package jp.nuits.muse.rtc

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal fun bindingSuccess(txid: ByteArray, password: String): ByteArray {
    val header = ByteBuffer.allocate(20)
        .putShort(RtcStun.BINDING_SUCCESS.toShort()).putShort(24).putInt(RtcStun.MAGIC).put(txid).array()
    val mac = Mac.getInstance("HmacSHA1").apply {
        init(SecretKeySpec(password.encodeToByteArray(), "HmacSHA1"))
    }.doFinal(header)
    return header + byteArrayOf(0, 8, 0, 20) + mac
}

class RtcMediaSessionTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val offer = RtcJoin.buildJoin(null, "media.invalid", 3478, 1, video = true)
    private val started = CountDownLatch(1)
    private val stopped = CountDownLatch(1)

    private fun session(port: Int, advertised: Boolean = true, slowDns: Boolean = true) = RtcMediaSession(
        offer, JoinAnswer("server", 200, if (advertised) "127.0.0.1" else "", ""),
        "media.invalid", port, {}, { _, _ -> }, udp = false,
        resolveHost = {
            started.countDown()
            try {
                if (slowDns) Thread.sleep(5000)
                arrayOf(loopback, loopback)
            } finally {
                stopped.countDown()
            }
        },
    )

    @Test fun stalledDnsCannotExtendIceTimeout() = runBlocking {
        val rtc = session(9, advertised = false)
        val error = runCatching { rtc.connect(this, 400) }.exceptionOrNull()
        assertTrue(error is TimeoutCancellationException)
        assertTrue(stopped.await(1, TimeUnit.SECONDS))
        rtc.close()
    }

    @Test fun advertisedIceCanWinWhileDnsIsBlocked() = checkConnection()

    @Test fun tcpLossDuringIceSetupCannotReturnADeadPath() = checkConnection(disconnect = true)

    @Test fun dnsAndJoinStartOnlyOnePathPerAddress() = checkConnection(slowDns = false)

    private fun checkConnection(disconnect: Boolean = false, slowDns: Boolean = true) = runBlocking {
        ServerSocket(0, 4, loopback).use { server ->
            server.soTimeout = 2000
            val rtc = session(server.localPort, slowDns = slowDns)
            val attempt = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { rtc.connect(this@runBlocking, 3000) }
            }
            try {
                assertTrue(started.await(1, TimeUnit.SECONDS))
                server.accept().use { peer ->
                    peer.soTimeout = 2000
                    val input = DataInputStream(peer.getInputStream())
                    val probe = ByteArray(input.readUnsignedShort()).also(input::readFully)
                    val reply = bindingSuccess(probe.copyOfRange(8, 20), offer.serverPwd)
                    if (!slowDns) {
                        assertTrue(stopped.await(1, TimeUnit.SECONDS))
                        server.soTimeout = 300
                        assertThrows(SocketTimeoutException::class.java) { server.accept().close() }
                    }
                    DataOutputStream(peer.getOutputStream()).apply {
                        writeShort(reply.size)
                        write(reply)
                    }
                    if (disconnect) {
                        // Hold the caller's event loop until the reader sees EOF after the reply.
                        val lost = CountDownLatch(1)
                        rtc.lost.invokeOnCompletion { lost.countDown() }
                        peer.shutdownOutput()
                        assertTrue(lost.await(1, TimeUnit.SECONDS))
                        assertTrue(attempt.await().exceptionOrNull() is IOException)
                    } else {
                        assertEquals("tcp", attempt.await().getOrThrow())
                    }
                    assertTrue(stopped.await(1, TimeUnit.SECONDS))
                }
            } finally {
                rtc.close()
            }
        }
    }
}
