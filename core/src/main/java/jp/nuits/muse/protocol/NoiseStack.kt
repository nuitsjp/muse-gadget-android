package jp.nuits.muse.protocol

import org.bouncycastle.math.ec.rfc7748.X25519
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock

class ProtoException(message: String) : IllegalArgumentException(message)
class NoiseProtocolException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

object NoiseProto {
    const val WIRE_VARINT = 0
    const val WIRE_FIXED64 = 1
    const val WIRE_DELIMITED = 2
    const val WIRE_FIXED32 = 5

    private const val MAX_FIELD_NUMBER = (1 shl 29) - 1

    private fun validFieldNumber(fieldNumber: Int): Boolean =
        fieldNumber in 1..MAX_FIELD_NUMBER && fieldNumber !in 19000..19999

    fun encodeVarint(unsignedValue: Long): ByteArray {
        val out = ByteArrayOutputStream(10)
        var v = unsignedValue
        while (true) {
            val b = (v and 0x7FL).toInt()
            v = v ushr 7
            if (v != 0L) {
                out.write(b or 0x80)
            } else {
                out.write(b)
                return out.toByteArray()
            }
        }
    }

    fun encodeKey(fieldNumber: Int, wireType: Int): ByteArray {
        if (!validFieldNumber(fieldNumber)) throw ProtoException("Invalid field number: $fieldNumber")
        if (wireType !in intArrayOf(WIRE_VARINT, WIRE_FIXED64, WIRE_DELIMITED, WIRE_FIXED32)) {
            throw ProtoException("Invalid wire type: $wireType")
        }
        return encodeVarint(((fieldNumber.toLong() shl 3) or wireType.toLong()))
    }

    fun varintField(fieldNumber: Int, unsignedValue: Long): ByteArray =
        encodeKey(fieldNumber, WIRE_VARINT) + encodeVarint(unsignedValue)

    fun int64Field(fieldNumber: Int, value: Long): ByteArray = varintField(fieldNumber, value)

    fun int32Field(fieldNumber: Int, value: Int): ByteArray = varintField(fieldNumber, value.toLong())

    fun uint32Field(fieldNumber: Int, value: Long): ByteArray {
        if (value < 0L || value > 0xFFFFFFFFL) throw ProtoException("uint32 out of range")
        return varintField(fieldNumber, value)
    }

    fun boolField(fieldNumber: Int, value: Boolean): ByteArray =
        varintField(fieldNumber, if (value) 1L else 0L)

    fun delimitedField(fieldNumber: Int, payload: ByteArray): ByteArray =
        encodeKey(fieldNumber, WIRE_DELIMITED) + encodeVarint(payload.size.toLong()) + payload

    fun stringField(fieldNumber: Int, value: String): ByteArray =
        delimitedField(fieldNumber, value.toByteArray(Charsets.UTF_8))

    fun bytesField(fieldNumber: Int, value: ByteArray): ByteArray =
        delimitedField(fieldNumber, value)

    fun readVarint(data: ByteArray, startOffset: Int): Pair<Long, Int> {
        var value = 0L
        var shift = 0
        var offset = startOffset
        for (i in 0 until 10) {
            if (offset >= data.size) throw ProtoException("Truncated varint")
            val b = data[offset].toInt() and 0xFF
            offset += 1
            if (i == 9 && (b and 0xFE) != 0) throw ProtoException("Malformed varint")
            value = value or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return value to offset
            }
            shift += 7
        }
        throw ProtoException("Malformed varint")
    }

    fun decodeInt32(unsignedWire: Long): Int {
        val signed = unsignedWire // two's complement in 64-bit signed Long!
        if (signed < Int.MIN_VALUE.toLong() || signed > Int.MAX_VALUE.toLong()) {
            throw ProtoException("int32 out of range")
        }
        return signed.toInt()
    }

    fun decodeUint32(unsignedWire: Long): Long {
        if (unsignedWire < 0L || unsignedWire > 0xFFFFFFFFL) {
            throw ProtoException("uint32 out of range")
        }
        return unsignedWire
    }

    fun readKey(data: ByteArray, offset: Int): Triple<Int, Int, Int> {
        val (key, next) = readVarint(data, offset)
        if (key < 0L || key > Int.MAX_VALUE.toLong()) throw ProtoException("Invalid key")
        val fieldNumber = (key ushr 3).toInt()
        val wireType = (key and 0x07L).toInt()
        if (!validFieldNumber(fieldNumber)) throw ProtoException("Invalid field number")
        if (wireType !in intArrayOf(WIRE_VARINT, WIRE_FIXED64, WIRE_DELIMITED, WIRE_FIXED32)) {
            throw ProtoException("Invalid wire type")
        }
        return Triple(fieldNumber, wireType, next)
    }

    fun readDelimited(data: ByteArray, offset: Int): Pair<ByteArray, Int> {
        val (lenUnsigned, bodyStart) = readVarint(data, offset)
        if (lenUnsigned < 0L || lenUnsigned > (data.size - bodyStart).toLong()) {
            throw ProtoException("Truncated delimited field")
        }
        val end = bodyStart + lenUnsigned.toInt()
        return data.copyOfRange(bodyStart, end) to end
    }

    fun skipField(data: ByteArray, offset: Int, wireType: Int): Int = when (wireType) {
        WIRE_VARINT -> readVarint(data, offset).second
        WIRE_FIXED64 -> (offset + 8).also { if (it > data.size) throw ProtoException("Truncated fixed64") }
        WIRE_DELIMITED -> readDelimited(data, offset).second
        WIRE_FIXED32 -> (offset + 4).also { if (it > data.size) throw ProtoException("Truncated fixed32") }
        else -> throw ProtoException("Invalid wire type")
    }
}

