package jp.nuits.muse.protocol

import jp.nuits.muse.rtc.*
import org.json.JSONObject
import java.security.MessageDigest
import java.security.cert.*
import java.util.Base64

private fun ByteArray.b64() = Base64.getEncoder().encodeToString(this)
private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
private fun JSONObject.bytes(key: String) = Base64.getDecoder().decode(getString(key))
private fun result(vararg fields: Pair<String, Any?>) = JSONObject(mapOf(*fields))
private fun assembled(data: ByteArray?) = result("done" to (data != null), "data" to data?.b64())

private fun vector(v: JSONObject): JSONObject {
    val scalar = v.getString("device_private_scalar_hex").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    val ecdh = PairingV5.computeP256Ecdh(PairingV5.keyPairFromScalar(scalar).private,
        PairingV5.b64UrlDecode(v.getString("mobile_pub")))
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

    val thash = MessageDigest.getInstance("SHA-256").digest(transcript.toByteArray(Charsets.UTF_8))

    val derived = PairingV5.deriveSessionKeys(
        ecdhSecret = ecdh,
        mobileNonce = PairingV5.b64UrlDecode(v.getString("mobile_nonce")),
        deviceNonce = PairingV5.b64UrlDecode(v.getString("device_nonce")),
        transcriptHash = thash,
    )
    return result("transcript" to transcript, "mobile_tx_hex" to derived.mobileTxKey.hex(),
        "mobile_rx_hex" to derived.mobileRxKey.hex(), "session_id" to PairingV5.b64UrlEncode(derived.sessionId))
}

private class Interop {
    private lateinit var initiator: NoiseXX.Initiator
    private lateinit var responder: NoiseXX.Responder
    private lateinit var states: Pair<NoiseXX.CipherState, NoiseXX.CipherState>
    private lateinit var pairing: PairingSession
    private val frames = NoiseFraming.Decoder()
    private val ble = BleFraming.ChunkAssembler()

