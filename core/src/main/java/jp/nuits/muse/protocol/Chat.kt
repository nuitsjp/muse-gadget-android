package jp.nuits.muse.protocol

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.Base64
import java.util.UUID

private fun headers(vararg extra: NoiseHeader) = listOf(
    NoiseHeader("x-request-id", UUID.randomUUID().toString()),
    NoiseHeader("x-app-id", "musegadget"), *extra,
)
private val json = NoiseHeader("Content-Type", "application/json")
private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    .replace("%21", "!").replace("%7E", "~").replace("%27", "'").replace("%28", "(").replace("%29", ")")

internal class ChatRefused(message: String) : IOException(message)
internal class InvalidChatResponse(message: String) : IOException(message)
internal class ReplyLimit(message: String) : IllegalArgumentException(message)

private fun Pair<Int, ByteArray>.result(): JSONObject {
    if (first !in 200..299) throw ChatRefused("Chat request refused: HTTP $first")
    val body = try {
        strictObject(second.decodeToString(throwOnInvalidSequence = true))
    } catch (_: Exception) {
        throw InvalidChatResponse("Invalid chat response")
    }
    if (body.opt("ok") == false || !body.isNull("error")) throw ChatRefused("Chat request rejected")
    return if (body.has("result")) body.getJSONObject("result") else body
}

data class SideChat(val sessionId: String, val exists: Boolean)

private suspend fun LinkSession.postChat(
    message: String,
    sessionId: String?,
    voice: Boolean?,
    device: String?,
    attachment: JSONObject? = null,
): ChatReceipt {
    require(sessionId == null || sessionId.isNotBlank())
    val body = JSONObject().put("message", message).put("device_id", this.device.nodeId)
        .put("session_id", sessionId).put("device", device)
    if (voice != null) body.put("output_modality", if (voice) "voice" else "text")
    if (attachment != null) {
        val items = JSONArray()
        if (message.isNotBlank()) items.put(JSONObject().put("type", "text").put("text", message))
        body.put("items", items.put(attachment))
    }
    val ack = request("POST", "/chat/stream", body.toString().toByteArray(), headers(json)).result()
    val session = ack.string("session_id")
    val isThread = ack.opt("is_thread") == true
    if (sessionId != null && (sessionId != session || !isThread))
        throw InvalidChatResponse("Side chat acknowledgement mismatch")
    val alias = ack.string("reply_to_message_id")
    val id = ack.string("message_id") ?: alias
    if (id.isNullOrBlank() || id.length > 512 || (alias != null && (alias.isBlank() || alias.length > 512)))
        throw InvalidChatResponse("Invalid chat acknowledgement")
    return ChatReceipt(id, session, alias, isThread)
}

suspend fun LinkSession.sendChat(
    message: String,
    sessionId: String? = null,
    voice: Boolean = false,
    device: String? = null,
): ChatReceipt = postChat(message, sessionId, voice, device)

private fun attachment(bytes: ByteArray, type: String, mimeType: String, filename: String?): JSONObject {
    require(bytes.size in 1..2 * 1024 * 1024) { "Attachment must contain 1 byte to 2 MiB" }
    return JSONObject().put("type", type).put("mime_type", mimeType)
        .put("filename", filename?.takeIf { it.isNotEmpty() })
        .put("data_base64", Base64.getEncoder().encodeToString(bytes))
}

/** Send a WAV voice note. A null voice setting lets Muse choose its reply modality. */
suspend fun LinkSession.sendVoice(
    wavBytes: ByteArray,
    sessionId: String? = null,
    message: String = "",
    voice: Boolean? = null,
    device: String? = null,
): ChatReceipt = postChat(message, sessionId, voice, device,
    attachment(wavBytes, "file", "audio/wav", "voice_note.wav"))

suspend fun LinkSession.sendImage(
    imageBytes: ByteArray,
    mimeType: String,
    sessionId: String? = null,
    message: String = "",
    filename: String? = null,
    voice: Boolean = false,
): ChatReceipt {
    require(mimeType in setOf("image/jpeg", "image/png", "image/gif", "image/webp")) { "Unsupported image type" }
    return postChat(message, sessionId, voice, null, attachment(imageBytes, "image", mimeType, filename))
}