data class NoiseTransportFrame(
    val chunkId: Long = 0L,
    val chunkIndex: Long = 0L,
    val totalChunks: Long = 1L,
    val payload: ByteArray = ByteArray(0),
)

object NoiseFraming {
    const val MAX_CHUNK_PAYLOAD = 65489
    const val MAX_PENDING_ASSEMBLIES = 16
    const val MAX_TOTAL_CHUNKS = 256L
    const val MAX_ASSEMBLY_BYTES = 16 * 1024 * 1024
    const val ASSEMBLY_TTL_MS = 60_000L
    private val rng = SecureRandom()

    fun encodeNoiseFrame(frame: NoiseTransportFrame): ByteArray {
        val out = ByteArrayOutputStream()
        if (frame.chunkId != 0L) out.write(NoiseProto.int64Field(1, frame.chunkId))
        if (frame.chunkIndex != 0L) out.write(NoiseProto.uint32Field(2, frame.chunkIndex))
        if (frame.totalChunks != 0L) out.write(NoiseProto.uint32Field(3, frame.totalChunks))
        if (frame.payload.isNotEmpty()) out.write(NoiseProto.bytesField(4, frame.payload))
        return out.toByteArray()
    }

    fun decodeNoiseFrame(data: ByteArray): NoiseTransportFrame {
        var chunkId = 0L
        var chunkIndex = 0L
        var totalChunks = 1L
        var payload = ByteArray(0)
        var offset = 0
        while (offset < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, offset)
            offset = when (fn) {
                1 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("chunk_id wrong wire type")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    chunkId = v
                    n
                }
                2 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("chunk_index wrong wire type")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    chunkIndex = NoiseProto.decodeUint32(v)
                    n
                }
                3 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("total_chunks wrong wire type")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    totalChunks = NoiseProto.decodeUint32(v)
                    n
                }
                4 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("payload wrong wire type")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    payload = b
                    n
                }
                else -> NoiseProto.skipField(data, next, wt)
            }
        }
        return NoiseTransportFrame(chunkId, chunkIndex, totalChunks, payload)
    }

    fun encodeNoiseFrames(data: ByteArray, chunkId: Long? = null): List<ByteArray> {
        val selectedId = chunkId ?: rng.nextLong()
        val totalChunks = maxOf(1, (data.size + MAX_CHUNK_PAYLOAD - 1) / MAX_CHUNK_PAYLOAD)
        require(totalChunks.toLong() <= MAX_TOTAL_CHUNKS) { "Payload too large for noise framing" }
        if (data.isEmpty()) {
            return listOf(encodeNoiseFrame(NoiseTransportFrame(selectedId, 0L, 1L, ByteArray(0))))
        }
        return (0 until totalChunks).map { idx ->
            val start = idx * MAX_CHUNK_PAYLOAD
            val end = minOf(start + MAX_CHUNK_PAYLOAD, data.size)
            encodeNoiseFrame(
                NoiseTransportFrame(
                    chunkId = selectedId,
                    chunkIndex = idx.toLong(),
                    totalChunks = totalChunks.toLong(),
                    payload = data.copyOfRange(start, end),
                )
            )
        }
    }

    class Decoder(private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
        private class Assembly(
            val total: Int,
            val createdAtMs: Long,
            val chunks: MutableMap<Int, ByteArray> = HashMap(),
            var totalBytes: Int = 0,
        )

        private val pending = LinkedHashMap<Long, Assembly>()
        private var poisoned = false

        fun decode(frameBytes: ByteArray): ByteArray? {
            if (poisoned) throw IllegalStateException("NoiseFrameDecoder poisoned")
            try {
                val frame = decodeNoiseFrame(frameBytes)
                require(frame.totalChunks in 1..MAX_TOTAL_CHUNKS) { "Invalid totalChunks" }
                require(frame.chunkIndex in 0 until frame.totalChunks) { "chunkIndex out of range" }
                require(frame.payload.size <= MAX_CHUNK_PAYLOAD) { "Noise frame payload too large" }

                val now = clockMs()
                pending.entries.removeIf { now - it.value.createdAtMs > ASSEMBLY_TTL_MS }

                val totalInt = frame.totalChunks.toInt()
                val idxInt = frame.chunkIndex.toInt()
                val asm = pending.getOrPut(frame.chunkId) {
                    require(pending.size < MAX_PENDING_ASSEMBLIES) { "Too many pending noise assemblies" }
                    Assembly(total = totalInt, createdAtMs = now)
                }
                if (asm.total != totalInt || idxInt in asm.chunks) {
                    pending.remove(frame.chunkId)
                    throw IllegalArgumentException("Inconsistent or duplicate noise chunk")
                }
                asm.totalBytes += frame.payload.size
                if (asm.totalBytes > MAX_ASSEMBLY_BYTES) {
                    pending.remove(frame.chunkId)
                    throw IllegalArgumentException("Noise assembly exceeded byte budget")
                }
                asm.chunks[idxInt] = frame.payload
                if (asm.chunks.size < asm.total) return null
                pending.remove(frame.chunkId)
                if (asm.total == 1) return asm.chunks[0]!!
                val out = ByteArrayOutputStream(asm.totalBytes)
                for (i in 0 until asm.total) {
                    out.write(asm.chunks[i]!!)
                }
                return out.toByteArray()
            } catch (e: Exception) {
                poisoned = true
                throw e
            }
        }
    }
}

