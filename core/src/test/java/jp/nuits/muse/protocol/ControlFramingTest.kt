package jp.nuits.muse.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ControlFramingTest {
    @Test fun everySplitPreservesUtf8AndFollowingFrames() {
        val text = "通話🎧"
        val first = ControlFraming.encodeMessage(JSONObject().put("text", text))
        val next = ControlFraming.encodeMessage(JSONObject().put("id", 2))
        val bytes = first + ByteArray(4) + next
        for (at in 0..bytes.size) {
            val decoder = ControlFraming.Decoder()
            val messages = decoder.feed(bytes.copyOf(at)) + decoder.feed(bytes.copyOfRange(at, bytes.size))
            assertEquals(2, messages.size)
            assertEquals(text, messages.first().getString("text"))
            assertEquals(2, messages.last().getInt("id"))
        }
    }

    @Test fun singleBytesAndSplitInvalidLength() {
        val decoder = ControlFraming.Decoder()
        val data = ControlFraming.encodeMessage(JSONObject().put("n", 7))
        val decoded = data.flatMap { decoder.feed(byteArrayOf(it)) }
        assertEquals(7, decoded.single().getInt("n"))
        assertTrue(decoder.feed(byteArrayOf(-1, -1, -1)).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { decoder.feed(byteArrayOf(-1)) }
        assertThrows(IllegalArgumentException::class.java) { decoder.feed(data) }
    }
}
