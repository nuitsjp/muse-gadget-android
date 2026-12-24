package jp.nuits.muse.protocol

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class RotationGate(private val now: () -> Long) {
    private val mutex = Mutex()
    private var held: String? = null
    private var until = 0L

    suspend fun run(token: String, rotate: () -> Pair<Boolean, Int?>): Pair<Boolean, Int?> = mutex.withLock {
        if (held == token && now() < until) return@withLock false to MuseApi.NO_ANSWER
        val result = rotate()
        val status = result.second
        if (MuseApi.mayHaveRotated(status)) {
            held = token
            until = now() + 300_000
        } else if (held == token) {
            held = null
        }
        result
    }
}

class WakeGate(
    private val now: () -> Long,
    private val jitter: () -> Double = { kotlin.random.Random.nextDouble(0.0, 0.25) },
) {
    private class Hold(var until: Long = 0, var backoff: Double = 30.0)
    private val holds = mutableMapOf<String, Hold>()
    private var owner: String? = null
    private var next = 0L
    private val mutex = Mutex()
    private fun deadline(seconds: Double) = now() + (seconds * 1000 * (1 + jitter())).toLong()

    suspend fun request(ownerKey: String, vm: String, send: () -> WakeVmAnswer?) = mutex.withLock {
        if (owner == ownerKey && (now() < next || now() < (holds[vm]?.until ?: 0))) return@withLock
        val plannedNext = deadline(30.0)
        val answer = send() ?: return@withLock
        if (owner != ownerKey) {
            owner = ownerKey
            holds.clear()
        }
        next = plannedNext
        if (vm !in holds && holds.size >= 64) {
            val current = now()
            holds.entries.removeIf { it.value.until <= current }
        }
        val hold = holds.getOrPut(vm) { Hold() }
        hold.until = 0L
        when (answer.status) {
            401, 403, 404 -> holds[vm] = Hold(deadline(600.0))
            429, 503 -> {
                if (answer.status == 503 && answer.retryAfterSeconds == null) return@withLock
                val seconds = answer.retryAfterSeconds?.coerceIn(30.0, 3600.0)
                    ?: (hold.backoff * 2).coerceAtMost(3600.0).also { hold.backoff = it }
                hold.until = deadline(seconds)
            }
            in 200..299 -> holds.remove(vm)
        }
        Unit
    }
}

class AuthRejectionGate {
    private var owner: String? = null
    private var rejected = false
    private var backoffMs = 15_000L

    fun onFetchStatus(ownerKey: String, status: Int?): Boolean {
        if (owner != ownerKey) {
            owner = ownerKey
            rejected = false
            backoffMs = 15_000L
        }
        if (status != 401) {
            rejected = false
            backoffMs = 15_000L
            return false
        }
        return true
    }

    fun delayAfterRefreshMs(ownerKey: String, rotated: Boolean, refreshStatus: Int?): Long {
        if (owner != ownerKey) {
            owner = ownerKey
            rejected = false
            backoffMs = 15_000L
        }
        if (!rotated) {
            rejected = true
            return if (MuseApi.mayHaveRotated(refreshStatus)) 60_000L else 15_000L
        }
        if (!rejected) {
            // Allow one immediate retry with the first refreshed token; back off on repeated 401s.
            rejected = true
            backoffMs = 15_000L
            return 0L
        }
        val wait = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
        return wait
    }
}
