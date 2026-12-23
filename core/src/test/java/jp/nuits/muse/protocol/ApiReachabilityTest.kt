package jp.nuits.muse.protocol

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class ApiReachabilityTest {
    @Test fun onlySuccessfulHttpTunnelsCountAndNoHeadersCarryDeviceTokens() {
        for (status in listOf("200 OK", "204", "407 Proxy Authentication Required", "xyz")) {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(server.inetAddress, server.localPort))
                val headers = CompletableFuture.supplyAsync {
                    server.accept().use { socket ->
                        socket.soTimeout = 2_000
                        val input = socket.getInputStream().bufferedReader()
                        val request = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                        socket.getOutputStream().write("HTTP/1.1 $status\r\n\r\n".encodeToByteArray())
                        request
                    }
                }
                assertEquals(status.startsWith("2"), ApiReachability.check(proxy, 2_000))
                assertEquals(listOf("CONNECT api.muse.ai:443 HTTP/1.1", "Host: api.muse.ai:443"),
                    headers.get(2, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun tokenOnlyAndCheckedPairingStayDistinctOnDisk() {
        val saved = SavedPairing("synthetic", "refresh", "device", "", "", "", "", 0, "none", "gadget-123abc")
        for (verified in listOf(false, true)) {
            val record = saved.copy(vmVerifiedAtSetup = verified)
            assertEquals(record, SavedPairing.fromJson(record.toJson()))
        }
    }
}
