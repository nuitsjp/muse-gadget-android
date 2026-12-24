package jp.nuits.muse.rtc

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

// ---------------------------------------------------------------------------
// RTP parsing, H.264 depacketization (RFC 6184), SPS parser & RTCP PLI
// Matches downloads/muse-gadget-sdk/linux/src/musegadget/rtc/rtp.py
// ---------------------------------------------------------------------------

data class RtpPacket(
    val payloadType: Int,
    val marker: Boolean,
    val seq: Int,
    val timestamp: Long,
    val ssrc: Long,
    val payload: ByteArray,
)

object RtpCodec {
    val START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)

    fun isRtcp(data: ByteArray): Boolean {
        if (data.size < 8) return false
        val pt = data[1].toInt() and 0xFF
        return pt in 192..223
    }

    /**
     * Inspects a decrypted (compound) RTCP packet per RFC 3550 and returns true if any
     * sub-packet is an RTCP BYE (PT = 203).
     */
    fun containsRtcpBye(plainRtcp: ByteArray): Boolean {
        var offset = 0
        while (offset + 4 <= plainRtcp.size) {
            val b0 = plainRtcp[offset].toInt() and 0xFF
            if ((b0 ushr 6) != 2) return false
            val pt = plainRtcp[offset + 1].toInt() and 0xFF
            val words = ((plainRtcp[offset + 2].toInt() and 0xFF) shl 8) or
                (plainRtcp[offset + 3].toInt() and 0xFF)
            val packetBytes = (words + 1) * 4
            if (packetBytes <= 0 || offset + packetBytes > plainRtcp.size) return false
            if (pt == 203) return true
            offset += packetBytes
        }
        return false
    }

    fun parseRtp(data: ByteArray): RtpPacket {
        if (data.size < 12) throw IllegalArgumentException("not RTP")
        val b0 = data[0].toInt() and 0xFF
        if ((b0 ushr 6) != 2) throw IllegalArgumentException("not RTP v2")
        var offset = 12 + 4 * (b0 and 0x0F)
        var end = data.size
        if (offset > end) throw IllegalArgumentException("bad RTP lengths")
        if ((b0 and 0x10) != 0) {
            if (offset + 4 > end) throw IllegalArgumentException("bad RTP extension length")
            val extWords = ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)
            offset += 4 + 4 * extWords
            if (offset > end) throw IllegalArgumentException("bad RTP extension length")
        }
        if ((b0 and 0x20) != 0) {
            val padding = data[data.size - 1].toInt() and 0xFF
            if (padding <= 0 || padding > end - offset) throw IllegalArgumentException("bad RTP padding length")
            end -= padding
        }
        val b1 = data[1].toInt() and 0xFF
        val hdr = ByteBuffer.wrap(data, 2, 10).order(ByteOrder.BIG_ENDIAN)
        val seq = hdr.short.toInt() and 0xFFFF
        val ts = hdr.int.toLong() and 0xFFFFFFFFL
        val ssrc = hdr.int.toLong() and 0xFFFFFFFFL
        return RtpPacket(
            payloadType = b1 and 0x7F,
            marker = (b1 and 0x80) != 0,
            seq = seq,
            timestamp = ts,
            ssrc = ssrc,
            payload = data.copyOfRange(offset, end),
        )
    }

    fun buildRtp(
        payloadType: Int,
        seq: Int,
        timestamp: Long,
        ssrc: Long,
        payload: ByteArray,
        marker: Boolean = false,
    ): ByteArray {
        val out = ByteBuffer.allocate(12 + payload.size).order(ByteOrder.BIG_ENDIAN)
        out.put(0x80.toByte())
        out.put((payloadType or (if (marker) 0x80 else 0)).toByte())
        out.putShort((seq and 0xFFFF).toShort())
        out.putInt((timestamp and 0xFFFFFFFFL).toInt())
        out.putInt((ssrc and 0xFFFFFFFFL).toInt())
        out.put(payload)
        return out.array()
    }

    fun buildPli(senderSsrc: Long, mediaSsrc: Long): ByteArray =
        ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .put(0x81.toByte())
            .put(206.toByte())
            .putShort(2)
            .putInt((senderSsrc and 0xFFFFFFFFL).toInt())
            .putInt((mediaSsrc and 0xFFFFFFFFL).toInt())
            .array()

    fun spsDimensions(accessUnit: ByteArray): Pair<Int, Int>? {
        val nals = splitAnnexBNals(accessUnit)
        for (nal in nals) {
            if (nal.isNotEmpty() && (nal[0].toInt() and 0x1F) == 7) {
                return try {
                    parseSps(nal.copyOfRange(1, nal.size))
                } catch (_: Exception) {
                    null
                }
            }
        }
        return null
    }

    fun splitAnnexBNals(accessUnit: ByteArray): List<ByteArray> {
        val nals = ArrayList<ByteArray>()
        var nalStart = -1
        var zeros = 0
        for (i in accessUnit.indices) {
            val byte = accessUnit[i].toInt()
            if (byte == 0) {
                zeros++
                continue
            }
            // Annex B permits both 00 00 01 and 00 00 00 01 in the same access unit.
            if (byte == 1 && zeros >= 2) {
                val end = i - zeros
                if (nalStart >= 0 && nalStart < end) nals.add(accessUnit.copyOfRange(nalStart, end))
                nalStart = i + 1
            }
            zeros = 0
        }
        if (nalStart >= 0 && nalStart < accessUnit.size) {
            nals.add(accessUnit.copyOfRange(nalStart, accessUnit.size))
        }
        return nals
    }

    private class BitReader(raw: ByteArray) {
        private val data: ByteArray
        private var pos = 0

        init {
            val out = ByteArrayOutputStream(raw.size)
            var i = 0
            while (i < raw.size) {
                if (i + 2 < raw.size && raw[i] == 0.toByte() && raw[i + 1] == 0.toByte() && raw[i + 2] == 3.toByte()) {
                    out.write(0)
                    out.write(0)
                    i += 3
                } else {
                    out.write(raw[i].toInt() and 0xFF)
                    i += 1
                }
            }
            data = out.toByteArray()
        }

        fun bit(): Int {
            val byteIdx = pos ushr 3
            if (byteIdx >= data.size) throw IndexOutOfBoundsException("SPS truncated")
            val v = ((data[byteIdx].toInt() and 0xFF) ushr (7 - (pos and 7))) and 1
            pos += 1
            return v
        }

        fun bits(n: Int): Int {
            var v = 0
            repeat(n) { v = (v shl 1) or bit() }
            return v
        }

        fun ue(): Int {
            var zeros = 0
            while (bit() == 0) {
                zeros += 1
                if (zeros > 31) throw IllegalArgumentException("malformed Exp-Golomb")
            }
            return ((1 shl zeros) - 1) + bits(zeros)
        }

        fun se(): Int {
            val v = ue()
            return if ((v and 1) != 0) (v + 1) / 2 else -(v / 2)
        }
    }

    private fun parseSps(data: ByteArray): Pair<Int, Int> {
        val b = BitReader(data)
        val profile = b.bits(8)
        b.bits(16)
        b.ue()
        var chroma = 1
        if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chroma = b.ue()
            if (chroma == 3) b.bit()
            b.ue()
            b.ue()
            b.bit()
            if (b.bit() != 0) {
                val count = if (chroma != 3) 8 else 12
                for (i in 0 until count) {
                    if (b.bit() != 0) {
                        var last = 8
                        var next = 8
                        val sz = if (i < 6) 16 else 64
                        repeat(sz) {
                            if (next != 0) {
                                next = (last + b.se() + 256) % 256
                            }
                            last = if (next != 0) next else last
                        }
                    }
                }
            }
        }
        b.ue()
        val pocType = b.ue()
        if (pocType == 0) {
            b.ue()
        } else if (pocType == 1) {
            b.bit()
            b.se()
            b.se()
            val cycle = b.ue()
            if (cycle > 255) throw IllegalArgumentException("malformed SPS")
            repeat(cycle) { b.se() }
        }
        b.ue()
        b.bit()
        val widthMbs = b.ue() + 1
        val heightUnits = b.ue() + 1
        val frameMbsOnly = b.bit()
        if (frameMbsOnly == 0) b.bit()
        b.bit()
        var width = widthMbs * 16
        var height = heightUnits * 16 * (2 - frameMbsOnly)
        if (b.bit() != 0) {
            val left = b.ue()
            val right = b.ue()
            val top = b.ue()
            val bottom = b.ue()
            val cropX = if (chroma == 1 || chroma == 2) 2 else 1
            val cropY = (if (chroma == 1) 2 else 1) * (2 - frameMbsOnly)
            width -= (left + right) * cropX
            height -= (top + bottom) * cropY
        }
        return width to height
    }
}