enum class NoiseServiceType(val code: Int) {
    DAEMON(0),
    SENTINEL(1),
    VAULT(2),
    AUTHD(3),
    GADGET(6);

    companion object {
        fun fromCode(code: Int): NoiseServiceType =
            entries.firstOrNull { it.code == code } ?: throw ProtoException("Unknown service type: $code")
    }
}

enum class NoiseResetCode(val code: Int) {
    UNSPECIFIED(0),
    CANCELLED(1),
    TIMEOUT(2),
    PROTOCOL_ERROR(3),
    REFUSED_STREAM(4),
    INTERNAL_ERROR(5),
    SERVICE_UNAVAILABLE(6);

    companion object {
        fun fromCode(code: Int): NoiseResetCode =
            entries.firstOrNull { it.code == code } ?: throw ProtoException("Unknown reset code: $code")
    }
}

data class NoiseHeader(val key: String = "", val value: String = "")

sealed class ServiceFrameValue {
    data class Request(
        val verb: String = "",
        val path: String = "",
        val headers: List<NoiseHeader> = emptyList(),
        val body: ByteArray = ByteArray(0),
        val endBody: Boolean = false,
    ) : ServiceFrameValue()

    data class Response(
        val status: Int = 0,
        val headers: List<NoiseHeader> = emptyList(),
        val body: ByteArray = ByteArray(0),
        val endBody: Boolean = false,
    ) : ServiceFrameValue()

    data class BodyChunk(
        val data: ByteArray = ByteArray(0),
        val endBody: Boolean = false,
    ) : ServiceFrameValue()

    data class Reset(
        val code: NoiseResetCode = NoiseResetCode.UNSPECIFIED,
        val reason: String = "",
    ) : ServiceFrameValue()
}

data class ServiceFrame(
    val streamId: Long = 0L,
    val value: ServiceFrameValue? = null,
)

object NoiseEnvelope {
    private fun decodeUtf8Strict(bytes: ByteArray): String = bytes.decodeToString(throwOnInvalidSequence = true)

