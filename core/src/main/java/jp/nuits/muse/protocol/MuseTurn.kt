package jp.nuits.muse.protocol

import org.json.JSONArray
import org.json.JSONObject

data class ChatReceipt(
    val messageId: String,
    val sessionId: String?,
    val replyToMessageId: String? = null,
    val isThread: Boolean = false,
) {
    internal val userIds get() = setOfNotNull(messageId, replyToMessageId)
}

sealed interface TurnEvent

data class AgentStatus(val activityCode: String?, val activityText: String?) : TurnEvent
data class TaskFinished(val status: String) : TurnEvent
data class ChatReply(
    val messageId: String,
    val text: String,
    val done: Boolean,
    val bound: Boolean = false,
    val streamed: String = "",
) : TurnEvent

internal fun JSONObject.string(key: String) = (opt(key) as? String)?.takeIf { it.isNotEmpty() }
private fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

private fun JSONObject.finalText(id: String): String? {
    (opt("display_text") as? String)?.let { return it }
    (opt("transcript") as? String)?.let { return it }
    val row = optJSONObject("transcript")?.optJSONArray("messages")?.objects()?.lastOrNull {
        it.string("role") == "assistant" && it.string("id")?.bare() == id
    }
    if (row == null) return string("content")
    return row.optJSONArray("content")?.objects()?.mapNotNull {
        if (it.string("type") == "text" && !it.string("recipient")?.trim().equals("commentary", true))
            it.string("text") else null
    }?.joinToString("\n").orEmpty()
}

internal val controls = Regex("""[\x00-\x08\x0b-\x1f\x7f-\x9f\ud800-\udfff]""")

internal fun ChatReply.applyText(
    id: String, name: String, p: JSONObject, ready: Boolean, hidden: Boolean, bound: Boolean,
): ChatReply {
    val row = name == "message.assistant"
    val delta = if (name == "delta.text_append" && !hidden) {
        p.string("text").orEmpty().replace(controls, "")
    } else ""
    val streamed = this.streamed + delta
    val text = when {
        hidden -> ""
        name == "delta.text_append" -> this.text + delta
        row || ready -> p.finalText(id)?.takeIf { ready || it.isNotEmpty() } ?: this.text
        else -> this.text
    }.replace(controls, "")
    if (text.toByteArray().size > 64 * 1024 || streamed.toByteArray().size > 64 * 1024)
        throw ReplyLimit("Reply exceeds 64 KiB")
    return copy(text = text, done = ready || done, bound = bound, streamed = streamed)
}

internal fun caption(text: String): String {
    val marker = "[[hatch_widget:"
    var start = text.indexOf(marker)
    if (start < 0) return text
    val out = StringBuilder()
    var from = 0
    while (start >= 0) {
        out.append(text, from, start)
        var space = false
        var line = false
        while (out.isNotEmpty() && out.last() in " \r\n\t") {
            if (out.last() == '\n') line = true
            space = true
            out.setLength(out.length - 1)
        }
        val end = text.indexOf("]]", start + marker.length)
        if (end < 0) return out.toString()
        from = end + 2
        while (from < text.length && text[from] in " \r\n\t") {
            if (text[from++] == '\n') line = true
            space = true
        }
        if (space && out.isNotEmpty() && from < text.length) out.append(if (line) '\n' else ' ')
        start = text.indexOf(marker, from)
    }
    return out.append(text, from, text.length).toString()
}

private val activityCodes = setOf("working", "responding", "idle", "online", "thinking", "researching",
    "planning", "listening", "speaking", "processing", "generating", "executing")
private val terminalStatuses = setOf("completed", "failed", "errored", "cancelled", "canceled")

