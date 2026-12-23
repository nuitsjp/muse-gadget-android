package jp.nuits.muse.rtc

import jp.nuits.muse.protocol.VoicePcmSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VideoStreamTest {
    private val key = byteArrayOf(0, 0, 0, 1, 0x65, 2)
    private val delta = byteArrayOf(0, 0, 1, 0x41, 3)

    @Test fun skipBrokenChainAndResumeAtKeyframe() {
        val release = CountDownLatch(1)
        val busy = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val bytes = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray) {
                busy.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                super.write(b)
                if (size() >= key.size + delta.size) drained.countDown()
            }
        }
        val stream = VideoStream(bytes, maxPending = 1)
        stream.writeUnit(delta, null)
        stream.writeUnit(key, null)
        assertTrue(busy.await(2, TimeUnit.SECONDS))
        stream.writeUnit(delta, null)
        stream.writeUnit(delta, null)
        assertTrue(stream.needsKeyframe)
        release.countDown()
        assertTrue(drained.await(2, TimeUnit.SECONDS))
        stream.writeUnit(delta, null)
        stream.writeUnit(key, null)
        stream.close()
        assertEquals(3L, stream.written)
        assertEquals(3L, stream.dropped)
        assertArrayEquals(key + delta + key, bytes.toByteArray())
    }

    @Test fun finishIsBoundedAndFailureIsObservable() {
        val stuck = CountDownLatch(1)
        val stream = VideoStream(object : OutputStream() {
            override fun write(b: Int) {
                stuck.await()
                throw IOException("storage full")
            }
        })
        stream.writeUnit(key, null)
        assertFalse(stream.finish(10))
        stuck.countDown()
        assertTrue(stream.finish())
        assertEquals(1L, stream.dropped)
        assertThrows(IOException::class.java) { stream.close() }
    }

    @Test fun oneBrokenSinkDoesNotStopOthers() {
        val bad = object : VideoH264Sink {
            override val needsKeyframe = false
            override fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?) = throw IOException()
        }
        val bytes = ByteArrayOutputStream()
        val outputs = VideoOutputs(bad, VideoStream(bytes))
        outputs.writeUnit(key, null)
        outputs.writeUnit(delta, null)
        assertEquals(listOf(bad), outputs.failed)
        outputs.close()
        assertArrayEquals(key + delta, bytes.toByteArray())
        assertThrows(IOException::class.java) { VideoOutputs(bad).writeUnit(key, null) }
    }

    private class Done : Exception()
    private fun frames(live: Boolean, gatedCount: Int, threshold: Int, vararg frames: ByteArray): List<ByteArray> {
        val sent = mutableListOf<ByteArray>()
        val source = object : VoicePcmSource {
            val data = frames.iterator()
            override suspend fun nextFrame() = if (data.hasNext()) data.next() else null
        }
        runBlocking {
            try {
                withTimeout(2000) {
                    VideoInput(threshold).pump(source, live, { sent.size < gatedCount }, { _, _ -> }) {
                        sent.add(it.copyOf())
                        if (sent.size == 4) throw Done()
                    }
                }
            } catch (_: Done) { }
        }
        return sent
    }

    @Test fun finitePcmDoesNotLoseASampleAndContinuesAfterEof() {
        val input = ByteArray(964) { (it * 3).toByte() }
        val expected = Pcm24To48Upsampler().feed(input)
        val packets = frames(false, 1, 0, input.copyOfRange(0, 2), input.copyOfRange(2, input.size))
        assertArrayEquals(ByteArray(1920), packets.first())
        assertArrayEquals(expected.copyOf(3840), packets[1] + packets[2])
        assertArrayEquals(ByteArray(1920), packets.last())
    }

    @Test fun liveGateDiscardsInputAndThresholdReplacesQuietFrames() {
        val audio = ByteArray(1920) { 3 }
        val packets = frames(true, 1, 0, audio)
        assertArrayEquals(ByteArray(1920), packets.first())
        assertArrayEquals(audio, packets[1])
        assertTrue(frames(false, 0, 1000, audio).all { it.contentEquals(ByteArray(1920)) })
        assertThrows(IllegalArgumentException::class.java) { VideoInput(32768) }
        assertThrows(IllegalArgumentException::class.java) { frames(true, 0, 0, byteArrayOf(1)) }
    }
}
