package jp.nuits.muse.protocol

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RequestGatesTest {
    @Test
    fun lostOwnershipBeforeStartClosesBothWaiters() = runBlocking {
        val link = LinkSession("localhost", "vm", "synthetic",
            DeviceDescription("gadget-112233", "Test", "1", guide = "Test"),
            ownerGuard = { false }, httpClient = OkHttpClient())
        assertEquals(LinkOutcome.CLOSED, link.run(CompletableDeferred()))
        assertTrue(runCatching { link.waitRegistered(100) }.exceptionOrNull() is java.io.IOException)
        assertTrue(runCatching { link.waitTransportReady(100) }.exceptionOrNull() is java.io.IOException)
    }

    @Test
    fun newPairingKeepsItsIdentityAcrossSaveAndRefresh() {
        val dir = java.nio.file.Files.createTempDirectory("pairing-test").toFile()
        try {
            val store = GadgetStateStore(dir)
            val record = SavedPairing("access", "refresh", "device", "", "", "", "", 0, "", "gadget-112233")
            store.saveNewPairing(record)
            assertTrue(store.pairingMatchesOwner(record.pairingId))
            assertTrue(store.rotate(record) { TokenRefreshAnswer("next", "rotated", 200) }.first)
            assertTrue(store.pairingMatchesOwner(record.pairingId))
            assertEquals("rotated", store.loadPairing()?.refreshToken)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun postRedirectsPreserveOriginAndStripProxyCredentials() {
        val start = Request.Builder().url("https://example.org/start").post("{}".toRequestBody())
            .header("Proxy-Authorization", "proxy").header("Authorization", "device").build()
        fun follow(code: Int, location: String): List<Request> {
            val requests = mutableListOf<Request>()
            val client = OkHttpClient.Builder().addInterceptor {
                requests.add(it.request())
                Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(code)
                    .message("redirect").header("Location", location).body("".toResponseBody()).build()
            }.build()
            MuseApi.executeWithinOrigin(start, client).close()
            return requests
        }
        for (code in listOf(307, 308)) {
            val requests = follow(code, "/next")
            assertEquals(6, requests.size)
            for (req in requests.drop(1)) {
                assertEquals("POST", req.method)
                assertSame(start.body, req.body)
                assertNull(req.header("Proxy-Authorization"))
                assertEquals("device", req.header("Authorization"))
            }
            for (url in listOf("https://other.example/", "http://example.org/", "https://example.org:444/")) {
                assertEquals(1, follow(code, url).size)
            }
        }
        for (code in 301..303) assertEquals(1, follow(code, "/next").size)
    }

    @Test
    fun wakeHasGlobalFloorAndSeparateVmHolds() = runBlocking {
        var time = 0L
        val gate = WakeGate({ time }, { 0.0 })
        gate.request("owner", "a") { WakeVmAnswer(429) }
        time = 29_999
        gate.request("owner", "b") { error("global floor") }
        time++
        gate.request("owner", "b") { WakeVmAnswer(403) }
        time = 60_000
        gate.request("owner", "a") { WakeVmAnswer(503) }
        time = 89_999
        gate.request("owner", "a") { error("global floor after ordinary 503") }
        time++
        var sent = 0
        gate.request("owner", "a") { sent++; WakeVmAnswer(503, 7200.0) }
        time = 629_999
        gate.request("owner", "b") { error("refusal") }
        time++
        gate.request("owner", "b") { sent++; WakeVmAnswer(200) }
        time = 3_689_999
        gate.request("owner", "a") { error("retry-after") }
        time++
        gate.request("owner", "a") { sent++; WakeVmAnswer(200) }
        assertEquals(3, sent)
    }

    @Test
    fun newOwnerResetsBothWakeLimits() = runBlocking {
        val gate = WakeGate({ 0L }, { 0.0 })
        gate.request("first", "vm") { WakeVmAnswer(401) }
        gate.request("first", "vm") { error("old owner should be held") }
        var sent = false
        gate.request("second", "vm") { sent = true; WakeVmAnswer(200) }
        assertTrue(sent)
    }

    @Test
    fun wakeLoadsRotatedTokenUnderLockAndPreservesLimitsOnAbortedSend() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("wake-lock-test").toFile()
        try {
            val store = GadgetStateStore(dir)
            val initial = SavedPairing("old-access", "r1", "device", "", "", "", "", 0, "", "gadget-112233", pairingId = "owner-1")
            store.saveNewPairing(initial)
            val owner1 = store.loadPairing()!!.pairingId

            var time = 0L
            val gate = WakeGate({ time }, { 0.0 })
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val observedTokens = java.util.Collections.synchronizedList(mutableListOf<String>())

            val firstJob = launch(Dispatchers.Default) {
                gate.request(owner1, "vm-a") {
                    val tok = store.loadPairing()?.takeIf { it.pairingId == owner1 }?.accessToken ?: return@request null
                    observedTokens.add(tok)
                    firstEntered.complete(Unit)
                    runBlocking { releaseFirst.await() }
                    time = 30_000L
                    WakeVmAnswer(200)
                }
            }
            var secondJob: Job? = null
            try {
                withTimeout(5_000L) { firstEntered.await() }

                secondJob = launch(Dispatchers.Default) {
                    gate.request(owner1, "vm-b") {
                        val tok = store.loadPairing()?.takeIf { it.pairingId == owner1 }?.accessToken ?: return@request null
                        observedTokens.add(tok)
                        WakeVmAnswer(200)
                    }
                }
                // Give secondJob time to park on WakeGate's mutex before rotation finishes.
                delay(40L)
                assertTrue(store.rotate(initial) { TokenRefreshAnswer("new-access", "r2", 200) }.first)
            } finally {
                releaseFirst.complete(Unit)
                withTimeout(5_000L) {
                    firstJob.join()
                    secondJob?.join()
                }
            }
            assertEquals(listOf("old-access", "new-access"), observedTokens.toList())

            // Aborted send (null) neither burns the 30s floor nor resets a newer owner's hold.
            time = 60_000L
            gate.request("owner-2", "vm-c") { WakeVmAnswer(401) }
            val replacement = initial.copy(accessToken = "owner2-access", refreshToken = "s1", pairingId = "owner-2")
            store.saveNewPairing(replacement)
            // Stale owner-1 coroutine wakes up after owner-2 paired and returns null inside send.
            gate.request(owner1, "vm-a") {
                store.loadPairing()?.takeIf { it.pairingId == owner1 } ?: return@request null
                WakeVmAnswer(200)
            }
            // owner-2's 401 hold on vm-c and 30s floor must still be enforced.
            gate.request("owner-2", "vm-c") { error("stale owner aborted send must not clear owner-2 hold") }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun refreshDistinguishesDnsFailureFromLostResponse() = runBlocking {
        val gate = RotationGate { 0L }
        val offline = OkHttpClient.Builder().dns(object : Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> =
                throw java.net.UnknownHostException(hostname)
        }).proxy(java.net.Proxy.NO_PROXY).build()
        val failure = MuseApi.refreshDeviceToken("test", "test", "https://offline.invalid", client = offline)
        assertNull(failure.status)
        gate.run("test") { false to failure.status }
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val reader = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    assertTrue(socket.getInputStream().bufferedReader().readLine().startsWith("POST "))
                }
            }
            val local = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build()
            val lost = MuseApi.refreshDeviceToken("test", "test", "http://127.0.0.1:${server.localPort}", client = local)
            reader.await()
            assertEquals(MuseApi.NO_ANSWER, lost.status)
            var retried = false
            gate.run("test") { retried = true; false to lost.status }
            assertTrue(retried)
            gate.run("test") { error("request already sent") }
        }
        Unit
    }

    @Test
    fun rotationJournalTracksOnlyUncertainAttemptsAndRefusalStopsRetries() {
        val dir = java.nio.file.Files.createTempDirectory("rotation-test").toFile()
        try {
            val store = GadgetStateStore(dir)
            val journal = dir.resolve(".rotation.json")
            val first = SavedPairing("a", "r", "device", "", "", "", "", 0, "", "gadget-112233", pairingId = "one")
            store.saveNewPairing(first)
            fun attempt(code: Int?) = store.rotate(first) {
                assertTrue(journal.exists())
                TokenRefreshAnswer(null, null, code)
            }
            for (status in listOf(null, 503, 429)) {
                assertEquals(false to status, attempt(status))
                assertFalse(journal.exists())
            }
            attempt(MuseApi.NO_ANSWER)
            assertTrue(journal.exists())
            attempt(503)
            assertTrue(journal.exists())
            assertEquals(false to 401, attempt(401))
            assertFalse(journal.exists())
            assertNull(store.loadPairing())
            store.rotate(first) { error("refused token reused") }

            val second = first.copy(pairingId = "two")
            for (answer in listOf(TokenRefreshAnswer(null, null, 401), TokenRefreshAnswer("old", "stale", 200))) {
                store.saveNewPairing(first)
                store.rotate(first) {
                    store.saveNewPairing(second)
                    answer
                }
                assertEquals(second, store.loadPairing())
            }
            assertTrue(store.rotate(second) { TokenRefreshAnswer("new", "next", 200) }.first)
            assertFalse(journal.exists())
            assertTrue(store.rotate(second) { error("already rotated") }.first)
            assertEquals("next", store.loadPairing()?.refreshToken)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun concurrentUncertainRefreshIsHeldForFiveMinutes() = runBlocking {
        for (status in listOf(0, 500, 502, 504)) {
            var time = 0L
            val gate = RotationGate { time }
            val calls = java.util.concurrent.atomic.AtomicInteger()
            coroutineScope {
                repeat(8) {
                    launch(Dispatchers.Default) {
                        gate.run("one") { calls.incrementAndGet(); false to status }
                    }
                }
            }
            assertEquals(1, calls.get())
            time = 299_999
            gate.run("one") { error("premature retry") }
            time++
            assertEquals(503, gate.run("one") { false to 503 }.second)
            assertTrue(gate.run("one") { true to 200 }.first)
        }
    }

    @Test
    fun staleTokenRotationSuccessDoesNotClearHeldNewerToken() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("rotation-stale-hold-test").toFile()
        try {
            val store = GadgetStateStore(dir)
            val pairingA = SavedPairing("a1", "A", "device", "", "", "", "", 0, "", "gadget-112233", pairingId = "one")
            store.saveNewPairing(pairingA)
            assertTrue(store.rotate(pairingA) { TokenRefreshAnswer("a2", "B", 200) }.first)
            val pairingB = store.loadPairing()!!
            assertEquals("B", pairingB.refreshToken)

            var time = 1_000L
            val gate = RotationGate { time }
            var bSends = 0

            // 1. B loses its response -> held for 300s.
            assertEquals(
                false to MuseApi.NO_ANSWER,
                gate.run(pairingB.refreshToken) {
                    store.rotate(pairingB) {
                        bSends++
                        TokenRefreshAnswer(null, null, MuseApi.NO_ANSWER)
                    }
                },
            )
            assertEquals(1, bSends)

            // 2. Immediate retry of B is blocked.
            assertEquals(
                false to MuseApi.NO_ANSWER,
                gate.run(pairingB.refreshToken) { error("B should still be held") },
            )
            assertEquals(1, bSends)

            // 3. Stale A completes as already rotated (true to 200) -> must NOT clear B's hold.
            assertEquals(
                true to 200,
                gate.run(pairingA.refreshToken) {
                    store.rotate(pairingA) { error("A is already rotated") }
                },
            )

            // 4. B must still be held within the 300s window.
            assertEquals(
                false to MuseApi.NO_ANSWER,
                gate.run(pairingB.refreshToken) {
                    bSends++
                    false to MuseApi.NO_ANSWER
                },
            )
            assertEquals(1, bSends)

            // 5. After 300s, B is allowed again.
            time += 300_000L
            assertEquals(
                true to 200,
                gate.run(pairingB.refreshToken) {
                    store.rotate(pairingB) {
                        bSends++
                        TokenRefreshAnswer("a3", "C", 200)
                    }
                },
            )
            assertEquals(2, bSends)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun webSocketUpgradeFollowsSameOriginAndBlocksCrossOrigin() = runBlocking {
        val desc = DeviceDescription("gadget-112233", "Test", "0.1.0", guide = "guide")
        suspend fun dial(handler: (Request) -> Response): Pair<LinkOutcome, List<Request>> {
            val seen = java.util.Collections.synchronizedList(mutableListOf<Request>())
            val client = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor {
                    seen.add(it.request())
                    handler(it.request())
                }
                .build()
            val sess = LinkSession(
                noiseHost = "example.org",
                vmId = "vm-1",
                vmAuthToken = "vm-tok",
                device = desc,
                registerDevice = false,
                httpClient = client,
            )
            return sess.run(CompletableDeferred()) to seen
        }

        val (sameOutcome, sameReqs) = dial { req ->
            if (req.url.encodedPath == "/v1/noise") {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(307)
                    .message("redirect").header("Location", "/v2/noise?vm_id=vm-1").body("".toResponseBody()).build()
            } else {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401)
                    .message("unauthorized").body("".toResponseBody()).build()
            }
        }
        assertEquals(LinkOutcome.AUTH_REJECTED, sameOutcome)
        assertEquals(2, sameReqs.size)
        assertEquals("/v2/noise", sameReqs[1].url.encodedPath)
        assertEquals("Bearer vm-tok", sameReqs[1].header("Authorization"))

        val (queryOutcome, queryReqs) = dial { req ->
            if (req.url.queryParameter("vm_id") == "vm-1") {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(307)
                    .message("redirect").header("Location", "?vm_id=vm-2").body("".toResponseBody()).build()
            } else {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401)
                    .message("unauthorized").body("".toResponseBody()).build()
            }
        }
        assertEquals(LinkOutcome.AUTH_REJECTED, queryOutcome)
        assertEquals(2, queryReqs.size)
        assertEquals("/v1/noise", queryReqs[1].url.encodedPath)
        assertEquals("vm-2", queryReqs[1].url.queryParameter("vm_id"))

        for (bad in listOf(
            "wss://other.example/v1/noise",
            "ws://example.org/v1/noise",
            "https://example.org/v1/noise",
            "wss://example.org:444/v1/noise",
        )) {
            val (out, reqs) = dial { req ->
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(302)
                    .message("redirect").header("Location", bad).body("".toResponseBody()).build()
            }
            assertEquals(LinkOutcome.CLOSED, out)
            assertEquals(1, reqs.size)
        }

        val (loopOut, loopReqs) = dial { req ->
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(302)
                .message("redirect").header("Location", "/loop").body("".toResponseBody()).build()
        }
        assertEquals(LinkOutcome.CLOSED, loopOut)
        assertEquals(6, loopReqs.size)
    }

    @Test
    fun rotationDiskFailuresSkipUnjournaledSendAndHoldUnsavedAnswer() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("rotation-io-test").toFile()
        try {
            val store = GadgetStateStore(dir)
            val journal = dir.resolve(".rotation.json")
            val first = SavedPairing("a", "r", "device", "", "", "", "", 0, "", "gadget-112233", pairingId = "one")
            store.saveNewPairing(first)

            // 1. Journal write failure: never send the single-use refresh token.
            var sent = false
            val unjournaled = store.rotate(first, writeFile = { _, _ -> throw java.io.IOException("disk full") }) {
                sent = true
                TokenRefreshAnswer("new", "next", 200)
            }
            assertFalse(sent)
            assertEquals(false to null, unjournaled)

            // 2. Post-send pairing save failure: preserve .rotation.json and return NO_ANSWER so RotationGate holds.
            var time = 0L
            val gate = RotationGate { time }
            val saveFailed = gate.run(first.refreshToken) {
                store.rotate(first, writeFile = { target, content ->
                    if (target.name == "pairing.json") throw java.io.IOException("disk full")
                    target.writeText(content, Charsets.UTF_8)
                }) {
                    TokenRefreshAnswer("new", "next", 200)
                }
            }
            assertEquals(false to MuseApi.NO_ANSWER, saveFailed)
            assertTrue(journal.exists())
            assertEquals("r", store.loadPairing()?.refreshToken)
            gate.run(first.refreshToken) { error("must hold for 5 minutes after save failure") }
            Unit
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun wakeVmDoesNotAutoRetry503RetryAfterZeroAndFollows307() {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val bodies = java.util.Collections.synchronizedList(mutableListOf<String>())
        var redirectPhase = false
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            calls.incrementAndGet()
            bodies.add(ex.requestBody.readBytes().toString(Charsets.UTF_8))
            if (!redirectPhase) {
                ex.responseHeaders.add("Retry-After", "0")
                ex.sendResponseHeaders(503, 0)
                ex.responseBody.close()
            } else if (ex.requestURI.path == "/vm/wake") {
                ex.responseHeaders.add("Location", "/v2/vm/wake")
                ex.sendResponseHeaders(307, 0)
                ex.responseBody.close()
            } else {
                ex.sendResponseHeaders(200, 0)
                ex.responseBody.close()
            }
        }
        server.start()
        try {
            val client = OkHttpClient.Builder()
                .proxy(java.net.Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val base = "http://127.0.0.1:${server.address.port}"

            val ans503 = MuseApi.wakeVm("tok", "vm-1", base, client)
            assertEquals(503, ans503.status)
            assertEquals(0.0, ans503.retryAfterSeconds!!, 0.001)
            assertEquals(1, calls.get())

            calls.set(0)
            bodies.clear()
            redirectPhase = true
            val ans200 = MuseApi.wakeVm("tok", "vm-1", base, client)
            assertEquals(200, ans200.status)
            assertEquals(2, calls.get())
            assertEquals(listOf("{\"vm_id\":\"vm-1\"}", "{\"vm_id\":\"vm-1\"}"), bodies.toList())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun unpairIfOwnerRemovesOnlyMatchingPairingAcrossRotation() {
        val dir = java.nio.file.Files.createTempDirectory("unpair-owner-test").toFile()
        try {
            val store = GadgetStateStore(dir)
            val first = SavedPairing("a1", "r1", "device", "", "", "", "", 0, "", "gadget-112233", pairingId = "one")
            store.saveNewPairing(first)
            val firstOwner = store.loadPairing()!!.pairingId
            assertTrue(store.rotate(first) { TokenRefreshAnswer("a2", "r2", 200) }.first)
            assertTrue(store.unpairIfOwner(firstOwner))
            assertNull(store.loadPairing())
            assertFalse(store.unpairIfOwner(firstOwner))

            store.saveNewPairing(first)
            val second = first.copy(accessToken = "b1", refreshToken = "s1", pairingId = "two")
            store.saveNewPairing(second)
            assertFalse(store.unpairIfOwner(firstOwner))
            assertEquals(second, store.loadPairing())
            assertTrue(store.unpairIfOwner(second.pairingId))
            assertNull(store.loadPairing())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun handshakeMsg2TimeoutReturnsClosedWithoutCancellingCallerLoop() = runBlocking {
        val desc = DeviceDescription("gadget-112233", "Test", "0.1.0", guide = "guide")
        val upgraded = Channel<Unit>(capacity = Channel.UNLIMITED)
        val sockets = java.util.Collections.synchronizedList(mutableListOf<java.net.Socket>())
        java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val acceptJob = launch(Dispatchers.IO) {
                while (isActive) {
                    val sock = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    sockets.add(sock)
                    launch(Dispatchers.IO) {
                        try {
                            val reader = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            var wsKey = ""
                            while (true) {
                                val line = reader.readLine() ?: return@launch
                                if (line.isEmpty()) break
                                if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                                    wsKey = line.substringAfter(':').trim()
                                }
                            }
                            val accept = java.util.Base64.getEncoder().encodeToString(
                                java.security.MessageDigest.getInstance("SHA-1")
                                    .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
                            )
                            val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                                "Upgrade: websocket\r\n" +
                                "Connection: Upgrade\r\n" +
                                "Sec-WebSocket-Accept: $accept\r\n\r\n"
                            sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                            sock.getOutputStream().flush()
                            upgraded.trySend(Unit)
                            // Hold socket open and drain msg1 without ever sending Noise msg2.
                            val buf = ByteArray(256)
                            while (sock.getInputStream().read(buf) >= 0) {
                                // stall handshake at msg2
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            try {
                val client = OkHttpClient.Builder()
                    .proxy(java.net.Proxy.NO_PROXY)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
                val wsUrl = "ws://127.0.0.1:${server.localPort}/v1/noise?vm_id=vm-1"

                val outcomes = mutableListOf<LinkOutcome>()
                val loopJob = launch {
                    repeat(2) {
                        val sess = LinkSession(
                            noiseHost = "127.0.0.1",
                            vmId = "vm-1",
                            vmAuthToken = "vm-tok",
                            device = desc,
                            registerDevice = false,
                            httpClient = client,
                            handshakeTimeoutMs = 80L,
                            noiseUrlOverride = wsUrl,
                        )
                        outcomes.add(sess.run(CompletableDeferred()))
                    }
                }
                withTimeout(3_000L) { loopJob.join() }
                assertFalse(loopJob.isCancelled)
                assertEquals(listOf(LinkOutcome.CLOSED, LinkOutcome.CLOSED), outcomes)

                // External cancellation while stalled in msg2 handshake must still propagate.
                var caughtCancellation = false
                val cancelJob = launch {
                    try {
                        val sess = LinkSession(
                            noiseHost = "127.0.0.1",
                            vmId = "vm-1",
                            vmAuthToken = "vm-tok",
                            device = desc,
                            registerDevice = false,
                            httpClient = client,
                            handshakeTimeoutMs = 10_000L,
                            noiseUrlOverride = wsUrl,
                        )
                        sess.run(CompletableDeferred())
                    } catch (e: CancellationException) {
                        caughtCancellation = true
                        throw e
                    }
                }
                while (upgraded.tryReceive().isSuccess) {
                    // drain earlier upgrade signals
                }
                withTimeout(2_000L) { upgraded.receive() }
                cancelJob.cancelAndJoin()
                assertTrue(cancelJob.isCancelled)
                assertTrue(caughtCancellation)
            } finally {
                acceptJob.cancel()
                for (s in sockets) runCatching { s.close() }
            }
        }
    }

    @Test
    fun queryOnlyRedirectHugeRetryAfterBlankRefreshAuthBackoff() = runBlocking {
        // Finding #20: Query-only WebSocket Location preserves original path.
        assertEquals(
            "wss://example.org/v1/noise?vm_id=b",
            MuseApi.resolveSameOrigin("wss://example.org/v1/noise?vm_id=a", "?vm_id=b"),
        )
        assertNull(MuseApi.resolveSameOrigin("wss://example.org/v1/noise?vm_id=a", "https://example.org/v1/noise?vm_id=b"))

        // Finding #21: AuthRejectionGate allows 1 immediate retry on first rotated 401, then backs off 15s -> 30s -> 60s.
        val authGate = AuthRejectionGate()
        assertTrue(authGate.onFetchStatus("owner-1", 401))
        assertEquals(0L, authGate.delayAfterRefreshMs("owner-1", rotated = true, refreshStatus = 200))
        assertTrue(authGate.onFetchStatus("owner-1", 401))
        assertEquals(15_000L, authGate.delayAfterRefreshMs("owner-1", rotated = true, refreshStatus = 200))
        assertTrue(authGate.onFetchStatus("owner-1", 401))
        assertEquals(30_000L, authGate.delayAfterRefreshMs("owner-1", rotated = true, refreshStatus = 200))
        assertTrue(authGate.onFetchStatus("owner-1", 401))
        assertEquals(60_000L, authGate.delayAfterRefreshMs("owner-1", rotated = true, refreshStatus = 200))
        assertFalse(authGate.onFetchStatus("owner-1", 200))
        assertTrue(authGate.onFetchStatus("owner-1", 401))
        assertEquals(0L, authGate.delayAfterRefreshMs("owner-1", rotated = true, refreshStatus = 200))

        // Findings #23 & #24: Blank refresh tokens are rejected as NO_ANSWER; 503 with huge Retry-After does not throw.
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val mode = java.util.concurrent.atomic.AtomicReference("503_huge")
        server.createContext("/") { ex ->
            when (mode.get()) {
                "503_huge" -> {
                    ex.responseHeaders.add("Retry-After", "9999999999")
                    ex.sendResponseHeaders(503, 0)
                    ex.responseBody.close()
                }
                "200_blank" -> {
                    val body = """{"access_token":"   ","refresh_token":"next-r"}""".toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
            }
        }
        server.start()
        val dir = java.nio.file.Files.createTempDirectory("edge-api-test").toFile()
        try {
            val client = OkHttpClient.Builder()
                .proxy(java.net.Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val base = "http://127.0.0.1:${server.address.port}"

            val wake503 = MuseApi.wakeVm("tok", "vm-1", base, client)
            assertEquals(503, wake503.status)
            assertEquals(86400.0, wake503.retryAfterSeconds!!, 0.001)

            val ref503 = MuseApi.refreshDeviceToken("ref", "gadget-112233", base, client = client)
            assertEquals(503, ref503.status)
            assertNull(ref503.accessToken)

            mode.set("200_blank")
            val store = GadgetStateStore(dir)
            val saved = SavedPairing("valid-a", "valid-r", "device", "", "", "", "", 0, "", "gadget-112233", pairingId = "p1")
            store.saveNewPairing(saved)
            val rotRes = store.rotate(saved) {
                MuseApi.refreshDeviceToken("valid-r", "gadget-112233", base, client = client)
            }
            assertEquals(false to MuseApi.NO_ANSWER, rotRes)
            assertEquals(saved, store.loadPairing())
            assertTrue(java.io.File(dir, ".rotation.json").isFile)
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun webSocketHugeRetryAfter() = runBlocking {
        val desc = DeviceDescription("gadget-112233", "Test", "0.1.0", guide = "guide")

        // 1. Finding #24: WebSocket 503 with Retry-After: 9999999999 must not throw uncaught NumberFormatException on OkHttp Dispatcher.
        val uncaught = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val prevUncaught = Thread.getDefaultUncaughtExceptionHandler()
        val httpServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        httpServer.createContext("/") { ex ->
            ex.responseHeaders.add("Retry-After", "9999999999")
            ex.sendResponseHeaders(503, -1)
            ex.close()
        }
        httpServer.start()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.add(e) }
        try {
            val wsUrl503 = "ws://127.0.0.1:${httpServer.address.port}/v1/noise?vm_id=vm-1"
            for (cli in listOf(
                OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build(),
                MuseApi.httpClient.newBuilder().proxy(java.net.Proxy.NO_PROXY).build(),
            )) {
                val sess503 = LinkSession(
                    noiseHost = "127.0.0.1",
                    vmId = "vm-1",
                    vmAuthToken = "vm-tok",
                    device = desc,
                    registerDevice = false,
                    httpClient = cli,
                    noiseUrlOverride = wsUrl503,
                )
                val outcome503 = sess503.run(CompletableDeferred())
                delay(60L)
                assertEquals(LinkOutcome.UNREACHABLE, outcome503)
                assertEquals("Uncaught exceptions on OkHttp Dispatcher", emptyList<Throwable>(), uncaught.toList())
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(prevUncaught)
            httpServer.stop(0)
        }
    }
}
