package jp.nuits.muse.protocol

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.jce.ECNamedCurveTable
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock

object BleFraming {
    const val CHUNK_MAGIC: Byte = 0xFE.toByte()
    const val HEADER_BYTES = 3
    const val MAX_PACKET_BYTES = 160
    const val MAX_CHUNKS = 255
    const val MAX_MESSAGE_BYTES = 8192
    const val DEFAULT_ATT_MTU = 23
    const val CHUNK_STAGGER_MS = 50L

    fun encodeChunks(data: ByteArray, mtu: Int = DEFAULT_ATT_MTU): List<ByteArray> {
        val notifyMax = minOf(if (mtu > 3) mtu - 3 else 20, MAX_PACKET_BYTES)
        val usable = notifyMax - HEADER_BYTES
        require(usable > 0) { "Invalid BLE MTU: $mtu" }
        val fragments = mutableListOf<ByteArray>()
        if (data.isEmpty()) {
            fragments.add(ByteArray(0))
        } else {
            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + usable, data.size)
                fragments.add(data.copyOfRange(offset, end))
                offset = end
            }
        }
        require(fragments.size <= MAX_CHUNKS) {
            "Message needs ${fragments.size} chunks (max $MAX_CHUNKS)"
        }
        val total = fragments.size
        return fragments.mapIndexed { idx, frag ->
            ByteArray(HEADER_BYTES + frag.size).also { pkt ->
                pkt[0] = CHUNK_MAGIC
                pkt[1] = idx.toByte()
                pkt[2] = total.toByte()
                System.arraycopy(frag, 0, pkt, HEADER_BYTES, frag.size)
            }
        }
    }

    class ChunkAssembler(private val maxBytes: Int = MAX_MESSAGE_BYTES) {
        private val buf = ByteArrayOutputStream()
        private var total = 0
        private var next = 0

        fun reset() {
            buf.reset()
            total = 0
            next = 0
        }

        fun feed(packet: ByteArray): ByteArray? {
            if (packet.size < HEADER_BYTES || packet[0] != CHUNK_MAGIC) {
                return packet.copyOf()
            }
            val index = packet[1].toInt() and 0xFF
            val pktTotal = packet[2].toInt() and 0xFF
            val fragLen = packet.size - HEADER_BYTES
            if (pktTotal == 0) {
                reset()
                return null
            }
            if (index == 0 || pktTotal != total) {
                reset()
                total = pktTotal
            }
            if (index != next || index >= total) {
                reset()
                return null
            }
            if (buf.size() + fragLen > maxBytes) {
                reset()
                return null
            }
            buf.write(packet, HEADER_BYTES, fragLen)
            next = index + 1
            if (next < total) {
                return null
            }
            val complete = buf.toByteArray()
            reset()
            return complete
        }
    }
}

class PairingException(val status: String) : Exception(status)

object PairingV5 {
    const val PAIRING_VERSION = 5
    const val PAIRING_MODEL = "hatch_link"
    const val PAIRING_SUITE = "p256-hkdf-sha256-aes-gcm-v1"
    const val POLICY_BUTTON = "confirm_press"
    const val POLICY_APP = "confirm_app"
    const val AUTH_OFFICIAL = "fleet_ecdsa_p256_v1"
    const val AUTH_COMMUNITY = "none"
    const val BUTTON_CONFIRM_TIMEOUT_S = 60

    const val RECORD_LABEL = "hatch-link ble setup v1"
    private val SESSION_ID_LABEL = "hatch-link session id v1".toByteArray(Charsets.UTF_8)

    const val ERROR_INVALID_HELLO = "error_pairing_invalid_hello"
    const val ERROR_DECRYPT = "error_pairing_decrypt"

    const val DIRECTION_TO_DEVICE = 0
    const val DIRECTION_FROM_DEVICE = 1

    private const val P256_POINT_BYTES = 65
    internal const val NONCE_BYTES = 16
    private const val SESSION_ID_BYTES = 16
    private const val TAG_BYTES = 16
    private const val MAX_B64_CHARS = 4096
    internal const val MAX_CIPHERTEXT_B64_CHARS = 16384
    private val B64URL_RE = Regex("^[A-Za-z0-9_-]+$")
    private val DECIMAL_RE = Regex("^[0-9]+$")
    private val p256 = AlgorithmParameters.getInstance("EC").apply {
        init(ECGenParameterSpec("secp256r1"))
    }.getParameterSpec(ECParameterSpec::class.java)

