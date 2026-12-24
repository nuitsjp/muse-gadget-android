package jp.nuits.muse.audio

import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.VoicePcmSink
import jp.nuits.muse.protocol.VoicePcmSource
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/** Streaming PCM16LE mono 24 kHz files. Close after the call to finalize output sizes. */
class WavAudio(input: File, output: File) : VoicePcmSource, VoicePcmSink, Closeable {
    private val reader: RandomAccessFile
    private val writer: RandomAccessFile
    private var remaining: Long
    private var written = 0L
    private var closed = false

    init {
        require(input.canonicalFile != output.canonicalFile &&
            (!output.exists() || !Files.isSameFile(input.toPath(), output.toPath()))) { "WAV paths must differ" }
        reader = RandomAccessFile(input, "r")
        try {
            remaining = readHeader()
            writer = RandomAccessFile(output, "rw")
            try {
                writer.setLength(0)
                writeHeader()
            } catch (e: Throwable) {
                writer.close()
                throw e
            }
        } catch (e: Throwable) {
            reader.close()
            throw e
        }
    }

    private fun readHeader(): Long {
        fun id() = ByteArray(4).also(reader::readFully).decodeToString()
        fun size() = Integer.toUnsignedLong(Integer.reverseBytes(reader.readInt()))
        require(id() == "RIFF") { "Expected RIFF input" }
        val limit = size() + 8
        require(limit <= reader.length() && id() == "WAVE") { "Invalid or truncated WAV" }
        var format = false
        while (reader.filePointer + 8 <= limit) {
            val kind = id()
            val length = size()
            val end = reader.filePointer + length
            require(end <= limit) { "Truncated WAV chunk" }
            when (kind) {
                "fmt " -> {
                    require(length >= 16)
                    val bytes = ByteArray(minOf(40L, length).toInt()).also(reader::readFully)
                    val fmt = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                    val encoding = fmt.short.toInt() and 65535
                    val pcm = encoding == 1 || encoding == 65534 && length >= 40 &&
                        fmt.getShort(16).toInt() >= 22 && bytes.copyOfRange(24, 40).contentEquals(
                            byteArrayOf(1, 0, 0, 0, 0, 0, 16, 0, -128, 0, 0, -86, 0, 56, -101, 113))
                    require(pcm && fmt.short.toInt() == 1 && fmt.int == 24000 && fmt.getShort(12).toInt() == 2 &&
                        fmt.getShort(14).toInt() == 16) { "Expected uncompressed PCM16LE mono 24 kHz" }
                    format = true
                }
                "data" -> {
                    require(format && length % 2L == 0L) { "Invalid PCM data" }
                    return length
                }
            }
            reader.seek(end + length % 2)
        }
        throw IllegalArgumentException("Missing WAV data")
    }

    private fun writeHeader() {
        writer.seek(0)
        writer.write(ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".encodeToByteArray()).putInt((written + 36).toInt())
            .put("WAVEfmt ".encodeToByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(24000).putInt(48000).putShort(2).putShort(16)
            .put("data".encodeToByteArray()).putInt(written.toInt()).array())
    }

    override suspend fun nextFrame(): ByteArray? {
        check(!closed)
        if (remaining == 0L) return null
        val frame = ByteArray(minOf(RealtimeVoiceCall.FRAME_BYTES.toLong(), remaining).toInt())
        reader.readFully(frame)
        remaining -= frame.size
        return frame
    }

    override val queueCapacityBytes = 0
    override val queuedBytes = 0
    override fun flushPcm() = 0

    override fun writePcm(pcm: ByteArray): Int {
        check(!closed)
        require(pcm.size % 2 == 0 && written + 36 + pcm.size <= 0xffffffffL)
        writer.write(pcm)
        written += pcm.size
        return 0
    }

    override fun close() {
        if (closed) return
        closed = true
        reader.use { writer.use { writeHeader() } }
    }
}
