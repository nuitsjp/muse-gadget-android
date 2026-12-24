package jp.nuits.muse.protocol

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

sealed class ServiceEvent {
    data object Unpaired : ServiceEvent()
    data object SdkTokenChanged : ServiceEvent()
    data class TokenRefused(val interruptedRotation: Boolean) : ServiceEvent()
    data class Connecting(val vmId: String) : ServiceEvent()
    data class Registered(val vmId: String, val museName: String?) : ServiceEvent()
    data class Disconnected(val vmId: String, val outcome: LinkOutcome) : ServiceEvent()
    data class CommandsOmitted(val names: Set<String>) : ServiceEvent()
    data class Waiting(val delayMs: Long) : ServiceEvent()
}

internal open class ServiceIO {
    open val dispatcher: CoroutineDispatcher get() = Dispatchers.IO
    open val client: OkHttpClient get() = MuseApi.httpClient
    open val noiseUrl: String? get() = null
    open fun now() = System.nanoTime() / 1_000_000
    open fun epochSeconds() = System.currentTimeMillis() / 1000L
    open suspend fun refresh(store: GadgetStateStore, pairing: SavedPairing) = store.refresh(pairing)
    open suspend fun lookup(pairing: SavedPairing) = runInterruptible {
        MuseApi.fetchVmsWithStatus(pairing.accessToken, ServerHosts.apiRoot(pairing.apiUrlV2))
    }
    open suspend fun wake(store: GadgetStateStore, pairing: SavedPairing, vmId: String) = store.wake(pairing, vmId)
    open suspend fun serve(link: LinkSession, stop: CompletableDeferred<Unit>) = link.run(stop)
}

internal class ReconnectDelay {
    private var next = 2000L
    var floor = 0L
    fun take(): Long = maxOf(floor, next).also { next = minOf(60_000, next * 2) }
    fun reset() { next = 2000L; floor = 0L }
}

/**
 * One explicitly started service lifetime, including all reconnects. The application owns the coroutine.
 * Use [session] only for the current registered connection. A call uses [withCallSession] independently.
 */
