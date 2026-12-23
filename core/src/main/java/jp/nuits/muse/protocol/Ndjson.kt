package jp.nuits.muse.protocol

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Android's JSONObject also accepts unquoted keys, comments and trailing data. */
internal fun strictObject(text: String): JSONObject {
    JsonReader(text.reader()).use { reader ->
        reader.strictness = Strictness.STRICT
        if (reader.peek() != JsonToken.BEGIN_OBJECT) throw IOException("Expected a JSON object")
        reader.skipValue()
        if (reader.peek() != JsonToken.END_DOCUMENT) throw IOException("Trailing JSON data")
    }
    return JSONObject(text)
}

internal class NdjsonReader(private val maxLineBytes: Int) {
    init { require(maxLineBytes > 0) }
    private val pending = ByteArrayOutputStream()

    suspend fun feed(chunk: ByteArray, receive: suspend (JSONObject) -> Boolean): Boolean {
        var start = 0
        for (i in chunk.indices) {
            if (chunk[i] != '\n'.code.toByte()) continue
            append(chunk, start, i + 1 - start)
            val line = pending.toByteArray().decodeToString(throwOnInvalidSequence = true)
            pending.reset()
            if (!line.all { it in " \t\r\n" } && !receive(strictObject(line))) return false
            start = i + 1
        }
        append(chunk, start, chunk.size - start)
        return true
    }

    private fun append(bytes: ByteArray, offset: Int, count: Int) {
        if (count > maxLineBytes - pending.size()) throw IOException("NDJSON line too large")
        pending.write(bytes, offset, count)
    }

    fun finish() {
        if (pending.size() != 0) throw IOException("Response ended within an NDJSON record")
    }
}

/** Reads bounded UTF-8 objects through LF, including the last record. Return false to stop early. */
suspend fun DuplexNoiseStream.readNdjson(
    maxLineBytes: Int = 1024 * 1024,
    receive: suspend (JSONObject) -> Boolean,
) {
    val reader = NdjsonReader(maxLineBytes)
    while (true) {
        val chunk = readChunk() ?: break
        if (!reader.feed(chunk, receive)) return
    }
    reader.finish()
}