suspend fun LinkSession.chatHistory(receipt: ChatReceipt): MuseTurn? {
    val session = requireNotNull(receipt.sessionId)
    val path = "/chat/history?session_id=${encode(session)}&limit=100"
    val events = request("GET", path, headers = headers()).result().getJSONArray("chat_events")
    return MuseTurn.fromHistory(events, receipt, device.nodeId)
}

internal class ChatEvents {
    private val pending = ByteArrayOutputStream()

    inline fun feed(bytes: ByteArray, accept: (JSONObject) -> Unit) {
        var start = 0
        for (i in 0..bytes.size) {
            if (i != bytes.size && bytes[i] != 10.toByte()) continue
            if (pending.size() + i - start + (if (i < bytes.size) 1 else 0) > 256 * 1024)
                throw ReplyLimit("Chat event exceeds 256 KiB")
            pending.write(bytes, start, i - start)
            if (i < bytes.size) finish(accept)
            start = i + 1
        }
    }

    inline fun finish(accept: (JSONObject) -> Unit) {
        if (pending.size() == 0) return
        val line = pending.toByteArray()
        pending.reset()
        val event = try {
            strictObject(line.decodeToString(throwOnInvalidSequence = true))
        } catch (_: JSONException) {
            return
        } catch (_: IOException) {
            return
        }
        if (event.string("type") == "event") accept(event)
    }
}

/** On a shared chat, parentless replies belong to the last message.user until another user speaks. */
internal class ReplyWindow(
    private val receipt: ChatReceipt,
    fresh: Boolean,
    private val emit: (TurnEvent) -> Unit = {},
) {
    val turn = MuseTurn(receipt)
    private var afterNote = fresh
    private var rowSeq = 0L
    private var liveSeq = 0L

    fun feed(event: JSONObject) {
        val p = event.optJSONObject("payload") ?: return
        val session = event.session(p)
        if (session != null && receipt.sessionId != null && session != receipt.sessionId) return
        val name = event.string("event")
        val seq = event.opt("seq")
        if (seq is Int || seq is Long) {
            val number = (seq as Number).toLong()
            if (name == "message.user" || name == "message.assistant") {
                if (number <= rowSeq) return
                rowSeq = number
            } else {
                if (number <= liveSeq) return
                liveSeq = number
            }
        }
        val id = event.message(p)
        if (name == "message.user") {
            afterNote = id in receipt.userIds
            return
        }
        val parent = p.parent()
        if (afterNote || parent in receipt.userIds || turn.hasReply(id) || turn.hasReply(parent))
            turn.feed(event, inWindow = afterNote)?.let(emit)
    }
}

/** A missing side chat can be created by posting the first message. Other failures must not send. */
internal suspend fun LinkSession.subscription(sessionId: String?): DuplexNoiseStream? {
    require(sessionId == null || sessionId.isNotBlank())
    val stream = openStreamRequest("POST", "/chat/subscribe", headers(json, NoiseHeader("Accept", "application/x-ndjson")),
        maxBufferBytes = 1024 * 1024, coalesce = true)
    try {
        stream.sendBody(JSONObject().put("session_id", sessionId).toString().toByteArray(), endBody = true)
        val status = withTimeout(60_000) { stream.awaitStatus() }
        if (status in 200..299) return stream
        if (status != 404 || sessionId == null) throw ChatRefused("Chat subscription refused: HTTP $status")
    } catch (error: Throwable) {
        stream.close()
        throw error
    }
    stream.close()
    return null
}

/** Check existence without creating a thread or consuming events. */
suspend fun LinkSession.openSideChat(sessionId: String): SideChat {
    val stream = subscription(sessionId)
    stream?.close()
    return SideChat(sessionId, stream != null)
}

/** Keep one subscription across turns. onOpen runs before the first event is delivered. */
suspend fun LinkSession.subscribeChat(
    sessionId: String? = null,
    onOpen: suspend () -> Unit = {},
    consume: suspend (JSONObject) -> Unit,
) {
    val stream = subscription(sessionId) ?: throw IOException("Chat subscription refused: HTTP 404")
    try {
        onOpen()
        val parser = ChatEvents()
        while (true) parser.feed(stream.readChunk() ?: break) { consume(it) }
        parser.finish { consume(it) }
    } finally {
        stream.close()
    }
}

