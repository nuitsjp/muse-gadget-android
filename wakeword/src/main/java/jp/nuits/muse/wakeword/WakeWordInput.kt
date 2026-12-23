package jp.nuits.muse.wakeword

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A detected call's queued 24 kHz mono PCM. The input belongs to this call only. */
class WakeWordInput internal constructor(private val queue: PreRollFrameBuffer) {
    private val changed = Channel<Unit>(Channel.CONFLATED)
    private val room = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var done = false
    @Volatile private var failure: Throwable? = null
    val preRollBytes get() = queue.preRollBytesAtTrigger
    fun backlogBytes() = queue.backlogBytes()

    suspend fun nextFrame(): ByteArray? {
        while (true) {
            failure?.let { throw it }
            val ended = done
            val frame = queue.pollTriggeredFrame()
            if (frame != null) {
                room.trySend(Unit)
                return frame
            }
            if (ended) {
                failure?.let { throw it }
                return null
            }
            changed.receive()
        }
    }

    internal suspend fun capture(
        detector: WakeDetector,
        source: suspend () -> ByteArray?,
        realtime: Boolean,
        wake: CompletableDeferred<Boolean>,
    ) {
        try {
            while (true) {
                val pcm = source() ?: break
                if (!wake.isCompleted) {
                    queue.pushFrame(pcm, 0)
                    val samples = ShortArray(pcm.size / 2)
                    ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
                    if (detector.feed24k(samples)) {
                        queue.startCapture()
                        wake.complete(true)
                    }
                } else {
                    if (realtime) queue.pushFrame(pcm, 0)
                    else while (!queue.offer(pcm, 0)) room.receive()
                    changed.trySend(Unit)
                }
                yield()
            }
        } catch (e: Throwable) {
            failure = e
            wake.completeExceptionally(e)
        } finally {
            done = true
            changed.trySend(Unit)
            wake.complete(false)
        }
    }
}

/**
 * Explicitly start local detection. Run a single WAV call, or listen again after each successful live call.
 * Open the current pairing and call inside [onWake]. Let call/cleanup failures propagate to stop listening.
 */
suspend fun WakeDetector.listenForCalls(
    source: suspend () -> ByteArray?,
    realtime: Boolean,
    wakeTimeoutMs: Long? = null,
    onWake: suspend (WakeWordInput) -> String,
): String {
    require(wakeTimeoutMs == null || wakeTimeoutMs > 0)
    while (true) {
        currentCoroutineContext().ensureActive()
        reset()
        val reason = coroutineScope {
            val input = WakeWordInput(PreRollFrameBuffer())
            val wake = CompletableDeferred<Boolean>()
            val reader = launch { input.capture(this@listenForCalls, source, realtime, wake) }
            try {
                val found = if (wakeTimeoutMs == null) wake.await() else withTimeout(wakeTimeoutMs) { wake.await() }
                if (!found) return@coroutineScope null
                onWake(input)
            } finally {
                reader.cancel()
            }
        } ?: return "no_wake_word"
        if (!realtime) return reason
    }
}
