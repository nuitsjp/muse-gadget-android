package jp.nuits.muse.protocol

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class StreamOrderTest {
    private val link = LinkSession("local", "vm", "test", DeviceDescription("test", "test", "1", guide = "guide"))
    private fun stream(bytes: Int = 1_000_000, chunks: Int = 256) =
        DuplexNoiseStream(link, 3L, NoiseServiceType.DAEMON, bytes, chunks)
    private fun head(status: Int = 200, end: Boolean = false, data: ByteArray = byteArrayOf()) =
        ServiceFrameValue.Response(status, body = data, endBody = end)
    private fun data(end: Boolean = false) = ServiceFrameValue.BodyChunk(byteArrayOf(1), end)

    @Test fun badOrderAndStatusFailOnlyTheirOwnStream() = runBlocking {
        for (frames in listOf(listOf(data()), listOf(head(), head()), listOf(head(99)), listOf(head(600)),
            listOf(ServiceFrameValue.Reset()), listOf(ServiceFrameValue.Request()))) {
            val buffered = BufferedCall()
            val duplex = stream()
            for (frame in frames) {
                buffered.onFrame(frame)
                duplex.onFrame(frame)
            }
            assertTrue(buffered.done.isCancelled)
            assertTrue(runCatching { duplex.awaitStatus() }.exceptionOrNull() is IOException)
            assertTrue(runCatching { duplex.readChunk() }.exceptionOrNull() is IOException)
        }
        for (status in listOf(100, 200, 599)) {
            val buffered = BufferedCall()
            val duplex = stream()
            for (frame in listOf(head(status), data(true))) {
                buffered.onFrame(frame)
                duplex.onFrame(frame)
            }
            assertEquals(status, buffered.done.await().first)
            assertEquals(status, duplex.awaitStatus())
            assertArrayEquals(byteArrayOf(1), duplex.readChunk())
            assertNull(duplex.readChunk())
            duplex.onFrame(data())
            assertTrue(runCatching { duplex.readChunk() }.exceptionOrNull() is IOException)
        }
    }

    @Test fun queuedBytesSurviveOverflowAndHttpErrorsAreBoundedAndPrivate() = runBlocking {
        for (duplex in listOf(stream(bytes = 1), stream(chunks = 1))) {
            duplex.onFrame(head())
            duplex.onFrame(data())
            duplex.onFrame(data())
            assertArrayEquals(byteArrayOf(1), duplex.readChunk())
            assertTrue(runCatching { duplex.readChunk() }.exceptionOrNull() is IOException)
        }
        val refused = stream()
        refused.onFrame(head(429, data = "sensitive".encodeToByteArray()))
        refused.onFrame(ServiceFrameValue.BodyChunk(ByteArray(70_000), true))
        val error = runCatching { refused.waitResponse() }.exceptionOrNull() as HttpStatusException
        assertEquals(429, error.status)
        assertEquals(65536, error.body.size)
        assertFalse(error.message!!.contains("sensitive"))
        val buffered = BufferedCall()
        buffered.onFrame(head(data = ByteArray(1024 * 1024)))
        buffered.onFrame(data(true))
        assertTrue(runCatching { buffered.done.await() }.exceptionOrNull() is ResponseSizeException)
    }

    @Test fun badUtf8IsRejectedAndNextFramedControlMessageSurvives() {
        assertThrows(Exception::class.java) { NoiseEnvelope.decodeHeader(byteArrayOf(10, 1, -1)) }
        val bad = ControlFraming.encodeMessage(org.json.JSONObject().put("a", "x"))
        bad[bad.indexOf('x'.code.toByte())] = -1
        val good = ControlFraming.encodeMessage(org.json.JSONObject().put("b", 1))
        assertEquals(1, ControlFraming.Decoder().feed(bad + good).single().getInt("b"))
    }

    @Test fun noiseAssemblyExpiresByElapsedTime() {
        var now = 0L
        val decoder = NoiseFraming.Decoder { now }
        val data = ByteArray(100_000)
        val pieces = NoiseFraming.encodeNoiseFrames(data, 123L)
        assertTrue(pieces.size > 1)
        assertNull(decoder.decode(pieces[0]))
        now = NoiseFraming.ASSEMBLY_TTL_MS + 1
        for (piece in pieces.drop(1)) assertNull(decoder.decode(piece))
        assertArrayEquals(data, decoder.decode(pieces[0]))
    }

    @Test fun httpCoalescesByBytesAndEnforcesBudgetIndependently() = runBlocking {
        fun response(limit: Int) = DuplexNoiseStream(link, 3L, NoiseServiceType.DAEMON, limit, coalesce = true)
        val http = response(1 shl 20)
        http.onFrame(head())
        repeat(20_000) { http.onFrame(data()) }
        assertArrayEquals(ByteArray(16_384) { 1 }, http.readChunk())
        assertArrayEquals(ByteArray(3616) { 1 }, http.readChunk())
        http.onFrame(ServiceFrameValue.BodyChunk(ByteArray(1 shl 20), true))
        repeat(64) { assertEquals(16384, http.readChunk()!!.size) }
        assertNull(http.readChunk())
        val slow = response(2)
        slow.onFrame(head())
        repeat(3) { slow.onFrame(data()) }
        assertTrue(runCatching { slow.readChunk() }.exceptionOrNull() is ResponseSizeException)
    }
}
