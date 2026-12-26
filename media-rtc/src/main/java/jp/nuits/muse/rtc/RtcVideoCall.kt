package jp.nuits.muse.rtc

import jp.nuits.muse.protocol.monotonicMs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

interface VideoH264Sink {
    /** Receives one complete H.264 Annex-B access unit and optional SPS-parsed (width, height). */
    fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?)
    /** True if the decoder needs an IDR keyframe immediately. */
    val needsKeyframe: Boolean
    val dropped: Long get() = 0
}

sealed class VideoCallEvent {
    data class Connected(val transport: String) : VideoCallEvent()
    data class VideoFrame(val width: Int, val height: Int) : VideoCallEvent()
    data class AudioLevel(val micRms: Int, val speaking: Boolean) : VideoCallEvent()
}

class MediaStats {
    internal val startedMs = monotonicMs()
    internal val incoming = AtomicLong()
    val bytesIn get() = incoming.get()
    @Volatile var transport = ""
        internal set
    @Volatile var rtpAudio = 0L
        internal set
    @Volatile var rtpVideo = 0L
        internal set
    @Volatile var rtcp = 0L
        internal set
    @Volatile var srtpErrors = 0L
        internal set
    @Volatile var decodeErrors = 0L
        internal set
    @Volatile var lateAudio = 0L
        internal set
    @Volatile var videoFrames = 0L
        internal set
    @Volatile var plisSent = 0L
        internal set
}