    fun b64UrlEncode(data: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(data)

    fun b64UrlDecode(text: String?, maxChars: Int = MAX_B64_CHARS): ByteArray {
        if (text == null || text.isEmpty() || text.length > maxChars) {
            throw IllegalArgumentException("Invalid base64url length")
        }
        if (text.length % 4 == 1 || !B64URL_RE.matches(text)) {
            throw IllegalArgumentException("Invalid base64url")
        }
        return Base64.getUrlDecoder().decode(text)
    }

    fun parseCounter(text: String?): Long {
        if (text == null || !DECIMAL_RE.matches(text)) {
            throw IllegalArgumentException("Invalid counter")
        }
        val big = BigInteger(text)
        if (big < BigInteger.ZERO || big >= BigInteger.ONE.shiftLeft(64)) {
            throw IllegalArgumentException("Counter overflow")
        }
        return big.toLong() // unsigned 64-bit representation in Long bits
    }

    fun buildTranscript(
        community: Boolean,
        authEpoch: Int,
        policy: String,
        deviceId: String,
        nodeId: String,
        mac: String,
        firmwareVersion: String,
        mobilePub: String,
        devicePub: String,
        mobileNonce: String,
        deviceNonce: String,
    ): String {
        val button = policy == POLICY_BUTTON
        require(button || (community && policy == POLICY_APP)) {
            "Unsupported pairing policy: $policy"
        }
        require(if (community) authEpoch == 0 else authEpoch > 0) {
            "Invalid auth epoch: $authEpoch"
        }
        val fields = listOf(deviceId, nodeId, mac, firmwareVersion, mobilePub, devicePub, mobileNonce, deviceNonce)
        require(fields.all { it.isNotEmpty() }) { "Transcript fields must be non-empty" }
        return listOf(
            "hatch-link-pairing-v$PAIRING_VERSION",
            "version=$PAIRING_VERSION",
            "initiator_role=mobile",
            "responder_role=link",
            "device_id=$deviceId",
            "node_id=$nodeId",
            "mac=$mac",
            "model=$PAIRING_MODEL",
            "firmware_version=$firmwareVersion",
            "selected_cipher_suite=$PAIRING_SUITE",
            "pairing_auth=${if (community) AUTH_COMMUNITY else AUTH_OFFICIAL}",
            "pairing_auth_epoch=$authEpoch",
            "pairing_policy=$policy",
            "confirm_timeout_seconds=${if (button) BUTTON_CONFIRM_TIMEOUT_S else 0}",
            "mobile_pub=$mobilePub",
            "device_pub=$devicePub",
            "mobile_nonce=$mobileNonce",
            "device_nonce=$deviceNonce",
        ).joinToString("\n")
    }

    data class DerivedSessionKeys(
        val sessionSecret: ByteArray,
        val mobileTxKey: ByteArray,
        val mobileRxKey: ByteArray,
        val sessionId: ByteArray,
    )

    fun deriveSessionKeys(
        ecdhSecret: ByteArray,
        mobileNonce: ByteArray,
        deviceNonce: ByteArray,
        transcriptHash: ByteArray,
    ): DerivedSessionKeys {
        val sha = MessageDigest.getInstance("SHA-256")
        sha.update(mobileNonce)
        sha.update(deviceNonce)
        sha.update(transcriptHash)
        val salt = sha.digest()

        val hkdfExtractExpand = HKDFBytesGenerator(SHA256Digest())
        hkdfExtractExpand.init(HKDFParameters(ecdhSecret, salt, RECORD_LABEL.toByteArray(Charsets.UTF_8)))
        val sessionSecret = ByteArray(32)
        hkdfExtractExpand.generateBytes(sessionSecret, 0, 32)

        val mobileTx = hkdfExpandOnly(sessionSecret, "mobile->device".toByteArray(Charsets.UTF_8), 32)
        val mobileRx = hkdfExpandOnly(sessionSecret, "device->mobile".toByteArray(Charsets.UTF_8), 32)

        val sidSha = MessageDigest.getInstance("SHA-256")
        sidSha.update(SESSION_ID_LABEL)
        sidSha.update(transcriptHash)
        sidSha.update(ecdhSecret)
        val sessionId = sidSha.digest().copyOf(SESSION_ID_BYTES)
        return DerivedSessionKeys(sessionSecret, mobileTx, mobileRx, sessionId)
    }

    private fun hkdfExpandOnly(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val gen = HKDFBytesGenerator(SHA256Digest())
        gen.init(HKDFParameters.skipExtractParameters(prk, info))
        val out = ByteArray(length)
        gen.generateBytes(out, 0, length)
        return out
    }

    fun recordNonce(direction: Int, counter: Long): ByteArray {
        val buf = ByteBuffer.allocate(12)
        buf.put(direction.toByte())
        buf.put(0)
        buf.put(0)
        buf.put(0)
        buf.putLong(counter)
        return buf.array()
    }

    fun recordAad(sessionIdB64: String, direction: Int, counter: Long): ByteArray {
        val arrow = if (direction == DIRECTION_TO_DEVICE) "m2d" else "d2m"
        val unsignedStr = java.lang.Long.toUnsignedString(counter)
        return "$RECORD_LABEL|$sessionIdB64|$arrow|$unsignedStr".toByteArray(Charsets.UTF_8)
    }

    fun aesGcmEncrypt(key: ByteArray, nonce12: ByteArray, plaintext: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce12))
        cipher.updateAAD(aad)
        val sealed = cipher.doFinal(plaintext)
        val ct = sealed.copyOfRange(0, sealed.size - TAG_BYTES)
        val tag = sealed.copyOfRange(sealed.size - TAG_BYTES, sealed.size)
        return ct to tag
    }

    fun aesGcmDecrypt(key: ByteArray, nonce12: ByteArray, ciphertext: ByteArray, tag: ByteArray, aad: ByteArray): ByteArray {
        require(tag.size == TAG_BYTES) { "Invalid tag length" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce12))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext + tag)
    }

    fun generateP256KeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        return kpg.generateKeyPair()
    }

    fun keyPairFromScalar(scalar32: ByteArray): KeyPair {
        val spec = ECNamedCurveTable.getParameterSpec("secp256r1")
        val d = BigInteger(1, scalar32)
        val q = spec.g.multiply(d).normalize()
        val kf = KeyFactory.getInstance("EC")
        val priv = kf.generatePrivate(ECPrivateKeySpec(d, p256))
        val pub = decodeUncompressedP256PublicKey(q.getEncoded(false))
        return KeyPair(pub, priv)
    }

    fun encodeUncompressedP256PublicKey(pub: java.security.PublicKey): ByteArray {
        val ecPub = pub as ECPublicKey
        val x = toFixed32(ecPub.w.affineX)
        val y = toFixed32(ecPub.w.affineY)
        return byteArrayOf(0x04) + x + y
    }

    fun decodeUncompressedP256PublicKey(uncompressed65: ByteArray): java.security.PublicKey {
        if (uncompressed65.size != P256_POINT_BYTES || uncompressed65[0] != 0x04.toByte()) {
            throw IllegalArgumentException("Invalid uncompressed P-256 point")
        }
        val spec = ECNamedCurveTable.getParameterSpec("secp256r1")
        val point = spec.curve.decodePoint(uncompressed65)
        if (point.isInfinity || !point.isValid) {
            throw IllegalArgumentException("Invalid P-256 curve point")
        }
        val kf = KeyFactory.getInstance("EC")
        val coordinates = ECPoint(point.affineXCoord.toBigInteger(), point.affineYCoord.toBigInteger())
        return kf.generatePublic(ECPublicKeySpec(coordinates, p256))
    }

    fun computeP256Ecdh(privateKey: java.security.PrivateKey, peerUncompressed65: ByteArray): ByteArray {
        val peerPub = decodeUncompressedP256PublicKey(peerUncompressed65)
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(privateKey)
        ka.doPhase(peerPub, true)
        val secret = ka.generateSecret()
        return if (secret.size == 32) secret else toFixed32(BigInteger(1, secret))
    }

    private fun toFixed32(bi: BigInteger): ByteArray {
        val raw = bi.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }
}

