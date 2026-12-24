package jp.nuits.muse.protocol

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import jp.nuits.muse.rtc.H264Depacketizer
import jp.nuits.muse.rtc.JoinAnswer
import jp.nuits.muse.rtc.Pcm24To48Upsampler
import jp.nuits.muse.rtc.Pcm48To24Downsampler
import jp.nuits.muse.rtc.RtcJoin
import jp.nuits.muse.rtc.RtcMediaSession
import jp.nuits.muse.rtc.RtcStun
import jp.nuits.muse.rtc.RtpCodec
import jp.nuits.muse.rtc.SrtpException
import jp.nuits.muse.rtc.SrtpSession
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class ProtocolConformanceTest {

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0)
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun loadVectorJson(resourcePath: String): JSONObject {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream(resourcePath)) {
            "Missing test resource $resourcePath"
        }
        return JSONObject(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    @Test
    fun officialLinkPairingV5VectorsPassBitForBit() {
        val root = loadVectorJson("vectors/link_pairing_v5.json")
        val vectors = root.getJSONArray("vectors")
        assertEquals(5, vectors.length())

        for (i in 0 until vectors.length()) {
            val v = vectors.getJSONObject(i)
            val name = v.getString("name")
            val mobileKp = PairingV5.keyPairFromScalar(hexToBytes(v.getString("mobile_private_scalar_hex")))
            val deviceKp = PairingV5.keyPairFromScalar(hexToBytes(v.getString("device_private_scalar_hex")))

            val mobilePubBytes = PairingV5.encodeUncompressedP256PublicKey(mobileKp.public)
            val devicePubBytes = PairingV5.encodeUncompressedP256PublicKey(deviceKp.public)
            assertEquals("$name mobile_pub", v.getString("mobile_pub"), PairingV5.b64UrlEncode(mobilePubBytes))
            assertEquals("$name device_pub", v.getString("device_pub"), PairingV5.b64UrlEncode(devicePubBytes))

            val ecdh = PairingV5.computeP256Ecdh(deviceKp.private, mobilePubBytes)
            assertEquals("$name ecdh_secret", v.getString("ecdh_secret_hex"), bytesToHex(ecdh))

            val transcript = PairingV5.buildTranscript(
                community = v.getBoolean("community"),
                authEpoch = v.getInt("pairing_auth_epoch"),
                policy = v.getString("pairing_policy"),
                deviceId = v.getString("device_id"),
                nodeId = v.getString("node_id"),
                mac = v.getString("mac"),
                firmwareVersion = v.getString("firmware_version"),
                mobilePub = v.getString("mobile_pub"),
                devicePub = v.getString("device_pub"),
                mobileNonce = v.getString("mobile_nonce"),
                deviceNonce = v.getString("device_nonce"),
            )
            assertEquals("$name transcript", v.getString("transcript"), transcript)

            val thash = MessageDigest.getInstance("SHA-256").digest(transcript.toByteArray(Charsets.UTF_8))
            assertEquals("$name transcript_hash", v.getString("transcript_hash"), PairingV5.b64UrlEncode(thash))

            val derived = PairingV5.deriveSessionKeys(
                ecdhSecret = ecdh,
                mobileNonce = PairingV5.b64UrlDecode(v.getString("mobile_nonce")),
                deviceNonce = PairingV5.b64UrlDecode(v.getString("device_nonce")),
                transcriptHash = thash,
            )
            assertEquals("$name session_secret", v.getString("session_secret_hex"), bytesToHex(derived.sessionSecret))
            assertEquals("$name mobile_tx_key", v.getString("mobile_tx_key_hex"), bytesToHex(derived.mobileTxKey))
            assertEquals("$name mobile_rx_key", v.getString("mobile_rx_key_hex"), bytesToHex(derived.mobileRxKey))
            val sessionIdB64 = PairingV5.b64UrlEncode(derived.sessionId)
            assertEquals("$name session_id", v.getString("session_id"), sessionIdB64)

            val aad = PairingV5.recordAad(sessionIdB64, PairingV5.DIRECTION_TO_DEVICE, 0L)
            assertEquals("$name aad", v.getString("client_finished_aad"), String(aad, Charsets.UTF_8))

            val plain = PairingV5.aesGcmDecrypt(
                key = derived.mobileTxKey,
                nonce12 = PairingV5.recordNonce(PairingV5.DIRECTION_TO_DEVICE, 0L),
                ciphertext = PairingV5.b64UrlDecode(v.getString("client_finished_ciphertext")),
                tag = PairingV5.b64UrlDecode(v.getString("client_finished_tag")),
                aad = aad,
            )
            assertEquals("$name client_finished_plaintext", v.getString("client_finished_plaintext"), String(plain, Charsets.UTF_8))
        }
    }

    @Test
    fun pairingSessionEndToEndIncludesSdkTokenOnConfirmed() {
        val mobileKp = PairingV5.keyPairFromScalar(hexToBytes("0000000000000000000000000000000000000000000000000000000000000001"))
        val deviceKp = PairingV5.keyPairFromScalar(hexToBytes("0000000000000000000000000000000000000000000000000000000000000002"))
        val mobilePub = PairingV5.encodeUncompressedP256PublicKey(mobileKp.public)
        val mobileNonce = ByteArray(16) { it.toByte() }
        val deviceNonce = ByteArray(16) { (it + 16).toByte() }
        val testToken = "mgst_" + "A".repeat(43) // ends in 'A' which is valid canonical base64url

        val session = PairingSession(
            nodeId = "gadget-000001",
            deviceId = "hatch-link:02:00:00:00:00:01",
            mac = "02:00:00:00:00:01",
            firmwareVersion = "1.0.0",
            sdkToken = testToken,
            keyGenerator = { deviceKp },
            randomBytes = { deviceNonce },
        )

        val hello = JSONObject()
            .put("action", "pairing_client_hello")
            .put("version", 5)
            .put("pairing_auth", "none")
            .put("pairing_policy", "confirm_app")
            .put("mobile_pub", PairingV5.b64UrlEncode(mobilePub))
            .put("mobile_nonce", PairingV5.b64UrlEncode(mobileNonce))

        val ready = session.handleHello(hello)
        assertEquals("pairing_ready", ready.getString("type"))
        assertEquals("nvTyapSqQyZdB05npJn8Hw", ready.getString("session_id"))

        val env = JSONObject()
            .put("action", "pairing_encrypted")
            .put("session_id", "nvTyapSqQyZdB05npJn8Hw")
            .put("counter", "0")
            .put("ciphertext", "3M6fs3n6CsoKHYqTwICzefAmxtmWQpcxPDEscMbMsODAzADA")
            .put("tag", "q9aJrjbfUkpsijVR5qLiaQ")

        val decrypted = session.decrypt(env)
        val gen = session.handleClientFinished(JSONObject(decrypted))
        assertTrue(gen > 0)
        assertTrue(session.confirmed)

        val statusEnv = session.encryptStatus("pairing_confirmed", gen)
        assertNotNull(statusEnv)
        assertEquals("0", statusEnv!!.getString("counter"))
    }

    @Test
    fun officialVmSelectVectorsPass() {
        val cases = loadVectorJson("vectors/vm-select-v1.json")
            .getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name")
            val vmsArr = c.getJSONArray("vms")
            val vms = (0 until vmsArr.length()).map { j ->
                val o = vmsArr.getJSONObject(j)
                MuseVmEntry(
                    vmUrl = o.getString("vm_url"),
                    vmAuthToken = "tok",
                    vmName = o.getString("vm_name"),
                    vmId = o.getString("vm_id"),
                    isDefault = o.getBoolean("is_default"),
                )
            }
            val chosen = MuseApi.selectVm(vms, c.getString("preferred"))
            assertNotNull(name, chosen)
            val expect = c.getJSONObject("expect")
            assertEquals("$name vm_name", expect.getString("vm_name"), chosen!!.vmName)
            val expectedSid = if (expect.isNull("session_id")) "" else expect.getString("session_id")
            assertEquals("$name session_id", expectedSid, MuseApi.vmSessionId(chosen))
        }
    }

    @Test
    fun bleFramingChunksAndReassembles() {
        val payload = ByteArray(450) { (it * 7).toByte() }
        val packets = BleFraming.encodeChunks(payload, mtu = 64)
        assertTrue(packets.size > 1)
        val assembler = BleFraming.ChunkAssembler()
        var out: ByteArray? = null
        for (p in packets) {
            out = assembler.feed(p)
        }
        assertNotNull(out)
        assertArrayEquals(payload, out)
    }

    @Test
    fun noiseXXHandshakeAndTransportRoundTrip() {
        val initiator = NoiseXX.Initiator()
        val responder = NoiseXX.Responder("server-hello".toByteArray(Charsets.UTF_8))
        initiator.initialize()
        responder.initialize()

        val m1 = initiator.writeMessage1()
        val m2 = responder.readMessage1AndWriteMessage2(m1)
        val serverPayload = initiator.readMessage2(m2)
        assertEquals("server-hello", String(serverPayload, Charsets.UTF_8))
        val m3 = initiator.writeMessage3()
        responder.readMessage3(m3)

        val (cSend, cRecv) = initiator.split()
        val (sSend, sRecv) = responder.split()

        val clientTransport = NoiseTransport(cSend, cRecv)
        val enc = clientTransport.encryptHttpRequest(
            method = "POST",
            path = "/voice/end-call",
            body = """{"ok":true}""".toByteArray(Charsets.UTF_8),
            service = NoiseServiceType.DAEMON,
            headers = listOf(NoiseHeader("Content-Type", "application/json")),
        )
        assertEquals(1L, enc.streamId)
        assertEquals(1, enc.frames.size)

        // Simulate server decrypting request and sending response
        val plainReq = sRecv.decryptWithAd(ByteArray(0), enc.frames[0])
        val unwrapped = NoiseFraming.Decoder().decode(plainReq)
        assertNotNull(unwrapped)

        val respFrame = ByteArray(0).let {
            val respProto = NoiseProto.int32Field(1, 200) +
                NoiseProto.bytesField(3, """{"ok":true,"result":{"ok":true}}""".toByteArray()) +
                NoiseProto.boolField(4, true)
            val sf = NoiseProto.int64Field(1, 1L) + NoiseProto.delimitedField(3, respProto)
            val sr = NoiseProto.bytesField(1, sf)
            val nf = NoiseFraming.encodeNoiseFrames(sr)[0]
            sSend.encryptWithAd(ByteArray(0), nf)
        }

        val dec = clientTransport.decryptFrame(respFrame)
        assertNotNull(dec)
        assertEquals(1L, dec!!.streamId)
        val respVal = dec.value as ServiceFrameValue.Response
        assertEquals(200, respVal.status)
        assertTrue(respVal.endBody)
        assertEquals("""{"ok":true,"result":{"ok":true}}""", String(respVal.body, Charsets.UTF_8))
    }

    @Test
    fun sdkTokenValidationAndStateStore() {
        val valid = "mgst_" + "A".repeat(42) + "0"
        val invalid = "mgst_short"
        assertTrue(GadgetStateStore.isValidSdkToken(valid))
        assertFalse(GadgetStateStore.isValidSdkToken(invalid))

        val tmpDir = Files.createTempDirectory("muse-test").toFile()
        try {
            val store = GadgetStateStore(tmpDir)
            val id1 = store.loadOrCreateIdentity()
            val id2 = store.loadOrCreateIdentity()
            assertEquals(id1.mac, id2.mac)
            assertTrue(id1.bleName.startsWith("MuseGadget"))

            store.saveSdkToken(valid)
            assertEquals(valid, store.loadSdkToken())
            val fp = GadgetStateStore.sdkTokenFingerprint(valid)
            assertFalse(fp.contains("AAAA"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun srtpMatchesRfc3711AndLibsrtpKnownVectors() {
        // RFC 3711 B.3 key derivation test vectors
        val mk = hexToBytes("E1F97A0D3E018BE0D64FA32C06DE4139")
        val ms = hexToBytes("0EC675AD498AFEEBB6960B3AABE6")
        assertEquals(
            "C61E7A93744F39EE10734AFE3FF7A087",
            SrtpSession.deriveKey(mk, ms, 0, 16).joinToString("") { "%02X".format(it.toInt() and 0xFF) },
        )
        assertEquals(
            "30CBBC08863D8C85D49DB34A9AE1",
            SrtpSession.deriveKey(mk, ms, 2, 14).joinToString("") { "%02X".format(it.toInt() and 0xFF) },
        )

        // Exact libsrtp known-answer vectors from muse-gadget-sdk test_rtc_srtp.py
        val key30 = ByteArray(30) { it.toByte() }
        val rtpPkt = RtpCodec.buildRtp(111, 4660, 960L * 7L, 100L, "opus-payload-0123456789".toByteArray(Charsets.US_ASCII))
        val expectedProtected = hexToBytes("806f123400001a40000000649c5fa8537a5563ed445b2da0c83e0b8d1fa94d9f7f3e264882c67696106f276ab8")
        assertArrayEquals(expectedProtected, SrtpSession(key30).protectRtp(rtpPkt))
        assertArrayEquals(rtpPkt, SrtpSession(key30).unprotectRtp(expectedProtected))

        val pli = RtpCodec.buildPli(101L, 201L)
        val expectedPli = hexToBytes("81ce000200000065270b4d4180000001179c9c93e63b478aa918")
        assertArrayEquals(expectedPli, SrtpSession(key30).protectRtcp(pli))
        assertArrayEquals(pli, SrtpSession(key30).unprotectRtcp(expectedPli))

        // Replay & tamper rejection
        val rx = SrtpSession(key30)
        rx.unprotectRtp(expectedProtected)
        try {
            rx.unprotectRtp(expectedProtected)
            fail("Expected replay rejection")
        } catch (_: SrtpException) {
        }
        val tampered = expectedProtected.copyOf()
        tampered[20] = (tampered[20].toInt() xor 1).toByte()
        try {
            SrtpSession(key30).unprotectRtp(tampered)
            fail("Expected tamper rejection")
        } catch (_: SrtpException) {
        }
    }

    @Test
    fun annexBRecognizesMixedStartCodesWithoutSplittingEscapedBytes() {
        val unit = hexToBytes("00000001674200000301020000000168cb00000106050000016511")
        val nals = RtpCodec.splitAnnexBNals(unit)
        assertEquals(listOf("67420000030102", "68cb", "0605", "6511"), nals.map(::bytesToHex))
        assertArrayEquals(hexToBytes("6511"), RtpCodec.splitAnnexBNals(hexToBytes("0000016511")).single())
    }

    @Test
    fun rtcJoinAndStunAndH264DepacketizerWork() {
        val offer = RtcJoin.buildJoin(
            threadId = "thread-123",
            edgeHost = "edge.example.com",
            edgePort = 3478,
            vipType = RtcJoin.ENDPOINT_TYPES.getValue("HATCH"),
            video = true,
        )
        assertTrue(offer.payload.isNotEmpty())
        assertEquals(30, offer.srtpKey.size)
        assertEquals(4, offer.clientUfrag.length)
        assertEquals(16, offer.serverUfrag.length)

        // STUN Binding Request + simulated authenticated Binding Success response
        val pwd = offer.serverPwd
        val (req, txid) = RtcStun.bindingRequest("${offer.serverUfrag}:${offer.clientUfrag}", pwd, 0x6EFFFF00, 12345L, nominate = true)
        assertTrue(RtcStun.isStun(req))

        val respHdr = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
            .putShort(RtcStun.BINDING_SUCCESS.toShort())
            .putShort(24)
            .putInt(RtcStun.MAGIC)
            .put(txid)
            .array()
        val mac = Mac.getInstance("HmacSHA1").apply {
            init(SecretKeySpec(pwd.toByteArray(Charsets.UTF_8), "HmacSHA1"))
        }.doFinal(respHdr)
        val resp = respHdr + byteArrayOf(0x00, 0x08, 0x00, 0x14) + mac
        assertTrue(RtcStun.parseResponse(resp, txid, pwd))
        assertFalse(RtcStun.parseResponse(resp, txid, "wrong-password"))

        // H.264 FU-A IDR depacketization
        val depack = H264Depacketizer()
        assertTrue(depack.needsKeyframe)
        val fuStart = byteArrayOf(0x7C, 0x85.toByte(), 0x11, 0x22)
        val fuEnd = byteArrayOf(0x7C, 0x45, 0x33, 0x44)
        val p1 = RtpCodec.parseRtp(RtpCodec.buildRtp(127, 10, 90000L, 201L, fuStart, marker = false))
        val p2 = RtpCodec.parseRtp(RtpCodec.buildRtp(127, 11, 90000L, 201L, fuEnd, marker = true))
        assertEquals(null, depack.push(p1))
        val unit = depack.push(p2)
        assertNotNull(unit)
        assertFalse(depack.needsKeyframe)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22, 0x33, 0x44), unit)

        // 24k <-> 48k audio resampler roundtrip shape
        val pcm24 = ByteArray(1920)
        val up = Pcm24To48Upsampler().feed(pcm24)
        assertEquals(3840, up.size)
        val down = Pcm48To24Downsampler().feed(up)
        assertEquals(1920, down.size)
    }

    @Test
    fun preRollFrameBufferDiscardsWakeWordAndChimeBleedAndBoundsOverflow() {
        val buf = PreRollFrameBuffer(maxPreRollBytes = 6, maxStartupBytes = 8)
        buf.pushFrame(byteArrayOf(1, 2, 3, 4), 0)
        buf.pushFrame(byteArrayOf(5, 6, 7, 8), 1)
        assertNull(buf.pollTriggeredFrame())
        buf.startCapture()
        assertEquals(6, buf.preRollBytesAtTrigger)
        assertArrayEquals(byteArrayOf(3, 4), buf.pollTriggeredFrame())
        assertEquals(4, buf.backlogBytes())
        buf.reset()
        buf.pushFrame(byteArrayOf(1, 2), 30)
        buf.startCapture(includePreRoll = false, muteUntilElapsedMs = 500L)
        assertEquals(0, buf.preRollBytesAtTrigger)
        buf.pushFrame(byteArrayOf(99, 99), 499L)
        assertNull(buf.pollTriggeredFrame())
        buf.pushFrame(ByteArray(8), 500L)
        assertEquals(8, buf.backlogBytes())
        org.junit.Assert.assertThrows(jp.nuits.muse.wakeword.WakeWordBacklogException::class.java) {
            buf.pushFrame(ByteArray(2), 501L)
        }
        org.junit.Assert.assertThrows(jp.nuits.muse.wakeword.WakeWordBacklogException::class.java) {
            buf.pollTriggeredFrame()
        }
        buf.reset()
        assertNull(buf.pollTriggeredFrame())
    }

    @Test
    fun rtcpByeDetectionHandlesSingleAndCompoundPackets() {
        // Minimal RTCP Receiver Report (PT=201, length=1 -> 8 bytes)
        val rr = byteArrayOf(0x80.toByte(), 201.toByte(), 0x00, 0x01, 0x00, 0x00, 0x00, 0xC8.toByte())
        assertFalse(RtpCodec.containsRtcpBye(rr))

        // RTCP BYE (PT=203, SC=1, length=1 -> 8 bytes)
        val bye = byteArrayOf(0x81.toByte(), 203.toByte(), 0x00, 0x01, 0x00, 0x00, 0x00, 0xC8.toByte())
        assertTrue(RtpCodec.containsRtcpBye(bye))

        // Compound RR + BYE protected & unprotected over SRTCP
        val key30 = ByteArray(30) { (it + 3).toByte() }
        val protectedCompound = SrtpSession(key30).protectRtcp(rr + bye)
        assertTrue(RtpCodec.isRtcp(protectedCompound))
        val plainCompound = SrtpSession(key30).unprotectRtcp(protectedCompound)
        assertTrue(RtpCodec.containsRtcpBye(plainCompound))
    }

    @Test
    fun rtcMediaSessionConnectPropagatesCancellationWithoutWrappingAsIoException() = runBlocking {
        val offer = RtcJoin.buildJoin(
            threadId = null,
            edgeHost = "127.0.0.1",
            edgePort = 65530,
            vipType = RtcJoin.ENDPOINT_TYPES.getValue("HATCH"),
            video = true,
        )
        val answer = JoinAnswer(
            serverUfrag = offer.serverUfrag,
            status = 200,
            ipv4 = "127.0.0.1",
            ipv6 = "",
        )
        val session = RtcMediaSession(
            offer = offer,
            answer = answer,
            host = "127.0.0.1",
            port = 65530,
            onAudio48k = {},
            onVideoUnit = { _, _ -> },
        )

        var caught: Throwable? = null
        val deferred = async(Dispatchers.IO) {
            try {
                session.connect(this, timeoutMs = 10_000L)
            } catch (t: Throwable) {
                caught = t
                throw t
            }
        }
        delay(80L)
        deferred.cancel()
        try {
            deferred.await()
        } catch (_: CancellationException) {
        }
        assertTrue(
            "Cancelling ICE connect during hangup must throw CancellationException, got: $caught",
            caught is CancellationException,
        )
    }

    @Test
    fun avatarSyncDetectsRevisionUrlMissingAndLegacyManifestChanges() {
        val tmpDir = Files.createTempDirectory("muse-avatar-test").toFile()
        try {
            val existing = java.io.File(tmpDir, "still.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val urlA = "/api/gadget/identity/avatar?variant=base&media=image&appearance=dark"
            val urlB = "/api/gadget/identity/avatar?variant=alt&media=image&appearance=dark"

            // Unchanged revision, URL, and file -> skip download
            assertFalse(AvatarSync.shouldFetchAsset(urlA, urlA, existing, "100", "100"))
            // Changed revision with same URL -> re-download
            assertTrue(AvatarSync.shouldFetchAsset(urlA, urlA, existing, "200", "100"))
            // Same revision with changed URL -> re-download
            assertTrue(AvatarSync.shouldFetchAsset(urlB, urlA, existing, "100", "100"))
            // Legacy manifest without cached URL -> re-download once
            assertTrue(AvatarSync.shouldFetchAsset(urlA, "", existing, "100", "100"))
            // Missing or empty local file -> re-download
            assertTrue(AvatarSync.shouldFetchAsset(urlA, urlA, null, "100", "100"))
            val emptyFile = java.io.File(tmpDir, "empty.bin").apply { writeBytes(ByteArray(0)) }
            assertTrue(AvatarSync.shouldFetchAsset(urlA, urlA, emptyFile, "100", "100"))
            // Empty server revision -> re-check
            assertTrue(AvatarSync.shouldFetchAsset(urlA, urlA, existing, "", ""))
            // Absent remote URL -> do not fetch
            assertFalse(AvatarSync.shouldFetchAsset(null, urlA, existing, "200", "100"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
