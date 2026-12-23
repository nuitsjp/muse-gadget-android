package jp.nuits.muse.protocol

import org.junit.Assert.*
import org.junit.Test

class CallAdmissionTest {
    @Test fun retryRequiresStrictAcknowledgement() {
        val ack = """{"ok":true,"result":{"ok":true}}"""
        assertTrue(isEndCallAcknowledged(200, ack.encodeToByteArray()))
        assertFalse(isEndCallAcknowledged(400, ack.encodeToByteArray()))
        for (body in listOf("", "{}", """{"ok":true}""", """{"ok":true,"result":{"ok":"true"}}""",
            """{"ok":"true","result":{"ok":true}}""", ack + " trailing")) {
            assertFalse(body, isEndCallAcknowledged(200, body.encodeToByteArray()))
        }
        assertFalse(isEndCallAcknowledged(200, ack.encodeToByteArray() + 0xff.toByte()))
    }
}
