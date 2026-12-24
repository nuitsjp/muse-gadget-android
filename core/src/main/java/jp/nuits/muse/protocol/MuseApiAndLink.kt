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
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class MuseVmEntry(
    val vmUrl: String,
    val vmAuthToken: String,
    val vmName: String,
    val vmId: String,
    val isDefault: Boolean,
    val suspended: Boolean = false,
)

data class WakeVmAnswer(
    val status: Int?,
    val retryAfterSeconds: Double? = null,
)

data class TokenRefreshAnswer(
    val accessToken: String?,
    val refreshToken: String?,
    val status: Int?,
)

object MuseApi {
    const val APP_VERSION = "0.2.0"
    const val FETCH_PATH = "/fetch_vms"
    const val REFRESH_PATH = "/device_token/refresh"
    const val WAKE_PATH = "/vm/wake"
    const val MAX_REDIRECTS = 5
    const val NO_ANSWER = 0
    private const val RETRY_AFTER_MAX_S = 86400.0
    private val VM_LABEL_RE = Regex("^[A-Za-z0-9-]+$")
    private val EXPLICIT_SCHEME_RE = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val SAFE_RETRY_AFTER_INTERCEPTOR = Interceptor { chain ->
        val resp = chain.proceed(chain.request())
        val ra = resp.header("Retry-After")?.trim()
        if (ra != null && ra.length > 6 && ra.all { it in '0'..'9' }) {
            val digits = ra.trimStart('0').ifEmpty { "0" }
            val capped = if (digits.length > 6) "86400" else minOf(digits.toInt(), 86400).toString()
            resp.newBuilder().header("Retry-After", capped).build()
        } else {
            resp
        }
    }
    internal val SAFE_WS_RETRY_AFTER_INTERCEPTOR = Interceptor { chain ->
        try {
            chain.proceed(chain.request())
        } catch (_: NumberFormatException) {
            // OkHttp 4.12 skips networkInterceptors when forWebSocket=true, so
            // RetryAndFollowUpInterceptor.retryAfter throws NumberFormatException on HTTP 503
            // with a >9-digit Retry-After header. Return 503 cleanly instead of crashing Dispatcher.
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message("Service Unavailable")
                .header("Retry-After", "86400")
                .body("".toResponseBody(null))
                .build()
        } catch (e: RuntimeException) {
            throw IOException(e.message ?: "Unexpected HTTP client error", e)
        }
    }

