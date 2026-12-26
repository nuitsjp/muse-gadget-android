package jp.nuits.muse.protocol

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object ControlFraming {
    const val MAX_INBOUND_MESSAGE = 4 * 1024 * 1024

    internal fun encodedSize(obj: JSONObject) = Int.SIZE_BYTES + obj.toString().encodeToByteArray().size

    fun encodeMessage(obj: JSONObject): ByteArray {
        val raw = obj.toString().encodeToByteArray()
        return ByteBuffer.allocate(Int.SIZE_BYTES + raw.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(raw.size).put(raw).array()
    }

    /** Consume each byte once, keeping only an incomplete header or body between feeds. */
    class Decoder {
        private val header = ByteBuffer.allocate(Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        private var length = 0
        private var partial: ByteArrayOutputStream? = null
        private var error: IllegalArgumentException? = null

        fun check() { error?.let { throw it } }

        fun feed(chunk: ByteArray): List<JSONObject> {
            check()
            val result = mutableListOf<JSONObject>()
            var offset = 0
            while (offset < chunk.size) {
                if (length == 0) {
                    val count = minOf(header.remaining(), chunk.size - offset)
                    header.put(chunk, offset, count)
                    offset += count
                    if (header.hasRemaining()) break
                    length = header.getInt(0)
                    header.clear()
                    if (length !in 0..MAX_INBOUND_MESSAGE) {
                        error = IllegalArgumentException("Control message too large: $length")
                        if (result.isEmpty()) check()
                        return result
                    }
                    if (length == 0) continue
                }

                val buffered = partial
                val remaining = length - (buffered?.size() ?: 0)
                if (chunk.size - offset < remaining) {
                    val out = buffered ?: ByteArrayOutputStream().also { partial = it }
                    out.write(chunk, offset, chunk.size - offset)
                    break
                }
                val bytes = if (buffered == null) chunk else {
                    buffered.write(chunk, offset, remaining)
                    buffered.toByteArray()
                }
                val start = if (buffered == null) offset else 0
                try {
                    result.add(strictObject(bytes.decodeToString(start, start + length, throwOnInvalidSequence = true)))
                } catch (_: Exception) {
                    // Invalid JSON/UTF-8 affects this message only. The next length is still known.
                }
                offset += remaining
                partial = null
                length = 0
            }
            return result
        }
    }
}
