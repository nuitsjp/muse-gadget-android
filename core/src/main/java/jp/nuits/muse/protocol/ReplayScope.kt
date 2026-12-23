package jp.nuits.muse.protocol

import org.json.JSONObject

internal val messages = setOf("delta.message_start", "delta.text_append", "delta.message_done", "message.assistant")
internal val statuses = setOf("agent.status", "task.status")
internal fun String.bare() = removePrefix("assistant-msg-")
internal fun JSONObject.session(payload: JSONObject) = payload.string("session_id") ?: string("session_id")
internal fun JSONObject.message(payload: JSONObject) =
    payload.string("message_id") ?: string("message_id") ?: payload.string("id")
internal fun JSONObject.parent() = string("reply_to_message_id") ?: string("parent_message_id")

internal data class ChatId(val value: String, val task: Boolean = false)

internal fun chatEventIds(event: JSONObject, payload: JSONObject, parents: Boolean): Set<ChatId> = buildSet {
    fun addId(value: String?, task: Boolean = false) {
        if (value == null) return
        require(value.length <= 512) { "Oversized chat identifier" }
        add(ChatId(if (task) value else value.bare(), task))
    }
    addId(payload.string("message_id"))
    addId(payload.string("id"))
    addId(payload.string("task_id"), task = true)
    addId(event.string("message_id"))
    if (parents) {
        addId(payload.string("reply_to_message_id"))
        addId(payload.string("parent_message_id"))
    }
}

/** IDs seen on a dedicated side chat. Share one scope across its turns on a connection. */
class ReplayScope(private val limit: Int = 2048) {
    init { require(limit > 0) }
    private val retired = linkedSetOf<ChatId>()

    internal operator fun contains(id: ChatId) = id in retired

    internal fun retire(ids: Iterable<ChatId>) {
        retired.addAll(ids)
        while (retired.size > limit) retired.remove(retired.first())
    }

    fun retireRequest(receipt: ChatReceipt) = retire(receipt.userIds.map { ChatId(it) })

    fun observeIdle(event: JSONObject, sessionId: String) {
        val payload = event.optJSONObject("payload") ?: return
        val name = event.string("event")
        if (event.string("type") == "event" && sessionId.isNotEmpty() && event.session(payload) == sessionId &&
            (name in statuses || name in messages)) retire(chatEventIds(event, payload, parents = true))
    }
}
