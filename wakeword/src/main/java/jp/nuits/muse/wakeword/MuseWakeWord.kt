package jp.nuits.muse.wakeword

import java.io.Closeable
import java.io.File
import java.util.ArrayDeque

enum class WakeSensitivity(val nativeCode: Int) {
    LOW(0),
    DEFAULT(1),
    HIGH(2),
}

object MuseWakeWordNative {
    init {
        System.loadLibrary("muse_wakeword")
    }

    @JvmStatic
    external fun nativeCreate(sensitivity: Int, modelPath: ByteArray?): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    @JvmStatic
    external fun nativeReset(handle: Long): Boolean

    @JvmStatic
    external fun nativeFeed24k(handle: Long, pcm24k: ShortArray, frames: Int): Int

    @JvmStatic
    external fun nativeTakePeakScore(handle: Long): Float
}

interface WakeDetector {
    fun reset()
    fun feed24k(pcm24k: ShortArray, frames: Int = pcm24k.size): Boolean
}

class WakeWordDetector(
    sensitivity: WakeSensitivity = WakeSensitivity.DEFAULT,
    model: File? = null,
) : WakeDetector, Closeable {
    private val lock = Any()
    private var handle: Long = MuseWakeWordNative.nativeCreate(sensitivity.nativeCode, model?.absolutePath?.encodeToByteArray())

    init {
        if (handle == 0L) {
            throw IllegalStateException(if (model == null) "Hey Muse runner unavailable" else "Cannot open or run the requested Hey Muse model")
        }
    }

    override fun feed24k(pcm24k: ShortArray, frames: Int): Boolean {
        synchronized(lock) {
            check(handle != 0L) { "WakeWordDetector is closed" }
            require(frames in 0..pcm24k.size) { "Invalid PCM sample count" }
            val rc = MuseWakeWordNative.nativeFeed24k(handle, pcm24k, frames)
            if (rc < 0) {
                throw IllegalStateException("Hey Muse native inference failed; reset required")
            }
            return rc == 1
        }
    }

    fun takePeakScore(): Float {
        synchronized(lock) {
            if (handle == 0L) return 0f
            return MuseWakeWordNative.nativeTakePeakScore(handle)
        }
    }

    override fun reset() {
        synchronized(lock) {
            check(handle != 0L) { "WakeWordDetector is closed" }
            if (!MuseWakeWordNative.nativeReset(handle)) {
                throw IllegalStateException("Hey Muse native runner reset failed")
            }
        }
    }

    /** Tests chunk boundaries and reset on generated tones and silence. Does not open a microphone. */
    fun selfCheck() {
        val audio = ShortArray(4 * 24000) { i ->
            val t = i / 24000.0
            if ((t * 2).toInt() % 2 == 0) 0 else
                (6000 * kotlin.math.sin(2 * Math.PI * (300 + 200 * t) * t)).toInt().toShort()
        }
        synchronized(lock) {
            try {
                for (step in intArrayOf(960, 1, 3, 1023, 24000)) {
                    reset()
                    for (start in audio.indices step step) {
                        val frame = audio.copyOfRange(start, minOf(start + step, audio.size))
                        check(!feed24k(frame)) { "Wake signal detected on self-test tones" }
                    }
                }
            } finally {
                reset()
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (handle != 0L) {
                val h = handle
                handle = 0L
                MuseWakeWordNative.nativeDestroy(h)
            }
        }
    }
}

class WakeWordBacklogException : java.io.IOException("Wake word capture exceeded the admission buffer")

/** One second before detection. At most 91 seconds including admission, measured in PCM bytes. */
class PreRollFrameBuffer(
    private val maxPreRollBytes: Int = 48_000,
    private val maxStartupBytes: Int = 91 * 48_000,
) {
    init {
        require(maxPreRollBytes in 0..maxStartupBytes && maxPreRollBytes % 2 == 0 && maxStartupBytes > 0)
    }

    private val frames = ArrayDeque<ByteArray>()
    private var capturing = false
    private var bytes = 0
    private var muteUntilElapsedMs = 0L
    private var overflow = false
    var preRollBytesAtTrigger: Int = 0
        private set

    @Synchronized
    fun pushFrame(frameBytes: ByteArray, nowElapsedMs: Long = android.os.SystemClock.elapsedRealtime()) {
        if (!offer(frameBytes, nowElapsedMs)) {
            overflow = true
            throw WakeWordBacklogException()
        }
    }

    @Synchronized
    internal fun offer(frame: ByteArray, now: Long): Boolean {
        require(frame.size in 2..1920 && frame.size % 2 == 0) { "Expected 1–960 PCM16 samples" }
        if (overflow) throw WakeWordBacklogException()
        if (capturing) {
            if (now < muteUntilElapsedMs) return true
            if (frame.size > maxStartupBytes - bytes) return false
        }
        frames.addLast(frame)
        bytes += frame.size
        while (!capturing && bytes > maxPreRollBytes) {
            val excess = bytes - maxPreRollBytes
            val first = frames.removeFirst()
            if (excess < first.size) frames.addFirst(first.copyOfRange(excess, first.size))
            bytes -= minOf(excess, first.size)
        }
        return true
    }

    /** Chime suppression and omission of the wake phrase are explicit application choices. */
    @Synchronized
    fun startCapture(includePreRoll: Boolean = true, muteUntilElapsedMs: Long = 0L) {
        check(!capturing) { "Capture already started" }
        if (!includePreRoll) {
            frames.clear()
            bytes = 0
        }
        preRollBytesAtTrigger = bytes
        this.muteUntilElapsedMs = muteUntilElapsedMs
        capturing = true
    }

    @Synchronized
    fun muteUntil(untilElapsedMs: Long) {
        muteUntilElapsedMs = maxOf(muteUntilElapsedMs, untilElapsedMs)
    }

    @Synchronized
    fun pollTriggeredFrame(): ByteArray? {
        if (overflow) throw WakeWordBacklogException()
        if (!capturing) return null
        return frames.pollFirst()?.also { bytes -= it.size }
    }

    @Synchronized
    fun backlogBytes(): Int = if (capturing) bytes else 0

    @Synchronized
    fun reset() {
        capturing = false
        muteUntilElapsedMs = 0L
        preRollBytesAtTrigger = 0
        frames.clear()
        bytes = 0
        overflow = false
    }
}
