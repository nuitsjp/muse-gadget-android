package jp.nuits.muse.protocol

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class ApiReachabilityTest {
    @Test fun directTriesLaterAddressesAndReportsClosedPortsAndDnsSeparately() {
        val v4 = InetAddress.getByName("127.0.0.1")
        val v6 = InetAddress.getByName("::1")
        val other = InetAddress.getByName("127.0.0.2")
        for ((live, closed) in listOf(v4 to v6, v6 to v4, v4 to other)) {
            ServerSocket(0, 2, live).use { listener ->
                fun check(vararg ips: InetAddress) =
                    ApiReachability.direct(2000, listener.localPort) { ips.toList() }
                assertEquals(ApiReachability.Result.TCP, check(closed))
                assertEquals(ApiReachability.Result.ONLINE, check(closed, live))
                assertEquals(ApiReachability.Result.ONLINE, check(live, closed))
                assertEquals(ApiReachability.Result.DNS, check())
                assertEquals(ApiReachability.Result.DNS, ApiReachability.direct(2000) {
                    throw java.net.UnknownHostException()
                })
            }
        }
    }

    @Test fun dnsCannotBlockTheCallerIndefinitely() {
        val release = CompletableFuture<Unit>()
        try {
            assertEquals(ApiReachability.Result.DNS_TIMEOUT, ApiReachability.direct(100) {
                release.get(3, TimeUnit.SECONDS)
                emptyList()
            })
        } finally {
            release.complete(Unit)
        }
    }

    @Test fun lateSetupCannotOverwriteANewerPairingOrUndoUnpair() {
        val dir = Files.createTempDirectory("pair-commit").toFile()
        try {
            val store = GadgetStateStore(dir)
            val first = SavedPairing("synthetic", "refresh", "device", "", "", "", "", 0, "none", "gadget-123abc")
            val second = first.copy(pairingId = "other")
            val initial = store.preparePairing(force = false).third
            assertTrue(store.commitPairing(initial, first))
            assertFalse(store.commitPairing(initial, second))
            assertEquals(first, store.loadPairing())
            val previous = store.preparePairing(force = true).third
            store.saveNewPairing(second)
            assertFalse(store.commitPairing(previous, first))
            assertEquals(second, store.loadPairing())
            store.unpair()
            assertFalse(store.commitPairing(previous, first))
            assertNull(store.loadPairing())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun unreadableRegistrationAllowsSetupWithoutDeletingIt() {
        val dir = Files.createTempDirectory("old-pair").toFile()
        try {
            val store = GadgetStateStore(dir)
            val record = SavedPairing("synthetic", "refresh", "device", "", "", "", "", 0, "none", "gadget-123abc")
            val file = dir.resolve("pairing.json")
            assertFalse(store.hasUnreadablePairing())
            for (id in listOf(null, "", "  ")) {
                val previous = record.toJson().apply {
                    if (id == null) remove("pairing_id") else put("pairing_id", id)
                }.toString()
                file.writeText(previous)
                assertTrue(store.hasUnreadablePairing())
                store.preparePairing(force = false)
                assertEquals(previous, file.readText())
                store.saveNewPairing(record)
                assertFalse(store.hasUnreadablePairing())
                assertThrows(AlreadyPairedException::class.java) { store.preparePairing(force = false) }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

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

    @Test fun pairingRequiresExplicitReplacementAndKeepsCredentialsUntilCommit() {
        val dir = Files.createTempDirectory("pair-guard").toFile()
        try {
            val store = GadgetStateStore(dir)
            val (identity, token) = store.preparePairing(force = false)
            assertNull(token)
            val saved = SavedPairing("synthetic", "refresh", "device", "", "", "", "", 0, "none", identity.setupNodeId)
            store.saveNewPairing(saved)
            assertThrows(AlreadyPairedException::class.java) { store.preparePairing(force = false) }
            assertEquals(identity.setupNodeId, store.preparePairing(force = true).first.setupNodeId)
            assertEquals(saved, store.loadPairing())
            store.unpair()
            assertEquals(identity, store.preparePairing(force = false).first)
        } finally {
            dir.deleteRecursively()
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
