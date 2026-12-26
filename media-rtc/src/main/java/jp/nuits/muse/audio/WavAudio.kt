package jp.nuits.muse.audio

import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.VoicePcmSink
import jp.nuits.muse.protocol.VoicePcmSource
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/** Streaming PCM16LE mono 24 kHz files. Close after the call to finalize output sizes. */
class WavAudio(input: File, output: File) : VoicePcmSource, VoicePcmSink, Closeable {
    private val reader: InputStream
    private val writer: RandomAccessFile
    private val pcmReader: WavPcmReader
    private var written = 0L
    private var closed = false

    init {
        require(input.canonicalFile != output.canonicalFile &&
            (!output.exists() || !Files.isSameFile(input.toPath(), output.toPath()))) { "WAV paths must differ" }
        reader = input.inputStream().buffered()
        try {
            pcmReader = WavPcmReader(reader)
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
        return pcmReader.nextFrame()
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

/** Consume the RIFF chunks in order so a pipe never needs to seek or report its length. */
internal class WavPcmReader(input: InputStream) {
    private val reader = DataInputStream(input)
    private var unknownLength = false
    private var riffRemaining = 0L
    private var remaining = readHeader()

    private fun readHeader(): Long {
        fun id() = ByteArray(4).also(reader::readFully).decodeToString()
        fun size() = Integer.toUnsignedLong(Integer.reverseBytes(reader.readInt()))
        require(id() == "RIFF") { "Expected RIFF input" }
        riffRemaining = size() - 4
        require(id() == "WAVE") { "Invalid WAV" }
        var format = false
        while (riffRemaining >= 8) {
            val kind = id()
            val length = size()
            riffRemaining -= 8
            if (kind == "data") {
                require(format) { "Missing WAV format" }
                unknownLength = length == 0xffffffffL || length == 0x7fffffffL
                if (unknownLength) return minOf(riffRemaining, length)
                // WAV frame counts contain only complete PCM16 samples.
                return length - length % 2
            }
            val padded = length + length % 2
            require(padded <= riffRemaining) { "Truncated WAV chunk" }
            riffRemaining -= padded
            var unread = padded
            if (kind == "fmt ") {
                require(length >= 16)
                val bytes = ByteArray(minOf(40L, length).toInt()).also(reader::readFully)
                unread -= bytes.size
                val fmt = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val encoding = fmt.short.toInt() and 65535
                val pcm = encoding == 1 || encoding == 65534 && length >= 40 &&
                    fmt.getShort(16).toInt() >= 22 && bytes.copyOfRange(24, 40).contentEquals(
                        byteArrayOf(1, 0, 0, 0, 0, 0, 16, 0, -128, 0, 0, -86, 0, 56, -101, 113))
                require(pcm && fmt.short.toInt() == 1 && fmt.int == 24000 && fmt.getShort(12).toInt() == 2 &&
                    fmt.getShort(14).toInt() == 16) { "Expected uncompressed PCM16LE mono 24 kHz" }
                format = true
            }
            if (unread > 0) {
                val buffer = ByteArray(minOf(8192L, unread).toInt())
                while (unread > 0) {
                    val count = minOf(unread, buffer.size.toLong()).toInt()
                    reader.readFully(buffer, 0, count)
                    unread -= count
                }
            }
        }
        throw IllegalArgumentException("Missing WAV data")
    }

    fun nextFrame(): ByteArray? {
        if (remaining == 0L) return null
        val frame = ByteArray(minOf(RealtimeVoiceCall.FRAME_BYTES.toLong(), remaining).toInt())
        require(frame.size <= riffRemaining) { "truncated input WAV" }
        var count = 0
        while (count < frame.size) {
            val read = reader.read(frame, count, frame.size - count)
            if (read < 0) break
            count += read
        }
        require(count % 2 == 0 && (unknownLength || count == frame.size)) { "truncated input WAV" }
        if (count < frame.size) {
            remaining = 0
            return if (count == 0) null else frame.copyOf(count)
        }
        remaining -= count
        riffRemaining -= count
        return frame
    }
}
