package jp.nuits.muse.rtc

import jp.nuits.muse.protocol.MicInput
import jp.nuits.muse.protocol.SpeechActivity
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.VoicePcmSource
import jp.nuits.muse.protocol.monotonicMs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** A 24 kHz source can split a 20 ms Opus frame at any sample boundary. */
internal class VideoInput(threshold: Int) {
    private val mic = MicInput(threshold, false)

    suspend fun pump(
        source: VoicePcmSource,
        realtime: Boolean,
        gated: () -> Boolean,
        level: (Int, Boolean) -> Unit,
        send: (ByteArray) -> Unit,
    ): Nothing {
        val activity = SpeechActivity()
        val upsampler = Pcm24To48Upsampler()
        val silence = ByteArray(MuseOpusEncoder.FRAME_BYTES)
        val pending = ByteArray(silence.size)
        var filled = 0
        var deadline = monotonicMs().toDouble()

        suspend fun pace(frame: ByteArray, eof: Boolean = false) {
            currentCoroutineContext().ensureActive()
            send(frame)
            val backlog = if (realtime && !eof) source.backlogBytes() else null
            if (realtime && !eof && backlog == null) return
            val step = if (backlog != null && backlog > RealtimeVoiceCall.FRAME_BYTES) {
                20.0 / RealtimeVoiceCall.CATCH_UP_RATE
            } else 20.0
            deadline += step
            if (backlog != null) deadline = maxOf(deadline, monotonicMs() - 20.0)
            delay((deadline - monotonicMs()).toLong().coerceAtLeast(0L))
        }

        suspend fun emit() {
            if (realtime && gated()) {
                activity.reset()
                pace(silence)
                return
            }
            while (!realtime && gated()) {
                activity.reset()
                pace(silence)
            }
            val frame = mic.prepare(pending.copyOf(), eof = false, now = monotonicMs())
            level(frame.rms, activity.update(frame.rms, filled / 4)) // 48 kHz PCM16 to 24 kHz samples
            pace(frame.pcm)
            mic.sent(frame)
        }

        while (true) {
            currentCoroutineContext().ensureActive()
            val pcm = source.nextFrame() ?: break
            require(pcm.size in 2..RealtimeVoiceCall.FRAME_BYTES && pcm.size % 2 == 0) { "Expected a 24 kHz PCM16 frame" }
            val upsampled = upsampler.feed(pcm)
            var at = 0
            while (at < upsampled.size) {
                val count = minOf(upsampled.size - at, pending.size - filled)
                upsampled.copyInto(pending, filled, at, at + count)
                filled += count
                at += count
                if (filled == pending.size) {
                    emit()
                    filled = 0
                }
            }
            if (realtime && source.backlogBytes() == null) deadline = monotonicMs().toDouble()
        }
        if (filled != 0) {
            pending.fill(0, filled)
            emit()
        }
        // Silence after EOF keeps the return channel alive until the peer replies.
        deadline = monotonicMs().toDouble()
        while (true) pace(silence, eof = true)
    }
}
