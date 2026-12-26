package jp.nuits.muse.protocol

/** A single voice or video admission, including its media and end-of-call cleanup. */
interface RealtimeCall {
    /** Once true, opening another call could start a duplicate conversation. */
    val admissionSent: Boolean
    suspend fun run(source: VoicePcmSource, sink: VoicePcmSink, realtimeInput: Boolean = source.realtime): String
    suspend fun bargeIn()
    fun requestHangup(reason: String = "user_hangup")
}

interface VoicePcmSource {
    /** Reads the next 24 kHz mono PCM16LE frame (up to 1920 bytes = 960 samples). Null = EOF. */
    suspend fun nextFrame(): ByteArray?
    /** Live capture drops gated input. A finite source waits while the gate is closed. */
    val realtime: Boolean get() = false
    /** Non-null only after local activation. Its pre-roll never counts as post-wake speech. */
    val wakePreRollBytes: Int? get() = null
    /** Queued pre-roll / startup backlog bytes, or null if live unqueued capture. */
    fun backlogBytes(): Int? = null
    /** Capture latency in ms from microphone to nextFrame(); capped at MAX_DEVICE_LATENCY_MS. */
    val inputLatencyMs: Long get() = 0L
}

interface VoicePcmSink {
    /** Maximum bytes the hardware/playback queue holds. */
    val queueCapacityBytes: Int
    /** Currently queued unplayed bytes. */
    val queuedBytes: Int
    /** Playback latency in ms after queuedBytes stops counting audio; capped at MAX_DEVICE_LATENCY_MS. */
    val outputLatencyMs: Long get() = 0L
    /** Enqueues 24 kHz mono PCM16LE bytes and returns total bytes currently queued. */
    fun writePcm(pcm: ByteArray): Int
    /** Immediately stops and discards queued audio, returning discarded byte count. */
    fun flushPcm(): Int
}
