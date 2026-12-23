package jp.nuits.muse.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class ProvisionFailureTest {
    @Test fun diagnosisSeparatesNetworkVmAndAuthFailuresWithoutEchoingDetails() {
        val privateValue = "synthetic-private-value"
        val network = listOf(
            UnknownHostException(privateValue), ConnectException(privateValue),
            SocketTimeoutException(privateValue), SSLHandshakeException(privateValue),
        ).map { vmFailureDetail(null, it) }
        val http = listOf(401, 403, 429, 503).map { status ->
            vmFailureDetail(status, null).also { assertTrue(it.contains(status.toString())) }
        }
        val messages = network + http + vmFailureDetail(200, null) + vmFailureDetail(null, null)
        assertEquals(messages.size, messages.distinct().size)
        assertFalse(messages.any { it.contains(privateValue) })
    }
}
