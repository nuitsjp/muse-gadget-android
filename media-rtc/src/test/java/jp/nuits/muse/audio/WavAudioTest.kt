package jp.nuits.muse.audio

import jp.nuits.muse.protocol.RealtimeVoiceCall.Companion.FRAME_BYTES
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavAudioTest {
    @get:Rule val folder = TemporaryFolder()

    private fun wav(payload: ByteArray, declared: Int, riffSize: Int, metadata: Boolean = false): ByteArray {
        val bytes = ByteBuffer.allocate(44 + (if (metadata) 10 else 0) + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".encodeToByteArray()).putInt(riffSize)
            .put("WAVEfmt ".encodeToByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(24000).putInt(48000).putShort(2).putShort(16)
        if (metadata) bytes.put("JUNK".encodeToByteArray()).putInt(1).put(1).put(0)
        return bytes.put("data".encodeToByteArray()).putInt(declared).put(payload).array()
    }

    private fun read(data: ByteArray) = runBlocking {
        val input = folder.newFile().apply { writeBytes(data) }
        WavAudio(input, folder.newFile()).use { audio ->
            val frames = mutableListOf<ByteArray>()
            while (true) frames.add(audio.nextFrame() ?: break)
            frames
        }
    }

    private fun assertTruncated(block: () -> Unit) {
        val error = assertThrows(IllegalArgumentException::class.java) { block() }
        assertEquals("truncated input WAV", error.message)
    }

    @Test fun wavReadChecksDeclaredLength() {
        val size = FRAME_BYTES + 6
        val data = wav(ByteArray(size), size, 36 + size)
        assertEquals(listOf(FRAME_BYTES, 6), read(data).map { it.size })
        assertTrue(read(wav(byteArrayOf(), 0, 36)).isEmpty())
        val samples = byteArrayOf(1, 0, 2, 0, 3, 0)
        assertArrayEquals(samples, read(wav(samples + 0, 7, 43)).single())
        assertTruncated { read(wav(samples, 6, 40)) }
        for (missing in listOf(1, 2, 6, size)) {
            assertTruncated { read(data.copyOf(data.size - missing)) }
        }
    }

    @Test fun wavReadUnknownLength() {
        for (marker in listOf(-1, Int.MAX_VALUE)) {
            for (size in listOf(0, FRAME_BYTES, FRAME_BYTES + 6, FRAME_BYTES + 1)) {
                val payload = ByteArray(size) { (it % 251).toByte() }
                val data = wav(payload, marker, marker, metadata = true)
                if (size % 2 == 1) assertTruncated { read(data) }
                else assertArrayEquals(payload, read(data).fold(byteArrayOf(), ByteArray::plus))
            }
        }
    }

    @Test fun wavReadLargeDeclaredLengthIsNotPlaceholder() {
        for (declared in listOf(-2, Int.MAX_VALUE - 1)) {
            assertTruncated { read(wav(ByteArray(6), declared, -1)) }
        }
    }

    @Test fun wavReadNonseekableInput() {
        val payload = byteArrayOf(1, 0, 2, 0, 3, 0)
        for (declared in listOf(-1, Int.MAX_VALUE, -2, Int.MAX_VALUE - 1)) {
            PipedInputStream().use { pipe ->
                PipedOutputStream(pipe).use { it.write(wav(payload, declared, -1, metadata = true)) }
                val reader = WavPcmReader(pipe)
                if (declared == -1 || declared == Int.MAX_VALUE) {
                    assertArrayEquals(payload, reader.nextFrame())
                    assertNull(reader.nextFrame())
                } else {
                    assertTruncated { reader.nextFrame() }
                }
            }
        }
    }
}
