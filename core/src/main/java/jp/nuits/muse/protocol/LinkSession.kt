package jp.nuits.muse.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class LinkOutcome {
    CLOSED,
    AUTH_REJECTED,
    FORBIDDEN,
    UNREACHABLE,
    UNPAIRED,
    STOPPED,
}

class LinkSession(
    private val noiseHost: String,
    val vmId: String,
    private val vmAuthToken: String,
    val device: DeviceDescription,
    private val registerDevice: Boolean = true,
    appId: String? = null,
    private val ownerGuard: () -> Boolean = { true },
    private val onRegistered: (museName: String?) -> Unit = {},
    private val commands: LinkSession.() -> List<Command> = { emptyList() },
    private val onCommandsOmitted: (Set<String>) -> Unit = {},
    private val crashReports: CrashReports? = null,
    private val httpClient: OkHttpClient = MuseApi.httpClient,
    private val handshakeTimeoutMs: Long = 20_000L,
    private val noiseUrlOverride: String? = null,
    private val commandSlots: CommandSlots = CommandSlots(),
    /** Receives a registered name (or "unknown") and received, started, ok, dropped or an error code. */
    private val onCommandEvent: (name: String, event: String) -> Unit = { _, _ -> },
    /** Called as soon as Muse reports the device was unpaired, before session teardown. */
    private val onUnpaired: () -> Unit = {},
) {
    companion object {
        private const val MAX_INLINE_REQUEST_BYTES = 64 * 1024
        private const val REQUEST_CHUNK_BYTES = 16 * 1024
    }

    val isRegistered get() = registered.isCompleted && !registered.isCancelled && isReadyAndOpen
    private val started = AtomicBoolean()
    private val sendMutex = Mutex()
    private val chatWaits = mutableMapOf<String?, ChatWait>()
    private val wsEvents = Channel<Any>(capacity = 256)
    @Volatile private var ws: WebSocket? = null
    private lateinit var transport: NoiseTransport
    private val transportReady = CompletableDeferred<Unit>()
    private val streams = java.util.concurrent.ConcurrentHashMap<Long, DuplexNoiseStream>()
    private val bufferedRequests = java.util.concurrent.ConcurrentHashMap<Long, BufferedCall>()
    private var controlStreamId = 0L
    private lateinit var dispatcher: CommandDispatcher
    private val registered = CompletableDeferred<Unit>()
    private var registerReqId = ""
    private val controlDecoder = ControlFraming.Decoder()
    private val sessionExceptionHandler = CoroutineExceptionHandler { _, _ ->
        // Prevent uncaught child coroutine exceptions in SupervisorJob from crashing Android process.
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + sessionExceptionHandler)

    @Volatile
    var museName: String? = null
        private set

    @Volatile
    private var transportActive: Boolean = false

    val isReadyAndOpen: Boolean
        get() = transportActive && transportReady.isCompleted && !transportReady.isCancelled && isOwned()

    private class ChatWait {
        val mutex = Mutex()
        var users = 0
    }

    // Parentless answers cannot be attributed to two outstanding sends on the same chat.
    internal suspend fun <T> withChatLock(sessionId: String?, action: suspend () -> T): T {
        val wait = synchronized(chatWaits) {
            chatWaits.getOrPut(sessionId, ::ChatWait).also { it.users++ }
        }
        try {
            return wait.mutex.withLock { action() }
        } finally {
            synchronized(chatWaits) {
                if (--wait.users == 0) chatWaits.remove(sessionId)
            }
        }
    }

    private val appId = appId?.let(::validateAppId)

    internal fun buildNoiseUrl(): String {
        if (!noiseUrlOverride.isNullOrEmpty()) return noiseUrlOverride
        val encodedVm = URLEncoder.encode(vmId, "UTF-8").replace("+", "%20")
            .replace("%21", "!").replace("%7E", "~").replace("%27", "'").replace("%28", "(").replace("%29", ")")
        val base = "wss://$noiseHost/v1/noise?vm_id=$encodedVm"
        return if (appId != null) {
            "$base&app_id=${URLEncoder.encode(appId, "UTF-8")}"
        } else {
            base
        }
    }

    fun isOwned(): Boolean = ownerGuard()

    suspend fun waitTransportReady(timeoutMs: Long = 20_000L) {
        withTimeout(timeoutMs) { transportReady.await() }
        if (!isReadyAndOpen) throw IOException("Noise session closed")
    }

    suspend fun waitRegistered(timeoutMs: Long = 20_000L) {
        check(registerDevice)
        withTimeout(timeoutMs) { registered.await() }
        if (!isReadyAndOpen) throw IOException("Registered session closed")
    }

    suspend fun run(stopSignal: CompletableDeferred<Unit>): LinkOutcome {
        check(started.compareAndSet(false, true)) { "LinkSession is single-use" }
        var socket: WebSocket? = null

        try {
            if (!isOwned()) return LinkOutcome.CLOSED
            val wsClient = httpClient.newBuilder()
                // Let OkHttp try the next DNS route before the WebSocket upgrade.
                // LINK registration still starts only after onOpen.
                .retryOnConnectionFailure(true)
                .connectTimeout(5, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .apply {
                    interceptors().remove(MuseApi.SAFE_WS_RETRY_AFTER_INTERCEPTOR)
                    addInterceptor(MuseApi.SAFE_WS_RETRY_AFTER_INTERCEPTOR)
                }
                .build()
            var currentUrl = buildNoiseUrl()
            var httpCode = 0
            try {
                withTimeout(handshakeTimeoutMs) {
                    for (hop in 0..MuseApi.MAX_REDIRECTS) {
                        if (!isOwned()) {
                            httpCode = 0
                            break
                        }
                        val attempt = CompletableDeferred<Pair<Int, String?>>()
                        val req = Request.Builder()
                            .url(currentUrl)
                            .header("Authorization", "Bearer $vmAuthToken")
                            .header("User-Agent", MuseApi.userAgent())
                            .build()
                        val candidate = wsClient.newWebSocket(req, object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                ws = webSocket
                                attempt.complete(101 to null)
                            }

                            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                                if (ws === webSocket && wsEvents.trySend(bytes.toByteArray()).isFailure) {
                                    wsEvents.close(IOException("Noise receive queue full"))
                                    webSocket.cancel()
                                }
                            }

                            override fun onMessage(webSocket: WebSocket, text: String) {
                                if (ws === webSocket) wsEvents.close(IOException("Unexpected text WebSocket frame"))
                            }

                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                                webSocket.close(code, null)
                                if (ws === webSocket) wsEvents.close()
                            }

                            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                                if (ws === webSocket) wsEvents.close()
                            }

                            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                                val code = response?.code
                                val location = response?.header("Location")
                                if (!attempt.isCompleted) {
                                    if (code != null) attempt.complete(code to location)
                                    else attempt.completeExceptionally(t)
                                }
                                if (ws === webSocket) wsEvents.close(t)
                            }
                        })
                        val (code, location) = try {
                            attempt.await()
                        } catch (e: Throwable) {
                            candidate.cancel()
                            throw e
                        }
                        if (code == 101) {
                            socket = candidate
                            httpCode = 101
                            break
                        }
                        candidate.cancel()
                        httpCode = code
                        val nextUrl = if (code in intArrayOf(301, 302, 303, 307, 308) &&
                            hop < MuseApi.MAX_REDIRECTS &&
                            !location.isNullOrEmpty()
                        ) {
                            MuseApi.resolveSameOrigin(currentUrl, location)
                        } else {
                            null
                        }
                        if (nextUrl == null) break
                        currentUrl = nextUrl
                    }
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return LinkOutcome.CLOSED
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return LinkOutcome.CLOSED
            }
            if (httpCode == 401) return LinkOutcome.AUTH_REJECTED
            if (httpCode == 403) return LinkOutcome.FORBIDDEN
            if (httpCode in intArrayOf(502, 503, 504)) return LinkOutcome.UNREACHABLE
            if (httpCode != 101) return LinkOutcome.CLOSED
            val activeSocket = socket ?: return LinkOutcome.CLOSED

            // Noise XX 3-message handshake
            val initiator = NoiseXX.Initiator()
            initiator.initialize()
            val msg1 = initiator.writeMessage1()
            if (!activeSocket.send(msg1.toByteString())) return LinkOutcome.CLOSED

            val msg2Obj = try {
                withTimeout(handshakeTimeoutMs) { wsEvents.receive() }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                return LinkOutcome.CLOSED
            }
            val msg2 = msg2Obj as? ByteArray ?: return LinkOutcome.CLOSED
            initiator.readMessage2(msg2)
            if (!isOwned()) return LinkOutcome.CLOSED

            val msg3 = initiator.writeMessage3()
            if (!activeSocket.send(msg3.toByteString())) return LinkOutcome.CLOSED
            val (sendC, recvC) = initiator.split()
            transport = NoiseTransport(sendC, recvC)

            if (registerDevice) {
                openControlStream()
            }
            transportActive = true
            transportReady.complete(Unit)

            val outcomeDeferred = CompletableDeferred<LinkOutcome>()
            val readerJob = scope.launch {
                try {
                    readLoop()
                    val out = if (stopSignal.isCompleted) LinkOutcome.STOPPED else LinkOutcome.CLOSED
                    outcomeDeferred.complete(out)
                } catch (_: CancellationException) {
                    val out = if (stopSignal.isCompleted) LinkOutcome.STOPPED else LinkOutcome.CLOSED
                    outcomeDeferred.complete(out)
                } catch (_: RegistrationRejected) {
                    outcomeDeferred.complete(LinkOutcome.FORBIDDEN)
                } catch (_: UnpairedSignal) {
                    outcomeDeferred.complete(LinkOutcome.UNPAIRED)
                } catch (_: Throwable) {
                    val out = if (stopSignal.isCompleted) LinkOutcome.STOPPED else LinkOutcome.CLOSED
                    outcomeDeferred.complete(out)
                }
            }
            val stopWatcher = scope.launch {
                try {
                    stopSignal.await()
                    outcomeDeferred.complete(LinkOutcome.STOPPED)
                    readerJob.cancel()
                } catch (_: CancellationException) {
                }
            }
            val finalOutcome = outcomeDeferred.await()
            stopWatcher.cancel()
            readerJob.cancel()
            return finalOutcome
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return LinkOutcome.CLOSED
        } finally {
            transportActive = false
            val err = IOException("Noise session ended")
            registered.completeExceptionally(err)
            if (!transportReady.isCompleted) transportReady.completeExceptionally(err)
            scope.cancel()
            wsEvents.close()
            val s = withContext(NonCancellable) {
                sendMutex.withLock {
                    val active = socket ?: ws
                    ws = null
                    failRequests(err)
                    active
                }
            }
            if (s != null) {
                try {
                    if (!s.close(1000, null)) {
                        s.cancel()
                    }
                } catch (_: Exception) {
                    try {
                        s.cancel()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private class RegistrationRejected : Exception()
    private class UnpairedSignal : Exception()

    private suspend fun openControlStream() {
        sendEncrypted {
            val enc = transport.startStreamRequest("POST", "/api/gadget/control", NoiseServiceType.GADGET)
            controlStreamId = enc.streamId
            enc.frames
        }
        registerReqId = UUID.randomUUID().toString()
        dispatcher = CommandDispatcher(device, commands(), registerReqId, commandSlots, onCommandEvent)
        if (dispatcher.omitted.isNotEmpty()) onCommandsOmitted(dispatcher.omitted)
        val regMsg = dispatcher.registration
        val payload = ControlFraming.encodeMessage(regMsg)
        sendEncrypted {
            transport.encryptBodyChunk(controlStreamId, payload, NoiseServiceType.GADGET, endBody = false)
        }
    }

    private suspend fun readLoop() {
        while (true) {
            val res = wsEvents.receiveCatching()
            if (res.isClosed) break
            val frameBytes = res.getOrNull() as? ByteArray ?: continue
            val frame = transport.decryptFrame(frameBytes) ?: continue
            val sid = frame.streamId
            val valObj = frame.value ?: continue

            if (registerDevice && sid == controlStreamId) {
                when (valObj) {
                    is ServiceFrameValue.Response -> {
                        if (valObj.status !in 200..299) throw IOException("Control stream HTTP ${valObj.status}")
                        if (valObj.body.isNotEmpty()) handleControlBytes(valObj.body)
                        if (valObj.endBody) throw IOException("Control stream closed by VM")
                    }
                    is ServiceFrameValue.BodyChunk -> {
                        if (valObj.data.isNotEmpty()) handleControlBytes(valObj.data)
                        if (valObj.endBody) throw IOException("Control stream closed by VM")
                    }
                    is ServiceFrameValue.Reset -> throw IOException("Control stream reset")
                    else -> Unit
                }
                continue
            }

            val stream = streams[sid]
            if (stream != null) {
                stream.onFrame(valObj)
                continue
            }

            bufferedRequests[sid]?.onFrame(valObj)
        }
    }

    private suspend fun handleControlBytes(bytes: ByteArray) {
        val messages = controlDecoder.feed(bytes)
        for (msg in messages) {
            val method = msg.optString("method", "")
            val event = msg.optString("event", "")
            if (msg.optString("id", "") == registerReqId && method.isEmpty()) {
                val hasErr = msg.has("error") && !msg.isNull("error")
                val okField = !msg.has("ok") || msg.opt("ok") == true
                if (hasErr || !okField) throw RegistrationRejected()
                if (!registered.isCompleted && isReadyAndOpen) {
                    crashReports?.sendPending { report -> sendControl(report) }
                    registered.complete(Unit)
                    onRegistered(museName)
                    scope.launch {
                        val before = museName
                        fetchMuseName()
                        if (isReadyAndOpen && museName != before && !museName.isNullOrBlank()) {
                            onRegistered(museName)
                        }
                    }
                }
            } else if (event == "link.unpaired" || event == "node.unpaired" || method == "link.unpaired") {
                runCatching { onUnpaired() }
                throw UnpairedSignal()
            } else if (registered.isCompleted && method == "link.invoke") {
                val id = msg.opt("id") as? String ?: ""
                val name = msg.opt("command") as? String ?: ""
                val params = msg.opt("params") ?: JSONObject()
                scope.launch {
                    dispatcher.dispatch(id, name, params) { isReadyAndOpen }?.let { sendControl(it) }
                }
            }
        }
        controlDecoder.check()
    }

    private suspend fun sendControl(message: JSONObject) {
        val encoded = ControlFraming.encodeMessage(message)
        sendEncrypted {
            transport.encryptBodyChunk(controlStreamId, encoded, NoiseServiceType.GADGET, endBody = false)
        }
    }

    private suspend fun fetchMuseName() {
        try {
            val headers = listOf(
                NoiseHeader("x-request-id", UUID.randomUUID().toString()),
                NoiseHeader("x-app-id", "musegadget"),
            )
            val (status, body) = request("GET", "/api/gadget/me", ByteArray(0), headers, NoiseServiceType.GADGET, 15_000L)
            if (status in 200..299) {
                val json = strictObject(body.decodeToString(throwOnInvalidSequence = true))
                val name = json.optJSONObject("result")?.optString("muse_name", "")?.trim()
                if (!name.isNullOrEmpty()) {
                    museName = name
                }
            }
        } catch (_: Exception) {
        }
    }

    suspend fun request(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        headers: List<NoiseHeader> = emptyList(),
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        timeoutMs: Long = 60_000L,
    ): Pair<Int, ByteArray> {
        val call = BufferedCall()
        val upload = body.size > MAX_INLINE_REQUEST_BYTES
        var sid = 0L
        var completed = false
        try {
            sendEncrypted {
                val enc = if (upload) transport.startStreamRequest(method, path, service, headers)
                    else transport.encryptHttpRequest(method, path, body, service, headers)
                sid = enc.streamId
                bufferedRequests[sid] = call
                enc.frames
            }
            // Service body chunks are independent of the fragmentation of an encrypted Noise frame.
            if (upload) {
                for (start in body.indices step REQUEST_CHUNK_BYTES) {
                    currentCoroutineContext().ensureActive()
                    if (call.done.isCompleted) break
                    val end = minOf(start + REQUEST_CHUNK_BYTES, body.size)
                    sendStreamChunk(sid, body.copyOfRange(start, end), service, end == body.size, null)
                }
            }
            return withTimeout(timeoutMs) { call.done.await() }.also { completed = true }
        } finally {
            if (sid != 0L && bufferedRequests.remove(sid, call) && !completed) resetStream(sid, service)
        }
    }

    suspend fun openStreamRequest(
        method: String,
        path: String,
        headers: List<NoiseHeader> = emptyList(),
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        maxBufferBytes: Int = 2 * 1024 * 1024,
        maxBufferChunks: Int = 256,
        coalesce: Boolean = false,
    ): DuplexNoiseStream {
        require(maxBufferBytes > 0 && maxBufferChunks > 0)
        var stream: DuplexNoiseStream? = null
        sendEncrypted {
            val enc = transport.startStreamRequest(method, path, service, headers)
            val s = DuplexNoiseStream(this, enc.streamId, service, maxBufferBytes, maxBufferChunks, coalesce)
            streams[enc.streamId] = s
            stream = s
            enc.frames
        }
        return stream!!
    }

    /** Read a bounded HTTP response, including non-2xx status and headers. Cancel unfinished reads on exit. */
    suspend fun <T> streamHttp(
        method: String,
        path: String,
        body: ByteArray = byteArrayOf(),
        headers: List<NoiseHeader> = emptyList(),
        maxBufferBytes: Int = 1024 * 1024,
        consume: suspend (status: Int, stream: DuplexNoiseStream) -> T,
    ): T {
        val stream = openStreamRequest(method, path, headers + listOf(
            NoiseHeader("x-request-id", UUID.randomUUID().toString()), NoiseHeader("x-app-id", "musegadget")
        ), maxBufferBytes = maxBufferBytes, coalesce = true)
        try {
            if (body.isEmpty()) stream.halfClose()
            for (offset in body.indices step REQUEST_CHUNK_BYTES) {
                val end = minOf(offset + REQUEST_CHUNK_BYTES, body.size)
                stream.sendBody(body.copyOfRange(offset, end), endBody = end == body.size)
            }
            return consume(withTimeout(60_000) { stream.awaitStatus() }, stream)
        } finally {
            stream.close()
        }
    }

    internal suspend fun sendStreamChunk(
        streamId: Long,
        data: ByteArray,
        service: NoiseServiceType,
        endBody: Boolean,
        beforeEncryptCheck: (() -> Unit)?,
    ) {
        sendEncrypted(beforeEncryptCheck) {
            transport.encryptBodyChunk(streamId, data, service, endBody)
        }
    }

    internal suspend fun publishReset(streamId: Long, service: NoiseServiceType) {
        sendEncrypted { transport.encryptReset(streamId, service, "consumer closed") }
    }

    internal suspend fun resetStream(streamId: Long, service: NoiseServiceType) {
        withContext(NonCancellable) {
            try {
                withTimeout(1_000) { publishReset(streamId, service) }
            } catch (_: Exception) {
                // A failed reset already aborts the transport. Preserve the original cancellation or timeout.
            }
        }
    }

    internal fun removeStream(streamId: Long) {
        streams.remove(streamId)
    }

    private fun failRequests(error: IOException) {
        for (stream in streams.values) stream.fail(error)
        streams.clear()
        for (call in bufferedRequests.values) call.done.completeExceptionally(error)
        bufferedRequests.clear()
    }

    private suspend fun sendEncrypted(
        beforeEncryptCheck: (() -> Unit)? = null,
        build: () -> List<ByteArray>,
    ) = sendMutex.withLock {
        val socket = ws ?: throw IOException("WebSocket not connected")
        if (!isOwned()) throw IOException("Pairing no longer owned")
        beforeEncryptCheck?.invoke()
        // Once encryption has begun, even a partially queued batch consumes nonces.
        try {
            for (frame in build()) {
                if (!socket.send(frame.toByteString())) throw IOException("WebSocket send failed")
            }
        } catch (failure: Throwable) {
            transportActive = false
            ws = null
            wsEvents.cancel()
            failRequests(IOException("Noise send failed", failure))
            socket.cancel()
            throw failure
        }
    }
}