class GadgetService(
    private val store: GadgetStateStore,
    private val device: DeviceDescription,
    private val commands: LinkSession.() -> List<Command> = { emptyList() },
    private val reportCrashes: Boolean = false,
    private val onEvent: (ServiceEvent) -> Unit = {},
) {
    internal var io = ServiceIO()
    private val started = AtomicBoolean()
    private val stopped = CompletableDeferred<Unit>()
    private val slots = CommandSlots()
    private var lastRefresh: Long? = null
    private var warned = false
    private var wake: Job? = null
    @Volatile private var rejected: SavedPairing? = null
    @Volatile private var rejectedHold = false
    @Volatile private var current: LinkSession? = null
    val session: LinkSession? get() = current?.takeIf { !stopped.isCompleted && it.isRegistered }
    val isRunning get() = started.get() && !stopped.isCompleted

    fun stop() { stopped.complete(Unit) }

    suspend fun run() = withContext(io.dispatcher) {
        check(started.compareAndSet(false, true)) { "Start a new service after stop" }
        try {
            if (reportCrashes) store.crashReports.trackService { keepConnected() } else keepConnected()
        } finally {
            stop()
            wake?.cancel()
            current = null
        }
    }

    private suspend fun waitForRetry(ms: Long, owner: String?) {
        if (stopped.isCompleted) return
        onEvent(ServiceEvent.Waiting(ms))
        val end = io.now() + ms
        while (!stopped.isCompleted && store.loadPairing()?.pairingId == owner) {
            val remaining = end - io.now()
            if (remaining <= 0) return
            withTimeoutOrNull(minOf(1000, remaining)) { stopped.await() }
        }
    }

    // A rotation must be able to save its own answer after a stop. It never borrows a later pairing.
    private suspend fun refresh(pairing: SavedPairing, forced: Boolean): SavedPairing? {
        if (!forced && (pairing.accessTokenSavedAt > io.epochSeconds() - 10_800 ||
                lastRefresh?.let { io.now() - it < 300_000 } == true)) return pairing
        lastRefresh = io.now()
        val rotation = CoroutineScope(io.dispatcher).async { io.refresh(store, pairing) }
        val result = try {
            select<Pair<Boolean, Int?>?> {
                rotation.onAwait { it }
                stopped.onAwait { null }
            }
        } finally {
            if (!rotation.isCompleted) withContext(NonCancellable) {
                withTimeoutOrNull(8000) { rotation.join() }
            }
        } ?: return null
        val saved = store.loadPairing()
        if (saved?.pairingId != pairing.pairingId) {
            if (saved == null && result.second == 401) {
                onEvent(ServiceEvent.TokenRefused(store.heldPairing()?.nodeId == pairing.nodeId))
            }
            return null
        }
        return when {
            result.first -> saved
            forced -> null
            else -> pairing
        }
    }

    private suspend fun keepConnected() = coroutineScope {
        val backoff = ReconnectDelay()
        var tokenRejected = false
        var owner: String? = null
        try {
            while (isActive && !stopped.isCompleted) {
                val pairingStatus = store.pairingState()
                if (pairingStatus.state == SavedPairingState.REJECTED) {
                    val bad = pairingStatus.pairing
                    if (bad != null && bad != rejected) {
                        rejected = bad
                        rejectedHold = false
                    }
                    if (bad != null) runCatching { store.reject(bad, hold = rejectedHold) }
                    onEvent(ServiceEvent.Unpaired)
                    waitForRetry(30_000, null)
                    continue
                }
                if (pairingStatus.state == SavedPairingState.UNCLEAR) {
                    waitForRetry(30_000, null)
                    continue
                }
                val pairing = if (pairingStatus.state == SavedPairingState.VALID) pairingStatus.pairing else null
                if (pairing == null) {
                    rejected = null
                    rejectedHold = false
                    onEvent(ServiceEvent.Unpaired)
                    waitForRetry(30_000, null)
                    continue
                }
                if (rejected != null) {
                    if (pairing == rejected) {
                        runCatching { store.reject(pairing, hold = rejectedHold) }
                        onEvent(ServiceEvent.Unpaired)
                        waitForRetry(30_000, null)
                        continue
                    }
                    rejected = null
                    rejectedHold = false
                }
                if (owner != pairing.pairingId) {
                    owner = pairing.pairingId
                    lastRefresh = null
                    tokenRejected = false
                    backoff.reset()
                    wake?.cancel()
                    wake = null
                    if (reportCrashes) store.crashReports.beginOwner()
                }
                if (!warned && pairing.sdkTokenHint != GadgetStateStore.sdkTokenHint(store.loadSdkToken())) {
                    warned = true
                    onEvent(ServiceEvent.SdkTokenChanged)
                }
                val fresh = refresh(pairing, forced = false)
                if (stopped.isCompleted) break
                if (fresh == null) {
                    if (store.loadPairing() == pairing) waitForRetry(300_000, owner)
                    continue
                }
                val (vms, status) = io.lookup(fresh)
                if (stopped.isCompleted) break
                if (!store.pairingMatchesOwner(owner)) continue
                if (status == 401) {
                    if (refresh(fresh, forced = true) == null) {
                        if (store.loadPairing() == fresh) waitForRetry(300_000, owner)
                    } else if (tokenRejected) {
                        backoff.floor = 15_000
                        waitForRetry(backoff.take(), owner)
                    }
                    tokenRejected = true
                    continue
                }
                tokenRejected = false
                val vm = MuseApi.selectVm(vms, fresh.preferredVmId)
                val id = vm?.let(MuseApi::vmSessionId)
                if (vm == null || id.isNullOrEmpty()) {
                    waitForRetry(backoff.take(), owner)
                    continue
                }
                val (outcome, healthy) = connect(fresh, vm, id)
                if (!store.pairingMatchesOwner(owner)) continue
                if (outcome == LinkOutcome.STOPPED) break
                if (healthy) backoff.reset()
                when (outcome) {
                    LinkOutcome.UNPAIRED -> {
                        if (rejected != fresh) {
                            rejected = fresh
                            rejectedHold = false
                            runCatching { store.reject(fresh, hold = false) }
                        }
                        continue
                    }
                    LinkOutcome.AUTH_REJECTED, LinkOutcome.FORBIDDEN -> backoff.floor = 15_000
                    LinkOutcome.UNREACHABLE -> if (wake?.isActive != true) {
                        wake = launch { io.wake(store, fresh, id) }
                    }
                    else -> Unit
                }
                waitForRetry(if (healthy && outcome == LinkOutcome.CLOSED) 1000 else backoff.take(), owner)
            }
        } finally {
            wake?.cancel()
        }
    }

    private suspend fun connect(pairing: SavedPairing, vm: MuseVmEntry, vmId: String) = coroutineScope {
        val registered = AtomicReference<Long?>()
        val stop = CompletableDeferred<Unit>()
        val link = LinkSession(
            ServerHosts.noiseHost(pairing.noiseHost), vmId, vm.vmAuthToken, device.copy(nodeId = pairing.nodeId),
            ownerGuard = { !stopped.isCompleted && !stop.isCompleted && store.pairingMatchesOwner(pairing.pairingId) },
            commands = commands, commandSlots = slots,
            onCommandsOmitted = { onEvent(ServiceEvent.CommandsOmitted(it)) },
            crashReports = if (reportCrashes) store.crashReports else null,
            httpClient = io.client, noiseUrlOverride = io.noiseUrl,
            onRegistered = { name ->
                registered.compareAndSet(null, io.now())
                onEvent(ServiceEvent.Registered(vmId, name))
            },
            onUnpaired = {
                rejected = pairing
                rejectedHold = false
                runCatching { store.reject(pairing, hold = false) }
            },
        )
        current = link
        onEvent(ServiceEvent.Connecting(vmId))
        val connection = async {
            try {
                io.serve(link, stop)
            } catch (_: IOException) {
                LinkOutcome.CLOSED
            }
        }
        val outcome = try {
            var result: LinkOutcome? = null
            while (result == null && link.isOwned()) {
                result = withTimeoutOrNull(1000) {
                    select {
                        connection.onAwait { it }
                        stopped.onAwait { LinkOutcome.STOPPED }
                    }
                }
            }
            result ?: LinkOutcome.STOPPED
        } finally {
            current = null
            stop.complete(Unit)
            connection.cancel()
        }
        onEvent(ServiceEvent.Disconnected(vmId, outcome))
        outcome to (registered.get()?.let { io.now() - it >= 30_000 } == true)
    }
}