class RtcMediaSession(
    private val offer: JoinOffer,
    private val answer: JoinAnswer,
    private val host: String,
    private val port: Int,
    private val onAudio48k: (ByteArray) -> Unit,
    private val onVideoUnit: (ByteArray, Pair<Int, Int>?) -> Unit,
    private val udp: Boolean = true,
    private val tcp: Boolean = true,
    internal val resolveHost: (String) -> Array<InetAddress> = InetAddress::getAllByName,
) {
    companion object {
        const val OPUS_PT = 111
        const val H264_PT = 127
        const val CLIENT_AUDIO_SSRC = 100L
        const val CLIENT_VIDEO_SSRC = 101L
        const val SERVER_AUDIO_SSRC = 200L
        const val SERVER_VIDEO_SSRC = 201L
        private const val CHECK_INTERVAL_MS = 200L
        private const val CONSENT_INTERVAL_MS = 4_000L
        private const val CONSENT_TIMEOUT_MS = 30_000L
        private const val CHECK_RESPONSE_WINDOW_MS = 5_000L
    }

    private class MediaPath(
        val kind: String,
        private val sendFn: (ByteArray) -> Unit,
        private val closeFn: () -> Unit,
    ) {
        private val sendLock = Any()
        fun send(data: ByteArray) = synchronized(sendLock) {
            try {
                sendFn(data)
            } catch (_: Exception) {
            }
        }
        fun close() {
            try {
                closeFn()
            } catch (_: Exception) {
            }
        }
    }

    private val rng = SecureRandom()
    private val srtp = SrtpSession(offer.srtpKey)
    private val username = "${answer.serverUfrag}:${offer.clientUfrag}"
    private val tieBreaker = rng.nextLong()
    private val paths = CopyOnWriteArrayList<MediaPath>()
    private val connecting = CopyOnWriteArrayList<Socket>()
    private val pendingLock = Any()
    private val pendingChecks = LinkedHashMap<String, Pair<MediaPath, Long>>()

    @Volatile
    private var selected: MediaPath? = null
    private val connected = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean(false)
    val lost = CompletableDeferred<Unit>()
    val stats = MediaStats()

    private val h264 = H264Depacketizer()
    private val rxLock = Any()
    private val txLock = Any()
    private var decoder: MuseOpusDecoder? = null
    private var encoder: MuseOpusEncoder? = null
    private var txSeq = rng.nextInt(1 shl 16)
    private var txTs = rng.nextLong() and 0xFFFFFFFFL
    private var audioSeq: Int? = null
    private var lastPliMs: Long? = null
    private var videoDims: Pair<Int, Int>? = null
    private val workerJobs = CopyOnWriteArrayList<Job>()

    val lastMediaMs = AtomicLong(monotonicMs())
    val lastConsentMs = AtomicLong(monotonicMs())
    val transportName get() = stats.transport

    // A native resolver may keep blocking after interruption. Never join it on the call's deadline.
    private suspend fun resolve(): Array<InetAddress> = suspendCancellableCoroutine { continuation ->
        val lookup = FutureTask { continuation.resumeWith(runCatching { resolveHost(host) }) }
        continuation.invokeOnCancellation { lookup.cancel(true) }
        Dispatchers.IO.asExecutor().execute(lookup)
    }

    private suspend fun startPaths(scope: CoroutineScope) {
        val seen = mutableSetOf<InetAddress>()
        fun start(addr: InetAddress) {
            if (closed.get() || selected != null || !seen.add(addr)) return
            if (udp) workerJobs.add(scope.launch(Dispatchers.IO) { openUdp(addr) })
            if (tcp) workerJobs.add(scope.launch(Dispatchers.IO) { openTcp(addr) })
        }

        // Start ICE on JOIN addresses immediately. DNS may add more paths until one wins.
        for (address in listOf(answer.ipv4, answer.ipv6)) {
            if (address.isEmpty()) continue
            try {
                start(InetAddress.getByName(address))
            } catch (_: UnknownHostException) {
                // Ignore a malformed advertised address.
            }
        }
        if (host.isNotEmpty()) {
            try {
                resolve().forEach(::start)
            } catch (e: UnknownHostException) {
                if (seen.isEmpty()) throw e
            }
        }
        if (seen.isEmpty()) throw IOException("No media addresses available")
    }

    suspend fun connect(scope: CoroutineScope, timeoutMs: Long = 10_000L): String {
        check(!closed.get() && workerJobs.isEmpty()) { "Connect a media session only once" }
        require(udp || tcp) { "Enable at least one media transport" }
        val discovery = scope.launch(Dispatchers.IO) {
            try {
                startPaths(scope)
            } catch (e: Exception) {
                connected.completeExceptionally(e)
            }
        }
        workerJobs.add(discovery)

        val checkJob = scope.launch(Dispatchers.IO) {
            while (isActive && !closed.get() && selected == null) {
                for (p in paths) {
                    sendCheck(p, nominate = false)
                }
                delay(CHECK_INTERVAL_MS)
            }
        }

        try {
            withTimeout(timeoutMs) { connected.await() }
        } catch (e: Exception) {
            close()
            throw e
        } finally {
            discovery.cancel()
            checkJob.cancel()
        }

        val winner = selected
        closeConnecting()
        for (p in paths) {
            if (p !== winner) p.close()
        }
        if (winner == null || closed.get() || lost.isCompleted) {
            close()
            throw IOException("Media connection lost during ICE setup")
        }
        stats.transport = winner.kind
        val now = monotonicMs()
        lastMediaMs.set(now)
        lastConsentMs.set(now)
        sendCheck(winner, nominate = true)
        workerJobs.add(scope.launch(Dispatchers.IO) { consentLoop() })
        requestKeyframe()
        return winner.kind
    }

    private fun openUdp(addr: InetAddress) {
        val kind = if (addr is Inet6Address) "udp6" else "udp4"
        var sock: DatagramSocket? = null
        var path: MediaPath? = null
        try {
            sock = DatagramSocket()
            sock.soTimeout = 1000
            sock.connect(InetSocketAddress(addr, port))
            val s = sock
            val candidatePath = MediaPath(
                kind = kind,
                sendFn = { data ->
                    if (!s.isClosed) {
                        s.send(DatagramPacket(data, data.size))
                    }
                },
                closeFn = { s.close() },
            )
            path = candidatePath
            paths.add(candidatePath)
            if (closed.get() || selected?.let { it !== candidatePath } == true) return
            sendCheck(candidatePath, nominate = false)
            val buf = ByteArray(65535)
            val pkt = DatagramPacket(buf, buf.size)
            while (!closed.get() && !s.isClosed) {
                try {
                    pkt.length = buf.size
                    s.receive(pkt)
                    val len = pkt.length
                    if (len > 0) {
                        onPacket(candidatePath, buf.copyOfRange(0, len))
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    if (selected != null && selected !== candidatePath) break
                }
            }
        } catch (_: Exception) {
            if (path != null && selected === path && !closed.get()) {
                lost.complete(Unit)
            }
        } finally {
            if (path != null) paths.remove(path)
            try {
                sock?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun openTcp(addr: InetAddress) {
        val kind = "tcp"
        var sock: Socket? = null
        var path: MediaPath? = null
        try {
            sock = Socket()
            // A blocking Socket.connect is not interrupted by cancelling its coroutine.
            connecting.add(sock)
            try {
                if (closed.get() || selected != null) return
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(addr, port), 5000)
            } finally {
                connecting.remove(sock)
            }
            val s = sock
            val outStream = DataOutputStream(s.getOutputStream())
            val inStream = DataInputStream(s.getInputStream())
            val candidatePath = MediaPath(
                kind = kind,
                sendFn = { data ->
                    if (!s.isClosed) {
                        outStream.writeShort(data.size)
                        outStream.write(data)
                        outStream.flush()
                    }
                },
                closeFn = { s.close() },
            )
            path = candidatePath
            paths.add(candidatePath)
            if (closed.get() || selected?.let { it !== candidatePath } == true) return
            sendCheck(candidatePath, nominate = false)
            while (!closed.get() && !s.isClosed) {
                val size = inStream.readUnsignedShort()
                val frame = ByteArray(size)
                inStream.readFully(frame)
                onPacket(candidatePath, frame)
            }
            if (selected === candidatePath && !closed.get()) {
                lost.complete(Unit)
            }
        } catch (_: Exception) {
            if (path != null && selected === path && !closed.get()) {
                lost.complete(Unit)
            }
        } finally {
            if (path != null) paths.remove(path)
            try {
                sock?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun closeConnecting() {
        for (socket in connecting) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun sendCheck(path: MediaPath, nominate: Boolean) {
        val prio = ((if (path.kind.startsWith("udp")) 110 else 90) shl 24) or (0xFFFF shl 8) or 255
        val (pkt, txid) = RtcStun.bindingRequest(username, offer.serverPwd, prio, tieBreaker, nominate)
        val key = txid.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        synchronized(pendingLock) {
            pendingChecks[key] = path to monotonicMs()
            if (pendingChecks.size > 64) {
                val oldest = pendingChecks.keys.firstOrNull()
                if (oldest != null) pendingChecks.remove(oldest)
            }
        }
        path.send(pkt)
    }

    private suspend fun consentLoop() {
        while (!closed.get()) {
            delay(CONSENT_INTERVAL_MS)
            val sel = selected
            if (sel == null || monotonicMs() - lastConsentMs.get() > CONSENT_TIMEOUT_MS) {
                lost.complete(Unit)
                return
            }
            sendCheck(sel, nominate = true)
        }
    }

    private fun onPacket(path: MediaPath, data: ByteArray) {
        if (closed.get()) return
        stats.incoming.addAndGet(data.size.toLong())
        if (RtcStun.isStun(data)) {
            val txid = data.copyOfRange(8, 20)
            val key = txid.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            val entry = synchronized(pendingLock) { pendingChecks[key] }
            if (entry != null &&
                entry.first === path &&
                (monotonicMs() - entry.second) <= CHECK_RESPONSE_WINDOW_MS &&
                RtcStun.parseResponse(data, txid, offer.serverPwd)
            ) {
                synchronized(pendingLock) { pendingChecks.remove(key) }
                if (path === selected) {
                    lastConsentMs.set(monotonicMs())
                }
                if (selected == null) {
                    synchronized(this) {
                        if (!closed.get() && selected == null) {
                            selected = path
                            connected.complete(Unit)
                        }
                    }
                }
            }
            return
        }
        if (path !== selected || data.size < 12) return
        if (RtpCodec.isRtcp(data)) {
            // Reports (including BYE) are not RTP activity and cannot end the call.
            stats.rtcp++
            return
        }

        val ssrc = ByteBuffer.wrap(data, 8, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
        if (ssrc != SERVER_AUDIO_SSRC && ssrc != SERVER_VIDEO_SSRC) return

        val packet = try {
            RtpCodec.parseRtp(srtp.unprotectRtp(data))
        } catch (_: Exception) {
            stats.srtpErrors++
            return
        }
        lastMediaMs.set(monotonicMs())

        when (packet.payloadType) {
            OPUS_PT -> {
                stats.rtpAudio++
                val prev = audioSeq
                if (prev != null && ((packet.seq - prev) and 0xFFFF) >= 0x8000) {
                    stats.lateAudio++
                    return
                }
                audioSeq = packet.seq
                val pcm48 = try {
                    synchronized(rxLock) {
                        if (closed.get()) return
                        val dec = decoder ?: MuseOpusDecoder().also { decoder = it }
                        dec.decode(packet.payload)
                    }
                } catch (_: Exception) {
                    stats.decodeErrors++
                    return
                }
                onAudio48k(pcm48)
            }
            H264_PT -> {
                stats.rtpVideo++
                val unit = h264.push(packet)
                if (h264.needsKeyframe) {
                    requestKeyframe()
                }
                if (unit != null) {
                    stats.videoFrames++
                    videoDims = RtpCodec.spsDimensions(unit) ?: videoDims
                    onVideoUnit(unit, videoDims)
                }
            }
        }
    }

    fun requestKeyframe() {
        if (closed.get()) return
        val now = monotonicMs()
        synchronized(txLock) {
            if (closed.get() || selected == null || lastPliMs?.let { now - it < 1000L } == true) return
            stats.plisSent++
            lastPliMs = now
            val pli = RtpCodec.buildPli(CLIENT_VIDEO_SSRC, SERVER_VIDEO_SSRC)
            val protectedPli = srtp.protectRtcp(pli)
            selected?.send(protectedPli)
        }
    }

    fun sendAudio48k(pcm48k20ms: ByteArray) {
        if (closed.get()) return
        synchronized(txLock) {
            if (closed.get()) return
            val enc = encoder ?: MuseOpusEncoder(32000).also { encoder = it }
            val opusPayload = enc.encode(pcm48k20ms)
            val pkt = RtpCodec.buildRtp(OPUS_PT, txSeq, txTs, CLIENT_AUDIO_SSRC, opusPayload)
            txSeq = (txSeq + 1) and 0xFFFF
            txTs = (txTs + MuseOpusEncoder.FRAME_SAMPLES) and 0xFFFFFFFFL
            val protectedPkt = srtp.protectRtp(pkt)
            selected?.send(protectedPkt)
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        connected.cancel()
        for (j in workerJobs) j.cancel()
        workerJobs.clear()
        closeConnecting()
        for (p in paths) p.close()
        paths.clear()
        selected = null
        synchronized(txLock) {
            try {
                encoder?.close()
            } catch (_: Exception) {
            }
            encoder = null
        }
        synchronized(rxLock) {
            try {
                decoder?.close()
            } catch (_: Exception) {
            }
            decoder = null
        }
    }
}