    fun encodeHeader(h: NoiseHeader): ByteArray {
        val out = ByteArrayOutputStream()
        if (h.key.isNotEmpty()) out.write(NoiseProto.stringField(1, h.key))
        if (h.value.isNotEmpty()) out.write(NoiseProto.stringField(2, h.value))
        return out.toByteArray()
    }

    fun decodeHeader(data: ByteArray): NoiseHeader {
        var k = ""
        var v = ""
        var off = 0
        while (off < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, off)
            off = when (fn) {
                1 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("Header.key wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    k = decodeUtf8Strict(b)
                    n
                }
                2 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("Header.value wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    v = decodeUtf8Strict(b)
                    n
                }
                else -> NoiseProto.skipField(data, next, wt)
            }
        }
        return NoiseHeader(k, v)
    }

    fun encodeRequest(req: ServiceFrameValue.Request): ByteArray {
        val out = ByteArrayOutputStream()
        if (req.verb.isNotEmpty()) out.write(NoiseProto.stringField(1, req.verb))
        if (req.path.isNotEmpty()) out.write(NoiseProto.stringField(2, req.path))
        for (h in req.headers) out.write(NoiseProto.delimitedField(3, encodeHeader(h)))
        if (req.body.isNotEmpty()) out.write(NoiseProto.bytesField(4, req.body))
        if (req.endBody) out.write(NoiseProto.boolField(5, true))
        return out.toByteArray()
    }

    fun decodeResponse(data: ByteArray): ServiceFrameValue.Response {
        var status = 0
        val headers = mutableListOf<NoiseHeader>()
        var body = ByteArray(0)
        var endBody = false
        var off = 0
        while (off < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, off)
            off = when (fn) {
                1 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("Response.status wrong wire")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    status = NoiseProto.decodeInt32(v)
                    n
                }
                2 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("Response.headers wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    headers.add(decodeHeader(b))
                    n
                }
                3 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("Response.body wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    body = b
                    n
                }
                4 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("Response.endBody wrong wire")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    endBody = v != 0L
                    n
                }
                else -> NoiseProto.skipField(data, next, wt)
            }
        }
        return ServiceFrameValue.Response(status, headers, body, endBody)
    }

    fun encodeBodyChunk(chunk: ServiceFrameValue.BodyChunk): ByteArray {
        val out = ByteArrayOutputStream()
        if (chunk.data.isNotEmpty()) out.write(NoiseProto.bytesField(1, chunk.data))
        if (chunk.endBody) out.write(NoiseProto.boolField(2, true))
        return out.toByteArray()
    }

    fun decodeBodyChunk(data: ByteArray): ServiceFrameValue.BodyChunk {
        var chunkData = ByteArray(0)
        var endBody = false
        var off = 0
        while (off < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, off)
            off = when (fn) {
                1 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("BodyChunk.data wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    chunkData = b
                    n
                }
                2 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("BodyChunk.endBody wrong wire")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    endBody = v != 0L
                    n
                }
                else -> NoiseProto.skipField(data, next, wt)
            }
        }
        return ServiceFrameValue.BodyChunk(chunkData, endBody)
    }

    fun encodeReset(reset: ServiceFrameValue.Reset): ByteArray {
        val out = ByteArrayOutputStream()
        if (reset.code != NoiseResetCode.UNSPECIFIED) out.write(NoiseProto.int32Field(1, reset.code.code))
        if (reset.reason.isNotEmpty()) out.write(NoiseProto.stringField(2, reset.reason))
        return out.toByteArray()
    }

    fun decodeReset(data: ByteArray): ServiceFrameValue.Reset {
        var code = NoiseResetCode.UNSPECIFIED
        var reason = ""
        var off = 0
        while (off < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, off)
            off = when (fn) {
                1 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("Reset.code wrong wire")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    code = NoiseResetCode.fromCode(NoiseProto.decodeInt32(v))
                    n
                }
                2 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("Reset.reason wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    reason = decodeUtf8Strict(b)
                    n
                }
                else -> NoiseProto.skipField(data, next, wt)
            }
        }
        return ServiceFrameValue.Reset(code, reason)
    }

    fun encodeServiceFrame(frame: ServiceFrame): ByteArray {
        val out = ByteArrayOutputStream()
        if (frame.streamId != 0L) out.write(NoiseProto.int64Field(1, frame.streamId))
        when (val v = frame.value) {
            null -> Unit
            is ServiceFrameValue.Request -> out.write(NoiseProto.delimitedField(2, encodeRequest(v)))
            is ServiceFrameValue.Response -> throw ProtoException("Client never encodes Response")
            is ServiceFrameValue.BodyChunk -> out.write(NoiseProto.delimitedField(4, encodeBodyChunk(v)))
            is ServiceFrameValue.Reset -> out.write(NoiseProto.delimitedField(5, encodeReset(v)))
        }
        return out.toByteArray()
    }

    fun decodeServiceFrame(data: ByteArray): ServiceFrame {
        var streamId = 0L
        var value: ServiceFrameValue? = null
        var off = 0
        while (off < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, off)
            off = when (fn) {
                1 -> {
                    if (wt != NoiseProto.WIRE_VARINT) throw ProtoException("stream_id wrong wire")
                    val (v, n) = NoiseProto.readVarint(data, next)
                    streamId = v
                    n
                }
                2 -> throw NoiseProtocolException("Unexpected request frame from server")
                3 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("response wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    value = decodeResponse(b)
                    n
                }
                4 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("body_chunk wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    value = decodeBodyChunk(b)
                    n
                }
                5 -> {
                    if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("reset wrong wire")
                    val (b, n) = NoiseProto.readDelimited(data, next)
                    value = decodeReset(b)
                    n
                }
                else -> NoiseProto.skipField(data, next, wt)
            }
        }
        return ServiceFrame(streamId, value)
    }

    fun encodeServiceRequest(service: NoiseServiceType, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        if (service != NoiseServiceType.DAEMON) {
            out.write(NoiseProto.varintField(1, service.code.toLong()))
        }
        if (payload.isNotEmpty()) {
            out.write(NoiseProto.bytesField(2, payload))
        }
        return out.toByteArray()
    }

    fun decodeServiceResponse(data: ByteArray): ByteArray {
        var payload = ByteArray(0)
        var off = 0
        while (off < data.size) {
            val (fn, wt, next) = NoiseProto.readKey(data, off)
            off = if (fn == 1) {
                if (wt != NoiseProto.WIRE_DELIMITED) throw ProtoException("ServiceResponse.payload wrong wire")
                val (b, n) = NoiseProto.readDelimited(data, next)
                payload = b
                n
            } else {
                NoiseProto.skipField(data, next, wt)
            }
        }
        return payload
    }
}

