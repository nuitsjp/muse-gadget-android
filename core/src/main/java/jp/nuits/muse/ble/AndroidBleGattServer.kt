package jp.nuits.muse.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import jp.nuits.muse.protocol.WifiSetup
import jp.nuits.muse.protocol.BleFraming
import jp.nuits.muse.protocol.BleProvisionCredentials
import jp.nuits.muse.protocol.BleSetupController
import jp.nuits.muse.protocol.BleSetupNetwork
import jp.nuits.muse.protocol.BleSetupTransport
import jp.nuits.muse.protocol.GadgetIdentity
import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.MuseApi
import jp.nuits.muse.protocol.PairingSession
import jp.nuits.muse.protocol.ProvisionFailedException
import jp.nuits.muse.protocol.SavedPairing
import jp.nuits.muse.protocol.ServerHosts
import jp.nuits.muse.protocol.ApiReachability
import jp.nuits.muse.protocol.ProvisioningMode
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class AndroidSetupNetwork(private val context: Context) : BleSetupNetwork {
    @Volatile
    private var onlineCached = false
    private val running = AtomicBoolean(false)
    private var probeThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        probeThread = Thread({
            onlineCached = checkTcpReachable()
            while (running.get()) {
                try {
                    Thread.sleep(10_000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get()) break
                onlineCached = checkTcpReachable()
            }
        }, "setup-net-probe").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        probeThread?.interrupt()
    }

    override fun isOnlineNow(): Boolean {
        val ok = checkTcpReachable()
        onlineCached = ok
        return ok
    }

    override fun cachedOnline(): Boolean = onlineCached

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    override fun currentSsid(): String? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val raw = wm?.connectionInfo?.ssid ?: return null
            val cleaned = raw.removeSurrounding("\"")
            if (cleaned.isBlank() || cleaned == "<unknown ssid>") null else cleaned
        } catch (_: Exception) {
            null
        }
    }

    @Volatile private var failure: String? = null

    override fun failureDetail(): String? = failure

    private fun checkTcpReachable(): Boolean {
        val result = ApiReachability.probe()
        val online = result == ApiReachability.Result.ONLINE
        failure = when {
            online -> null
            runCatching { context.getSystemService(ConnectivityManager::class.java)?.activeNetwork == null }
                .getOrDefault(false) -> "ネットワーク未接続です。Wi-Fi の接続を確認してください"
            else -> result.detail
        }
        return online
    }
}