/** Subscribe before posting, except when the first message must create a side chat. */
suspend fun LinkSession.chat(
    message: String,
    sessionId: String? = null,
    voice: Boolean = false,
    timeoutMs: Long = 120_000,
): List<ChatReply> = withTimeout(timeoutMs) {
    withChatLock(sessionId) {
        var stream = subscription(sessionId)
        val fresh = stream == null
        try {
            val receipt = sendChat(message, sessionId, voice)
            if (fresh) stream = subscription(sessionId) ?: throw IOException("Side chat still missing after creation")
            awaitReplies(checkNotNull(stream), receipt, fresh, sessionId != null)
        } finally {
            stream?.close()
        }
    }
}

internal fun MuseTurn.visible() = replies.filter { it.bound }.map { it.copy(text = caption(it.text)) }
    .filter { it.text.isNotBlank() }

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun LinkSession.awaitReplies(
    stream: DuplexNoiseStream,
    receipt: ChatReceipt,
    fresh: Boolean,
    side: Boolean,
): List<ChatReply> = coroutineScope {
    val parser = ChatEvents()
    val reader = ReplyWindow(receipt, fresh)
    val turn = reader.turn
    var ended = false
    var lookup: Deferred<MuseTurn?>? = null
    var retry = false
    var deadline: Long? = null
    var answer: List<ChatReply>? = null
    try {
        while (answer == null) {
            val status = turn.terminalStatus
            if (status != null && status != "completed") throw IOException("Muse task $status")
            val quiet = if (ended) 0 else turn.remainingMs()
            if (quiet <= 0) {
                val visible = turn.visible()
                // A widget or commentary may be followed by the actual answer until the task completes.
                if (ended && (turn.replies.any { !it.done } || (visible.isEmpty() && status == null)))
                    throw IOException("Chat subscription ended before reply")
                if (!side || visible.isEmpty()) return@coroutineScope visible
                if (deadline == null) deadline = System.nanoTime() + 5_000_000_000L
                if (lookup == null) lookup = async {
                    if (retry) delay(500)
                    chatHistory(receipt)
                }
            }
            // Always consume ready live data before trusting a history snapshot. A changed
            // turn invalidates the in-flight request, including a response already queued.
            select<Unit> {
                if (!ended) stream.onChunk { result ->
                    val before = turn.lastChange
                    val bytes = stream.takeChunk(result)
                    if (bytes == null) {
                        ended = true
                        parser.finish(reader::feed)
                    } else parser.feed(bytes, reader::feed)
                    if (turn.lastChange != before) {
                        lookup?.cancel()
                        lookup = null
                        retry = false
                        deadline = null
                    }
                }
                lookup?.onAwait { history ->
                    val expected = turn.visible().map { it.messageId.bare() }
                    if (history?.finalText != null && expected.all(history::hasReply)) answer = history.visible()
                    lookup = null
                    retry = true
                }
                if (quiet in 1 until Long.MAX_VALUE) onTimeout(quiet) {}
                deadline?.let { end ->
                    onTimeout((end - System.nanoTime()) / 1_000_000) {
                        throw IOException("Chat history did not settle")
                    }
                }
            }
        }
        checkNotNull(answer)
    } finally {
        lookup?.cancel()
    }
}

/** MP3 chunks for a voice-modality reply. Only a 404 switches to the legacy endpoint. */
suspend fun LinkSession.streamTts(messageId: String, consume: suspend (ByteArray) -> Unit) {
    require(messageId.isNotBlank())
    for (prefix in listOf("/api/voice/tts-stream", "/voice/tts-stream")) {
        val done = streamHttp("GET", "$prefix?message_id=${encode(messageId)}",
            headers = listOf(NoiseHeader("Accept", "audio/mpeg")), maxBufferBytes = 8 * 1024 * 1024,
        ) { status, stream ->
            if (status == 404 && prefix.startsWith("/api/")) return@streamHttp false
            if (status !in 200..299) throw IOException("TTS request refused: HTTP $status")
            while (true) consume(stream.readChunk() ?: break)
            true
        }
        if (done) return
    }
}
