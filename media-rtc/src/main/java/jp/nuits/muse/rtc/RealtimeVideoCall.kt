package jp.nuits.muse.rtc

import jp.nuits.muse.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.Base64
import kotlin.math.roundToInt

data class VideoSummary(
    val frames: Long, val size: Pair<Int, Int>?, val fps: Double, val kbitPerSecond: Long,
    val transport: String, val stopped: Boolean, val videoDropped: Long, val playbackDropped: Long,
)

class RealtimeVideoCall(
    private val session: LinkSession,
    private val deviceId: String,
    private val videoSink: VideoH264Sink,
    val threadId: String? = null,
    private val halfDuplex: Boolean = true,
    micThreshold: Int = 0,
    idleTimeoutSec: Double = 45.0,
    overallTimeoutSec: Double = 300.0,
    readyTimeoutSec: Double = 35.0,
    cleanupTimeoutSec: Double = 10.0,
    mediaTimeoutSec: Double = 10.0,
    private val silenceTimer: CallSilenceTimer? = null,
    onRemoteCleanupFailed: ((callId: String, bodyBytes: ByteArray) -> Unit)? = null,
    private val onEvent: (VideoCallEvent) -> Unit = {},
) : RealtimeCall {
    private val admission = CallAdmission(session, threadId, cleanupTimeoutSec, onRemoteCleanupFailed)
    private val microphone = VideoInput(micThreshold)
    private val idleMs = timeoutMs(idleTimeoutSec)
    private val overallMs = timeoutMs(overallTimeoutSec)
    private val readyMs = timeoutMs(readyTimeoutSec)
    private val mediaMs = timeoutMs(mediaTimeoutSec)
    val callId get() = admission.id
    override val admissionSent get() = admission.sent
    val endCallAcknowledged get() = admission.acknowledged
    val cleanupError get() = admission.cleanupError
    val cleanupCancelled get() = admission.cleanupCancelled
    val stats get() = media?.stats
    @Volatile var reason = ""
        private set
    @Volatile var videoStopped = false
        private set
    @Volatile var videoSize: Pair<Int, Int>? = null
        private set
    @Volatile var videoFrames = 0L
        private set
    @Volatile var playbackDropped = 0L
        private set
    @Volatile var playbackError: IOException? = null
        private set
    @Volatile private var endedMs: Long? = null
    @Volatile private var activityMs = monotonicMs()
    private val hangupRequested = CompletableDeferred<String>()
    @Volatile
    private var media: RtcMediaSession? = null
    @Volatile
    private var sinkRef: VoicePcmSink? = null

    private val downsampler = Pcm48To24Downsampler()
    private val playbackLock = Any()
    private val playbackQueue = ArrayDeque<Pair<ByteArray, Boolean>>()
    private var playbackBytes = 0

    @Volatile
    private var playingUntilMs = monotonicMs() - 300
    @Volatile
    private var videoStarted = false

    override fun requestHangup(reason: String) {
        hangupRequested.complete(reason)
    }

    fun requestKeyframe() {
        media?.requestKeyframe()
    }

    override suspend fun bargeIn() {
        synchronized(playbackLock) {
            playbackQueue.clear()
            playbackBytes = 0
        }
        playingUntilMs = monotonicMs() - 300
        try {
            sinkRef?.flushPcm()
        } catch (_: Exception) {
        }
        onEvent(VideoCallEvent.AudioLevel(0, false))
    }


    fun summary(): VideoSummary {
        val metrics = stats
        val elapsed = if (metrics == null) 0 else (endedMs ?: monotonicMs()) - metrics.startedMs
        return VideoSummary(
            videoFrames, videoSize, if (elapsed > 0) (videoFrames * 10000.0 / elapsed).roundToInt() / 10.0 else 0.0,
            if (metrics != null && elapsed > 0) (metrics.bytesIn * 8.0 / elapsed).roundToInt().toLong() else 0,
            metrics?.transport.orEmpty(), videoStopped, videoSink.dropped, playbackDropped,
        )
    }

    private fun result(status: Int, body: ByteArray, what: String): JSONObject {
        if (status !in 200..299) throw IOException("$what failed (HTTP $status)")
        val json = try {
            strictObject(body.decodeToString(throwOnInvalidSequence = true))
        } catch (error: Exception) {
            throw IOException("$what returned invalid JSON", error)
        }
        if (json.opt("ok") != true) throw IOException("$what rejected (HTTP $status)")
        return json.optJSONObject("result") ?: throw IOException("Missing $what result")
    }

    override suspend fun run(source: VoicePcmSource, sink: VoicePcmSink, realtimeInput: Boolean): String {
        var workers: Job? = null
        return admission.runOnce(release = {
            endedMs = monotonicMs()
            workers?.cancel()
            media?.close()
            val joined = withTimeoutOrNull(minOf(1000, admission.timeout)) { workers?.join(); true }
            sinkRef = null
            synchronized(playbackLock) {
                playbackQueue.clear()
                playbackBytes = 0
            }
            try {
                sink.flushPcm()
            } catch (e: IOException) {
                playbackError = e
            }
            if (joined == null) throw SocketTimeoutException("Video worker shutdown timed out")
        }) {
            val started = monotonicMs()
            sinkRef = sink
            if (hangupRequested.isCompleted) return@runOnce hangupRequested.await().also { reason = it }
            val owner = SupervisorJob()
            workers = owner
            val scope = CoroutineScope(Dispatchers.IO + owner)
            val active = scope.async {
                val rtc = withTimeout(minOf(readyMs, overallMs)) { start(scope) }
                activityMs = monotonicMs()
                onEvent(VideoCallEvent.Connected(rtc.transportName))
                val input = scope.async {
                    microphone.pump(source, realtimeInput,
                        gated = { halfDuplex && monotonicMs() < playingUntilMs + 300 + safeDeviceLatencyMs { source.inputLatencyMs } },
                        level = { rms, speech ->
                            if (speech) {
                                activityMs = monotonicMs()
                                silenceTimer?.speech()
                            }
                            onEvent(VideoCallEvent.AudioLevel(rms, false))
                        },
                    ) { pcm ->
                        checkOwner()
                        rtc.sendAudio48k(pcm)
                    }
                }
                val output = scope.async { play(sink, realtimeInput) }
                val watchdog = scope.async { watch(rtc, started) }
                select<String> {
                    input.onAwait { it }
                    output.onAwait { it }
                    watchdog.onAwait { it }
                }
            }
            select<String> {
                hangupRequested.onAwait { it }
                active.onAwait { it }
            }.also { reason = it }
        }
    }

    private fun checkOwner() {
        if (!session.isOwned()) throw IOException("Call pairing is gone")
    }

    private suspend fun start(scope: CoroutineScope): RtcMediaSession {
        // Fail before requesting admission if this ABI cannot use Opus.
        MuseOpusEncoder().close()
        MuseOpusDecoder().close()
        currentCoroutineContext().ensureActive()
        val (epStatus, epBody) = session.request("GET", "/voice/calls/media-endpoint")
        val endpoint = result(epStatus, epBody, "media endpoint")
        val host = endpoint.opt("host") as? String
        val port = endpoint.opt("port") as? Int
        val vipCode = RtcJoin.ENDPOINT_TYPES[endpoint.opt("vip_type") as? String]
        if (host.isNullOrBlank() || port == null || port !in 1..65535 || vipCode == null) {
            throw IOException("Invalid media endpoint")
        }

        val offer = RtcJoin.buildJoin(
            threadId = threadId,
            edgeHost = host,
            edgePort = port,
            vipType = vipCode,
            video = true,
        )
        val joinBody = JSONObject()
            .put("payload_b64", Base64.getEncoder().encodeToString(offer.payload))
            .put("call_id", callId)
            .put("call_media_type", "video")
            .put("device_id", deviceId)
            .put("proactive_greeting_enabled", false)
            .put("enable_media_to_cosmos", endpoint.optBoolean("enable_media_to_cosmos", false))
        if (!threadId.isNullOrEmpty()) {
            joinBody.put("thread_id", threadId)
        }

        currentCoroutineContext().ensureActive()
        admission.sent = true
        val (jStatus, jBody) = session.request(
            method = "POST",
            path = "/voice/calls/join",
            body = joinBody.toString().toByteArray(Charsets.UTF_8),
            headers = listOf(NoiseHeader("Content-Type", "application/json")),
        )
        val joined = result(jStatus, jBody, "call join")
        val ansB64 = joined.opt("payload_b64") as? String
        if (ansB64.isNullOrEmpty()) throw IOException("VM admitted no media for video call")
        val answer = RtcJoin.parseJoinResponse(Base64.getDecoder().decode(ansB64))

        val rtc = RtcMediaSession(
            offer = offer,
            answer = answer,
            host = host,
            port = port,
            onAudio48k = { pcm48 -> onInboundAudio48k(pcm48) },
            onVideoUnit = { unit, dims -> video(scope, unit, dims) },
        )
        media = rtc
        currentCoroutineContext().ensureActive()
        rtc.connect(scope, timeoutMs = readyMs)
        return rtc
    }

    private fun video(scope: CoroutineScope, unit: ByteArray, dims: Pair<Int, Int>?) {
        if (videoStopped || !scope.isActive) return
        videoFrames++
        if (dims != null) videoSize = dims
        try {
            videoSink.writeUnit(unit, dims)
            if (dims != null) onEvent(VideoCallEvent.VideoFrame(dims.first, dims.second))
            if (videoSink.needsKeyframe) {
                requestKeyframe()
            } else if (!videoStarted) {
                videoStarted = true
                scope.launch { delay(1000L); requestKeyframe() }
            }
        } catch (_: Exception) {
            videoStopped = true
        }
    }

    private suspend fun watch(rtc: RtcMediaSession, started: Long): String {
        while (true) {
            checkOwner()
            val now = monotonicMs()
            if (rtc.lost.isCompleted || now - rtc.lastMediaMs.get() > mediaMs) return "media_lost"
            if (now - started >= overallMs) return "overall_timeout"
            val playing = now < playingUntilMs
            if (silenceTimer?.expired(playing, now) ?: (!playing && now - activityMs >= idleMs)) return "idle_timeout"
            delay(100)
        }
    }

    private fun onInboundAudio48k(pcm48: ByteArray) {
        val pcm24 = downsampler.feed(pcm48)
        var offset = 0
        while (offset < pcm24.size) {
            val end = (offset + RealtimeVoiceCall.FRAME_BYTES).coerceAtMost(pcm24.size)
            val part = pcm24.copyOfRange(offset, end)
            val audible = RealtimeVoiceCall.pcmRms(part) > 300
            synchronized(playbackLock) {
                while (playbackQueue.isNotEmpty() && playbackBytes + part.size > RealtimeVoiceCall.MAX_PLAYBACK_BYTES) {
                    val dropped = playbackQueue.removeFirst()
                    playbackBytes -= dropped.first.size
                    playbackDropped++
                }
                playbackQueue.addLast(part to audible)
                playbackBytes += part.size
            }
            offset = end
        }
    }

    private suspend fun play(sink: VoicePcmSink, live: Boolean): Nothing {
        var speaking = false
        var deadline = monotonicMs()
        while (true) {
            currentCoroutineContext().ensureActive()
            val item = synchronized(playbackLock) {
                val first = playbackQueue.peekFirst()
                if (first == null || sink.queueCapacityBytes > 0 &&
                    sink.queuedBytes + first.first.size > sink.queueCapacityBytes) null
                else playbackQueue.removeFirst().also { playbackBytes -= it.first.size }
            }
            if (item == null) {
                if (speaking && monotonicMs() >= playingUntilMs) {
                    speaking = false
                    onEvent(VideoCallEvent.AudioLevel(0, false))
                }
                delay(10)
                deadline = monotonicMs()
                continue
            }
            val (pcm, audible) = item
            val duration = pcm.size * 1000L / (RealtimeVoiceCall.SAMPLE_RATE * 2)
            var reportedQueued: Int? = null
            try {
                val writtenQueued = sink.writePcm(pcm)
                if (sink.queueCapacityBytes > 0) reportedQueued = writtenQueued
            } catch (e: IOException) {
                if (!live) throw e
                playbackError = e
            }
            val now = monotonicMs()
            val heldMs = if (reportedQueued != null) {
                reportedQueued.coerceAtLeast(0).toLong() * 1000L / (RealtimeVoiceCall.SAMPLE_RATE * 2)
            } else duration
            if (audible) {
                val outLatency = safeDeviceLatencyMs { sink.outputLatencyMs }
                playingUntilMs = maxOf(playingUntilMs, now + heldMs + outLatency + RealtimeVoiceCall.SETTLE_MS)
                activityMs = now
            }
            val active = now < playingUntilMs
            if (active || speaking != active) onEvent(VideoCallEvent.AudioLevel(0, active))
            speaking = active
            deadline = maxOf(deadline + duration, now - 200)
            delay((deadline - now).coerceAtLeast(0))
        }
    }
}
