package jp.nuits.muse.protocol

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.IOException

/** Runs only against chat_peer.py. Failed checks include the violated protocol condition. */
internal suspend fun LinkSession.exerciseChat() {
    for (message in listOf("eof-widget", "eof-commentary", "eof-draft")) {
        val result = runCatching { chat(message, timeoutMs = 2_000) }
        val failure = result.exceptionOrNull()
        check(failure is IOException && failure.message == "Chat subscription ended before reply") {
            "$message expected a premature EOF, got $result"
        }
    }
    check(chat("eof-empty", timeoutMs = 2_000).isEmpty())
    check(chat("eof-no-rows", timeoutMs = 2_000).isEmpty())
    check(chat("eof-visible", timeoutMs = 2_000).single().text == "answer")

    coroutineScope {
        val first = async(start = CoroutineStart.UNDISPATCHED) { chat("main", timeoutMs = 5_000) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { chat("quiet", timeoutMs = 8_000) }
        check(first.await().single().text == "Four.")
        check(second.await().single().text == "No terminal status")
    }
    check(runCatching { chat("must-not-send") }.exceptionOrNull() is IOException)
    check(openSideChat("missing") == SideChat("missing", false))
    check(openSideChat("thread").exists)
    check(runCatching { openSideChat("denied") }.exceptionOrNull() is IOException)
    check(runCatching { chat("denied", "denied") }.exceptionOrNull() is IOException)
    check(runCatching { chat("still-missing", "still-missing") }.exceptionOrNull() is IOException)
    val fresh = chat("fresh", "fresh", timeoutMs = 7_000)
    check(fresh.map { it.text } == listOf("one", "two")) { "Stale history returned: $fresh" }
    check(chat("empty", "empty", timeoutMs = 4_000).isEmpty())
    check(runCatching { chat("failed", "failed", timeoutMs = 2_000) }.exceptionOrNull()?.message == "Muse task failed")
    check(runCatching { chat("stale", "stale", timeoutMs = 9_000) }.exceptionOrNull()?.message ==
        "Chat history did not settle")
    val events = mutableListOf<String>()
    subscribeChat("events", onOpen = { events.add("open") }) { events.add(it.getJSONObject("payload").getString("display_text")) }
    check(events == listOf("open", "こんにちは"))

    val ack = ChatReceipt("a", "s", "b", isThread = true)
    check(sendVoice("RIFF".toByteArray()) == ack)
    check(sendVoice(ByteArray(2 * 1024 * 1024) { it.toByte() }, "s", "note", true, "mcu-wearable") == ack)
    check(sendImage("PNG".toByteArray(), "image/png", "s", "caption", "note.png") == ack)
    check(sendImage(ByteArray(2 * 1024 * 1024), "image/jpeg") == ack)
    for (size in listOf(0, 2 * 1024 * 1024 + 1)) {
        check(runCatching { sendVoice(ByteArray(size)) }.exceptionOrNull() is IllegalArgumentException)
        check(runCatching { sendImage(ByteArray(size), "image/jpeg") }.exceptionOrNull() is IllegalArgumentException)
    }
    check(runCatching { sendImage(ByteArray(1), "image/svg+xml") }.exceptionOrNull() is IllegalArgumentException)
    val mp3 = mutableListOf<String>()
    streamTts("old/?") { mp3.add(it.decodeToString()) }
    check(mp3 == listOf("legacy"))
    check(runCatching { streamTts("unavailable") { error("503 is not audio") } }.exceptionOrNull() is IOException)
    exerciseWaits()
}

private suspend fun LinkSession.exerciseWaits() {
    val text = ChatMessage.Text("hello")
    val denied = sendAndWait(text, "denied")
    check(denied.sent == ChatSendState.NOT_SENT && denied.problem == ChatProblem.REFUSED)
    coroutineScope {
        val first = async(start = CoroutineStart.UNDISPATCHED) { sendAndWait(text, "wait-unknown", 700) }
        val queued = sendAndWait(text, "wait-unknown", 100)
        check(queued.sent == ChatSendState.NOT_SENT && queued.problem == ChatProblem.TIMEOUT)
        val lost = first.await()
        check(lost.sent == ChatSendState.UNKNOWN && lost.problem == ChatProblem.TIMEOUT)
    }
    check(sendAndWait(text, "wait-refused").sent == ChatSendState.REJECTED)
    check(sendAndWait(text, "wait-mismatch").problem == ChatProblem.INVALID_RESPONSE)
    check(sendAndWait(text, "wait-limit", 2000).problem == ChatProblem.REPLY_LIMIT)
    for (case in listOf("wait-timeout", "wait-closed")) {
        val result = sendAndWait(text, case, 500)
        check(result.sent == ChatSendState.ACKNOWLEDGED && result.partial && result.reply == "draft") { "$case $result" }
        check(result.problem == if (case == "wait-timeout") ChatProblem.TIMEOUT else ChatProblem.STREAM_ENDED)
    }
    check(sendAndWait(text, "wait-fresh", 2000).reply == "new")
    check(sendAndWait(text, "wait-failed", 2000).problem == ChatProblem.TASK_FAILED)
    val empty = sendAndWait(text, "wait-empty", 5000)
    check(empty.problem == null && empty.reply == "" && !empty.partial)
    for ((name, input) in listOf(
        "wait-text" to text,
        "wait-image" to ChatMessage.Image("PNG".encodeToByteArray(), "image/png", "caption"),
        "wait-wav" to ChatMessage.Voice("RIFF".encodeToByteArray()),
    )) {
        val events = mutableListOf<TurnEvent>()
        val result = sendAndWait(input, name, 2000) { events.add(it) }
        check(result.receipt?.sessionId == name && result.sent == ChatSendState.ACKNOWLEDGED)
        check(result.reply == "corrected\n\nanswer" && !result.partial && result.problem == null)
        check(result.replies.first().streamed == "draft")
        check(events.first() == AgentStatus("working", "Thinking") && events.last() == TaskFinished("completed"))
    }
}