enum class PairingState {
    IDLE,
    WAIT_CLIENT_FINISHED,
    READY,
    PROVISIONING,
}

class PairingSession(
    private val nodeId: String,
    private val deviceId: String,
    private val mac: String,
    private val firmwareVersion: String,
    private val sdkToken: String?,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val keyGenerator: () -> KeyPair = { PairingV5.generateP256KeyPair() },
    private val randomBytes: (Int) -> ByteArray = { n -> ByteArray(n).also { SecureRandom().nextBytes(it) } },
) {
    private val lock = ReentrantLock()
    private var generation = 0
    private var state = PairingState.IDLE
    private var deadlineMs = 0L
    private var rxKey: ByteArray? = null
    private var txKey: ByteArray? = null
    private var sessionIdB64 = ""
    private var rxCounter = 0L
    private var txCounter = 0L

    init {
        resetLocked()
    }

    fun deviceInfoFields(): Map<String, Any> = mapOf(
        "device_id" to deviceId,
        "mac" to mac,
        "model" to PairingV5.PAIRING_MODEL,
        "pairing_protocol" to PairingV5.PAIRING_VERSION,
        "pairing_auth" to PairingV5.AUTH_COMMUNITY,
        "pairing_auth_epoch" to 0,
        "pairing_policy" to PairingV5.POLICY_APP,
    )

    val confirmed: Boolean
        get() = lock.withLock {
            expireLocked()
            state == PairingState.READY || state == PairingState.PROVISIONING
        }

    fun reset() = lock.withLock { resetLocked() }

    fun handleHello(message: JSONObject): JSONObject {
        val versionObj = message.opt("version")
        val versionOk = versionObj !is Boolean && versionObj is Number && versionObj.toDouble() == PairingV5.PAIRING_VERSION.toDouble()
        if (!versionOk ||
            message.optString("pairing_auth", "") != PairingV5.AUTH_COMMUNITY ||
            message.optString("pairing_policy", "") != PairingV5.POLICY_APP
        ) {
            throw PairingException(PairingV5.ERROR_INVALID_HELLO)
        }

        return lock.withLock {
            resetLocked()
            val mobilePub: ByteArray
            val mobileNonce: ByteArray
            try {
                mobilePub = PairingV5.b64UrlDecode(message.opt("mobile_pub") as? String)
                mobileNonce = PairingV5.b64UrlDecode(message.opt("mobile_nonce") as? String)
                if (mobilePub.size != 65 || mobilePub[0] != 0x04.toByte() || mobileNonce.size != PairingV5.NONCE_BYTES) {
                    throw IllegalArgumentException("Invalid hello key material")
                }
                PairingV5.decodeUncompressedP256PublicKey(mobilePub)
            } catch (_: Exception) {
                resetLocked()
                throw PairingException(PairingV5.ERROR_INVALID_HELLO)
            }

            val deviceKp = keyGenerator()
            val devicePub = PairingV5.encodeUncompressedP256PublicKey(deviceKp.public)
            val deviceNonce = randomBytes(PairingV5.NONCE_BYTES)
            val transcript = PairingV5.buildTranscript(
                community = true,
                authEpoch = 0,
                policy = PairingV5.POLICY_APP,
                deviceId = deviceId,
                nodeId = nodeId,
                mac = mac,
                firmwareVersion = firmwareVersion.ifEmpty { "unknown" },
                mobilePub = PairingV5.b64UrlEncode(mobilePub),
                devicePub = PairingV5.b64UrlEncode(devicePub),
                mobileNonce = PairingV5.b64UrlEncode(mobileNonce),
                deviceNonce = PairingV5.b64UrlEncode(deviceNonce),
            )
            val transcriptHash = MessageDigest.getInstance("SHA-256")
                .digest(transcript.toByteArray(Charsets.UTF_8))
            val ecdhSecret = PairingV5.computeP256Ecdh(deviceKp.private, mobilePub)
            val derived = PairingV5.deriveSessionKeys(ecdhSecret, mobileNonce, deviceNonce, transcriptHash)

            rxKey = derived.mobileTxKey
            txKey = derived.mobileRxKey
            sessionIdB64 = PairingV5.b64UrlEncode(derived.sessionId)
            rxCounter = 0L
            txCounter = 0L
            state = PairingState.WAIT_CLIENT_FINISHED
            deadlineMs = clockMs() + 60_000L

            JSONObject().apply {
                put("type", "pairing_ready")
                put("version", PairingV5.PAIRING_VERSION)
                put("device_id", deviceId)
                put("node_id", nodeId)
                put("mac", mac)
                put("model", PairingV5.PAIRING_MODEL)
                put("firmware_version", firmwareVersion.ifEmpty { "unknown" })
                put("pairing_auth", PairingV5.AUTH_COMMUNITY)
                put("pairing_auth_epoch", 0)
                put("pairing_policy", PairingV5.POLICY_APP)
                put("device_pub", PairingV5.b64UrlEncode(devicePub))
                put("device_nonce", PairingV5.b64UrlEncode(deviceNonce))
                put("transcript_hash", PairingV5.b64UrlEncode(transcriptHash))
                put("session_id", sessionIdB64)
            }
        }
    }

    fun decrypt(envelope: JSONObject): String = lock.withLock {
        if (expireLocked() || state == PairingState.IDLE || rxKey == null) {
            resetLocked()
            throw PairingException(PairingV5.ERROR_DECRYPT)
        }
        val plaintext: ByteArray
        try {
            if (envelope.optString("session_id", "") != sessionIdB64) {
                throw IllegalArgumentException("Wrong session")
            }
            val counter = PairingV5.parseCounter(envelope.opt("counter") as? String)
            if (counter != rxCounter) {
                throw IllegalArgumentException("Unexpected counter")
            }
            val ct = PairingV5.b64UrlDecode(envelope.opt("ciphertext") as? String, PairingV5.MAX_CIPHERTEXT_B64_CHARS)
            val tag = PairingV5.b64UrlDecode(envelope.opt("tag") as? String)
            plaintext = PairingV5.aesGcmDecrypt(
                rxKey!!,
                PairingV5.recordNonce(PairingV5.DIRECTION_TO_DEVICE, counter),
                ct,
                tag,
                PairingV5.recordAad(sessionIdB64, PairingV5.DIRECTION_TO_DEVICE, counter),
            )
        } catch (_: Exception) {
            resetLocked()
            throw PairingException(PairingV5.ERROR_DECRYPT)
        }
        rxCounter += 1L
        try {
            plaintext.decodeToString(throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) {
            resetLocked()
            throw PairingException(PairingV5.ERROR_DECRYPT)
        }
    }

    fun handleClientFinished(command: JSONObject): Int = lock.withLock {
        val exactKeys = command.length() == 1 && command.optString("action", "") == "pairing_client_finished"
        val ok = exactKeys && !expireLocked() && state == PairingState.WAIT_CLIENT_FINISHED && rxCounter == 1L
        if (!ok) {
            resetLocked()
            return 0
        }
        generation += 1
        state = PairingState.READY
        deadlineMs = clockMs() + 120_000L
        generation
    }

    fun markProvisioning(): Int = lock.withLock {
        if (!expireLocked() && state == PairingState.READY) {
            generation += 1
            state = PairingState.PROVISIONING
            deadlineMs = clockMs() + 120_000L
        }
        if (state == PairingState.PROVISIONING) generation else 0
    }

    fun extendProvisioning(gen: Int): Boolean = lock.withLock {
        val valid = provisioningLocked(gen)
        if (valid) deadlineMs = clockMs() + 120_000L
        valid
    }

    fun commitProvisioning(gen: Int, commit: () -> Boolean): Boolean = lock.withLock {
        provisioningLocked(gen) && commit()
    }

    fun encryptJson(plaintext: String, gen: Int = 0): JSONObject? = lock.withLock {
        if ((gen != 0 && gen != generation) || expireLocked() || state == PairingState.IDLE || txKey == null) {
            return null
        }
        val counter = txCounter
        val (ct, tag) = PairingV5.aesGcmEncrypt(
            txKey!!,
            PairingV5.recordNonce(PairingV5.DIRECTION_FROM_DEVICE, counter),
            plaintext.toByteArray(Charsets.UTF_8),
            PairingV5.recordAad(sessionIdB64, PairingV5.DIRECTION_FROM_DEVICE, counter),
        )
        txCounter += 1L
        JSONObject().apply {
            put("type", "pairing_encrypted")
            put("session_id", sessionIdB64)
            put("counter", java.lang.Long.toUnsignedString(counter))
            put("ciphertext", PairingV5.b64UrlEncode(ct))
            put("tag", PairingV5.b64UrlEncode(tag))
        }
    }

    fun encryptStatus(status: String, gen: Int = 0): JSONObject? {
        val msg = JSONObject().apply {
            put("type", "status")
            put("status", status)
            if (!sdkToken.isNullOrBlank() && status == "pairing_confirmed") {
                put("sdk_token", sdkToken)
            }
        }
        return encryptJson(msg.toString(), gen)
    }

    private fun provisioningLocked(gen: Int): Boolean =
        gen != 0 && gen == generation && !expireLocked() && state == PairingState.PROVISIONING

    private fun resetLocked() {
        generation += 1
        clearLocked()
    }

    private fun clearLocked() {
        state = PairingState.IDLE
        deadlineMs = 0L
        rxKey = null
        txKey = null
        sessionIdB64 = ""
        rxCounter = 0L
        txCounter = 0L
    }

    private fun expireLocked(): Boolean {
        if (state == PairingState.IDLE || clockMs() <= deadlineMs) return false
        clearLocked()
        return true
    }
}

data class BleProvisionCredentials(
    val accessToken: String,
    val refreshToken: String,
    val username: String,
    val apiUrl: String,
    val apiUrlV2: String,
    val noiseHost: String,
    val preferredVmId: String,
    val tokenOnly: Boolean,
)

class ProvisionFailedException(val status: String, val detail: String = status) : Exception(status)

interface BleSetupTransport {
    fun mtu(): Int
    fun sendPackets(packets: List<ByteArray>)
    fun disconnect(delayMs: Long)
}

/** Current connection is the Linux setup flow. Other modes must be explicitly selected. */
enum class ProvisioningMode { CURRENT_CONNECTION, CONFIGURE_WIFI, TOKENS_ONLY }

/** Called on the provisioning worker after encrypted pairing confirmation. */
fun interface WifiSetup {
    fun connect(ssid: String, password: String, auth: String?): Boolean
}

interface BleSetupNetwork {
    fun failureDetail(): String? = null
    fun isOnlineNow(): Boolean
    fun cachedOnline(): Boolean
    fun currentSsid(): String?
}

object ServerHosts {
    val ALLOWED_API_URLS = setOf("https://api.muse.ai", "https://hatch-api.meta.ai")
    const val DEFAULT_API_BASE = "https://api.muse.ai"
    const val DEFAULT_NOISE_HOST = "hatch.metaaivm.com"
    val ALLOWED_NOISE_HOSTS = setOf(DEFAULT_NOISE_HOST)

    fun apiAllowed(url: String?): Boolean = url.isNullOrEmpty() || url in ALLOWED_API_URLS
    fun noiseAllowed(host: String?): Boolean = host.isNullOrEmpty() || host in ALLOWED_NOISE_HOSTS

    fun apiRoot(apiUrlV2: String?): String =
        (if (apiAllowed(apiUrlV2) && !apiUrlV2.isNullOrEmpty()) apiUrlV2 else DEFAULT_API_BASE).trimEnd('/')

    fun noiseHost(saved: String?): String =
        if (noiseAllowed(saved) && !saved.isNullOrEmpty()) saved else DEFAULT_NOISE_HOST
}

class BleSetupController(
    private val pairing: PairingSession,
    private val identity: GadgetIdentity,
    private val version: String,
    private val transport: BleSetupTransport,
    private val network: BleSetupNetwork,
    private val wifiSetup: WifiSetup? = null,
    private val mode: ProvisioningMode = ProvisioningMode.CURRENT_CONNECTION,
    private val onStatusLog: (String) -> Unit = {},
    private val provision: (BleProvisionCredentials, ((() -> Boolean) -> Boolean)) -> Unit,
    private val onComplete: () -> Unit,
) {
    init { require((mode == ProvisioningMode.CONFIGURE_WIFI) == (wifiSetup != null)) }

    private val assembler = BleFraming.ChunkAssembler()
    private val connection = Any()
    private var connectionId = 0L
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ble-setup-worker").apply { isDaemon = true }
    }
    private val txLock = ReentrantLock()
    private val stateLock = ReentrantLock()
    private var plaintextBlocked = false
    private var provisioning = false

    fun onWrite(packet: ByteArray) {
        val (id, complete) = synchronized(connection) { connectionId to assembler.feed(packet) }
        if (complete != null) {
            worker.execute {
                try {
                    synchronized(connection) {
                        if (id == connectionId) handleMessage(complete, decrypted = false)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    fun onDisconnect() = synchronized(connection) {
        connectionId++
        assembler.reset()
        stateLock.withLock { plaintextBlocked = false }
        pairing.reset()
    }

    fun close() {
        onDisconnect()
        worker.shutdownNow()
    }

    private fun handleMessage(raw: ByteArray, decrypted: Boolean = false) {
        val command = try {
            strictObject(raw.decodeToString(throwOnInvalidSequence = true))
        } catch (_: Exception) {
            sendStatus("error_invalid_command")
            return
        }
        val action = command.optString("action", "")
        val blocked = stateLock.withLock { plaintextBlocked }

        when {
            !decrypted && action == "pairing_client_hello" -> handleHello(command)
            !decrypted && action == "pairing_encrypted" -> handleEncryptedRecord(command)
            action == "get_device_info" -> sendJson(buildDeviceInfo())
            !decrypted && blocked -> Unit
            !decrypted && action in SENSITIVE_ACTIONS -> sendStatus("error_encryption_required")
            decrypted && action == "pairing_client_finished" -> handleClientFinished(command)
            decrypted && action in SENSITIVE_ACTIONS && !pairing.confirmed ->
                sendStatus("error_pairing_confirm_required")
            decrypted && action == "wifi_scan" -> handleWifiScan()
            decrypted && action == "provision_v2" -> handleProvision(command)
            else -> sendStatus("error_unknown_action")
        }
    }

    private fun buildDeviceInfo(): JSONObject = JSONObject().apply {
        put("type", "device_info")
        put("node_id", identity.setupNodeId)
        put("version", version)
        for ((k, v) in pairing.deviceInfoFields()) {
            put(k, v)
        }
        put("build_sha", "")
        if (mode == ProvisioningMode.TOKENS_ONLY) put("wifi", "optional")
        put("network_ready", network.cachedOnline())
    }

    private fun handleHello(command: JSONObject) {
        val ready = try {
            pairing.handleHello(command)
        } catch (err: PairingException) {
            sendStatus(err.status)
            return
        }
        stateLock.withLock { plaintextBlocked = true }
        onStatusLog("スマホと暗号化ハンドシェイク中...")
        sendJson(ready)
    }

    private fun handleEncryptedRecord(envelope: JSONObject) {
        val plaintext = try {
            pairing.decrypt(envelope)
        } catch (err: PairingException) {
            sendStatus(err.status)
            transport.disconnect(300L)
            return
        }
        handleMessage(plaintext.toByteArray(Charsets.UTF_8), decrypted = true)
    }

    private fun handleClientFinished(command: JSONObject) {
        val gen = pairing.handleClientFinished(command)
        if (gen == 0) {
            sendStatus("error_pairing_decrypt")
            transport.disconnect(300L)
            return
        }
        onStatusLog("Museアプリの接続確認が完了しました。認証情報を待機中...")
        sendStatus("pairing_confirmed", gen)
    }

    private fun handleWifiScan() {
        val arr = JSONArray()
        val current = network.currentSsid()
        if (!network.cachedOnline()) {
            network.failureDetail()?.let(onStatusLog)
        } else {
            arr.put(
                JSONObject().apply {
                    put("ssid", current?.takeIf { it.isNotBlank() } ?: "Use current connection")
                    put("rssi", -40)
                    put("secure", false)
                }
            )
        }
        sendEncryptedJson(JSONObject().put("type", "wifi_scan_result").put("networks", arr))
    }

    private fun handleProvision(command: JSONObject) {
        val tokenOnly = mode == ProvisioningMode.TOKENS_ONLY
        val ssid = command.opt("ssid") ?: if (tokenOnly) "" else null
        val password = command.opt("password") ?: if (tokenOnly) "" else null
        val access = command.opt("access_token") as? String
        val refresh = command.opt("refresh_token") as? String
        if (ssid !is String || password !is String ||
            tokenOnly && (ssid.isNotEmpty() || password.isNotEmpty()) ||
            mode == ProvisioningMode.CONFIGURE_WIFI && ssid.isEmpty() ||
            access.isNullOrBlank() || refresh.isNullOrBlank() || command.opt("token_type") != "device") {
            sendStatus("error_missing_credentials")
            return
        }
        val apiUrl = command.optString("api_url", "")
        val apiUrlV2 = command.optString("api_url_v2", "")
        val noiseHost = command.optString("noise_host", "")
        if (!ServerHosts.apiAllowed(apiUrl) || !ServerHosts.apiAllowed(apiUrlV2) || !ServerHosts.noiseAllowed(noiseHost)) {
            sendStatus("error_invalid_host")
            return
        }
        var gen = 0
        val refusal: String? = stateLock.withLock {
            if (provisioning) {
                "error_operation_in_progress"
            } else {
                gen = pairing.markProvisioning()
                provisioning = gen != 0
                if (gen != 0) null else "error_pairing_confirm_required"
            }
        }
        if (refusal != null) {
            sendStatus(refusal)
            return
        }
        val rawPref = command.opt("preferred_vm_id") as? String ?: ""
        val prefVm = if (rawPref.length in 1..64 && rawPref.all { it in '!'..'~' }) rawPref else ""
        val creds = BleProvisionCredentials(
            accessToken = access,
            refreshToken = refresh,
            username = command.optString("username", ""),
            apiUrl = apiUrl,
            apiUrlV2 = apiUrlV2,
            noiseHost = noiseHost,
            preferredVmId = prefVm,
            tokenOnly = tokenOnly,
        )
        Thread({
            try {
                if (!pairing.extendProvisioning(gen)) return@Thread
                if (!creds.tokenOnly) {
                    sendStatus("wifi_connecting", gen)
                    val joined = mode == ProvisioningMode.CURRENT_CONNECTION || try {
                        val auth = command.opt("auth")
                        val compatible = when (auth) {
                            null, JSONObject.NULL -> true
                            "open", "owe" -> password.isEmpty()
                            "psk", "sae" -> password.isNotEmpty()
                            else -> false
                        }
                        compatible && wifiSetup!!.connect(ssid, password, auth as? String)
                    } catch (_: Exception) {
                        false
                    }
                    if (!joined || !runCatching { network.isOnlineNow() }.getOrDefault(false)) {
                        if (!pairing.extendProvisioning(gen)) return@Thread
                        if (joined) network.failureDetail()?.let(onStatusLog)
                        sendStatus("wifi_failed", gen)
                        return@Thread
                    }
                    sendStatus("wifi_connected", gen)
                }
                if (!pairing.extendProvisioning(gen)) return@Thread
                val commitFn: (() -> Boolean) -> Boolean = { save -> pairing.commitProvisioning(gen, save) }
                try {
                    provision(creds, commitFn)
                } catch (err: ProvisionFailedException) {
                    if (!pairing.extendProvisioning(gen)) return@Thread
                    onStatusLog("設定に失敗しました。${err.detail}")
                    sendStatus(err.status, gen)
                    transport.disconnect(500L)
                    return@Thread
                }
                sendStatus("auth_ok", gen)
                onStatusLog("ペアリング完了！")
                onComplete()
            } finally {
                stateLock.withLock { provisioning = false }
            }
        }, "ble-provision").apply {
            isDaemon = true
            start()
        }
    }

    fun sendStatus(status: String, gen: Int = 0) {
        txLock.withLock {
            val env = pairing.encryptStatus(status, gen)
            if (env != null) {
                sendLocked(env.toString())
                return
            }
            val blocked = stateLock.withLock { plaintextBlocked }
            if (gen != 0 || blocked || status !in PLAINTEXT_STATUSES) {
                return
            }
            transport.sendPackets(listOf(status.toByteArray(Charsets.UTF_8)))
        }
    }

    private fun sendJson(obj: JSONObject) {
        txLock.withLock {
            sendLocked(obj.toString())
        }
    }

    private fun sendEncryptedJson(obj: JSONObject, gen: Int = 0) {
        txLock.withLock {
            val env = pairing.encryptJson(obj.toString(), gen) ?: return
            sendLocked(env.toString())
        }
    }

    private fun sendLocked(text: String) {
        val packets = BleFraming.encodeChunks(text.toByteArray(Charsets.UTF_8), transport.mtu())
        transport.sendPackets(packets)
    }

    companion object {
        const val SERVICE_UUID = "7fdd3d1c-38ea-46cf-8b46-314ecf5f240c"
        const val RX_UUID = "4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01"
        const val TX_UUID = "d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c"
        const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
        const val PAIRED_FLAG_COMPANY_ID = 0xFFFF

        private val SENSITIVE_ACTIONS = setOf(
            "provision", "provision_v2", "wifi_scan", "ota", "device.ota",
            "unpair", "set_wifi", "set_auth",
        )
        private val PLAINTEXT_STATUSES = setOf(
            "error_encryption_required",
            "error_pairing_invalid_hello",
            "error_pairing_unavailable",
            "error_pairing_decrypt",
        )
    }
}
