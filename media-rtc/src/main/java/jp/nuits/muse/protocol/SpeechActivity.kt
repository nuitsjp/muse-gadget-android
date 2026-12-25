package jp.nuits.muse.protocol

// Only controls call timeouts. Never discard quiet PCM based on this estimate.
internal class SpeechActivity {
    private var samples = 0

    fun update(rms: Int, samples24k: Int): Boolean {
        // Echo Show 5: idle RMS around 20–60, quiet speech around 150–250.
        samples = if (rms >= 120) (samples + samples24k).coerceAtMost(1920) else 0
        return samples >= 1920 // 80 ms at 24 kHz
    }

    fun reset() {
        samples = 0
    }
}
