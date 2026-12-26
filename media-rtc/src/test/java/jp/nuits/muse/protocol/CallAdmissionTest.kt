package jp.nuits.muse.protocol

import org.junit.Assert.*
import org.junit.Test

class CallAdmissionTest {
    @Test fun retryDistinguishesRejectionFromMissingConfirmation() {
        val ack = """{"ok":true,"result":{"ok":true}}""".encodeToByteArray()
        assertEquals(EndCallResult.ACKNOWLEDGED, endCallResult(200, ack))
        assertEquals(EndCallResult.REJECTED, endCallResult(400, ack))
        assertEquals(EndCallResult.UNCONFIRMED, endCallResult(503, ack))
        assertEquals(EndCallResult.UNCONFIRMED, endCallResult(200, byteArrayOf()))
    }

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