    fun call(request: JSONObject): Any {
        val op = request.getString("op")
        if (op == "distrusted_root") {
            val der = request.bytes("payload")
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
            return try {
                checkMuseChain(listOf(cert))
                false
            } catch (_: CertificateException) {
                true
            }
        }
        val p = request.getJSONObject("payload")
        return when (op) {
            "local_voice" -> exerciseVoice(p)
            "wav" -> kotlinx.coroutines.runBlocking {
                val dir = java.nio.file.Files.createTempDirectory("pcm-interop").toFile()
                try {
                    val input = java.io.File(dir, "input.wav").apply { writeBytes(p.bytes("data")) }
                    val out = java.io.File(dir, "output.wav")
                    val sizes = mutableListOf<Int>()
                    check(runCatching { jp.nuits.muse.audio.WavAudio(input, input) }.isFailure)
                    jp.nuits.muse.audio.WavAudio(input, out).use { wav ->
                        while (true) {
                            val frame = wav.nextFrame() ?: break
                            sizes.add(frame.size)
                            wav.writePcm(frame)
                        }
                        wav.flushPcm()
                    }
                    result("output" to out.readBytes().b64(), "sizes" to sizes)
                } catch (_: IllegalArgumentException) {
                    result("invalid" to true)
                } finally {
                    dir.deleteRecursively()
                }
            }
            "local_link" -> exerciseLink(p.getInt("port"))
            "turns" -> {
                val scope = ReplayScope()
                val steps = p.getJSONArray("steps")
                var turn = MuseTurn("side", ownsChat = true, replayScope = scope)
                val snapshots = mutableListOf<JSONObject>()
                for (i in 0 until steps.length()) {
                    val step = steps.getJSONObject(i)
                    fun receipt() = ChatReceipt(step.getString("ack"), "side", isThread = true)
                    var changes = emptyList<TurnEvent>()
                    when (step.getString("op")) {
                        "open" -> turn = MuseTurn("side", ownsChat = true, replayScope = scope,
                            ignoreParentlessForMs = step.optLong("ignore"))
                        "event" -> changes = turn.feed(step.getJSONObject("value"))
                        "abandon" -> turn.abandonReply(step.getString("message_id"))
                        "ack" -> changes = turn.acknowledge(receipt(), step.optBoolean("follow_up"))
                        "expect" -> turn.expectFollowUp()
                        "retire" -> turn.retire()
                        "idle" -> scope.observeIdle(step.getJSONObject("value"), "side")
                        "stop" -> scope.retireRequest(receipt())
                    }
                    snapshots += result("replies" to turn.replies.map { listOf(it.messageId, it.text, it.done, it.bound, it.streamed) },
                        "events" to changes.map {
                            when (it) {
                                is ChatReply -> listOf("reply", it.messageId)
                                is AgentStatus -> listOf("status", it.activityCode, it.activityText)
                                is TaskFinished -> listOf("finished")
                            }
                        },
                        "complete" to turn.complete(), "terminal" to (turn.terminalStatus != null))
                }
                result("states" to snapshots)
            }
            "live" -> {
                val users = LiveUsers("chat")
                val view = LiveReplies("chat")
                val steps = p.getJSONArray("steps")
                val snapshots = mutableListOf<JSONObject>()
                for (i in 0 until steps.length()) {
                    val step = steps.getJSONObject(i)
                    val posted = when (step.getString("type")) {
                        "begin" -> { users.beginSend(); emptyList() }
                        "finish" -> users.finishSend(step.string("ack")?.let { ChatReceipt(it, "chat", step.string("alias")) })
                        else -> { view.feed(step); users.feed(step) }
                    }
                    snapshots += result("users" to posted, "replies" to view.replies.map {
                        listOf(it.messageId, it.text, it.streamed, it.done)
                    })
                }
                result("states" to snapshots)
            }
            "reply" -> {
                val turn = MuseTurn(ChatReceipt("note", null))
                val events = p.getJSONArray("events")
                for (i in 0 until events.length()) turn.feed(events.getJSONObject(i))
                result("texts" to turn.replies.map { it.text }, "done" to turn.replies.all { it.done })
            }
            "noise_init_start" -> {
                initiator = NoiseXX.Initiator().apply { initialize() }
                result("msg1" to initiator.writeMessage1().b64())
            }
            "noise_init_finish" -> {
                val data = initiator.readMessage2(p.bytes("msg2"))
                val msg = initiator.writeMessage3()
                val hash = initiator.handshakeHash().hex()
                states = initiator.split()
                result("msg3" to msg.b64(), "payload" to data.b64(), "hash" to hash)
            }
            "noise_resp_start" -> {
                responder = NoiseXX.Responder(p.bytes("payload")).apply { initialize() }
                result("msg2" to responder.readMessage1AndWriteMessage2(p.bytes("msg1")).b64())
            }
            "noise_resp_finish" -> {
                responder.readMessage3(p.bytes("msg3"))
                val hash = responder.handshakeHash().hex()
                states = responder.split()
                result("hash" to hash)
            }
            "noise_resp_encrypt", "noise_init_encrypt" ->
                result("ct" to states.first.encryptWithAd(p.bytes("ad"), p.bytes("pt")).b64())
            "noise_resp_decrypt", "noise_init_decrypt" ->
                result("pt" to states.second.decryptWithAd(p.bytes("ad"), p.bytes("ct")).b64())
            "noise_frames_encode" -> result("frames" to NoiseFraming.encodeNoiseFrames(
                p.bytes("data"), p.getLong("chunkId")).map { it.b64() })
            "noise_frames_decode" -> assembled(frames.decode(p.bytes("frame")))
            "envelope_encode_request" -> {
                val req = ServiceFrameValue.Request("POST", "/api/gadget/chat",
                    listOf(NoiseHeader("content-type", "application/json")), """{"hello":"世界"}""".toByteArray(), true)
                val frame = NoiseEnvelope.encodeServiceFrame(ServiceFrame(7, req))
                result("serviceRequest" to NoiseEnvelope.encodeServiceRequest(NoiseServiceType.GADGET, frame).b64())
            }
            "envelope_decode_response" -> {
                val frame = NoiseEnvelope.decodeServiceFrame(NoiseEnvelope.decodeServiceResponse(p.bytes("serviceResponse")))
                val r = frame.value as ServiceFrameValue.Response
                result("streamId" to frame.streamId, "status" to r.status, "body" to r.body.b64(), "endBody" to r.endBody)
            }
            "ble_encode" -> result("packets" to BleFraming.encodeChunks(p.bytes("data"), p.getInt("mtu")).map { it.b64() })
            "ble_feed" -> assembled(ble.feed(p.bytes("packet")))
            "pairing_vector_check" -> vector(p)
            "provision" -> provision(pairing, p)
            "pairing_hello" -> {
                pairing = PairingSession(p.getString("nodeId"), p.getString("deviceId"), p.getString("mac"),
                    p.getString("firmware"), p.getString("sdkToken"))
                pairing.handleHello(p.getJSONObject("hello"))
            }
            "pairing_client_finished" -> {
                val gen = pairing.handleClientFinished(JSONObject(pairing.decrypt(p)))
                result("confirmed" to pairing.encryptStatus("pairing_confirmed", gen))
            }
            "linux_service" -> kotlinx.coroutines.runBlocking {
                var current = 0L
                val gate = WakeGate({ current }, { 0.0 })
                val apps = p.getJSONArray("apps")
                val values = (0 until apps.length()).map { index ->
                    runCatching { validateAppId(apps.getString(index)) }.getOrNull() ?: JSONObject.NULL
                }
                val attempts = p.getJSONArray("attempts")
                val sent = mutableListOf<Int>()
                for (i in 0 until attempts.length()) {
                    val row = attempts.getJSONArray(i)
                    current = row.getLong(0) * 1000
                    gate.request(row.getString(1), row.getString(2)) {
                        sent.add(i)
                        WakeVmAnswer(row.getInt(3), (row.opt(4) as? Number)?.toDouble())
                    }
                }
                val policy = p.getJSONArray("policy")
                val backoff = ReconnectDelay()
                val delays = mutableListOf<Long>()
                for (index in 0 until policy.length()) {
                    when (policy.getString(index)) {
                        "reset" -> { backoff.reset(); continue }
                        "auth" -> backoff.floor = 15_000
                    }
                    delays.add(backoff.take())
                }
                result("apps" to values, "sent" to sent, "delays" to delays)
            }
            "vm_select_check" -> {
                val rows = p.getJSONArray("vms")
                val vms = List(rows.length()) {
                    val v = rows.getJSONObject(it)
                    MuseVmEntry(v.optString("vm_url"), "", v.optString("vm_name"), v.optString("vm_id"), v.optBoolean("is_default"))
                }
                val vm = MuseApi.selectVm(vms, p.optString("preferred"))!!
                result("vm_name" to vm.vmName, "session_id" to MuseApi.vmSessionId(vm).ifEmpty { JSONObject.NULL })
            }
            "rtc" -> {
                val session = SrtpSession(p.bytes("key"))
                val offer = RtcJoin.buildJoin("thread", "edge.example", 443, RtcJoin.ENDPOINT_TYPES.getValue("HATCH"), true)
                val (packet, id) = RtcStun.bindingRequest("server:client", "password", 1234, 5678L)
                result("rtp" to session.protectRtp(p.bytes("rtp")).b64(), "rtcp" to session.protectRtcp(p.bytes("rtcp")).b64(),
                    "stun" to packet.b64(), "id" to id.b64(), "join" to offer.payload.b64(), "sid" to offer.clientSessionId,
                    "transaction" to offer.transactionId, "key" to offer.srtpKey.b64())
            }
            "resample" -> {
                val pcm = p.bytes("pcm")
                val down = Pcm48To24Downsampler()
                val up = Pcm24To48Upsampler()
                val first = pcm.copyOfRange(0, 246)
                val rest = pcm.copyOfRange(first.size, pcm.size)
                result("down" to (down.feed(first) + down.feed(rest)).b64(),
                    "up" to (up.feed(first) + up.feed(rest)).b64())
            }
            "voice" -> {
                val gate = ReplyGate()
                val events = p.getJSONArray("events")
                val words = mutableListOf<Int>()
                val audio = mutableListOf<Int>()
                val flushes = mutableListOf<List<Boolean>>()
                for (i in 0 until events.length()) {
                    val ev = events.getJSONObject(i)
                    gate.onEvent(ev)
                    audio.add(if (ev.optString("type", "") == "continuous_audio_video.delta") gate.audioVerdict(ev) else -1)
                    words.add(gate.wordsVerdict())
                    val (fp, fw) = gate.takeFlush()
                    flushes.add(listOf(fp, fw))
                }
                result(
                    "rate" to RealtimeVoiceCall.SAMPLE_RATE,
                    "words" to words,
                    "audio" to audio,
                    "flushes" to flushes,
                )
            }
            else -> error(op)
        }
    }
}

fun main() {
    val cli = Interop()
    val writer = System.out.bufferedWriter(Charsets.UTF_8)
    System.`in`.bufferedReader(Charsets.UTF_8).forEachLine {
        writer.write(result("ok" to true, "data" to cli.call(JSONObject(it))).toString())
        writer.newLine()
        writer.flush()
    }
}
