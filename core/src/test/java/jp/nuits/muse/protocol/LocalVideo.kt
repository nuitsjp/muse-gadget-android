package jp.nuits.muse.protocol

import jp.nuits.muse.rtc.RealtimeVideoCall
import jp.nuits.muse.rtc.VideoCallEvent
import jp.nuits.muse.rtc.VideoH264Sink
import kotlinx.coroutines.*
import java.io.IOException

/** A local media endpoint performs ICE over real sockets, then sends synthetic Opus and H.264. */
internal suspend fun LinkSession.exerciseVideo() {
    for (case in listOf(
        "user_hangup", "cancel", "bye", "idle_timeout", "ice_cancel", "media", "bad_ack", "join_timeout",
        "race", "finite_error", "live_error", "bad_join", "ice_timeout", "bad_endpoint", "endpoint_timeout", "overall_timeout",
    )) {
        check(request("GET", "/test/video/$case").first == 200)
        val connected = CompletableDeferred<String>()
        var units = 0
        val video = object : VideoH264Sink {
            override val needsKeyframe = false
            override fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?) {
                units++
                if (case == "media") throw IOException("Broken display")
            }
        }
        var retries = 0
        val call = RealtimeVideoCall(this, device.nodeId, video,
            threadId = if (case in listOf("user_hangup", "cancel")) null else "side-映像",
            readyTimeoutSec = if (case in listOf("ice_timeout", "join_timeout")) 0.4 else 3.0,
            overallTimeoutSec = if (case in listOf("endpoint_timeout", "overall_timeout")) 0.5 else 5.0,
            mediaTimeoutSec = if (case == "bye") 0.3 else 3.0,
            idleTimeoutSec = if (case in listOf("idle_timeout", "media", "race", "live_error")) 0.35 else 5.0,
            onEvent = { if (it is VideoCallEvent.Connected) connected.complete(it.transport) },
            onRemoteCleanupFailed = { _, _ -> retries++ })
        val source = object : VoicePcmSource {
            var read = false
            override val realtime = case == "live_error"
            override suspend fun nextFrame(): ByteArray? {
                if (case != "media") awaitCancellation()
                if (read) return null
                read = true
                return ByteArray(982) { 5 }
            }
        }
        var flushes = 0
        var writes = 0
        val sink = object : VoicePcmSink {
            override val queueCapacityBytes = 0
            override val queuedBytes = 0
            override fun writePcm(pcm: ByteArray): Int {
                writes++
                if (case.endsWith("_error")) throw IOException("Output failed")
                return 0
            }
            override fun flushPcm(): Int { flushes++; return 0 }
        }
        withTimeout(5000) {
            val job = async { runCatching { call.run(source, sink) } }
            when (case) {
                "ice_cancel" -> {
                    while (request("GET", "/test/ice-state").first == 202 && !job.isCompleted) delay(20)
                    check(!connected.isCompleted)
                    call.requestHangup(case)
                }
                "user_hangup", "cancel", "bad_ack" -> {
                    while (!connected.isCompleted && !job.isCompleted) delay(5)
                    if (case == "cancel") job.cancelAndJoin() else call.requestHangup()
                }
            }
            if (case != "cancel") {
                val result = job.await()
                val error = result.exceptionOrNull()
                when (case) {
                    "bad_ack", "bad_join", "bad_endpoint", "finite_error" -> check(error is IOException) { "$case $result" }
                    "join_timeout", "ice_timeout", "endpoint_timeout" -> check(error is TimeoutCancellationException) { "$case $result" }
                    "bye" -> check(result.getOrThrow() == "media_lost" && call.stats!!.rtcp > 1)
                    "media", "race", "live_error" -> check(result.getOrThrow() == "idle_timeout") { "$case $result" }
                    else -> check(result.getOrThrow() == case) { "$case $result" }
                }
            }
            if (connected.isCompleted) {
                val path = connected.await()
                check(path in if (case == "race") listOf("udp4", "tcp") else if (case == "user_hangup" || case == "cancel")
                    listOf("tcp") else listOf("udp4"))
                check(call.stats!!.bytesIn > 0 && call.stats!!.plisSent > 0)
            }
            if (case == "media") {
                val stats = call.stats!!
                check(units == 1 && writes == 3 && call.videoStopped && call.videoFrames == 1L)
                check(stats.videoFrames == 2L && stats.rtpVideo == 2L && stats.rtpAudio == 4L)
                check(stats.lateAudio == 1L && stats.srtpErrors == 1L && stats.decodeErrors == 0L)
                check(call.summary().fps > 0 && call.summary().kbitPerSecond > 0)
            }
            if (case == "live_error") check(call.playbackError != null && writes > 1)
            check(call.endCallAcknowledged == (case !in listOf("bad_ack", "bad_endpoint", "endpoint_timeout"))) {
                "Unexpected cleanup in $case: ${call.cleanupError}"
            }
            check(retries == if (case == "bad_ack") 1 else 0)
            check(runCatching { call.run(source, sink) }.exceptionOrNull() is IllegalStateException)
            check(flushes == 1)
        }
    }
}
