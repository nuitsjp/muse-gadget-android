package jp.nuits.muse.protocol

import org.json.JSONObject

private class SequenceCursor {
    private var last: Long? = null

    fun accept(event: JSONObject): Boolean {
        val seq = when (val value = event.opt("seq")) {
            is Int -> value.toLong()
            is Long -> value
            else -> return true
        }
        if (last?.let { seq <= it } == true) return false
        last = seq
        return true
    }
}

/** A single subscription. Serialize events with beginSend and finishSend on the same coroutine. */
class LiveUsers(private val sessionId: String? = null) {
    private val sequence = SequenceCursor()
    private val seen = linkedSetOf<String>()
    private val pending = mutableListOf<Pair<String, String>>()
    private var sending = false

    private fun remember(id: String) {
        seen.remove(id)
        seen.add(id)
        if (seen.size > 256) seen.remove(seen.first())
    }

    fun beginSend() {
        check(!sending) { "A send is already pending" }
        sending = true
    }

    /** After a failed send pass null. Only a receipt can identify a local echo. */
    fun finishSend(receipt: ChatReceipt?): List<String> {
        receipt?.userIds?.forEach(::remember)
        sending = false
        val messages = pending.mapNotNull { (id, text) ->
            if (id in seen) null else text.also { remember(id) }
        }
        pending.clear()
        return messages
    }

    fun feed(event: JSONObject): List<String> {
        if (event.opt("type") != "event" || event.opt("event") != "message.user") return emptyList()
        val p = event.optJSONObject("payload") ?: return emptyList()
        if (!p.isNull("role") && p.opt("role") != "user") return emptyList()
        val session = event.session(p)
        if (sessionId != null && session != null && session != sessionId) return emptyList()
        if (!sequence.accept(event)) return emptyList()
        val id = event.message(p) ?: return emptyList()
        if (id.codePointCount(0, id.length) > 512 || id in seen || p.opt("display_text_ready") == false) return emptyList()
        val text = ((p.opt("display_text") as? String) ?: (p.opt("content") as? String)
            ?: (p.opt("text") as? String) ?: return emptyList()).replace(controls, "")
        if (text.toByteArray().size > 64 * 1024) throw ReplyLimit("User message exceeds 64 KiB")
        if (text.isEmpty()) return emptyList()
        if (sending) {
            if (pending.size >= 64) throw ReplyLimit("Too many user messages before acknowledgement")
            pending.add(id to text)
            return emptyList()
        }
        remember(id)
        return listOf(text)
    }
}

/** All assistant messages, including replies prompted by another device. Feed one subscription in order. */
class LiveReplies(private val sessionId: String? = null) {
    private val rows = SequenceCursor()
    private val deltas = SequenceCursor()
    private val recent = linkedMapOf<String, ChatReply>()

    /** Up to 32 messages, most recently updated last. */
    val replies: List<ChatReply> get() = recent.values.toList()

    /** Changed snapshot, keyed by messageId. A final empty text can retract an earlier reply. */
    fun feed(event: JSONObject): ChatReply? {
        if (event.opt("type") != "event") return null
        val p = event.optJSONObject("payload") ?: return null
        val session = event.session(p)
        if (sessionId != null && session != null && session != sessionId) return null
        val name = event.string("event") ?: return null
        if (name !in messages) return null
        val row = name == "message.assistant"
        if (!(if (row) rows else deltas).accept(event)) return null
        if (!p.isNull("role") && p.opt("role") != "assistant") return null
        val raw = event.message(p) ?: return null
        if (raw.codePointCount(0, raw.length) > 512) return null
        val id = raw.bare().takeIf { it.isNotEmpty() } ?: return null
        val previous = recent[id] ?: ChatReply(id, "", false)
        val ready = name == "delta.message_done" || row && p.opt("display_text_ready") != false
        val reply = if (previous.done && (!row || !ready)) previous
            else previous.applyText(id, name, p, ready, hidden = false, bound = false)
        recent.remove(id)
        recent[id] = reply
        if (recent.size > 32) recent.remove(recent.keys.first())
        return reply.takeIf { it != previous }
    }
}
