package jp.nuits.muse.protocol

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class CrashReportsTest {
    @get:Rule val temp = TemporaryFolder()
    private val pairing = SavedPairing("access", "refresh", "device", "user", "", "", "", 0, "", "gadget-123456")

    @Test fun crashIsRedactedAndClearsOnlyAfterSuccessfulSend() = runBlocking {
        val dir = temp.newFolder()
        val store = GadgetStateStore(dir)
        store.saveNewPairing(pairing)
        try {
            store.crashReports.trackService { error("private detail") }
        } catch (_: IllegalStateException) {}
        assertFalse(dir.resolve("error_report.json").readText().contains("private detail"))
        val reports = GadgetStateStore(dir).crashReports
        try {
            reports.sendPending { throw IOException() }
        } catch (_: IOException) {}
        reports.recordCrash()
        var calls = 0
        reports.sendPending {
            calls++
            assertEquals("link.error_report", it.getString("method"))
            assertEquals(2, it.getJSONObject("report").getInt("consecutive_count"))
            assertTrue(it.toString().toByteArray().size < 512)
            reports.recordCrash()
        }
        reports.sendPending { calls++; assertEquals(3, it.getJSONObject("report").getInt("consecutive_count")) }
        reports.sendPending { fail() }
        assertEquals(2, calls)
        reports.recordNormalExit()
        reports.recordCrash()
        reports.sendPending { assertEquals(1, it.getJSONObject("report").getInt("consecutive_count")) }
    }

    @Test fun unpairAndReplacementClearPendingCrash() = runBlocking {
        val store = GadgetStateStore(temp.newFolder())
        store.saveNewPairing(pairing)
        store.crashReports.recordCrash()
        store.saveNewPairing(pairing)
        store.crashReports.sendPending { fail() }
        store.crashReports.recordCrash()
        store.unpair()
        store.crashReports.sendPending { fail() }
    }

    @Test fun previousServiceNeedsSameBootBeforeReportingUncleanExit() = runBlocking {
        for (boot in listOf("old", "current", null)) {
            val store = GadgetStateStore(temp.newFolder())
            store.saveNewPairing(pairing)
            store.dir.resolve("error_report.json").writeText(
                """{"run":"interrupted","boot":"current","count":1,"version":"0.1"}"""
            )
            var sent = 0
            store.crashReports.trackService(boot) {
                store.crashReports.sendPending {
                    val report = it.getJSONObject("report")
                    assertEquals("unclean_exit", report.getString("reason"))
                    assertEquals(2, report.getInt("consecutive_count"))
                    assertEquals("0.1", report.getString("version"))
                    assertFalse(report.has("boot"))
                    sent++
                }
            }
            assertEquals(if (boot == "current") 1 else 0, sent)
            store.crashReports.trackService(boot) { store.crashReports.sendPending { fail() } }
        }
    }

    @Test fun ownerChangeDuringRunDoesNotReportOldFaultOnNewPairing() = runBlocking {
        val store = GadgetStateStore(temp.newFolder())
        store.saveNewPairing(pairing)
        val reports = store.crashReports
        runCatching {
            reports.trackService("boot") {
                store.saveNewPairing(pairing.copy(pairingId = "new"))
                error("private")
            }
        }
        reports.sendPending { fail() }
        runCatching { reports.trackService("boot") { throw kotlinx.coroutines.CancellationException() } }
        reports.trackService("boot") { reports.sendPending { fail() } }
    }
}
