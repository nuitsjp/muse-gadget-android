package jp.nuits.muse.rtc

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** Saves Annex B without blocking a media receiver. Unless closeOutput is set, the caller owns the stream. */
class VideoStream(
    private val output: OutputStream,
    maxPending: Int = 8,
    private val closeOutput: Boolean = false,
) : VideoH264Sink, Closeable {
    private val pending = ArrayBlockingQueue<ByteArray>(maxPending)
    private val skipped = AtomicLong()
    override val dropped get() = skipped.get()
    @Volatile override var needsKeyframe = true
        private set
    @Volatile var written = 0L
        private set
    @Volatile var error: Exception? = null
        private set
    @Volatile private var closed = false
    private val worker = thread(name = "Muse H264", isDaemon = true) {
        try {
            while (!closed || pending.isNotEmpty()) {
                val unit = pending.poll(50, TimeUnit.MILLISECONDS) ?: continue
                if (error != null) {
                    skipped.incrementAndGet()
                    continue
                }
                try {
                    output.write(unit)
                    written++
                } catch (e: Exception) {
                    error = e
                    skipped.incrementAndGet()
                }
            }
            output.flush()
        } catch (e: Exception) {
            if (error == null) error = e
        } finally {
            if (closeOutput) try {
                output.close()
            } catch (e: Exception) {
                if (error == null) error = e
            }
        }
    }

    @Synchronized override fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?) {
        error?.let { throw it }
        if (closed) return
        if (needsKeyframe && RtpCodec.splitAnnexBNals(accessUnit).none { it[0].toInt() and 31 == 5 }) {
            skipped.incrementAndGet()
            return
        }
        needsKeyframe = !pending.offer(accessUnit.copyOf())
        if (needsKeyframe) skipped.incrementAndGet()
    }

    /** Queue a final flush and wait at most timeoutMs for the writer. A stalled write may still finish later. */
    fun finish(timeoutMs: Long = 2000): Boolean {
        require(timeoutMs >= 0)
        synchronized(this) { closed = true }
        if (timeoutMs != 0L) worker.join(timeoutMs)
        return !worker.isAlive
    }

    override fun close() {
        if (!finish()) throw IOException("Video output still writing")
        error?.let { throw it }
    }
}

/** Fan out to nonblocking sinks. A failed destination is retired for the rest of this call. */
class VideoOutputs(private vararg val outputs: VideoH264Sink) : VideoH264Sink, Closeable {
    private val active = outputs.toMutableList()
    val failed: List<VideoH264Sink> get() = synchronized(this) { outputs.filter { it !in active } }
    override val dropped get() = outputs.sumOf { it.dropped }
    override val needsKeyframe: Boolean
        @Synchronized get() {
            var needed = false
            visit { if (it.needsKeyframe) needed = true }
            return needed
        }

    @Synchronized override fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?) {
        visit { it.writeUnit(accessUnit, size) }
    }

    private inline fun visit(deliver: (VideoH264Sink) -> Unit) {
        val iterator = active.iterator()
        while (iterator.hasNext()) {
            try {
                deliver(iterator.next())
            } catch (_: Exception) {
                iterator.remove()
            }
        }
        if (active.isEmpty()) throw IOException("No call video output left")
    }

    override fun close() {
        var failure: Exception? = null
        for (output in outputs) if (output is Closeable) try {
            output.close()
        } catch (e: Exception) {
            if (failure == null) failure = e else failure.addSuppressed(e)
        }
        failure?.let { throw it }
    }
}
