package jp.nuits.muse.protocol

import org.junit.Assert.*
import org.junit.Test

class CallSessionTest {
    private fun vm(id: String, url: String = "https://alpha.test") = MuseVmEntry(url, "token", "", id, true)

    @Test fun callsRequireOneExactMatchEvenWhenVmHasOnlyUrl() {
        val entry = vm("")
        assertSame(entry, MuseApi.requireVm(listOf(vm("b"), entry), "alpha"))
        assertThrows(IllegalArgumentException::class.java) { MuseApi.requireVm(listOf(vm("alpha"), entry), "alpha") }
        assertThrows(IllegalArgumentException::class.java) { MuseApi.requireVm(listOf(entry), "Alpha") }
        assertThrows(IllegalArgumentException::class.java) { MuseApi.requireVm(listOf(vm("", "invalid")), "") }
    }

    @Test fun appIdentityIsCanonicalForEveryConnection() {
        val device = DeviceDescription("node", "test", "1", guide = "guide")
        fun url(app: String?) = LinkSession("server", "test", "token", device, appId = app).buildNoiseUrl()
        assertEquals("wss://server/v1/noise?vm_id=test", url(null))
        assertTrue(url("hatch-web").endsWith("&app_id=hatch-web"))
        assertTrue(url("00012").endsWith("&app_id=12"))
        assertTrue(url(Long.MAX_VALUE.toString()).endsWith("&app_id=9223372036854775807"))
        for (bad in listOf("0", "0000", "01 ", "+1", "-1", "１２", "", "hatch", "9223372036854775808",
            "00000000000000000001")) assertThrows(IllegalArgumentException::class.java) { url(bad) }
    }
}