    val httpClient: OkHttpClient by lazy {
        val trust = MuseTrustManager()
        val context = javax.net.ssl.SSLContext.getInstance("TLS")
        context.init(null, arrayOf(trust), null)
        OkHttpClient.Builder()
            .sslSocketFactory(context.socketFactory, trust)
            .addInterceptor(SAFE_WS_RETRY_AFTER_INTERCEPTOR)
            .addNetworkInterceptor(SAFE_RETRY_AFTER_INTERCEPTOR)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    fun userAgent(): String = "musegadget/$APP_VERSION (Android)"

    fun vmSessionId(vm: MuseVmEntry): String {
        if (vm.vmId.isNotEmpty()) return vm.vmId
        val idx = vm.vmUrl.indexOf("://")
        if (idx < 0) return ""
        val hostPart = vm.vmUrl.substring(idx + 3)
        val dot = hostPart.indexOf('.')
        if (dot <= 0) return ""
        val label = hostPart.substring(0, dot)
        return if (VM_LABEL_RE.matches(label)) label else ""
    }

    fun requireVm(vms: List<MuseVmEntry>, vmId: String): MuseVmEntry {
        require(vmId.isNotBlank())
        return requireNotNull(vms.singleOrNull { vmSessionId(it) == vmId }) { "VM ID must match exactly one leased VM" }
    }

    fun selectVm(vms: List<MuseVmEntry>, preferredVmId: String? = null): MuseVmEntry? {
        if (!preferredVmId.isNullOrEmpty()) {
            for (vm in vms) {
                if (vmSessionId(vm) == preferredVmId) return vm
            }
        }
        return vms.firstOrNull { it.isDefault } ?: vms.firstOrNull()
    }

    fun sameOrigin(urlA: String, urlB: String): Boolean {
        return try {
            val a = URI(urlA)
            val b = URI(urlB)
            if (a.userInfo != null || b.userInfo != null) return false
            val schemeA = a.scheme?.lowercase() ?: return false
            val schemeB = b.scheme?.lowercase() ?: return false
            val hostA = a.host?.lowercase() ?: return false
            val hostB = b.host?.lowercase() ?: return false
            val portA = if (a.port != -1) a.port else defaultPort(schemeA)
            val portB = if (b.port != -1) b.port else defaultPort(schemeB)
            schemeA == schemeB && hostA == hostB && portA == portB && portA != -1
        } catch (_: Exception) {
            false
        }
    }

    private fun defaultPort(scheme: String): Int = when (scheme) {
        "http", "ws" -> 80
        "https", "wss" -> 443
        else -> -1
    }

    internal fun resolveSameOrigin(baseUrl: String, location: String): String? {
        val baseUri = try {
            URI(baseUrl)
        } catch (_: Exception) {
            return null
        }
        if (baseUri.userInfo != null) return null
        val baseScheme = baseUri.scheme?.lowercase() ?: return null
        val httpScheme = when (baseScheme) {
            "http", "ws" -> "http"
            "https", "wss" -> "https"
            else -> return null
        }
        val hasExplicitScheme = EXPLICIT_SCHEME_RE.containsMatchIn(location)
        if (hasExplicitScheme && location.substringBefore(':').lowercase() != baseScheme) {
            return null
        }
        val httpBase = (httpScheme + baseUrl.substring(baseScheme.length)).toHttpUrlOrNull() ?: return null
        if (httpBase.username.isNotEmpty() || httpBase.password.isNotEmpty()) return null
        val httpLoc = if (hasExplicitScheme) httpScheme + location.substring(baseScheme.length) else location
        val httpResolved = httpBase.resolve(httpLoc) ?: return null
        if (httpResolved.username.isNotEmpty() || httpResolved.password.isNotEmpty()) return null
        val resolved = baseScheme + httpResolved.toString().substring(httpScheme.length)
        return resolved.takeIf { sameOrigin(baseUrl, it) }
    }

    internal fun executeWithinOrigin(
        initialRequest: Request,
        client: OkHttpClient = httpClient,
        deadlineNanos: Long? = null,
    ): Response {
        val safeClient = if (SAFE_RETRY_AFTER_INTERCEPTOR in client.networkInterceptors) {
            client
        } else {
            client.newBuilder().addNetworkInterceptor(SAFE_RETRY_AFTER_INTERCEPTOR).build()
        }
        var req = initialRequest
        var redirects = 0
        while (true) {
            val call = safeClient.newCall(req)
            if (deadlineNanos != null) {
                val remaining = deadlineNanos - System.nanoTime()
                if (remaining <= 0) throw java.net.SocketTimeoutException("VM lookup timed out")
                call.timeout().timeout(remaining, TimeUnit.NANOSECONDS)
            }
            val resp = call.execute()
            val code = resp.code
            if (code !in intArrayOf(301, 302, 303, 307, 308)) {
                return resp
            }
            val location = resp.header("Location")
            if (location.isNullOrEmpty() || redirects >= MAX_REDIRECTS) {
                return resp
            }
            val resolved = req.url.resolve(location)?.toString() ?: return resp
            if (!sameOrigin(req.url.toString(), resolved)) {
                return resp
            }
            if (req.method != "GET" && code !in intArrayOf(307, 308)) {
                return resp
            }
            resp.close()
            req = req.newBuilder().url(resolved).removeHeader("Proxy-Authorization").build()
            redirects += 1
        }
    }

    fun fetchVmsWithStatus(accessToken: String, apiRoot: String = ServerHosts.DEFAULT_API_BASE): Pair<List<MuseVmEntry>, Int?> =
        fetchVmsWithStatus(accessToken, apiRoot) {}

    internal fun fetchVmsWithStatus(
        accessToken: String,
        apiRoot: String,
        onFailure: (Exception) -> Unit,
    ): Pair<List<MuseVmEntry>, Int?> {
        val req = Request.Builder()
            .url(apiRoot.trimEnd('/') + FETCH_PATH)
            .get()
            .header("Authorization", "Bearer $accessToken")
            .header("X-API-Version", "1.0.0")
            .header("User-Agent", userAgent())
            .build()
        val resp = try {
            executeWithinOrigin(req, deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(15))
        } catch (e: IOException) {
            onFailure(e)
            return emptyList<MuseVmEntry>() to null
        } catch (e: RuntimeException) {
            onFailure(e)
            return emptyList<MuseVmEntry>() to null
        }
        resp.use { r ->
            if (!r.isSuccessful) {
                return emptyList<MuseVmEntry>() to r.code
            }
            val text = try {
                r.body?.bytes()?.decodeToString(throwOnInvalidSequence = true) ?: ""
            } catch (e: Exception) {
                onFailure(e)
                return emptyList<MuseVmEntry>() to null
            }
            val data = try {
                JSONObject(text)
            } catch (e: Exception) {
                onFailure(e)
                return emptyList<MuseVmEntry>() to null
            }
            if (data.optString("error_title", "").isNotEmpty() || data.optString("backend_error_code", "").isNotEmpty()) {
                return emptyList<MuseVmEntry>() to r.code
            }
            val arr = data.optJSONArray("vm_list") ?: return emptyList<MuseVmEntry>() to r.code
            val list = mutableListOf<MuseVmEntry>()
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                val url = (entry.opt("vm_ws_url") as? String).orEmpty().ifEmpty { (entry.opt("vm_url") as? String).orEmpty() }
                val token = (entry.opt("vm_auth_token") as? String).orEmpty()
                if (url.isNotEmpty() && token.isNotEmpty()) {
                    list.add(
                        MuseVmEntry(
                            vmUrl = url,
                            vmAuthToken = token,
                            vmName = entry.optString("vm_name", ""),
                            vmId = (entry.opt("vm_id") as? String).orEmpty(),
                            isDefault = entry.optBoolean("default", false),
                            suspended = entry.optString("vm_state") == "SUSPENDED",
                        )
                    )
                }
            }
            return list to r.code
        }
    }

