package jp.nuits.muse.protocol

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class GadgetServiceTest {
    @get:Rule val temp = TemporaryFolder()
    private val pairing = SavedPairing("access", "refresh", "device", "", "", "", "", 20_000, "none",
        "gadget-123456", preferredVmId = "chosen")
    private val vm = MuseVmEntry("", "synthetic", "Desk", "chosen", false)
    private val device = DeviceDescription("gadget-abc123", "Desk", "1")
    private val events = mutableListOf<ServiceEvent>()
    private fun store() = GadgetStateStore(temp.newFolder()).also { it.saveNewPairing(pairing) }

    private open inner class Fake(val clock: TestCoroutineScheduler) : ServiceIO() {
        override val dispatcher = StandardTestDispatcher(clock)
        override val client = OkHttpClient()
        override fun now() = clock.currentTime
        override fun epochSeconds() = 20_000 + now() / 1000
        override suspend fun lookup(pairing: SavedPairing): Pair<List<MuseVmEntry>, Int?> =
            listOf(vm.copy(vmId = "default", isDefault = true), vm) to 200
        override suspend fun serve(link: LinkSession, stop: CompletableDeferred<Unit>): LinkOutcome = awaitCancellation()
        override suspend fun refresh(store: GadgetStateStore, pairing: SavedPairing): Pair<Boolean, Int?> = error("refresh")
        override suspend fun wake(store: GadgetStateStore, pairing: SavedPairing, vmId: String): Unit = error("wake")
    }

    @Test fun rotateAtThreeHoursAndWaitFiveMinutesAfterRejection() = runTest {
        val store = store()
        store.saveNewPairing(pairing.copy(accessTokenSavedAt = 9201, sdkTokenHint = "different"))
        val calls = mutableListOf<Long>()
        var attempt = 0
        val service = GadgetService(store, device, onEvent = events::add)
        service.io = object : Fake(testScheduler) {
            override suspend fun lookup(pairing: SavedPairing): Pair<List<MuseVmEntry>, Int?> = when (++attempt) {
                1 -> emptyList<MuseVmEntry>() to 503
                2 -> emptyList<MuseVmEntry>() to 401
                else -> super.lookup(pairing)
            }
            override suspend fun refresh(store: GadgetStateStore, pairing: SavedPairing): Pair<Boolean, Int?> {
                calls.add(now())
                // First proactive rotation and first forced one cannot use the token.
                return false to 503
            }
        }
        val running = launch { service.run() }
        advanceTimeBy(1999)
        assertTrue(calls.isEmpty())
        advanceTimeBy(2)
        assertEquals(listOf(2000L, 2000L), calls)
        advanceTimeBy(299_999)
        assertEquals(2, calls.size)
        runCurrent()
        assertEquals(302_000L, calls.last())
        assertEquals(1, events.count { it == ServiceEvent.SdkTokenChanged })
        assertTrue(events.contains(ServiceEvent.Connecting("chosen")))
        service.stop()
        running.join()
        assertNull(service.session)
    }

    @Test fun stopAndCancellationWaitAtMostEightSecondsForSave() = runTest {
        for (cancel in listOf(false, true)) for (wait in listOf(6000L, 12_000L)) {
            val store = store()
            store.saveNewPairing(pairing.copy(accessTokenSavedAt = 9200))
            val service = GadgetService(store, device)
            service.io = object : Fake(testScheduler) {
                override suspend fun refresh(store: GadgetStateStore, pairing: SavedPairing): Pair<Boolean, Int?> {
                    delay(wait)
                    return store.rotate(pairing) { TokenRefreshAnswer("new", "saved", 200) }
                }
            }
            val start = currentTime
            val running = launch { service.run() }
            runCurrent()
            if (cancel) running.cancel() else service.stop()
            running.join()
            assertEquals(minOf(wait, 8000L), currentTime - start)
            assertEquals(if (wait > 8000L) "access" else "new", store.loadPairing()!!.accessToken)
            advanceUntilIdle()
            assertEquals("new", store.loadPairing()!!.accessToken)
        }
    }

    @Test fun refusedAfterInterruptedRotationKeepsOnlyANote() = runTest {
        for (cut in listOf(false, true)) {
            val store = store()
            val saved = pairing.copy(accessTokenSavedAt = 0)
            store.saveNewPairing(saved)
            if (cut) store.rotate(saved) { TokenRefreshAnswer(null, null, MuseApi.NO_ANSWER) }
            val service = GadgetService(store, device, onEvent = events::add)
            service.io = object : Fake(testScheduler) {
                override suspend fun refresh(store: GadgetStateStore, pairing: SavedPairing) =
                    store.rotate(pairing) { TokenRefreshAnswer(null, null, 401) }
            }
            val job = launch { service.run() }
            runCurrent()
            assertNull(store.loadPairing())
            assertTrue(events.contains(ServiceEvent.TokenRefused(cut)))
            assertEquals(if (cut) saved.nodeId else null, store.heldPairing()?.nodeId)
            assertEquals(CheckStatus.FAIL, store.checkCredentials().first().status)
            if (cut) {
                val note = store.dir.resolve(".pairing.held").readText()
                assertFalse(note.contains(saved.accessToken))
                assertFalse(note.contains(saved.refreshToken))
            }
            service.stop()
            job.join()
            store.saveNewPairing(saved)
            assertNull(store.heldPairing())
        }
    }

    @Test fun reconnectWakeAndOwnerChangesRevokeOldSessions() = runTest {
        val store = store()
        val oldLinks = mutableListOf<LinkSession>()
        val wakes = mutableListOf<String>()
        val service = GadgetService(store, device, onEvent = events::add)
        service.io = object : Fake(testScheduler) {
            override suspend fun wake(store: GadgetStateStore, pairing: SavedPairing, vmId: String) {
                wakes.add(vmId)
            }
            override suspend fun serve(link: LinkSession, stop: CompletableDeferred<Unit>): LinkOutcome {
                oldLinks.add(link)
                return when (oldLinks.size) {
                    1 -> LinkOutcome.UNREACHABLE
                    2 -> LinkOutcome.FORBIDDEN
                    else -> awaitCancellation()
                }
            }
        }
        val job = launch { service.run() }
        advanceTimeBy(17_001)
        assertEquals(3, oldLinks.size)
        assertEquals(listOf("chosen"), wakes)
        assertEquals(listOf(2000L, 15_000L), events.filterIsInstance<ServiceEvent.Waiting>().map { it.delayMs })
        assertFalse(oldLinks[0].isOwned())
        assertTrue(oldLinks[2].isOwned())
        store.saveNewPairing(pairing.copy(pairingId = "other", nodeId = "gadget-abc123"))
        assertFalse(oldLinks[2].isOwned())
        advanceTimeBy(1001)
        assertEquals(4, oldLinks.size)
        assertEquals("gadget-abc123", oldLinks.last().device.nodeId)
        service.stop()
        job.join()
        assertFalse(oldLinks.last().isOwned())
    }

    @Test fun replacedOwnerDuringLookupAndRepeated401DoNotSpin() = runTest {
        val store = store()
        var calls = 0
        val refreshed = mutableListOf<String>()
        val service = GadgetService(store, device, onEvent = events::add)
        service.io = object : Fake(testScheduler) {
            override suspend fun lookup(pairing: SavedPairing): Pair<List<MuseVmEntry>, Int?> {
                if (++calls == 1) store.saveNewPairing(pairing.copy(pairingId = "new"))
                return emptyList<MuseVmEntry>() to 401
            }
            override suspend fun refresh(store: GadgetStateStore, pairing: SavedPairing): Pair<Boolean, Int?> {
                refreshed.add(pairing.pairingId)
                return store.rotate(pairing) { TokenRefreshAnswer("rotated", "refresh$calls", 200) }
            }
        }
        val job = launch { service.run() }
        runCurrent()
        assertEquals(listOf("new", "new"), refreshed)
        assertEquals(15_000L, (events.last() as ServiceEvent.Waiting).delayMs)
        service.stop()
        job.join()
    }

    @Test fun delayCapsAndResetsAfterHealthyRegistration() {
        val delays = ReconnectDelay()
        assertEquals(listOf(2000L,4000L,8000L,16000L,32000L,60000L), List(6) { delays.take() })
        repeat(2000) { assertEquals(60_000L, delays.take()) }
        delays.floor = 15_000
        delays.reset()
        assertEquals(2000L, delays.take())
    }

    @Test fun rejectedPairingPersistsAcrossRestartsAndBlocksReconnect() = runTest {
        val dir = temp.newFolder()
        val store = GadgetStateStore(dir)
        store.saveNewPairing(pairing)
        store.markRejected(pairing)

        // Simulate restart with rejected.json still present alongside pairing.json
        val reopened = GadgetStateStore(dir)
        assertEquals(SavedPairingState.REJECTED, reopened.pairingState().state)
        assertNull(reopened.loadPairing())
        assertFalse(reopened.pairingMatchesOwner(pairing.pairingId))
        assertEquals(CheckStatus.FAIL, reopened.checkCredentials().first().status)
        // Plain pairing (force = false) is permitted when rejected
        reopened.preparePairing(force = false)

        // Service cleans up rejected pairing instead of connecting with it
        var lookups = 0
        val service = GadgetService(reopened, device, onEvent = events::add)
        service.io = object : Fake(testScheduler) {
            override suspend fun lookup(pairing: SavedPairing): Pair<List<MuseVmEntry>, Int?> {
                lookups++
                return super.lookup(pairing)
            }
        }
        val job = launch { service.run() }
        runCurrent()
        assertEquals(0, lookups)
        assertEquals(SavedPairingState.GONE, reopened.pairingState().state)
        assertFalse(dir.resolve("rejected.json").exists())
        service.stop()
        job.join()

        // Unreadable rejected.json yields UNCLEAR and is cleared on saveNewPairing
        reopened.saveNewPairing(pairing)
        dir.resolve("rejected.json").writeText("{bad json")
        assertEquals(SavedPairingState.UNCLEAR, reopened.pairingState().state)
        assertNull(reopened.loadPairing())
        assertThrows(AlreadyPairedException::class.java) { reopened.preparePairing(force = false) }
        val next = pairing.copy(pairingId = "fresh-owner")
        reopened.saveNewPairing(next)
        assertEquals(SavedPairingState.VALID, reopened.pairingState().state)
        assertEquals(next, reopened.loadPairing())
    }
}