/** Feed events and acknowledgements in order on one coroutine. */
class MuseTurn(
    sessionId: String? = null,
    private val ownsChat: Boolean = false,
    private val replayScope: ReplayScope? = null,
    private val ignoreParentlessForMs: Long = 0,
) {
    constructor(receipt: ChatReceipt) : this(receipt.sessionId) { acknowledge(receipt) }

    init { require(ignoreParentlessForMs >= 0) }
    private val opened = System.nanoTime()
    var sessionId = sessionId
        private set
    private val userIds = mutableSetOf<String>()
    private val observed = mutableSetOf<ChatId>()
    private val pending = mutableListOf<JSONObject>()
    private var pendingBytes = 0
    var acknowledged = false
        private set
    private val followUps = mutableSetOf<String>()
    private val followUpTasks = mutableSetOf<String>()
    private val followUpParents = mutableMapOf<String, String>()
    private val byId = linkedMapOf<String, ChatReply>()
    private val ignored = linkedSetOf<String>()
    private val hidden = mutableSetOf<String>()
    private val running = mutableSetOf<String>()
    internal var lastChange = System.nanoTime()
        private set
    var busy = false
        private set
    var activityCode: String? = null
        private set
    var terminalStatus: String? = null
        private set
    val replies: List<ChatReply> get() = byId.values.toList()

    val finalText: String? get() {
        if (!acknowledged || (followUps.isNotEmpty() && quietMs < 30_000) || byId.isEmpty() || byId.values.any { !it.done }) return null
        return byId.values.map { caption(it.text) }.filter { it.isNotBlank() }.joinToString("\n")
    }

    /** Hold events while a second user message is being sent as part of this turn. */
    fun expectFollowUp() {
        check(acknowledged)
        acknowledged = false
    }

    fun acknowledge(receipt: ChatReceipt, followUp: Boolean = false): List<TurnEvent> {
        require(receipt.userIds.all { it.isNotBlank() && it.length <= 512 })
        if (ownsChat) require(!sessionId.isNullOrBlank() && sessionId == receipt.sessionId && receipt.isThread) {
            "Side chat acknowledgement mismatch"
        }
        if (sessionId == null) sessionId = receipt.sessionId
        if (followUp) {
            check(userIds.isNotEmpty())
            followUps.addAll(receipt.userIds)
            terminalStatus = null
            lastChange = System.nanoTime()
        } else {
            check(userIds.isEmpty())
        }
        userIds.addAll(receipt.userIds)
        acknowledged = true
        val held = pending.toList()
        pending.clear()
        pendingBytes = 0
        return held.flatMap(::feed)
    }

    /** Treat one reply as finished. Both the live id and its canonical row id are accepted. */
    fun abandonReply(messageId: String) {
        val key = messageId.bare()
        byId[key] = requireNotNull(byId[key]) { "Unknown reply" }.copy(done = true)
    }

    fun retire() {
        if (ownsChat && replayScope != null) {
            replayScope.retire(observed)
            replayScope.retire(userIds.map { ChatId(it) })
        }
    }

    private val quietMs get() = (System.nanoTime() - lastChange) / 1_000_000
    private val waiting get() = !acknowledged || busy || running.isNotEmpty() || byId.values.any { !it.done }

    fun complete() = !waiting && (followUps.isEmpty() || quietMs >= 30_000) &&
        (terminalStatus != null || quietMs >= 3_000)

    fun settled() = !waiting && terminalStatus != null && followUps.isEmpty() &&
        quietMs >= if (byId.isEmpty()) 3_000 else 1_000

    internal fun remainingMs(): Long {
        if (waiting) return Long.MAX_VALUE
        if (followUps.isNotEmpty()) return 30_000 - quietMs
        // A blank replacement or a widget-only final can precede the actual answer.
        if (byId.values.none { it.bound && caption(it.text).isNotBlank() } && terminalStatus == null) return Long.MAX_VALUE
        val quiet = if (terminalStatus != null && byId.isNotEmpty()) 1_000 else 3_000
        return quiet - quietMs
    }

    internal fun hasReply(id: String?) = id?.bare() in byId

    fun feed(event: JSONObject): List<TurnEvent> = listOfNotNull(feed(event, inWindow = false))

    internal fun feed(event: JSONObject, inWindow: Boolean): TurnEvent? {
        if (event.string("type") != "event") return null
        val payload = event.optJSONObject("payload") ?: return null
        val session = event.session(payload)
        if (session != null && sessionId != null && session != sessionId) return null
        if (ownsChat) {
            if (session == null || session != sessionId) return null
            val ids = chatEventIds(event, payload, parents = true)
            if (replayScope != null) {
                val own = chatEventIds(event, payload, parents = false)
                if (own.any { it in replayScope }) return null
                if (acknowledged && ids.any { it !in own && it.value !in userIds && it in replayScope }) return null
            }
            observed.addAll(ids)
            require(observed.size <= 256) { "Too many activity identifiers" }
        }
        if (!acknowledged) {
            require(pending.size < 64) { "Too many chat events before acknowledgement" }
            pendingBytes += listOf("text", "display_text", "content", "transcript")
                .sumOf { payload.string(it)?.toByteArray()?.size ?: 0 }
            require(pendingBytes <= 64 * 1024) { "Pending chat text exceeds 64 KiB" }
            pending.add(event)
            return null
        }
        return update(event, payload, history = false, inWindow = inWindow)
    }

    private fun status(name: String, p: JSONObject, id: String?, parent: String?): TurnEvent? {
        val wasFinished = terminalStatus != null
        val linked = parent in userIds || byId[parent?.bare()]?.bound == true
        if (!ownsChat && parent != null && !linked) return null
        val status = p.opt("status") as? String
        val task = p.string("task_id")
        if (task != null && task.length > 512) return null
        val finished = status in terminalStatuses
        if (name == "task.status") {
            if (ownsChat && finished && task !in running && !linked && byId[id]?.bound != true) return null
            if (ownsChat && task != null) {
                if (status == "running" && running.add(task) && followUps.isNotEmpty()) followUpTasks.add(task)
                if (finished) running.remove(task)
                require(running.size <= 256)
            }
            if (finished) {
                followUps.remove(parent)
                if (followUpTasks.remove(task)) followUps.clear()
            }
            if (status != null) terminalStatus = status.takeIf { finished && (!ownsChat || running.isEmpty()) }
        }
        val activity = p.opt("activity_code") as? String
        if (activity != null) {
            busy = activity !in setOf("", "idle", "online") && activity !in terminalStatuses
            if (name == "agent.status") activityCode = if (activity in activityCodes) activity else "other"
        } else if (status != null) busy = status != "" && status != "idle" && !finished
        if (running.isNotEmpty()) busy = true
        else if (name == "task.status" && terminalStatus != null) busy = false
        lastChange = System.nanoTime()
        if (name == "agent.status" && (ownsChat || linked || byId[id]?.bound == true) && terminalStatus == null) {
            return AgentStatus(activity, (p.opt("activity_text") as? String)?.replace(controls, ""))
        }
        return if (!wasFinished) terminalStatus?.let(::TaskFinished) else null
    }

    private fun update(event: JSONObject, p: JSONObject, history: Boolean, inWindow: Boolean = false): TurnEvent? {
        val name = event.string("event") ?: if (history) "message.assistant" else return null
        val rawId = event.message(p)
        val id = rawId?.bare()
        val parent = p.parent()
        if (!history && name in statuses) return status(name, p, id, parent)
        if (name !in messages || id.isNullOrEmpty() || p.string("role") == "user") return null
        if (id.length > 512) throw ReplyLimit("Oversized chat identifier")
        val self = parent?.bare() == id
        if (!history && self && id !in byId && !ownsChat) return null
        if (!history && !self && parent != null && parent !in userIds && parent.bare() !in byId) {
            if (byId[id]?.bound != true) {
                byId.remove(id)
                hidden.remove(id)
                ignored.remove(id)
                ignored.add(id)
                if (ignored.size > 256) ignored.remove(ignored.first())
            }
            return null
        }
        if (!history && id !in byId && (parent == null || self) && (System.nanoTime() - opened) / 1_000_000 < ignoreParentlessForMs) {
            ignored.remove(id)
            ignored.add(id)
            if (ignored.size > 256) ignored.remove(ignored.first())
        }
        if (id in ignored) return null
        if (id !in byId && byId.size >= 32) throw ReplyLimit("More than 32 replies")
        val previous = byId[id] ?: ChatReply(rawId, "", false)
        val row = name == "message.assistant"
        val bound = history || previous.bound || ownsChat || inWindow || parent in userIds ||
            byId[parent?.bare()]?.bound == true
        if (parent != null && parent in followUps) followUpParents[id] = parent
        if (previous.done && !row) {
            if (bound && !previous.bound) byId[id] = previous.copy(bound = true)
            return byId[id]
        }
        val commentary = p.optJSONObject("metadata")?.opt("is_commentary") == true ||
            p.string("recipient")?.trim().equals("commentary", true)
        val ready = name == "delta.message_done" || row && if (history)
            p.string("status") == "completed" && (p.opt("display_text_ready") == true || commentary)
        else p.opt("display_text_ready") != false
        if (previous.done && !ready) return null
        if (commentary) hidden.add(id) else if (row && ready) hidden.remove(id)
        byId[id] = previous.applyText(id, name, p, ready, id in hidden, bound)
        if (ready) followUpParents.remove(id)?.let { followUps.remove(it) }
        lastChange = System.nanoTime()
        return byId[id]
    }

    companion object {
        /** Only a matching user receipt may establish the execution ID, even if rows arrive out of order. */
        fun fromHistory(events: JSONArray, receipt: ChatReceipt, deviceId: String): MuseTurn? {
            require(!receipt.sessionId.isNullOrBlank() && receipt.messageId.isNotBlank() && deviceId.isNotBlank())
            val rows = events.objects().mapNotNull { event ->
                val p = event.optJSONObject("payload") ?: return@mapNotNull null
                if (p.string("session_id") != receipt.sessionId || p.opt("is_thread") != true ||
                    p.optJSONObject("chat_context")?.string("device_id") != deviceId) return@mapNotNull null
                val root = p.optJSONObject("metadata")?.string("root_message_execution_id") ?: return@mapNotNull null
                Triple(event, p, root)
            }
            val root = rows.filter { (_, p) ->
                p.string("role") == "user" && p.string("message_id") in receipt.userIds
            }.map { it.third }.distinct().singleOrNull() ?: return null
            val turn = MuseTurn(receipt)
            for ((index, entry) in rows.withIndex()) {
                val (event, p, key) = entry
                if (key != root || p.string("role") != "assistant") continue
                if (p.string("message_id") == null && p.string("id") == null &&
                    event.string("event") in setOf(null, "message.assistant")) {
                    // Anonymous history rows are independent and have no usable TTS identifier.
                    val anonymous = JSONObject(p.toString()).put("id", "anonymous-$index")
                    turn.update(event, anonymous, history = true)
                    turn.byId["anonymous-$index"]?.let { turn.byId["anonymous-$index"] = it.copy(messageId = "") }
                } else {
                    turn.update(event, p, history = true)
                }
            }
            return turn
        }
    }
}