    fun parseRetryAfterSeconds(value: String?, dateHeader: String? = null, nowEpochSec: Double = System.currentTimeMillis() / 1000.0): Double? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.all { it in '0'..'9' }) {
            val digits = trimmed.trimStart('0').ifEmpty { "0" }
            return if (digits.length > 6) RETRY_AFTER_MAX_S else minOf(digits.toDouble(), RETRY_AFTER_MAX_S)
        }
        val targetSec = parseHttpDateSeconds(trimmed) ?: return null
        val baseSec = dateHeader?.let { parseHttpDateSeconds(it) }
            ?: nowEpochSec.takeIf { it >= 1704067200.0 }
            ?: return null
        return minOf(maxOf(targetSec - baseSec, 0.0), RETRY_AFTER_MAX_S)
    }

    private fun parseHttpDateSeconds(text: String): Double? = try {
        ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond().toDouble()
    } catch (_: Exception) {
        null
    }

    private fun oneShotJsonBody(json: JSONObject): RequestBody = object : RequestBody() {
        // Prevent automatic OkHttp retries (including 503 Retry-After: 0) from bypassing rate/rotation gates.
        private val data = json.toString().toByteArray(Charsets.UTF_8)
        override fun contentType() = JSON_MEDIA
        override fun contentLength() = data.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: okio.BufferedSink) {
            sink.write(data)
        }
    }

    fun wakeVm(
        accessToken: String,
        vmId: String,
        apiRoot: String = ServerHosts.DEFAULT_API_BASE,
        client: OkHttpClient = httpClient,
    ): WakeVmAnswer {
        val body = oneShotJsonBody(JSONObject().put("vm_id", vmId))
        val req = Request.Builder()
            .url(apiRoot.trimEnd('/') + WAKE_PATH)
            .post(body)
            .header("Authorization", "Bearer $accessToken")
            .header("X-API-Version", "1.0.0")
            .header("User-Agent", userAgent())
            .build()
        val resp = try {
            executeWithinOrigin(req, client)
        } catch (_: IOException) {
            return WakeVmAnswer(null)
        } catch (_: RuntimeException) {
            return WakeVmAnswer(null)
        }
        resp.use { r ->
            val retry = if (r.code == 429 || r.code == 503) {
                parseRetryAfterSeconds(r.header("Retry-After"), r.header("Date"))
            } else {
                null
            }
            return WakeVmAnswer(r.code, retry)
        }
    }

    fun mayHaveRotated(status: Int?): Boolean {
        if (status == null || status in 300..499 || status == 503) return false
        return status == NO_ANSWER || status >= 500
    }

    fun refreshDeviceToken(
        refreshToken: String,
        deviceId: String,
        apiRoot: String = ServerHosts.DEFAULT_API_BASE,
        sdkToken: String? = null,
        client: OkHttpClient = httpClient,
    ): TokenRefreshAnswer {
        val rawRefresh = refreshToken.substringAfterLast(':')
        val json = JSONObject().put("device_id", deviceId).apply {
            if (!sdkToken.isNullOrBlank()) put("sdk_token", sdkToken)
        }
        val req = Request.Builder()
            .url(apiRoot.trimEnd('/') + REFRESH_PATH)
            .post(oneShotJsonBody(json))
            .header("Authorization", "Bearer hatch_refresh:$rawRefresh")
            .header("User-Agent", userAgent())
            .build()

        // The refresh token is in the headers. Track each redirect hop separately.
        var headersStarted = false
        val trackedClient = client.newBuilder()
            .apply {
                if (SAFE_RETRY_AFTER_INTERCEPTOR !in client.networkInterceptors) {
                    addNetworkInterceptor(SAFE_RETRY_AFTER_INTERCEPTOR)
                }
            }
            .eventListener(object : okhttp3.EventListener() {
                override fun callStart(call: okhttp3.Call) { headersStarted = false }
                override fun requestHeadersStart(call: okhttp3.Call) { headersStarted = true }
            })
            .build()
        val resp = try {
            executeWithinOrigin(req, trackedClient)
        } catch (_: IOException) {
            return TokenRefreshAnswer(null, null, if (headersStarted) NO_ANSWER else null)
        } catch (_: RuntimeException) {
            return TokenRefreshAnswer(null, null, if (headersStarted) NO_ANSWER else null)
        }
        resp.use { r ->
            if (!r.isSuccessful) {
                return TokenRefreshAnswer(null, null, r.code)
            }
            val payload = try {
                val root = JSONObject(r.body?.string() ?: "")
                root.optJSONObject("payload") ?: root
            } catch (_: Exception) {
                return TokenRefreshAnswer(null, null, NO_ANSWER)
            }
            val newAccess = (payload.opt("access_token") as? String)?.trim().orEmpty()
            val newRefresh = (payload.opt("refresh_token") as? String)?.trim().orEmpty()
            return if (newAccess.isNotEmpty() && newRefresh.isNotEmpty()) {
                TokenRefreshAnswer(newAccess, newRefresh, 200)
            } else {
                TokenRefreshAnswer(null, null, NO_ANSWER)
            }
        }
    }
}

