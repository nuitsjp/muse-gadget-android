package jp.nuits.muse.rtc

import jp.nuits.muse.protocol.VoicePcmSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VideoStreamTest {
    private val key = byteArrayOf(0, 0, 0, 1, 0x65, 2)
    private val delta = byteArrayOf(0, 0, 1, 0x41, 3)

    @Test fun skipBrokenChainAndResumeAtKeyframe() {
        val release = CountDownLatch(1)
        val busy = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val bytes = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray) {
                busy.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                super.write(b)
                if (size() >= key.size + delta.size) drained.countDown()
            }
        }
        val stream = VideoStream(bytes, maxPending = 1)
        stream.writeUnit(delta, null)
        stream.writeUnit(key, null)
        assertTrue(busy.await(2, TimeUnit.SECONDS))
        stream.writeUnit(delta, null)
        stream.writeUnit(delta, null)
        assertTrue(stream.needsKeyframe)
        release.countDown()
        assertTrue(drained.await(2, TimeUnit.SECONDS))
        stream.writeUnit(delta, null)
        stream.writeUnit(key, null)
        stream.close()
        assertEquals(3L, stream.written)
        assertEquals(3L, stream.dropped)
        assertArrayEquals(key + delta + key, bytes.toByteArray())
    }

    @Test fun finishIsBoundedAndFailureIsObservable() {
        val stuck = CountDownLatch(1)
        val stream = VideoStream(object : OutputStream() {
            override fun write(b: Int) {
                stuck.await()
                throw IOException("storage full")
            }
        })
        stream.writeUnit(key, null)
        assertFalse(stream.finish(10))
        stuck.countDown()
        assertTrue(stream.finish())
        assertEquals(1L, stream.dropped)
        assertThrows(IOException::class.java) { stream.close() }
    }

    @Test fun oneBrokenSinkDoesNotStopOthers() {
        val bad = object : VideoH264Sink {
            override val needsKeyframe = false
            override fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?) = throw IOException()
        }
        val bytes = ByteArrayOutputStream()
        val outputs = VideoOutputs(bad, VideoStream(bytes))
        outputs.writeUnit(key, null)
        outputs.writeUnit(delta, null)
        assertEquals(listOf(bad), outputs.failed)
        outputs.close()
        assertArrayEquals(key + delta, bytes.toByteArray())
        assertThrows(IOException::class.java) { VideoOutputs(bad).writeUnit(key, null) }
    }

    private class Done : Exception()
    private fun frames(live: Boolean, gatedCount: Int, threshold: Int, vararg frames: ByteArray, onSpeech: (Boolean) -> Unit = {}): List<ByteArray> {
        val sent = mutableListOf<ByteArray>()
        val source = object : VoicePcmSource {
            val data = frames.iterator()
            override suspend fun nextFrame() = if (data.hasNext()) data.next() else null
        }
        runBlocking {
            try {
                withTimeout(2000) {
                    VideoInput(threshold).pump(source, live, { sent.size < gatedCount }, { _, speech -> onSpeech(speech) }) {
                        sent.add(it.copyOf())
                        if (sent.size == 4) throw Done()
                    }
                }
            } catch (_: Done) { }
        }
        return sent
    }

    @Test fun videoCountsQuietSpeechOnlyAfter80ms() {
        val speech = mutableListOf<Boolean>()
        val pcm = ByteArray(1920) { if (it % 2 == 0) 154.toByte() else 0 }
        frames(true, 0, 0, pcm, pcm) { speech.add(it) }
        assertEquals(listOf(false, false, false, true), speech)
    }

    @Test fun finitePcmDoesNotLoseASampleAndContinuesAfterEof() {
        val input = ByteArray(964) { (it * 3).toByte() }
        val expected = Pcm24To48Upsampler().feed(input)
        val packets = frames(false, 1, 0, input.copyOfRange(0, 2), input.copyOfRange(2, input.size))
        assertArrayEquals(ByteArray(1920), packets.first())
        assertArrayEquals(expected.copyOf(3840), packets[1] + packets[2])
        assertArrayEquals(ByteArray(1920), packets.last())
    }

    @Test fun videoRetainsQuietAudioAfterSentSpeech() {
        val soft = ByteArray(1920) { 1 }
        val packets = frames(true, 0, 500, ByteArray(1920) { 3 }, soft)
        assertArrayEquals(soft, packets.last())
    }

    @Test fun liveGateDiscardsInputAndThresholdReplacesQuietFrames() {
        val audio = ByteArray(1920) { 3 }
        val packets = frames(true, 1, 0, audio)
        assertArrayEquals(ByteArray(1920), packets.first())
        assertArrayEquals(audio, packets[1])
        assertTrue(frames(false, 0, 1000, audio).all { it.contentEquals(ByteArray(1920)) })
        assertThrows(IllegalArgumentException::class.java) { VideoInput(32768) }
        assertThrows(IllegalArgumentException::class.java) { frames(true, 0, 0, byteArrayOf(1)) }
    }

    @Test fun rtpRejectsMalformedExtensionAndPaddingAndStapADropsWholeUnit() {
        // Extension header truncated (< 4 bytes) and extension body overflowing packet
        val shortExt = ByteArray(14).also { it[0] = 0x90.toByte() }
        assertThrows(IllegalArgumentException::class.java) { RtpCodec.parseRtp(shortExt) }
        val longExt = ByteArray(16).also { it[0] = 0x90.toByte(); it[15] = 2 }
        assertThrows(IllegalArgumentException::class.java) { RtpCodec.parseRtp(longExt) }
        // Padding = 0 and padding exceeding remaining payload
        val zeroPad = ByteArray(14).also { it[0] = 0xA0.toByte(); it[13] = 0 }
        assertThrows(IllegalArgumentException::class.java) { RtpCodec.parseRtp(zeroPad) }
        val bigPad = ByteArray(14).also { it[0] = 0xA0.toByte(); it[13] = 5 }
        assertThrows(IllegalArgumentException::class.java) { RtpCodec.parseRtp(bigPad) }
        // Valid extension + padding
        val valid = ByteArray(24).also {
            it[0] = 0xB0.toByte() // v2, X=1, P=1
            it[1] = 111
            it[15] = 1 // 1 word = 4 bytes extension payload -> offset = 12 + 4 + 4 = 20
            it[20] = 0x42
            it[21] = 0x43
            it[23] = 2 // 2 bytes padding -> end = 22
        }
        assertArrayEquals(byteArrayOf(0x42, 0x43), RtpCodec.parseRtp(valid).payload)

        // Malformed STAP-A must drop the entire access unit, even if a valid IDR preceded it
        fun pkt(seq: Int, marker: Boolean, payload: ByteArray) = RtpPacket(127, marker, seq, 0, 1, payload)
        val idr = byteArrayOf(0x65, 1, 2)
        val badStapCases = listOf(
            byteArrayOf(24), // empty STAP-A
            byteArrayOf(24, 0, 3, 0x65, 1, 2, 0x7F), // trailing 1 byte
            byteArrayOf(24, 0, 3, 0x65, 1, 2, 0, 0), // zero-length NAL
            byteArrayOf(24, 0, 3, 0x65, 1, 2, 0, 5, 1, 2), // truncated NAL
        )
        for (bad in badStapCases) {
            val dep = H264Depacketizer()
            assertNull(dep.push(pkt(1, false, idr)))
            assertNull(dep.push(pkt(2, true, bad)))
            assertTrue(dep.needsKeyframe)
        }
    }

    @Test fun mediaDnsFallbackUsesAdvertisedAddressesAndFailsWithoutThem() = runBlocking {
        val offer = RtcJoin.buildJoin(threadId = null, edgeHost = "unreachable.invalid", edgePort = 9, vipType = 1, video = true)
        val noIpAnswer = JoinAnswer(serverUfrag = "srv-u", status = 0, ipv4 = "", ipv6 = "")
        val failSession = RtcMediaSession(
            offer, noIpAnswer, "unreachable.invalid", 9, {}, { _, _ -> },
            resolveHost = { throw java.net.UnknownHostException("dns down") },
        )
        val start = System.nanoTime()
        val err = runCatching { failSession.connect(this, timeoutMs = 5_000L) }.exceptionOrNull()
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertTrue(err is IOException)
        assertTrue("Expected fast failure without advertised IP, took ${elapsedMs}ms", elapsedMs < 3_000L)

        // When DNS fails but answer supplies 127.0.0.1, connect falls back to the advertised IP.
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            val connected = java.util.concurrent.atomic.AtomicBoolean(false)
            val acceptor = Thread {
                try {
                    server.soTimeout = 2_000
                    server.accept().use {
                        connected.set(true)
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }
            val withIpOffer = RtcJoin.buildJoin(threadId = null, edgeHost = "unreachable.invalid", edgePort = server.localPort, vipType = 1, video = true)
            val withIpAnswer = JoinAnswer(serverUfrag = "srv-u", status = 0, ipv4 = "127.0.0.1", ipv6 = "")
            val fallbackSession = RtcMediaSession(
                withIpOffer, withIpAnswer, "unreachable.invalid", server.localPort, {}, { _, _ -> },
                udp = false, tcp = true,
                resolveHost = { throw java.net.UnknownHostException("dns down") },
            )
            runCatching { fallbackSession.connect(this, timeoutMs = 400L) }
            fallbackSession.close()
            acceptor.join(1_000L)
            assertTrue("Expected TCP fallback to advertised 127.0.0.1", connected.get())
        }
    }
}
