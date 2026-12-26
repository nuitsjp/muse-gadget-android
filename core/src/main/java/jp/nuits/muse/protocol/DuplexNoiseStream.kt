package jp.nuits.muse.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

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
