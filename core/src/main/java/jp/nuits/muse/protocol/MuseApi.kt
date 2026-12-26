package jp.nuits.muse.protocol

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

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