enum class LinkOutcome {
    CLOSED,
    AUTH_REJECTED,
    FORBIDDEN,
    UNREACHABLE,
    UNPAIRED,
    STOPPED,
}

data class DeviceDescription(
    val nodeId: String,
    val displayName: String,
    val version: String,
    val modelId: String = "android",
    val modelName: String = "Android",
    val guide: String? = null,
    val capabilities: JSONObject? = null,
) {
    init {
        require(modelId.matches(Regex("[a-z0-9-]{1,64}")))
        require(modelName.length in 1..128 && modelName.all { it in ' '..'~' && it != '"' && it != '\\' })
        require(guide == null || guide.toByteArray().size in 1..4096)
        require(capabilities == null || guide != null) { "Capabilities are part of device.guide" }
    }

    internal fun guidePayload() = JSONObject().put("format", "markdown").put("guide", guide)
        .put("capabilities", capabilities)

    internal fun registerMessage(requestId: String): JSONObject {
        val cmds = JSONObject()
        cmds.put("device.health", JSONObject()
            .put("description", "Device uptime, load, memory, storage, temperature and software version.")
            .put("required", JSONObject()).put("optional", JSONObject()))
        if (guide != null) cmds.put(
            "device.guide",
            JSONObject()
                .put("description", "Return the Markdown guide describing this Muse gadget.")
                .put("required", JSONObject())
                .put("optional", JSONObject())
        )
        val params = JSONObject()
            .put("node_id", nodeId)
            .put("display_name", displayName)
            .put("platform", "android")
            .put("version", version)
            .put("device_family", "gadget")
            .put("model_id", modelId)
            .put("metadata", JSONObject().put("model_name", modelName))
            .put("is_wakeup_supported", false)
            .put("commands_v2", cmds)
        return JSONObject()
            .put("type", "req")
            .put("id", requestId)
            .put("method", "link.register")
            .put("params", params)
    }
}

