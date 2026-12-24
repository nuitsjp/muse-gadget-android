package jp.nuits.muse.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveChatTest {
    private fun event(id: String, text: String, name: String = "message.user") = JSONObject()
        .put("type", "event").put("event", name)
        .put("payload", JSONObject().put("message_id", id).put("content", text))

    @Test fun failedSendKeepsPhoneMessagesAndSuccessfulSendSuppressesOnlyReceiptIds() {
        val users = LiveUsers("side")
        users.beginSend()
        for (id in listOf("local", "alias", "phone", "phone"))
            assertTrue(users.feed(event(id, "same")).isEmpty())
        assertEquals(listOf("same"), users.finishSend(ChatReceipt("local", "side", "alias")))
        assertTrue(users.feed(event("local", "same")).isEmpty())
        users.beginSend()
        users.feed(event("another", "a\u001b\ud800b"))
        assertEquals(listOf("ab"), users.finishSend(null))
    }

    @Test fun boundedUserAndAssistantHistory() {
        val users = LiveUsers()
        val replies = LiveReplies()
        for (i in 0 until 300) {
            users.feed(event("$i", "text"))
            replies.feed(event("$i", "text", "message.assistant"))
        }
        assertEquals(listOf("text"), users.feed(event("0", "text")))
        assertEquals(32, replies.replies.size)
        assertEquals("268", replies.replies.first().messageId)
        assertThrows(IllegalArgumentException::class.java) { users.feed(event("long", "é".repeat(32769))) }
        assertThrows(IllegalArgumentException::class.java) {
            replies.feed(event("long", "é".repeat(32769), "message.assistant"))
        }
        users.beginSend()
        repeat(64) { users.feed(event("pending$it", "x")) }
        assertThrows(IllegalArgumentException::class.java) { users.feed(event("one-more", "x")) }
    }
}
