package jp.nuits.muse.protocol

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.round

/** Public device.health fields only. Android and SELinux may make individual metrics unavailable. */
fun deviceHealth(): JSONObject {
    val report = JSONObject().put("version", MuseApi.APP_VERSION)
    runCatching { report.put("hostname", Os.uname().nodename.takeIf { it.isNotBlank() }) }
    runCatching { report.put("model", Build.MODEL?.takeIf { it.isNotBlank() }) }
    runCatching { report.put("uptime_s", SystemClock.elapsedRealtime() / 1000) }
    runCatching {
        val loads = File("/proc/loadavg").bufferedReader().use { it.readLine() }.split(' ').take(3)
        if (loads.size == 3) report.put("load", JSONArray(loads.map { round(it.toDouble() * 100) / 100 }))
    }
    runCatching {
        val memory = File("/proc/meminfo").useLines { lines ->
            lines.filter { it.startsWith("MemTotal:") || it.startsWith("MemAvailable:") }
                .associate { it.substringBefore(':') to it.substringAfter(':').trim().substringBefore(' ').toLong() / 1024 }
        }
        report.put("memory_mb", JSONObject().put("total", memory.getValue("MemTotal"))
            .put("available", memory.getValue("MemAvailable")))
    }
    runCatching {
        val data = StatFs(Environment.getDataDirectory().path)
        if (data.totalBytes > 0) report.put("disk_gb", JSONObject()
            .put("total", round(data.totalBytes / 1e8) / 10)
            .put("free", round(data.availableBytes / 1e8) / 10))
    }
    runCatching {
        val milli = File("/sys/class/thermal/thermal_zone0/temp").readText().trim().toInt()
        report.put("temperature_c", milli / 1000.0)
    }
    return report
}

enum class CheckStatus { OK, WARN, FAIL }

data class DeviceCheck(val name: String, val status: CheckStatus, val detail: String)

/** Only local checks. No pairing, permission dialog, account request or device ID in the results. */
fun GadgetStateStore.checkCredentials(): List<DeviceCheck> {
    val st = pairingState()
    val current = if (st.state == SavedPairingState.VALID) st.pairing else null
    val pairing = when {
        current != null -> DeviceCheck("Pairing", CheckStatus.OK, "Stored device tokens have the required structure")
        st.state == SavedPairingState.REJECTED -> DeviceCheck("Pairing", CheckStatus.FAIL, "The Muse removed this device. Pair again")
        st.state == SavedPairingState.UNCLEAR -> DeviceCheck("Pairing", CheckStatus.FAIL, "Cannot read saved pairing or removal mark")
        heldPairing() != null -> DeviceCheck("Pairing", CheckStatus.FAIL, "Interrupted rotation was refused. Pair again")
        else -> DeviceCheck("Pairing", CheckStatus.FAIL, "No valid saved pairing")
    }
    val token = runCatching { loadSdkToken() }.getOrNull()
    val sdk = when {
        token == null -> DeviceCheck("SDK token", CheckStatus.FAIL, "No valid SDK token")
        current != null && current.sdkTokenHint != GadgetStateStore.sdkTokenHint(token) ->
            DeviceCheck("SDK token", CheckStatus.WARN, "The token changed. Pair again to apply it")
        else -> DeviceCheck("SDK token", CheckStatus.OK, "Token format checked locally")
    }
    return listOf(pairing, sdk)
}

/** Tests the API route without sending credentials. Call only on an explicit diagnostic request. */
suspend fun GadgetStateStore.diagnose(context: Context): List<DeviceCheck> = withContext(Dispatchers.IO) {
    val trust = runCatching { MuseTrustManager().acceptedIssuers.isNotEmpty() }.getOrDefault(false)
    val route = ApiReachability.probe()
    val ble = if (Build.VERSION.SDK_INT >= 31 &&
        (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED)) {
        DeviceCheck("Bluetooth", CheckStatus.WARN, "Connect or advertise permission missing")
    } else {
        val available = runCatching {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            adapter != null && adapter.isEnabled && adapter.bluetoothLeAdvertiser != null
        }.getOrDefault(false)
        if (available) DeviceCheck("Bluetooth", CheckStatus.OK, "BLE advertiser available")
        else DeviceCheck("Bluetooth", CheckStatus.FAIL, "BLE advertiser unavailable")
    }
    checkCredentials() + listOf(ble,
        if (trust) DeviceCheck("Trust store", CheckStatus.OK, "System roots available")
        else DeviceCheck("Trust store", CheckStatus.FAIL, "No usable system roots"),
        if (route == ApiReachability.Result.ONLINE) DeviceCheck("Network", CheckStatus.OK, "API route available")
        else DeviceCheck("Network", CheckStatus.FAIL, route.detail),
    )
}