object NoiseXX {
    private val PROTOCOL_NAME = "Noise_XX_25519_AESGCM_SHA256".toByteArray(Charsets.US_ASCII)
    const val DH_KEY_LEN = 32
    const val AEAD_TAG_LEN = 16
    const val MIN_MSG2_LEN = DH_KEY_LEN + (DH_KEY_LEN + AEAD_TAG_LEN) + AEAD_TAG_LEN
    const val MIN_MSG3_LEN = DH_KEY_LEN + AEAD_TAG_LEN + AEAD_TAG_LEN
    private const val MAX_SAFE_NONCE = (1L shl 53) - 1L
    private val ALL_ZEROS_32 = ByteArray(32)

    private val LOW_ORDER_POINTS = listOf(
        ByteArray(32),
        ByteArray(32).apply { this[0] = 1 },
        intArrayOf(
            0xE0, 0xEB, 0x7A, 0x7C, 0x3B, 0x41, 0xB8, 0xAE, 0x16, 0x56, 0xE3, 0xFA, 0xF1, 0x9F, 0xC4, 0x6A,
            0xDA, 0x09, 0x8D, 0xEB, 0x9C, 0x32, 0xB1, 0xFD, 0x86, 0x62, 0x05, 0x16, 0x5F, 0x49, 0xB8, 0x00,
        ).map { it.toByte() }.toByteArray(),
        intArrayOf(
            0x5F, 0x9C, 0x95, 0xBC, 0xA3, 0x50, 0x8C, 0x24, 0xB1, 0xD0, 0xB1, 0x55, 0x9C, 0x83, 0xEF, 0x5B,
            0x04, 0x44, 0x5C, 0xC4, 0x58, 0x1C, 0x8E, 0x86, 0xD8, 0x22, 0x4E, 0xDD, 0xD0, 0x9F, 0x11, 0x57,
        ).map { it.toByte() }.toByteArray(),
        ByteArray(32) { idx -> when (idx) { 0 -> 0xEC.toByte(); 31 -> 0x7F.toByte(); else -> 0xFF.toByte() } },
        ByteArray(32) { idx -> when (idx) { 0 -> 0xED.toByte(); 31 -> 0x7F.toByte(); else -> 0xFF.toByte() } },
        ByteArray(32) { idx -> when (idx) { 0 -> 0xEE.toByte(); 31 -> 0x7F.toByte(); else -> 0xFF.toByte() } },
    )

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hkdf2(chainingKey: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
        val tempKey = hmacSha256(chainingKey, ikm)
        val out1 = hmacSha256(tempKey, byteArrayOf(0x01))
        val out2 = hmacSha256(tempKey, out1 + byteArrayOf(0x02))
        return out1 to out2
    }