object ControlFraming {
    const val MAX_INBOUND_MESSAGE = 4 * 1024 * 1024

    fun encodeMessage(obj: JSONObject): ByteArray {
        val raw = obj.toString().toByteArray(Charsets.UTF_8)
        val out = ByteBuffer.allocate(4 + raw.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(raw.size)
        out.put(raw)
        return out.array()
    }

    class Decoder {
        private val buf = ByteArrayOutputStream()
        private var error: IllegalArgumentException? = null

        fun check() { error?.let { throw it } }

        fun feed(chunk: ByteArray): List<JSONObject> {
            check()
            buf.write(chunk)
            val all = buf.toByteArray()
            var offset = 0
            val result = mutableListOf<JSONObject>()
            while (all.size - offset >= 4) {
                val len = ByteBuffer.wrap(all, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (len < 0 || len > MAX_INBOUND_MESSAGE) {
                    buf.reset()
                    error = IllegalArgumentException("Control message too large: $len")
                    if (result.isEmpty()) check()
                    return result
                }
                if (all.size - offset < 4 + len) break
                offset += 4
                if (len > 0) {
                    offset += len
                    try {
                        result.add(strictObject(all.decodeToString(offset - len, offset, throwOnInvalidSequence = true)))
                    } catch (_: Exception) {
                    }
                }
            }
            buf.reset()
            if (offset < all.size) {
                buf.write(all, offset, all.size - offset)
            }
            return result
        }
    }
}

class ResponseSizeException internal constructor() : IOException("Response stream byte limit exceeded")

class HttpStatusException(val status: Int, val body: ByteArray) : IOException("Request refused: HTTP $status")

/** The envelope decoder runs once per link. HTTP order and limits belong to each stream. */
private class ResponseOrder {
    var status: Int? = null
        private set
    @Volatile var ended = false
        private set

    fun accept(value: ServiceFrameValue): ByteArray {
        if (ended) throw IOException("Response data after EOF")
        return when (value) {
            is ServiceFrameValue.Reset -> throw IOException("Request stream reset")
            is ServiceFrameValue.Response -> {
                if (status != null || value.status !in 100..599) throw IOException("Invalid or duplicate response head")
                status = value.status
                ended = value.endBody
                value.body
            }
            is ServiceFrameValue.BodyChunk -> {
                if (status == null) throw IOException("Response body before head")
                ended = value.endBody
                value.data
            }
            else -> throw IOException("Unexpected request frame")
        }
    }
}

internal class BufferedCall {
    private val order = ResponseOrder()
    private val body = ByteArrayOutputStream()
    val done = CompletableDeferred<Pair<Int, ByteArray>>()

    fun onFrame(value: ServiceFrameValue) {
        if (done.isCompleted) return
        try {
            val data = order.accept(value)
            if (data.size > 1024 * 1024 - body.size()) throw ResponseSizeException()
            body.write(data)
            if (order.ended) done.complete(order.status!! to body.toByteArray())
        } catch (e: IOException) {
            done.completeExceptionally(e)
        }
    }
}

class DuplexNoiseStream internal constructor(
    private val session: LinkSession,
    val streamId: Long,
    private val service: NoiseServiceType,
    private val maxBufferBytes: Int,
    maxBufferChunks: Int = 256,
    private val coalesce: Boolean = false,
) {
    private val order = ResponseOrder()
    private var buffered = 0
    internal class Chunk(val bytes: ByteArray, var size: Int = bytes.size)
    private val chunks = Channel<Chunk>(capacity = if (coalesce) Channel.UNLIMITED else maxBufferChunks)
    private var tail: Chunk? = null
    private val responseReady = CompletableDeferred<Int>()
    @Volatile private var failure: Throwable? = null
    @Volatile private var closed = false
    private val inputClosed = AtomicBoolean()
    private val endLock = Mutex()
    @Volatile private var eofSent = false
    private var closeComplete = false
    val ended get() = order.ended
    var responseHeaders: List<NoiseHeader> = emptyList()
        private set

    @Synchronized
    internal fun onFrame(value: ServiceFrameValue) {
        if (closed || failure != null) return
        try {
            val data = order.accept(value)
            if (value is ServiceFrameValue.Response) {
                responseHeaders = value.headers
                responseReady.complete(value.status)
            }
            if (data.isNotEmpty()) {
                if (data.size > maxBufferBytes - buffered) throw ResponseSizeException()
                buffered += data.size
                if (coalesce) {
                    var offset = 0
                    while (offset < data.size) {
                        val last = tail
                        val part = last ?: Chunk(ByteArray(minOf(maxBufferBytes, 16 * 1024)), 0)
                        val n = minOf(part.bytes.size - part.size, data.size - offset)
                        data.copyInto(part.bytes, part.size, offset, offset + n)
                        offset += n
                        part.size += n
                        tail = part.takeIf { it.size < it.bytes.size }
                        if (last == null && chunks.trySend(part).isFailure) throw IOException("Stream already closed")
                    }
                } else if (chunks.trySend(Chunk(data)).isFailure) {
                    throw IOException("Response stream buffer full")
                }
            }
            if (ended) chunks.close()
        } catch (e: IOException) {
            fail(e)
        }
    }

    @Synchronized
    internal fun fail(error: Throwable) {
        if (failure == null) failure = error
        responseReady.completeExceptionally(error)
        chunks.close(error)
    }

    private fun ensureOpen() {
        failure?.let { throw it }
        if (closed) throw IOException("Request stream closed")
    }

    /** Await the HTTP status including non-2xx responses, leaving the body to the caller. */
    suspend fun awaitStatus(): Int = responseReady.await().also { ensureOpen() }

    suspend fun waitResponse(): Int {
        val status = awaitStatus()
        if (status !in 200..299) {
            val body = ByteArrayOutputStream()
            while (body.size() < 65536) {
                val chunk = readChunk() ?: break
                body.write(chunk, 0, minOf(chunk.size, 65536 - body.size()))
            }
            throw HttpStatusException(status, body.toByteArray())
        }
        return status
    }

    suspend fun readChunk(): ByteArray? = takeChunk(chunks.receiveCatching())

    internal val onChunk get() = chunks.onReceiveCatching

    @Synchronized internal fun takeChunk(result: ChannelResult<Chunk>): ByteArray? {
        if (coalesce) ensureOpen()
        if (closed) throw IOException("Request stream closed")
        if (result.isClosed) {
            ensureOpen()
            result.exceptionOrNull()?.let { throw it }
            return null
        }
        val part = result.getOrThrow()
        if (tail === part) tail = null
        buffered -= part.size
        return if (part.size == part.bytes.size) part.bytes else part.bytes.copyOf(part.size)
    }

    suspend fun sendBody(data: ByteArray, endBody: Boolean = false, beforeEncryptCheck: (() -> Unit)? = null) {
        ensureOpen()
        require(data.size <= 65536) { "Stream chunk exceeds 64 KiB" }
        if (endBody) {
            check(inputClosed.compareAndSet(false, true)) { "Stream input already closed" }
            endLock.withLock { send(data, true, beforeEncryptCheck) }
        } else {
            check(!inputClosed.get()) { "Stream input already closed" }
            send(data, false, beforeEncryptCheck)
        }
    }

    private suspend fun send(data: ByteArray, end: Boolean, beforeEncryptCheck: (() -> Unit)? = null) {
        session.sendStreamChunk(streamId, data, service, end) {
            ensureOpen()
            check(!eofSent) { "Stream input already closed" }
            beforeEncryptCheck?.invoke()
            if (end) eofSent = true
        }
    }

    suspend fun halfClose() {
        inputClosed.set(true)
        endLock.withLock {
            ensureOpen()
            if (!eofSent) send(ByteArray(0), true)
        }
    }

    suspend fun close() {
        closed = true
        responseReady.completeExceptionally(IOException("Stream closed"))
        chunks.cancel()
        synchronized(this) { tail = null }
        withContext(NonCancellable) {
            endLock.withLock {
                if (!closeComplete) {
                    if (!(ended && eofSent)) session.resetStream(streamId, service)
                    session.removeStream(streamId)
                    closeComplete = true
                }
            }
        }
    }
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
        private val nextSessionSeq = java.util.concurrent.atomic.AtomicLong(0L)
        private const val MAX_INLINE_REQUEST_BYTES = 64 * 1024
        private const val REQUEST_CHUNK_BYTES = 16 * 1024
    }

    internal val sessionSeq: Long = nextSessionSeq.incrementAndGet()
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
