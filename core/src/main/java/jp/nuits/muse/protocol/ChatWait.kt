package jp.nuits.muse.protocol

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

sealed interface ChatMessage {
    data class Text(val text: String, val voice: Boolean = false, val device: String? = null) : ChatMessage
    class Image(val bytes: ByteArray, val mimeType: String, val caption: String = "",
                val filename: String? = null, val voice: Boolean = false) : ChatMessage
    class Voice(val wav: ByteArray, val caption: String = "", val voice: Boolean? = null,
                val device: String? = null) : ChatMessage
}

enum class ChatSendState { NOT_SENT, UNKNOWN, REJECTED, ACKNOWLEDGED }
enum class ChatProblem { TIMEOUT, REFUSED, STREAM_ENDED, CONNECTION, INVALID_RESPONSE, REPLY_LIMIT, TASK_FAILED }

data class ChatResult(
    val sent: ChatSendState,
    val receipt: ChatReceipt?,
    val replies: List<ChatReply>,
    val terminalStatus: String?,
    val problem: ChatProblem?,
) {
    /** Null means no answer. An empty string is an answer that finished without public text. */
    val reply: String? = replies.joinToString("\n\n") { it.text.trim() }.takeIf { it.isNotEmpty() || problem == null }
    val partial: Boolean get() = problem != null && !reply.isNullOrEmpty()
}

private suspend fun LinkSession.post(message: ChatMessage, sessionId: String?) = when (message) {
    is ChatMessage.Text -> sendChat(message.text, sessionId, message.voice, message.device)
    is ChatMessage.Image -> sendImage(message.bytes, message.mimeType, sessionId, message.caption, message.filename, message.voice)
    is ChatMessage.Voice -> sendVoice(message.wav, sessionId, message.caption, message.voice, message.device)
}

/** One deadline includes queueing, subscription, upload, acknowledgement and the answer. Never resends. */
@OptIn(ExperimentalCoroutinesApi::class)
suspend fun LinkSession.sendAndWait(
    message: ChatMessage,
    sessionId: String? = null,
    timeoutMs: Long = 120_000,
    onEvent: (TurnEvent) -> Unit = {},
): ChatResult {
    require(timeoutMs > 0)
    require(sessionId == null || sessionId.isNotBlank())
    var state = ChatSendState.NOT_SENT
    var receipt: ChatReceipt? = null
    var reader: ReplyWindow? = null
    fun outcome(problem: ChatProblem?): ChatResult {
        val turn = reader?.turn
        return ChatResult(state, receipt, turn?.visible().orEmpty(), turn?.terminalStatus, problem)
    }

    return try {
        withTimeout(timeoutMs) {
            withChatLock(sessionId) {
                var stream = subscription(sessionId)
                val fresh = stream == null
                val held = mutableListOf<JSONObject>()
                var heldBytes = 0
                var ended = false
                val parser = ChatEvents()
                fun take(event: JSONObject) {
                    val active = reader
                    if (active != null) {
                        active.feed(event)
                        return
                    }
                    val payload = event.optJSONObject("payload")
                    if (payload != null) heldBytes += listOf("text", "display_text", "content", "transcript")
                        .sumOf { payload.string(it)?.encodeToByteArray()?.size ?: 0 }
                    if (held.size >= 64 || heldBytes > 64 * 1024) throw ReplyLimit("Too many events before acknowledgement")
                    held.add(event)
                }
                fun read(bytes: ByteArray?) {
                    if (bytes == null) {
                        ended = true
                        parser.finish(::take)
                    } else parser.feed(bytes, ::take)
                }
                try {
                    val ack = supervisorScope {
                        val sending = async(start = CoroutineStart.UNDISPATCHED) {
                            currentCoroutineContext().ensureActive()
                            if (!isReadyAndOpen) throw IOException("Session closed before send")
                            state = ChatSendState.UNKNOWN
                            post(message, sessionId)
                        }
                        try {
                            var value: ChatReceipt? = null
                            val initial = stream
                            while (value == null) {
                                select<Unit> {
                                    sending.onAwait { value = it }
                                    if (initial != null && !ended) initial.onChunk { read(initial.takeChunk(it)) }
                                }
                            }
                            checkNotNull(value)
                        } finally {
                            sending.cancel()
                        }
                    }
                    receipt = ack
                    state = ChatSendState.ACKNOWLEDGED
                    val window = ReplyWindow(ack, fresh, onEvent)
                    reader = window
                    held.forEach(window::feed)
                    held.clear()
                    if (fresh) stream = subscription(sessionId)
                    val following = stream ?: return@withChatLock outcome(ChatProblem.STREAM_ENDED)
                    val turn = window.turn
                    while (true) {
                        if (turn.terminalStatus != null && turn.terminalStatus != "completed")
                            return@withChatLock outcome(ChatProblem.TASK_FAILED)
                        if (turn.settled() || turn.complete() && turn.visible().isNotEmpty()) break
                        if (ended) return@withChatLock outcome(ChatProblem.STREAM_ENDED)
                        val wait = turn.remainingMs()
                        select<Unit> {
                            following.onChunk { read(following.takeChunk(it)) }
                            if (wait != Long.MAX_VALUE) onTimeout(wait.coerceAtLeast(1)) {}
                        }
                    }
                    outcome(null)
                } finally {
                    stream?.close()
                }
            }
        }
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        outcome(ChatProblem.TIMEOUT)
    } catch (_: ChatRefused) {
        if (state == ChatSendState.UNKNOWN) state = ChatSendState.REJECTED
        outcome(ChatProblem.REFUSED)
    } catch (_: JSONException) {
        outcome(ChatProblem.INVALID_RESPONSE)
    } catch (_: InvalidChatResponse) {
        outcome(ChatProblem.INVALID_RESPONSE)
    } catch (_: ReplyLimit) {
        outcome(ChatProblem.REPLY_LIMIT)
    } catch (_: IOException) {
        outcome(ChatProblem.CONNECTION)
    }
}
