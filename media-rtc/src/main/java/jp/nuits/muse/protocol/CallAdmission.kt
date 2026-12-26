package jp.nuits.muse.protocol

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal fun timeoutMs(seconds: Double): Long {
    require(seconds.isFinite() && seconds > 0) { "Timeout must be finite and positive" }
    return (seconds * 1000).toLong().coerceAtLeast(1)
}

internal fun monotonicMs() = System.nanoTime() / 1_000_000

/** The response must acknowledge both the request and its result, including when retrying a saved end. */
fun isEndCallAcknowledged(status: Int, body: ByteArray): Boolean {
    if (status !in 200..299) return false
    val ack = try {
        strictObject(body.decodeToString(throwOnInvalidSequence = true))
    } catch (_: Exception) {
        return false
    }
    return ack.opt("ok") == true && ack.optJSONObject("result")?.opt("ok") == true
}

enum class EndCallResult { ACKNOWLEDGED, REJECTED, UNCONFIRMED }

internal fun endCallResult(status: Int, body: ByteArray): EndCallResult = when {
    isEndCallAcknowledged(status, body) -> EndCallResult.ACKNOWLEDGED
    status in 400..499 -> EndCallResult.REJECTED
    else -> EndCallResult.UNCONFIRMED
}

/** Resend the original body only on a link to the same owner and VM. */
suspend fun LinkSession.sendEndCall(body: ByteArray, timeoutMs: Long): EndCallResult {
    val (status, response) = request(
        "POST", "/voice/end-call", body, listOf(NoiseHeader("Content-Type", "application/json")),
        timeoutMs = timeoutMs,
    )
    return endCallResult(status, response)
}

/** One admission, one end request. Its id never comes from a peer. */
internal class CallAdmission(
    private val session: LinkSession,
    threadId: String?,
    cleanupTimeoutSec: Double,
    private val retry: ((String, ByteArray) -> Unit)?,
) {
    init { require(threadId == null || threadId.isNotBlank()) { "Invalid thread ID" } }

    val id = UUID.randomUUID().toString()
    var threadId = threadId
        private set
    var sessionId: String? = null
        private set
    private val used = AtomicBoolean()
    private val started = Instant.now()
    val timeout = timeoutMs(cleanupTimeoutSec)
    var stream: DuplexNoiseStream? = null
    @Volatile var sent = false
    var acknowledged = false
        private set
    var drainIncomplete = false
        private set
    var cleanupError: Throwable? = null
        private set
    var cleanupCancelled = false
        private set

    fun confirm(event: JSONObject) {
        require(sessionId == null && event.opt("call_id") == id) { "Duplicate or mismatched voice call identity" }
        val sid = event.opt("session_id")
        val thread = if (event.isNull("thread_id")) null else event.opt("thread_id")
        require(sid is String && sid.isNotBlank()) { "Missing voice session identity" }
        require(threadId == null || threadId == thread) { "Voice thread identity mismatch" }
        require(thread == null || thread is String && thread.isNotBlank()) { "Invalid voice thread identity" }
        sessionId = sid
        threadId = thread as String?
    }

    suspend fun runOnce(release: suspend () -> Unit, run: suspend () -> String): String {
        check(used.compareAndSet(false, true)) { "A call can only run once" }
        var primary: Throwable? = null
        try {
            currentCoroutineContext().ensureActive()
            return run()
        } catch (e: Throwable) {
            primary = e
            throw e
        } finally {
            withContext(NonCancellable) {
                val local = runCatching { release() }.exceptionOrNull()
                val remote = runCatching { finish() }.exceptionOrNull()
                if (local != null && remote != null) remote.addSuppressed(local)
                cleanupError = remote ?: local
            }
            cleanupCancelled = !currentCoroutineContext().isActive
            cleanupError?.let { error ->
                if (primary != null) primary.addSuppressed(error)
                else if (!cleanupCancelled) throw error
            }
            if (primary == null) currentCoroutineContext().ensureActive()
        }
    }

    private suspend fun finish() {
        val media = stream
        var failure: Throwable? = null
        try {
            withTimeout(timeout) {
                if (sent) end()
                if (media != null) {
                    media.halfClose()
                    while (media.readChunk() != null) { /* Ignore media after stop. */ }
                }
            }
        } catch (e: Exception) {
            if (acknowledged) drainIncomplete = true else failure = e
        } finally {
            if (media != null) {
                try {
                    withTimeout(1_000) { media.close() }
                } catch (e: Exception) {
                    if (failure != null) failure.addSuppressed(e) else if (drainIncomplete) throw e
                }
            }
        }
        failure?.let { throw it }
    }

    private suspend fun end() {
        val format = DateTimeFormatterBuilder().appendInstant(3).toFormatter()
        val body = JSONObject()
            .put("call_id", id)
            .put("call_started_at", format.format(started))
            .put("call_ended_at", format.format(maxOf(Instant.now(), started.plusMillis(1))))
            .apply { threadId?.let { put("thread_id", it) } }
            .toString().encodeToByteArray()
        try {
            if (!session.isReadyAndOpen) throw IOException("Call connection no longer owned or open")
            if (session.sendEndCall(body, timeout) != EndCallResult.ACKNOWLEDGED) {
                throw IOException("End-call was not acknowledged")
            }
            acknowledged = true
        } catch (error: Throwable) {
            if (session.isOwned()) {
                runCatching { retry?.invoke(id, body) }.exceptionOrNull()?.let(error::addSuppressed)
            }
            throw error
        }
    }
}
