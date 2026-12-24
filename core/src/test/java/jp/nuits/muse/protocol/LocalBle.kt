package jp.nuits.muse.protocol

import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal fun provision(pairing: PairingSession, request: JSONObject): JSONObject {
    val mode = ProvisioningMode.valueOf(request.getString("mode"))
    val completed = CompletableFuture<Unit>()
    val messages = mutableListOf<JSONObject>()
    var connects = 0
    var checks = 0
    var saved = false
    var tokenOnly = false
    val transport = object : BleSetupTransport {
        override fun mtu() = 23
        override fun sendPackets(packets: List<ByteArray>) {
            val assembler = BleFraming.ChunkAssembler()
            val bytes = packets.mapNotNull { assembler.feed(it) }.single()
            messages.add(JSONObject(bytes.decodeToString()))
        }
        override fun disconnect(delayMs: Long) { completed.completeExceptionally(IllegalStateException()) }
    }
    val network = object : BleSetupNetwork {
        override fun isOnlineNow(): Boolean { checks++; return true }
        override fun cachedOnline() = false
        override fun currentSsid(): String? = null
    }
    val controller = BleSetupController(pairing, GadgetIdentity("02:00:00:aa:bb:cc"), "0.1.0", transport, network,
        mode = mode,
        wifiSetup = if (mode != ProvisioningMode.CONFIGURE_WIFI) null else WifiSetup { ssid, password, auth ->
            connects++
            ssid == "test network" && password == "synthetic" && auth == "psk"
        },
        provision = { data, commit ->
            tokenOnly = data.tokenOnly
            saved = commit { data.accessToken == "synthetic-access" && data.refreshToken == "synthetic-refresh" }
        },
        onComplete = { completed.complete(Unit) })
    try {
        for (msg in listOf(JSONObject().put("action", "get_device_info"), request.getJSONObject("envelope"))) {
            BleFraming.encodeChunks(msg.toString().toByteArray()).forEach(controller::onWrite)
        }
        completed.get(5, TimeUnit.SECONDS)
        return JSONObject().put("connects", connects).put("checks", checks).put("saved", saved)
            .put("tokenOnly", tokenOnly).put("wifi", messages.first().optString("wifi", ""))
            .put("statuses", org.json.JSONArray(messages.drop(1)))
    } finally {
        controller.close()
    }
}