    private fun buildNonceIv(nonce: Long): ByteArray {
        if (nonce < 0L) throw NoiseProtocolException("Nonce out of range")
        return ByteBuffer.allocate(12).putInt(0).putLong(nonce).array()
    }

    data class KeyPair25519(val privateKey: ByteArray, val publicKey: ByteArray)

    fun generateKeyPair(random: SecureRandom = SecureRandom()): KeyPair25519 {
        val priv = ByteArray(32)
        X25519.generatePrivateKey(random, priv)
        val pub = ByteArray(32)
        X25519.generatePublicKey(priv, 0, pub, 0)
        return KeyPair25519(priv, pub)
    }

    fun x25519Dh(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        if (peerPublicKey.size != DH_KEY_LEN) {
            throw NoiseProtocolException("x25519: invalid public key length")
        }
        for (low in LOW_ORDER_POINTS) {
            if (MessageDigest.isEqual(peerPublicKey, low)) {
                throw NoiseProtocolException("x25519: rejected low-order public key")
            }
        }
        val shared = ByteArray(32)
        X25519.scalarMult(privateKey, 0, peerPublicKey, 0, shared, 0)
        if (MessageDigest.isEqual(shared, ALL_ZEROS_32)) {
            throw NoiseProtocolException("x25519: DH produced all-zeros output")
        }
        return shared
    }

    class CipherState {
        private val lock = ReentrantLock()
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var key: SecretKeySpec? = null
        private var nonce = 0L
        private var poisoned = false

        fun initializeKey(rawKey: ByteArray) = lock.withLock {
            if (poisoned) throw NoiseProtocolException("CipherState poisoned")
            if (rawKey.size != 32) throw NoiseProtocolException("AES-GCM key must be 32 bytes")
            key = SecretKeySpec(rawKey.copyOf(), "AES")
            nonce = 0L
        }

