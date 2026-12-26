package jp.nuits.muse.protocol

import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CommandsTest {
    private val device = DeviceDescription("gadget-123456", "Desk", "1", guide = "guide",
        capabilities = JSONObject().put("audio", true))
    private fun cmd(name: String, ms: Long = 30_000) = Command(name, "test", timeoutMs = ms) { it }

    @Test fun observesReceiptValidationAndExecutionWithoutArgumentsOrUnknownNames() = runBlocking {
        val events = mutableListOf<String>()
        val cmd = Command("chat.switch", "switch", required = mapOf("name" to Parameter(JsonType.STRING, "name"))) {
            if (it.getString("name") == "denied") throw CommandFailure("unknown_chat", "private")
            it
        }
        val dispatcher = CommandDispatcher(device, listOf(cmd), "id", onCommandEvent = { name, event ->
            events += "$name $event"
            if (event == "started") error("observer failure")
        })
        suspend fun invoke(name: String, params: Any) = dispatcher.dispatch("secret", name, params) { true }!!
        assertFalse(invoke("private.name", "raw").getBoolean("ok"))
        assertFalse(invoke("chat.switch", JSONObject()).getBoolean("ok"))
        assertFalse(invoke("chat.switch", JSONObject().put("name", "denied")).getBoolean("ok"))
        assertTrue(invoke("chat.switch", JSONObject().put("name", "private")).getBoolean("ok"))
        assertNull(dispatcher.dispatch("", "chat.switch", JSONObject()) { true })
        assertEquals(listOf(
            "unknown received", "unknown invalid_params",
            "chat.switch received", "chat.switch invalid_params",
            "chat.switch received", "chat.switch started", "chat.switch unknown_chat",
            "chat.switch received", "chat.switch started", "chat.switch ok",
            "chat.switch received", "chat.switch dropped",
        ), events)
    }

    @Test fun registrationBudgetMatchesEncodedUtf8Exactly() {
        fun registration(extra: Int): CommandDispatcher {
            val first = Command("chat.one", "日本語\n\"🎧") { it }
            val second = Command("chat.two", "a" + "b".repeat(extra)) { it }
            return CommandDispatcher(device, listOf(first, second), "id")
        }
        val free = MAX_CONTROL_BYTES - ControlFraming.encodeMessage(registration(0).registration).size
        val exact = registration(free)
        assertTrue(exact.omitted.isEmpty())
        assertEquals(MAX_CONTROL_BYTES, ControlFraming.encodeMessage(exact.registration).size)
        assertEquals(setOf("chat.two"), registration(free + 1).omitted)
    }

    @Test fun rejectsInvalidContracts() {
        for (name in listOf("system.run", "file.read", "device.guide", "link.result", "x", "a..b",
            "a.b-", "a.B", "1.a", "a." + "a".repeat(63))) {
            assertThrows(IllegalArgumentException::class.java) { cmd(name) }
        }
        cmd("a." + "b".repeat(62), 600_000)
        cmd("a1.b_c.d", 1)
        for (ms in listOf(0L, 600_001L)) assertThrows(IllegalArgumentException::class.java) { cmd("a.b", ms) }
        assertThrows(IllegalArgumentException::class.java) {
            CommandDispatcher(device, listOf(cmd("a.b"), cmd("a.b")), "id")
        }
    }

    @Test fun registrationBudgetControlsExecutionAndIncludesGrace() = runBlocking {
        val oversized = Command("big.read", "あ".repeat(90_000)) { error("must not run") }
        val dispatcher = CommandDispatcher(device, listOf(oversized, cmd("a.b")), "id")
        assertEquals(setOf("big.read"), dispatcher.omitted)
        assertTrue(ControlFraming.encodeMessage(dispatcher.registration).size <= MAX_CONTROL_BYTES)
        val specs = dispatcher.registration.getJSONObject("params").getJSONObject("commands_v2")
        assertFalse(specs.has("big.read"))
        assertEquals(35_000, specs.getJSONObject("a.b").getInt("timeout_ms"))
        assertFalse(dispatcher.dispatch("i", "big.read", JSONObject()) { true }!!.getBoolean("ok"))
        val guide = dispatcher.dispatch("i", "device.guide", JSONObject()) { true }!!.getJSONObject("payload")
        assertTrue(guide.getJSONObject("capabilities").getBoolean("audio"))
        assertEquals("guide", guide.getString("guide"))
        assertNull(dispatcher.dispatch("i", "a.b", JSONObject()) { false })
    }

    @Test fun argumentsAreCheckedWithoutCoercionAndUndeclaredKeysAreRemoved() = runBlocking {
        val values = listOf("hi", 4L, 1.25, true, JSONObject(), JSONArray())
        val types = JsonType.entries
        for ((i, type) in types.withIndex()) {
            val param = mapOf("arg" to Parameter(type, "test"))
            val c = Command("test.use", "test", param, mapOf("opt" to Parameter(JsonType.STRING, "x"))) { it }
            for ((j, value) in values.withIndex()) {
                val r = c.execute(JSONObject().put("arg", value).put("extra", "x"))
                assertEquals(i == j || (type == JsonType.NUMBER && j == 1), r.getBoolean("ok"))
                if (r.getBoolean("ok")) assertFalse(r.getJSONObject("payload").has("extra"))
            }
            assertFalse(c.execute(JSONObject()).getBoolean("ok"))
            assertFalse(c.execute(JSONObject().put("arg", JSONObject.NULL)).getBoolean("ok"))
            assertFalse(c.execute(JSONObject().put("arg", values[i]).put("opt", false)).getBoolean("ok"))
        }
    }

    @Test fun explicitErrorsCarryOnlyTheirPublicDetailsAndRespectTheWireBudget() = runBlocking {
        val dispatcher = CommandDispatcher(device, listOf(
            Command("a.busy", "busy") {
                throw CommandFailure("busy", "wait", JSONObject().put("retry_ms", 750))
            },
            Command("a.large", "large") { throw CommandFailure("busy", "あ".repeat(34_000)) },
        ), "id")
        val response = dispatcher.dispatch("i", "a.busy", JSONObject()) { true }!!
        assertFalse(response.getBoolean("ok"))
        assertEquals("busy", response.getJSONObject("error").getString("code"))
        assertEquals("wait", response.getJSONObject("error").getString("message"))
        assertEquals(750, response.getJSONObject("payload").getInt("retry_ms"))
        val large = dispatcher.dispatch("i", "a.large", JSONObject()) { true }!!
        assertEquals("failed", large.getJSONObject("error").getString("code"))
        assertTrue(ControlFraming.encodeMessage(large).size <= 96 * 1024)
    }

    @Test fun cancelsTimeoutAndBoundsEncodedOutput() = runBlocking {
        var cancelled = false
        val dispatcher = CommandDispatcher(device, listOf(
            Command("a.sleep", "sleep", timeoutMs = 20) {
                try { awaitCancellation() } finally { cancelled = true }
            },
            Command("a.large", "large") { JSONObject().put("text", "あ".repeat(33000)) },
            Command("a.escape", "escape") { JSONObject().put("text", "\u0001".repeat(17000)) },
            Command("a.throw", "fail") { throw IllegalArgumentException("secret") },
        ), "id")
        for (name in listOf("a.sleep", "a.large", "a.escape", "a.throw")) {
            val r = dispatcher.dispatch("i", name, JSONObject()) { true }!!
            assertEquals("link.result", r.getString("method"))
            assertFalse(r.getBoolean("ok"))
            assertFalse(r.toString().contains("secret"))
            assertEquals(if (name == "a.sleep") "timeout" else "failed", r.getJSONObject("error").getString("code"))
        }
        assertTrue(cancelled)
        assertNull(dispatcher.dispatch("x".repeat(MAX_CONTROL_BYTES), "a.throw", JSONObject()) { true })
    }

    @Test fun deviceHealthWorksWithoutGuide() = runBlocking {
        val plain = device.copy(guide = null, capabilities = null)
        val dispatcher = CommandDispatcher(plain, emptyList(), "id")
        val specs = dispatcher.registration.getJSONObject("params").getJSONObject("commands_v2")
        assertEquals(setOf("device.health"), specs.keys().asSequence().toSet())
        val response = dispatcher.dispatch("id", "device.health", JSONObject()) { true }!!
        val payload = response.getJSONObject("payload")
        assertEquals(MuseApi.APP_VERSION, payload.getString("version"))
        assertTrue(payload.keys().asSequence().all { it in setOf("version", "hostname", "uptime_s", "load",
            "memory_mb", "disk_gb", "temperature_c", "model") })
        assertFalse(dispatcher.dispatch("id", "device.guide", JSONObject()) { true }!!.getBoolean("ok"))
        assertThrows(IllegalArgumentException::class.java) { cmd("device.health") }
        assertThrows(IllegalArgumentException::class.java) { plain.copy(guide = "あ".repeat(1366)) }
        assertThrows(IllegalArgumentException::class.java) { plain.copy(guide = "") }
        Unit
    }

    @Test fun reconnectCountsOldWorkAndDiscardsCancelledQueueAndResults() = runBlocking {
        val slots = CommandSlots()
        val release = CompletableDeferred<Unit>()
        var oldRuns = 0
        val first = CommandDispatcher(device, listOf(Command("job.run", "first") {
            oldRuns++
            withContext(NonCancellable) { release.await() }
            it
        }), "old", slots)
        val second = CommandDispatcher(device, listOf(cmd("job.run")), "new", slots)
        val jobs = List(6) { index ->
            async(start = CoroutineStart.UNDISPATCHED) {
                first.dispatch("$index", "job.run", JSONObject()) { true }
            }
        }
        assertEquals(4, oldRuns)
        jobs.forEach { it.cancel() }
        val next = async(start = CoroutineStart.UNDISPATCHED) {
            second.dispatch("new", "job.run", JSONObject()) { true }
        }
        yield()
        assertFalse(next.isCompleted)
        release.complete(Unit)
        jobs.joinAll()
        assertEquals(4, oldRuns)
        assertTrue(next.await()!!.getBoolean("ok"))
        val moved = CommandDispatcher(device, listOf(Command("job.move", "move") { it.put("done", true) }), "id")
        var remaining = 2
        assertNull(moved.dispatch("stale", "job.move", JSONObject()) { remaining-- > 0 })
    }
}
