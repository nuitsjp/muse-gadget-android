package jp.nuits.muse.protocol

import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** Only synthetic audio and a loopback Noise connection. */
internal fun exerciseVoice(p: JSONObject): JSONObject = runBlocking {
    val client = OkHttpClient()
    val stop = CompletableDeferred<Unit>()
    var owned = true
    val link = LinkSession(
        "localhost", "vm", "synthetic", DeviceDescription("test", "test", "1", guide = "guide"),
        registerDevice = false, httpClient = client, ownerGuard = { owned },
        noiseUrlOverride = "ws://127.0.0.1:${p.getInt("port")}/v1/noise",
    )
    val transport = launch { link.run(stop) }
    val results = JSONObject()
    try {
        link.waitTransportReady(5_000)
        val cases = p.getJSONArray("cases")
        for (caseIndex in 0 until cases.length()) {
            val spec = cases.getJSONObject(caseIndex)
            val name = spec.getString("name")
            val result = JSONObject()
            val events = JSONArray()
            val output = JSONArray()
            var flushes = 0
            val sink = object : VoicePcmSink {
                override val queueCapacityBytes = 8192
                override val queuedBytes get() = if (name == "flush-observer") queueCapacityBytes else 0
                override fun writePcm(pcm: ByteArray): Int {
                    output.put(Base64.getEncoder().encodeToString(pcm))
                    return 0
                }
                override fun flushPcm(): Int {
                    flushes++
                    if (name == "sink-failure") error("sink")
                    return queuedBytes
                }
            }
            lateinit var call: RealtimeVoiceCall
            val input = object : VoicePcmSource {
                override val realtime get() = name == "held"
                private var index = 0
                override suspend fun nextFrame(): ByteArray? {
                    if (name == "cancel") awaitCancellation()
                    if (name !in setOf("held", "finite", "threshold")) return null
                    if (++index > 4) return null
                    if (name == "held" && index == 4 || name == "finite" && index == 1) {
                        check(call.held)
                        link.request("GET", "/release-$name")
                        withTimeout(1_000) { while (call.held) yield() }
                    }
                    delay(10)
                    return if (name == "threshold") ByteArray(1920) { 1 } else ByteArray(1920) { index.toByte() }
                }
            }
            val cancel = CompletableDeferred<Unit>()
            call = RealtimeVoiceCall(
                link, name, threadId = spec.opt("thread") as? String,
                screen = name == "side", collectMicStats = true,
                device = if (name == "side") "test-1" else null,
                timezone = if (name == "side") "Asia/Tokyo" else null,
                micThreshold = if (name == "threshold") 400 else 0,
                overallTimeoutSec = if (name == "overall") 0.15 else 5.0,
                idleTimeoutSec = if (name == "idle") 0.1 else 45.0,
                readyTimeoutSec = if (name == "timeout") 0.2 else 3.0,
                cleanupTimeoutSec = if (name == "drain" || name == "no-ack") 0.35 else 2.0,
                speechTimeoutSec = if (name == "no-speech") 0.08 else null,
                onRemoteCleanupFailed = { id, body ->
                    val end = JSONObject(body.decodeToString())
                    check(id == end.getString("call_id"))
                    result.put("retry", end)
                },
            ) { event ->
                if (event is VoiceCallEvent.Ready) {
                    if (name == "cancel") cancel.complete(Unit)
                    if (name == "new-owner") owned = false
                }
                if (event is VoiceCallEvent.AudioChunk) events.put("audio:${event.responseId}:${event.offset}")
                else if (event !is VoiceCallEvent.AudioLevel) events.put(event.toString())
                if (name == "flush-observer" && event is VoiceCallEvent.PlaybackFlushed) error("observer")
                if (name == "ready-observer" && event is VoiceCallEvent.Ready) error("observer")
            }
            try {
                val reason = if (name == "cancel") {
                    val task = async { call.run(input, sink) }
                    withTimeout(2000) { cancel.await() }
                    task.cancel(CancellationException("user cancel"))
                    task.await()
                } else call.run(input, sink)
                result.put("reason", reason)
            } catch (e: Exception) {
                result.put("error", e.message ?: e.javaClass.simpleName)
            }
            check(runCatching { call.run(input, sink) }.exceptionOrNull() is IllegalStateException)
            result.put("thread", call.threadId).put("session", call.sessionId)
                .put("ack", call.endCallAcknowledged).put("drain", call.mediaDrainIncomplete)
                .put("errors", call.advisoryErrorCount).put("cleanup", call.cleanupError?.message)
                .put("sent", call.micStats!!.sentSamples).put("muted", call.micStats!!.mutedSamples)
            results.put(name, result.put("events", events).put("flushes", flushes).put("output", output))
        }
    } finally {
        stop.complete(Unit)
        transport.join()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
    results
}
