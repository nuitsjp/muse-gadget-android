package jp.nuits.muse.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.VoicePcmSink
import jp.nuits.muse.protocol.VoicePcmSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

class AndroidPcm24kTrack : VoicePcmSink, java.io.Closeable {
    private val headLock = Any()
    private val writeLock = Any()
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)
    private val flushGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val minBuf = AudioTrack.getMinBufferSize(
        RealtimeVoiceCall.SAMPLE_RATE,
        AudioFormat.CHANNEL_OUT_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
    ).coerceAtLeast(RealtimeVoiceCall.FRAME_BYTES * 8)

    override val queueCapacityBytes: Int = maxOf(minBuf * 2, RealtimeVoiceCall.SAMPLE_RATE * 2) // >= 1s buffer

    private val track: AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RealtimeVoiceCall.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
        )
        .setBufferSizeInBytes(queueCapacityBytes)
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
        .apply { play() }

    private val writtenSamples = AtomicLong(0L)
    private var lastHeadUnsigned = 0L
    private var headWrapOffset = 0L

    private fun playedSamplesLocked(): Long {
        if (released.get()) return writtenSamples.get()
        val raw = try {
            track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        } catch (_: Exception) {
            return writtenSamples.get()
        }
        if (raw < lastHeadUnsigned) {
            headWrapOffset += 0x100000000L
        }
        lastHeadUnsigned = raw
        return headWrapOffset + raw
    }

    override val queuedBytes: Int
        get() = synchronized(headLock) {
            if (released.get()) return 0
            val pendingSamples = (writtenSamples.get() - playedSamplesLocked()).coerceAtLeast(0L)
            (pendingSamples * 2L).coerceAtMost(queueCapacityBytes.toLong()).toInt()
        }

    override fun writePcm(pcm: ByteArray): Int {
        if (pcm.isEmpty() || released.get()) return queuedBytes
        val genAtStart = flushGeneration.get()
        synchronized(writeLock) {
            if (released.get() || flushGeneration.get() != genAtStart) return queuedBytes
            var offset = 0
            while (offset < pcm.size && !released.get() && flushGeneration.get() == genAtStart) {
                val written = try {
                    track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                } catch (_: Exception) {
                    break
                }
                if (written <= 0) break
                offset += written
                if (!released.get() && flushGeneration.get() == genAtStart) {
                    writtenSamples.addAndGet((written / 2).toLong())
                }
            }
            if (!released.get() && flushGeneration.get() == genAtStart) {
                try {
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        track.play()
                    }
                } catch (_: Exception) {
                }
            }
        }
        return queuedBytes
    }

    override fun flushPcm(): Int {
        if (released.get()) return 0
        flushGeneration.incrementAndGet()
        val discarded = queuedBytes
        // Pause outside writeLock first so any in-flight WRITE_BLOCKING unblocks immediately.
        try {
            track.pause()
            track.flush()
        } catch (_: Exception) {
        }
        synchronized(writeLock) {
            if (!released.get()) {
                synchronized(headLock) {
                    try {
                        track.pause()
                        track.flush()
                        writtenSamples.set(0L)
                        lastHeadUnsigned = 0L
                        headWrapOffset = 0L
                        track.play()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return discarded
    }

    override fun close() {
        if (!released.compareAndSet(false, true)) return
        flushGeneration.incrementAndGet()
        // Stop/flush outside writeLock first so any blocked writePcm returns immediately.
        try {
            track.pause()
            track.flush()
            track.stop()
        } catch (_: Exception) {
        }
        synchronized(writeLock) {
            synchronized(headLock) {
                writtenSamples.set(0L)
                lastHeadUnsigned = 0L
                headWrapOffset = 0L
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
    }
}

class AndroidMic24kCapture : VoicePcmSource, java.io.Closeable {
    override val realtime = true

    override suspend fun nextFrame(): ByteArray? = withContext(Dispatchers.IO) {
        val frame = ByteArray(RealtimeVoiceCall.FRAME_BYTES)
        val count = record.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
        check(count >= 0) { "AudioRecord.read failed: $count" }
        when (count) {
            0 -> null
            frame.size -> frame
            else -> frame.copyOf(count)
        }
    }

    override fun close() = record.release()

    private val minBuf = AudioRecord.getMinBufferSize(
        RealtimeVoiceCall.SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
    ).coerceAtLeast(RealtimeVoiceCall.FRAME_BYTES * 8)

    @SuppressLint("MissingPermission")
    private val record = AudioRecord(
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        RealtimeVoiceCall.SAMPLE_RATE,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        minBuf * 2,
    ).apply {
        try {
            check(state == AudioRecord.STATE_INITIALIZED) { "AudioRecord initialization failed" }
            startRecording()
            check(recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone unavailable" }
        } catch (e: Exception) {
            release()
            throw e
        }
    }
}