class H264Depacketizer {
    companion object {
        const val MAX_UNIT_BYTES = 2 * 1024 * 1024
        const val MAX_UNIT_NALS = 256
    }

    private val nals = ArrayList<ByteArray>()
    private var bytes = 0
    private var fu: ByteArrayOutputStream? = null
    private var expectedSeq: Int? = null
    private var broken = false
    var needsKeyframe: Boolean = true
        private set

    fun push(packet: RtpPacket): ByteArray? {
        if (expectedSeq != null && packet.seq != expectedSeq) {
            drop()
        }
        expectedSeq = (packet.seq + 1) and 0xFFFF
        if (!broken) {
            consume(packet.payload)
            if (bytes > MAX_UNIT_BYTES || nals.size > MAX_UNIT_NALS) {
                drop()
            }
        }
        if (!packet.marker) return null
        if (fu != null) drop()

        val finishedNals = ArrayList(nals)
        val wasBroken = broken
        nals.clear()
        bytes = 0
        fu = null
        broken = false

        if (wasBroken || finishedNals.isEmpty()) return null
        if (finishedNals.any { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 5 }) {
            needsKeyframe = false
        }
        if (needsKeyframe) return null

        val out = ByteArrayOutputStream(bytes + finishedNals.size * 4)
        for (nal in finishedNals) {
            out.write(RtpCodec.START_CODE)
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun drop() {
        nals.clear()
        bytes = 0
        fu = null
        broken = true
        needsKeyframe = true
    }

    private fun consume(payload: ByteArray) {
        if (payload.isEmpty()) return
        bytes += payload.size
        val b0 = payload[0].toInt() and 0xFF
        val kind = b0 and 0x1F
        when {
            kind in 1..23 -> nals.add(payload)
            kind == 24 -> { // STAP-A
                var offset = 1
                if (offset == payload.size) {
                    drop()
                    return
                }
                while (offset < payload.size) {
                    if (offset + 2 > payload.size) {
                        drop()
                        return
                    }
                    val size = ((payload[offset].toInt() and 0xFF) shl 8) or (payload[offset + 1].toInt() and 0xFF)
                    offset += 2
                    if (size == 0 || offset + size > payload.size) {
                        drop()
                        return
                    }
                    nals.add(payload.copyOfRange(offset, offset + size))
                    offset += size
                }
            }
            kind == 28 && payload.size >= 2 -> { // FU-A
                val b1 = payload[1].toInt() and 0xFF
                val start = (b1 and 0x80) != 0
                val end = (b1 and 0x40) != 0
                if (start) {
                    fu = ByteArrayOutputStream().apply {
                        write((b0 and 0xE0) or (b1 and 0x1F))
                    }
                }
                val curFu = fu
                if (curFu == null) {
                    drop()
                    return
                }
                if (payload.size > 2) {
                    curFu.write(payload, 2, payload.size - 2)
                }
                if (end) {
                    nals.add(curFu.toByteArray())
                    fu = null
                }
            }
        }
    }
}