@SuppressLint("MissingPermission")
class AndroidBlePairingServer(
    private val context: Context,
    private val store: GadgetStateStore,
    private val version: String = MuseApi.APP_VERSION,
    private val wifiSetup: WifiSetup? = null,
    private val mode: ProvisioningMode = ProvisioningMode.CURRENT_CONNECTION,
    private val onStatusUpdate: (String) -> Unit,
    private val onProvisionCommitted: () -> Unit = {},
    private val onPairedSuccess: (SavedPairing) -> Unit,
    private val onClosed: (String) -> Unit,
) : BleSetupTransport {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = btManager.adapter
    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null
    private var txCharacteristic: BluetoothGattCharacteristic? = null
    private var savedAdapterName: PairingName? = null

    @Volatile
    private var activeDevice: BluetoothDevice? = null

    @Volatile
    private var negotiatedMtu: Int = BleFraming.DEFAULT_ATT_MTU

    @Volatile
    private var notifying: Boolean = false

    @Volatile
    private var lastTxValue: ByteArray = ByteArray(0)

    private val stopped = AtomicBoolean(false)
    private val setupNet = AndroidSetupNetwork(context)
    private var controller: BleSetupController? = null
    @Volatile
    private var committedOwnerKey: String = ""

    private val timeoutRunnable = Runnable {
        stop("ペアリング受付時間が終了しました")
    }

    private val completeRunnable = Runnable {
        dispatchDelayedBleCompletion(
            alreadyStopped = stopped.get(),
            expectedOwnerKey = committedOwnerKey,
            store = store,
            stopServer = ::stop,
            onPairedSuccess = onPairedSuccess,
        )
    }

    override fun mtu(): Int = negotiatedMtu

    override fun sendPackets(packets: List<ByteArray>) {
        val srv = gattServer ?: return
        val dev = activeDevice ?: return
        val ch = txCharacteristic ?: return
        for ((idx, pkt) in packets.withIndex()) {
            if (idx > 0) {
                try {
                    Thread.sleep(BleFraming.CHUNK_STAGGER_MS)
                } catch (_: InterruptedException) {
                    return
                }
            }
            lastTxValue = pkt
            if (notifying) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        srv.notifyCharacteristicChanged(dev, ch, false, pkt)
                    } else {
                        @Suppress("DEPRECATION")
                        ch.value = pkt
                        @Suppress("DEPRECATION")
                        srv.notifyCharacteristicChanged(dev, ch, false)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun disconnect(delayMs: Long) {
        val dev = activeDevice ?: return
        mainHandler.postDelayed({
            if (dev == activeDevice) {
                try {
                    gattServer?.cancelConnection(dev)
                } catch (_: Exception) {
                }
            }
        }, delayMs)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            onStatusUpdate("BLEペアリング待機中（スマホの Muse アプリから追加してください）")
        }

        override fun onStartFailure(errorCode: Int) {
            stop("BLEアドバタイズ開始失敗 (error=$errorCode)")
        }
    }

    /** Replacing a pairing requires explicit consent. The previous pairing stays active until commit. */
    fun start(timeoutSeconds: Int = 600, force: Boolean = false): GadgetIdentity {
        require(timeoutSeconds > 0)
        check(!stopped.get() && controller == null) { "Create a new server for each pairing attempt" }
        return try {
            startServer(timeoutSeconds, force)
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    private fun startServer(timeoutSeconds: Int, force: Boolean): GadgetIdentity {
        val (identity, sdkToken, expectedId) = store.preparePairing(force)
        val bt = adapter ?: throw IllegalStateException("Bluetoothアダプターが見つかりません")
        check(bt.isEnabled) { "Bluetooth must be enabled before pairing" }
        val adv = bt.bluetoothLeAdvertiser
            ?: throw IllegalStateException("この端末ではBLE Peripheralアドバタイズが利用できません")
        advertiser = adv

        savedAdapterName = PairingName.change(bt.name, identity.bleName, bt::setName)

        setupNet.start()

        val pairingSession = PairingSession(
            nodeId = identity.setupNodeId,
            deviceId = identity.deviceId,
            mac = identity.mac,
            firmwareVersion = version,
            sdkToken = sdkToken,
        )

        val ctrl = BleSetupController(
            pairing = pairingSession,
            identity = identity,
            version = version,
            transport = this,
            network = setupNet,
            wifiSetup = wifiSetup,
            mode = mode,
            onStatusLog = onStatusUpdate,
            provision = { creds, commit -> verifyAndSaveProvision(creds, commit, identity.setupNodeId, sdkToken, expectedId) },
            onComplete = {
                if (!stopped.get()) {
                    mainHandler.postDelayed(completeRunnable, 1500L)
                }
            },
        )
        controller = ctrl

        val gattCallback = object : BluetoothGattServerCallback() {
            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                mainHandler.post {
                    if (stopped.get()) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        stop("GATTサービスを登録できませんでした")
                        return@post
                    }
                    try {
                        startAdvertising(adv, bt.name == identity.bleName)
                    } catch (_: Exception) {
                        stop("BLEアドバタイズを開始できませんでした")
                    }
                }
            }

            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (activeDevice != null && activeDevice != device) {
                        gattServer?.cancelConnection(device)
                        return
                    }
                    activeDevice = device
                    negotiatedMtu = BleFraming.DEFAULT_ATT_MTU
                    onStatusUpdate("スマホがBLE接続しました。認証を開始しています...")
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (activeDevice?.address == device.address) {
                        activeDevice = null
                        lastTxValue = ByteArray(0)
                        notifying = false
                        negotiatedMtu = BleFraming.DEFAULT_ATT_MTU
                        ctrl.onDisconnect()
                    }
                }
            }

            override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
                if (device == activeDevice) negotiatedMtu = mtu
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic,
            ) {
                if (device != activeDevice) return
                val v = lastTxValue
                val slice = if (offset < v.size) v.copyOfRange(offset, v.size) else ByteArray(0)
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                if (device != activeDevice) return
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
                if (characteristic.uuid == UUID.fromString(BleSetupController.RX_UUID) && value != null) {
                    ctrl.onWrite(value)
                }
            }

            override fun onDescriptorReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                descriptor: BluetoothGattDescriptor,
            ) {
                if (device != activeDevice) return
                val bytes = if (notifying) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, bytes)
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                if (device != activeDevice) return
                if (descriptor.uuid == UUID.fromString(BleSetupController.CCCD_UUID)) {
                    notifying = value != null && value.isNotEmpty() && value[0].toInt() != 0
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
        }

        val srv = btManager.openGattServer(context, gattCallback)
            ?: throw IllegalStateException("GATTサーバーの起動に失敗しました")
        gattServer = srv

        val service = BluetoothGattService(
            UUID.fromString(BleSetupController.SERVICE_UUID),
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        val rxChar = BluetoothGattCharacteristic(
            UUID.fromString(BleSetupController.RX_UUID),
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val txChar = BluetoothGattCharacteristic(
            UUID.fromString(BleSetupController.TX_UUID),
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        val cccd = BluetoothGattDescriptor(
            UUID.fromString(BleSetupController.CCCD_UUID),
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
        )
        txChar.addDescriptor(cccd)
        service.addCharacteristic(rxChar)
        service.addCharacteristic(txChar)
        txCharacteristic = txChar
        check(srv.addService(service)) { "GATTサービスを登録できませんでした" }
        mainHandler.postDelayed(timeoutRunnable, timeoutSeconds * 1000L)
        return identity
    }

    private fun startAdvertising(adv: BluetoothLeAdvertiser, includeName: Boolean) {
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()

        // Never broadcast the user's own name or let a long local name overflow a legacy packet.
        if (!includeName) onStatusUpdate("Bluetooth の端末名を含めずにペアリングを開始します")
        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(includeName)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(BleSetupController.PAIRED_FLAG_COMPANY_ID, byteArrayOf(0x00))
            .build()

        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid.fromString(BleSetupController.SERVICE_UUID))
            .build()

        adv.startAdvertising(settings, advData, scanResp, advertiseCallback)
    }

    private fun verifyAndSaveProvision(
        creds: BleProvisionCredentials,
        commit: ((() -> Boolean) -> Boolean),
        setupNodeId: String,
        sdkToken: String?,
        expectedId: String?,
    ) {
        val apiUrl = creds.apiUrl.takeIf { it.startsWith("https://") } ?: ""
        val apiUrlV2 = creds.apiUrlV2.takeIf { it.startsWith("https://") } ?: ""
        if (!creds.tokenOnly) {
            var failure: Exception? = null
            val (vms, status) = MuseApi.fetchVmsWithStatus(creds.accessToken, ServerHosts.apiRoot(apiUrlV2)) {
                failure = it
            }
            if (vms.isEmpty()) throw ProvisionFailedException("auth_failed", vmFailureDetail(status, failure))
        }
        val record = SavedPairing(
            accessToken = creds.accessToken,
            refreshToken = creds.refreshToken,
            tokenType = "device",
            username = creds.username,
            apiUrl = apiUrl,
            apiUrlV2 = apiUrlV2,
            noiseHost = creds.noiseHost,
            accessTokenSavedAt = System.currentTimeMillis() / 1000L,
            sdkTokenHint = GadgetStateStore.sdkTokenHint(sdkToken),
            nodeId = setupNodeId,
            preferredVmId = creds.preferredVmId,
            vmVerifiedAtSetup = !creds.tokenOnly,
        )
        val saved = commit {
            val current = try {
                store.commitPairing(expectedId, record)
            } catch (_: Exception) {
                throw ProvisionFailedException("error_storage", "登録情報を保存できませんでした")
            }
            if (!current) throw ProvisionFailedException("error_storage", "受付中に登録が変わったため設定を中止しました")
            committedOwnerKey = record.pairingId
            true
        }
        if (!saved) throw ProvisionFailedException("error_storage", "ペアリングの有効期限が切れました")
        onProvisionCommitted()
    }

    fun stop(reason: String = "") {
        if (!stopped.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(timeoutRunnable)
        mainHandler.removeCallbacks(completeRunnable)
        setupNet.stop()
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {
        }
        try {
            gattServer?.clearServices()
            gattServer?.close()
        } catch (_: Exception) {
        }
        controller?.close()
        savedAdapterName?.let { saved ->
            val restore = RestoreAdapterName(context.applicationContext, checkNotNull(adapter), saved)
            if (Looper.myLooper() == mainHandler.looper) restore.start() else mainHandler.post(restore::start)
        }
        onClosed(reason)
    }
}

internal fun dispatchDelayedBleCompletion(
    alreadyStopped: Boolean,
    expectedOwnerKey: String,
    store: GadgetStateStore,
    stopServer: (String) -> Unit,
    onPairedSuccess: (SavedPairing) -> Unit,
) {
    if (alreadyStopped) return
    val saved = if (expectedOwnerKey.isNotEmpty()) {
        store.loadPairing()?.takeIf { it.pairingId == expectedOwnerKey }
    } else {
        null
    }
    if (saved != null) {
        stopServer("ペアリングが完了しました")
        onPairedSuccess(saved)
    } else {
        stopServer("")
    }
}

internal fun vmFailureDetail(status: Int?, failure: Exception?): String = when {
    failure is javax.net.ssl.SSLException -> "VM 取得時に TLS 接続に失敗しました"
    failure is java.net.UnknownHostException -> "VM 取得先の名前解決に失敗しました"
    failure is java.io.InterruptedIOException -> "VM 取得がタイムアウトしました"
    failure is java.net.ConnectException -> "VM 取得先への TCP 接続に失敗しました"
    status == 401 || status == 403 -> "認証またはアクセスが拒否されました（HTTP $status）"
    status == 429 -> "要求が多すぎます。時間を置いて再試行してください（HTTP 429）"
    status == null -> "VM 一覧を受信できないか、応答を読み取れませんでした"
    status in 200..299 -> "利用できる VM が見つかりませんでした"
    else -> "VM 一覧を取得できませんでした（HTTP $status）"
}
