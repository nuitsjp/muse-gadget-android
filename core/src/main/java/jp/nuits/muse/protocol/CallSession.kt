package jp.nuits.muse.protocol

import kotlinx.coroutines.*
import java.io.IOException

/** Voice and video use a dedicated unregistered connection, independent of a device's control link. */
suspend fun <T> GadgetStateStore.withCallSession(
    vmId: String,
    appId: String = "hatch-web",
    action: suspend (LinkSession) -> T,
): T = withContext(Dispatchers.IO) {
    val pairing = loadPairing() ?: throw IOException("No current device pairing")
    val application = validateAppId(appId)
    val (entries, status) = withTimeout(15_000) {
        runInterruptible { MuseApi.fetchVmsWithStatus(pairing.accessToken, ServerHosts.apiRoot(pairing.apiUrlV2)) }
    }
    if (status != 200) throw IOException("VM lookup failed")
    val vm = MuseApi.requireVm(entries, vmId)
    val link = LinkSession(
        ServerHosts.noiseHost(pairing.noiseHost), vmId, vm.vmAuthToken,
        DeviceDescription(pairing.nodeId, "Muse voice", MuseApi.APP_VERSION, guide = "Voice"),
        registerDevice = false, appId = application,
        ownerGuard = { pairingMatchesOwner(pairing.pairingId) },
    )
    val stop = CompletableDeferred<Unit>()
    val connection = launch { link.run(stop) }
    try {
        link.waitTransportReady(35_000)
        if (!link.isReadyAndOpen) throw IOException("Pairing changed while connecting")
        action(link)
    } finally {
        stop.complete(Unit)
        connection.cancelAndJoin()
    }
}

fun validateAppId(value: String): String {
    if (value == "hatch-web") return value
    val number = value.takeIf { it.length in 1..19 && it.all { c -> c in '0'..'9' } }?.toLongOrNull()
    require(number != null && number > 0) { "App ID must be a positive int64 or hatch-web" }
    return number.toString()
}