        fun encryptWithAd(ad: ByteArray, plaintext: ByteArray): ByteArray = lock.withLock {
            if (poisoned) throw NoiseProtocolException("CipherState poisoned")
            val k = key ?: return plaintext.copyOf()
            if (nonce >= MAX_SAFE_NONCE) {
                poisoned = true
                throw NoiseProtocolException("CipherState nonce exhausted")
            }
            val n = nonce++
            try {
                cipher.init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, buildNonceIv(n)))
                cipher.updateAAD(ad)
                cipher.doFinal(plaintext)
            } catch (e: Exception) {
                poisoned = true
                throw NoiseProtocolException("CipherState encrypt failed", e)
            }
        }

        fun decryptWithAd(ad: ByteArray, ciphertext: ByteArray): ByteArray = lock.withLock {
            if (poisoned) throw NoiseProtocolException("CipherState poisoned")
            val k = key ?: return ciphertext.copyOf()
            if (nonce >= MAX_SAFE_NONCE) {
                poisoned = true
                throw NoiseProtocolException("CipherState nonce exhausted")
            }
            val n = nonce++
            try {
                cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, buildNonceIv(n)))
                cipher.updateAAD(ad)
                cipher.doFinal(ciphertext)
            } catch (e: Exception) {
                poisoned = true
                throw NoiseProtocolException("CipherState decrypt failed", e)
            }
        }
    }

    private class SymmetricState {
        private var ck = ByteArray(32)
        private var h = ByteArray(32)
        private var cipher = CipherState()

        fun initialize() {
            val padded = ByteArray(32)
            System.arraycopy(PROTOCOL_NAME, 0, padded, 0, PROTOCOL_NAME.size)
            h = padded
            ck = padded.copyOf()
            mixHash(ByteArray(0))
        }

        fun mixHash(data: ByteArray) {
            val sha = MessageDigest.getInstance("SHA-256")
            sha.update(h)
            sha.update(data)
            h = sha.digest()
        }

        fun mixKey(ikm: ByteArray) {
            val (newCk, tempK) = hkdf2(ck, ikm)
            ck = newCk
            cipher = CipherState().also { it.initializeKey(tempK) }
        }

        fun encryptAndHash(plaintext: ByteArray): ByteArray {
            val ct = cipher.encryptWithAd(h, plaintext)
            mixHash(ct)
            return ct
        }

        fun decryptAndHash(ciphertext: ByteArray): ByteArray {
            val pt = cipher.decryptWithAd(h, ciphertext)
            mixHash(ciphertext)
            return pt
        }

        fun split(): Pair<CipherState, CipherState> {
            val (k1, k2) = hkdf2(ck, ByteArray(0))
            ck.fill(0)
            h.fill(0)
            return CipherState().apply { initializeKey(k1) } to CipherState().apply { initializeKey(k2) }
        }

        fun handshakeHash(): ByteArray = h.copyOf()
    }

    class Initiator {
        private val ss = SymmetricState()
        private var e: KeyPair25519? = null
        private var s: KeyPair25519? = null
        private var re: ByteArray? = null
        private var rs: ByteArray? = null
        private var phase = 0

        fun initialize() {
            check(phase == 0) { "Wrong NoiseXX phase" }
            ss.initialize()
            phase = 1
        }

        fun writeMessage1(): ByteArray {
            check(phase == 1) { "Wrong NoiseXX phase" }
            val ekp = generateKeyPair()
            e = ekp
            ss.mixHash(ekp.publicKey)
            ss.encryptAndHash(ByteArray(0))
            phase = 2
            return ekp.publicKey.copyOf()
        }

        fun readMessage2(msg: ByteArray): ByteArray {
            check(phase == 2) { "Wrong NoiseXX phase" }
            if (msg.size < MIN_MSG2_LEN) {
                phase = 6
                throw NoiseProtocolException("NoiseXX msg2 too short: ${msg.size}")
            }
            try {
                val peerE = msg.copyOfRange(0, DH_KEY_LEN)
                re = peerE
                ss.mixHash(peerE)
                val ee = x25519Dh(e!!.privateKey, peerE)
                ss.mixKey(ee)

                val peerS = ss.decryptAndHash(msg.copyOfRange(DH_KEY_LEN, DH_KEY_LEN + DH_KEY_LEN + AEAD_TAG_LEN))
                rs = peerS
                val es = x25519Dh(e!!.privateKey, peerS)
                ss.mixKey(es)

                val payload = ss.decryptAndHash(msg.copyOfRange(DH_KEY_LEN + DH_KEY_LEN + AEAD_TAG_LEN, msg.size))
                phase = 3
                return payload
            } catch (ex: Exception) {
                phase = 6
                throw ex
            }
        }

        fun writeMessage3(): ByteArray {
            check(phase == 3) { "Wrong NoiseXX phase" }
            try {
                val skp = generateKeyPair()
                s = skp
                val encS = ss.encryptAndHash(skp.publicKey)
                val se = x25519Dh(skp.privateKey, re!!)
                ss.mixKey(se)
                val encPayload = ss.encryptAndHash(ByteArray(0))
                phase = 4
                return encS + encPayload
            } catch (ex: Exception) {
                phase = 6
                throw ex
            }
        }

        internal fun handshakeHash() = ss.handshakeHash()

        fun split(): Pair<CipherState, CipherState> {
            check(phase == 4) { "Wrong NoiseXX phase" }
            phase = 5
            val res = ss.split()
            e = null
            s = null
            re = null
            rs = null
            return res
        }
    }

    class Responder(private val payload: ByteArray = ByteArray(0)) {
        private val ss = SymmetricState()
        private var e: KeyPair25519? = null
        private var s: KeyPair25519? = null
        private var re: ByteArray? = null
        private var phase = 0

        fun initialize() {
            check(phase == 0)
            ss.initialize()
            phase = 1
        }

        fun readMessage1AndWriteMessage2(msg1: ByteArray): ByteArray {
            check(phase == 1)
            if (msg1.size < DH_KEY_LEN) throw NoiseProtocolException("msg1 too short")
            val peerE = msg1.copyOfRange(0, DH_KEY_LEN)
            re = peerE
            ss.mixHash(peerE)
            ss.decryptAndHash(msg1.copyOfRange(DH_KEY_LEN, msg1.size))

            val ekp = generateKeyPair()
            e = ekp
            ss.mixHash(ekp.publicKey)
            ss.mixKey(x25519Dh(ekp.privateKey, peerE))

            val skp = generateKeyPair()
            s = skp
            val encS = ss.encryptAndHash(skp.publicKey)
            ss.mixKey(x25519Dh(skp.privateKey, peerE))
            val encPayload = ss.encryptAndHash(payload)
            phase = 3
            return ekp.publicKey + encS + encPayload
        }

        fun readMessage3(msg3: ByteArray) {
            check(phase == 3)
            if (msg3.size < MIN_MSG3_LEN) throw NoiseProtocolException("msg3 too short")
            val rs = ss.decryptAndHash(msg3.copyOfRange(0, DH_KEY_LEN + AEAD_TAG_LEN))
            ss.mixKey(x25519Dh(e!!.privateKey, rs))
            ss.decryptAndHash(msg3.copyOfRange(DH_KEY_LEN + AEAD_TAG_LEN, msg3.size))
            phase = 4
        }

        internal fun handshakeHash() = ss.handshakeHash()

        fun split(): Pair<CipherState, CipherState> {
            check(phase == 4)
            phase = 5
            val (c1, c2) = ss.split()
            return c2 to c1
        }
    }
}

