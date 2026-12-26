package jp.nuits.muse.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import jp.nuits.muse.protocol.CheckStatus
import jp.nuits.muse.protocol.DeviceCheck
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.rtc.MuseOpusDecoder
import jp.nuits.muse.rtc.MuseOpusEncoder
import jp.nuits.muse.protocol.VoicePcmSink
import jp.nuits.muse.protocol.VoicePcmSource
import jp.nuits.muse.rtc.Pcm24To48Upsampler
import jp.nuits.muse.rtc.Pcm48To24Downsampler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/** Query formats and exercise Opus on synthetic silence. Does not open a microphone or speaker. */
fun checkAudio(deviceRate: Int = 24000): List<DeviceCheck> {
    require(deviceRate == 24000 || deviceRate == 48000)
    fun check(name: String, test: () -> Boolean) = if (runCatching(test).getOrDefault(false)) {
        DeviceCheck(name, CheckStatus.OK, "Supported")
    } else DeviceCheck(name, CheckStatus.FAIL, "Unavailable")
    return listOf(
        check("PCM input $deviceRate Hz") {
            AudioRecord.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0
        },
        check("PCM output $deviceRate Hz") {
            AudioTrack.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0
        },
        check("Opus") {
            val packet = MuseOpusEncoder().use { it.encode(ByteArray(MuseOpusEncoder.FRAME_BYTES)) }
            MuseOpusDecoder().use { it.decode(packet).size == MuseOpusEncoder.FRAME_BYTES }
        },
    )
}

private const val FRAME = RealtimeVoiceCall.FRAME_BYTES
private const val QUEUE = FRAME * 8

/** Counts are always in 24 kHz PCM bytes, including when using a 48 kHz device. */
class AndroidPcm24kTrack(
    private val deviceRate: Int = 24000,
    queueFrames: Int = 8,
    override val outputLatencyMs: Long = 0L,
) : VoicePcmSink, java.io.Closeable {
    init {
        require(deviceRate == 24000 || deviceRate == 48000)
        require(queueFrames in 8..125)
        require(outputLatencyMs in 0L..RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS)
    }
    private val ratio = deviceRate / 24000
    private var upsampler = Pcm24To48Upsampler()
    private var released = false
    override val queueCapacityBytes = FRAME * queueFrames
    private val minBuf = AudioTrack.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
    private val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(deviceRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(maxOf(minBuf, queueCapacityBytes * ratio))
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
        .apply {
            try { play() } catch (e: Exception) { release(); throw e }
        }
    private var written = 0L
    private var lastHead = 0L
    private var headWrap = 0L

    override val queuedBytes: Int
        @Synchronized get() {
            if (released || track.playState != AudioTrack.PLAYSTATE_PLAYING) throw IOException("Audio output stopped")
            val head = track.playbackHeadPosition.toLong() and 0xffffffffL
            if (head < lastHead) headWrap += 0x100000000L
            lastHead = head
            return ((written - headWrap - head).coerceAtLeast(0) * 2 / ratio).coerceAtMost(queueCapacityBytes.toLong()).toInt()
        }

    @Synchronized
    override fun writePcm(pcm: ByteArray): Int {
        require(pcm.size in 2..FRAME && pcm.size % 2 == 0)
        if (queuedBytes + pcm.size > queueCapacityBytes) throw IOException("Audio playback queue full")
        val bytes = if (ratio == 2) upsampler.feed(pcm) else pcm
        val count = track.write(bytes, 0, bytes.size, AudioTrack.WRITE_NON_BLOCKING)
        if (count > 0) written += count / 2
        if (count != bytes.size) throw IOException("Incomplete AudioTrack write ($count)")
        return queuedBytes
    }

    @Synchronized
    override fun flushPcm(): Int {
        if (released) return 0
        val discarded = queuedBytes
        track.pause()
        track.flush()
        written = 0
        lastHead = 0
        headWrap = 0
        upsampler = Pcm24To48Upsampler()
        track.play()
        return discarded
    }

    @Synchronized
    override fun close() {
        if (released) return
        released = true
        try {
            track.pause()
            track.flush()
            track.stop()
        } finally {
            track.release()
        }
    }
}

/** Start capture on the first read, so VM lookup and admission cannot queue pre-call audio. */
class AndroidMic24kCapture(
    deviceRate: Int = 24000,
    override val inputLatencyMs: Long = 0L,
) : VoicePcmSource, java.io.Closeable {
    init {
        require(deviceRate == 24000 || deviceRate == 48000)
        require(inputLatencyMs in 0L..RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS)
    }
    override val realtime = true
    private val ratio = deviceRate / 24000
    private val decimator = if (ratio == 2) Pcm48To24Downsampler() else null
    private val minBuf = AudioRecord.getMinBufferSize(deviceRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    @SuppressLint("MissingPermission")
    private val record = AudioRecord(
        MediaRecorder.AudioSource.VOICE_RECOGNITION, deviceRate, AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, QUEUE * ratio),
    ).apply {
        if (state != AudioRecord.STATE_INITIALIZED) {
            release()
            throw IOException("AudioRecord initialization failed")
        }
    }
    private var started = false
    private var closed = false

    override suspend fun nextFrame(): ByteArray = withContext(Dispatchers.IO) {
        synchronized(this@AndroidMic24kCapture) {
            check(!closed)
            if (!started) {
                record.startRecording()
                started = true
            }
        }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("Microphone stopped")
        val frame = ByteArray(FRAME * ratio)
        val count = record.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
        if (count <= 0 || count % 2 != 0) throw IOException("AudioRecord read failed ($count)")
        val bytes = if (count == frame.size) frame else frame.copyOf(count)
        decimator?.feed(bytes) ?: bytes
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try { if (started) record.stop() } finally { record.release() }
    }
}
