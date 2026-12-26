package jp.nuits.muse.protocol

class MicStats {
    var sentSamples = 0L
        internal set
    var mutedSamples = 0L
        internal set
    var belowThresholdFrames = 0L
        internal set
    val sentSeconds get() = sentSamples / 24000.0
    val mutedSeconds get() = mutedSamples / 24000.0
    val mutedFraction get() = if (sentSamples == 0L) 0.0 else mutedSamples.toDouble() / sentSamples
}

/** Count only frames accepted by the transport. The input position also includes discarded capture. */
internal class MicInput(
    private val threshold: Int,
    collectStats: Boolean,
    speechTimeoutSec: Double? = null,
    private var speechAfterBytes: Long = 0,
) {
    init {
        require(threshold in 0..32767) { "Mic threshold must be between 0 and 32767" }
        require(speechAfterBytes >= 0)
        speechTimeoutSec?.let { timeoutMs(it) }
    }

    val stats = if (collectStats) MicStats() else null
    private var lastSpeech: Long? = null
    private var quietBytes = speechTimeoutSec?.times(48000)
    @Volatile var noSpeech = false
        private set

    fun armWake(preRollBytes: Int) {
        require(preRollBytes in 0..48_000)
        if (quietBytes == null) {
            quietBytes = 5.0 * 48000
            speechAfterBytes = preRollBytes.toLong()
        }
    }

    data class Frame(val pcm: ByteArray, val rms: Int, val active: Boolean, val muted: Boolean, val capturedMs: Long)

    fun prepare(pcm: ByteArray, eof: Boolean, now: Long): Frame {
        val rms = RealtimeVoiceCall.pcmRms(pcm)
        val active = rms >= maxOf(300, threshold)
        val muted = eof || rms < threshold && lastSpeech?.let { now - it <= 400 } != true
        return Frame(if (muted && !eof) ByteArray(pcm.size) else pcm, rms, active, muted, now)
    }

    fun sent(frame: Frame, eof: Boolean = false, position: Long = 0) {
        // A hold can discard prepared audio before the transport accepts it.
        if (frame.active) lastSpeech = frame.capturedMs
        if (!eof && stats != null) {
            val samples = frame.pcm.size / 2
            stats.sentSamples += samples
            if (frame.rms < threshold) stats.belowThresholdFrames++
            if (frame.muted) stats.mutedSamples += samples
        }
        val left = quietBytes ?: return
        if (eof || position >= speechAfterBytes) {
            quietBytes = if (!frame.muted && frame.rms >= 300) null else left - frame.pcm.size
            noSpeech = quietBytes?.let { it <= 0 } == true
        }
    }
}
