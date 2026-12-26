package jp.nuits.muse.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/** Opt-in. Only the crash kind, count, version, uptime and exception class can go on the wire. */
class CrashReports internal constructor(private val store: GadgetStateStore) {
    private val file = File(store.dir, "error_report.json")
    private val sending = Mutex()
    private var boot: String? = null
    private var run: String? = null
    @Volatile private var lastSentId: String? = null

    private fun record(state: JSONObject, reason: String, error: Exception? = null, uptime: Long? = null) {
        val count = state.optInt("count", 0) + 1
        val report = JSONObject().put("schema_version", 1).put("kind", "crash")
            .put("reason", reason).put("consecutive_count", count)
            .put("version", state.optString("version", MuseApi.APP_VERSION))
        if (error != null) {
            report.put("fault", JSONObject().put("cause", error.javaClass.simpleName.take(64)))
            report.put("uptime_seconds", uptime)
        }
        state.remove("run")
        state.remove("boot")
        state.put("count", count).put("pending", report).put("id", UUID.randomUUID().toString())
    }

    fun recordCrash() = synchronized(store.lock) {
        if (store.loadPairing() == null) return@synchronized
        val state = store.readJson(file) ?: JSONObject()
        record(state, "unhandled_exception")
        store.writeAtomic(file, state.toString())
    }

    fun recordNormalExit() = synchronized(store.lock) {
        val state = store.readJson(file) ?: return@synchronized
        state.remove("run")
        state.remove("boot")
        store.writeAtomic(file, state.put("count", 0).toString())
    }

    /** Called again when a running service discovers a new pairing. */
    internal fun beginOwner() = synchronized(store.lock) {
        val id = run ?: return@synchronized
        if (store.loadPairing() == null) return@synchronized
        val state = store.readJson(file) ?: JSONObject()
        if (state.opt("run") == id) return@synchronized
        if (state.has("run") && boot != null && state.opt("boot") == boot) {
            record(state, "unclean_exit")
        } else if (state.has("run")) {
            state.put("count", 0)
        }
        state.put("run", id).put("boot", boot).put("version", MuseApi.APP_VERSION)
        store.writeAtomic(file, state.toString())
    }

    /** Wrap one service lifetime. Pass Android's boot count if boot_id cannot be read. */
    suspend fun <T> trackService(
        bootId: String? = runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }.getOrNull(),
        block: suspend () -> T,
    ): T = RandomAccessFile(File(store.dir, ".report.lock"), "rw").use { lock ->
        // An unfinished marker belongs to a dead process only if no service still holds this file.
        val lease = lock.channel.tryLock() ?: error("Service reporting already active")
        lease.use {
            run = UUID.randomUUID().toString()
            boot = bootId?.takeIf { it.isNotBlank() }
            val start = System.nanoTime()
            runCatching { beginOwner() }
            var fault: Exception? = null
            try {
                block()
            } catch (e: Exception) {
                if (e !is CancellationException) fault = e
                throw e
            } finally {
                synchronized(store.lock) {
                    runCatching {
                        val state = store.readJson(file)
                        if (state != null && state.opt("run") == run) {
                            if (fault == null) recordNormalExit() else {
                                record(state, "unhandled_exception", fault, (System.nanoTime() - start) / 1_000_000_000)
                                store.writeAtomic(file, state.toString())
                            }
                        }
                    }
                    run = null
                    boot = null
                }
            }
        }
    }

    internal fun clear() {
        lastSentId = null
        file.delete()
    }

    internal suspend fun sendPending(send: suspend (JSONObject) -> Unit): Unit = sending.withLock {
        val state = synchronized(store.lock) { store.readJson(file) } ?: return@withLock
        val id = state.optString("id")
        if (id.isNotEmpty() && id == lastSentId) return@withLock
        val report = state.optJSONObject("pending") ?: return@withLock
        send(JSONObject().put("method", "link.error_report").put("report", report))
        if (id.isNotEmpty()) lastSentId = id
        synchronized(store.lock) {
            runCatching {
                val current = store.readJson(file)
                if (current != null && current.optString("id") == id) {
                    current.remove("pending")
                    store.writeAtomic(file, current.toString())
                }
            }
            Unit
        }
    }
}