class NoiseTransport(
    private val sendCipher: NoiseXX.CipherState,
    private val recvCipher: NoiseXX.CipherState,
) {
    data class EncryptedFrames(val streamId: Long, val frames: List<ByteArray>)

    private val lock = ReentrantLock()
    private val decoder = NoiseFraming.Decoder()
    private var nextStreamId = 1L
    private var dead = false
    private val emptyAd = ByteArray(0)

    fun encryptHttpRequest(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        headers: List<NoiseHeader> = emptyList(),
    ): EncryptedFrames = sendApplicationRequest(method, path, body, service, headers, endBody = true)

    fun startStreamRequest(
        method: String,
        path: String,
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        headers: List<NoiseHeader> = emptyList(),
    ): EncryptedFrames = sendApplicationRequest(method, path, ByteArray(0), service, headers, endBody = false)

    private fun sendApplicationRequest(
        method: String,
        path: String,
        body: ByteArray,
        service: NoiseServiceType,
        headers: List<NoiseHeader>,
        endBody: Boolean,
    ): EncryptedFrames = lock.withLock {
        check(!dead) { "NoiseTransport is dead" }
        try {
            val sid = nextStreamId++
            val frame = ServiceFrame(
                streamId = sid,
                value = ServiceFrameValue.Request(method, path, headers, body, endBody),
            )
            EncryptedFrames(sid, encryptFrameLocked(service, frame))
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    fun encryptBodyChunk(
        streamId: Long,
        data: ByteArray,
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        endBody: Boolean = false,
    ): List<ByteArray> = lock.withLock {
        check(!dead) { "NoiseTransport is dead" }
        try {
            val frame = ServiceFrame(streamId, ServiceFrameValue.BodyChunk(data, endBody))
            encryptFrameLocked(service, frame)
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    fun encryptReset(
        streamId: Long,
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        reason: String = "",
        code: NoiseResetCode = NoiseResetCode.CANCELLED,
    ): List<ByteArray> = lock.withLock {
        check(!dead) { "NoiseTransport is dead" }
        try {
            val frame = ServiceFrame(streamId, ServiceFrameValue.Reset(code, reason))
            encryptFrameLocked(service, frame)
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    fun decryptFrame(ciphertext: ByteArray): ServiceFrame? = lock.withLock {
        check(!dead) { "NoiseTransport is dead" }
        try {
            val plain = recvCipher.decryptWithAd(emptyAd, ciphertext)
            val reassembled = decoder.decode(plain) ?: return null
            val payload = NoiseEnvelope.decodeServiceResponse(reassembled)
            if (payload.isEmpty()) throw NoiseProtocolException("Empty ServiceResponse payload")
            NoiseEnvelope.decodeServiceFrame(payload)
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    private fun encryptFrameLocked(service: NoiseServiceType, frame: ServiceFrame): List<ByteArray> {
        val frameBytes = NoiseEnvelope.encodeServiceFrame(frame)
        val reqBytes = NoiseEnvelope.encodeServiceRequest(service, frameBytes)
        val protoFrames = NoiseFraming.encodeNoiseFrames(reqBytes)
        return protoFrames.map { sendCipher.encryptWithAd(emptyAd, it) }
    }
}
