package jp.nuits.muse.protocol

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.sqrt

sealed class VoiceCallEvent {
    data object Ready : VoiceCallEvent()
    data class WorkingChanged(val working: Boolean) : VoiceCallEvent()
    data class TranscriptDelta(val responseId: String?, val text: String) : VoiceCallEvent()
    data class TranscriptDone(val responseId: String?, val text: String) : VoiceCallEvent()
    data class AudioLevel(val micRms: Int, val speaking: Boolean) : VoiceCallEvent()
    data class ResponseStarted(val responseId: String?) : VoiceCallEvent()
    data class ResponseDone(val responseId: String?, val status: String?) : VoiceCallEvent()
    /** Offset is measured in 24 kHz samples for this response. */
    data class AudioChunk(val responseId: String?, val offset: Long, val pcm: ByteArray) : VoiceCallEvent()
    data class PlaybackFlushed(val responseIds: List<String?>) : VoiceCallEvent()
    data object InputSuppressed : VoiceCallEvent()
}

interface VoicePcmSource {
    /** Reads the next 24 kHz mono PCM16LE frame (up to 1920 bytes = 960 samples). Null = EOF. */
    suspend fun nextFrame(): ByteArray?
    /** Live capture drops gated input. A finite source waits while the gate is closed. */
    val realtime: Boolean get() = false
    /** Non-null only after local activation. Its pre-roll never counts as post-wake speech. */
    val wakePreRollBytes: Int? get() = null
    /** Queued pre-roll / startup backlog bytes, or null if live unqueued capture. */
    fun backlogBytes(): Int? = null
    /** Capture latency in ms from microphone to nextFrame(); capped at MAX_DEVICE_LATENCY_MS. */
    val inputLatencyMs: Long get() = 0L
}

interface VoicePcmSink {
    /** Maximum bytes the hardware/playback queue holds. */
    val queueCapacityBytes: Int
    /** Currently queued unplayed bytes. */
    val queuedBytes: Int
    /** Playback latency in ms after queuedBytes stops counting audio; capped at MAX_DEVICE_LATENCY_MS. */
    val outputLatencyMs: Long get() = 0L
    /** Enqueues 24 kHz mono PCM16LE bytes and returns total bytes currently queued. */
    fun writePcm(pcm: ByteArray): Int
    /** Immediately stops and discards queued audio, returning discarded byte count. */
    fun flushPcm(): Int
}

internal fun safeDeviceLatencyMs(read: () -> Long): Long =
    runCatching(read).getOrDefault(0L).coerceIn(0L, RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS)

class ReplyGate {
    companion object {
        const val MAX_IDS = 128
        const val STALE = 0
        const val WAITING = 1
        const val PLAYING = 2
        const val CONTINUING = 3

        const val VERDICT_DROP = 0
        const val VERDICT_HOLD = 1
        const val VERDICT_PLAY = 2

        fun identifier(value: Any?): String? {
            val s = value as? String ?: return null
            if (s.isEmpty() || '\u0000' in s) return null
            return if (s.length <= 128 && Charsets.UTF_8.newEncoder().canEncode(s) &&
                s.encodeToByteArray().size <= 128) s else null
        }

        fun providerId(event: JSONObject): String? {
            if (event.optString("type", "") != "continuous_audio_video.delta") return null
            return identifier(event.opt("response_id"))
        }
    }

    val ids = LinkedHashMap<String, Int>()
    private val items = HashSet<String>()
    var fenced = false
        private set
    var item: String? = null
        private set
    var confirmed = false
        private set
    var blocked = false
        private set
    private var turnFresh = false
    private var flushPlaying = false
    private var flushWaiting = false
    var openResponse: String? = null
        private set
    private var wordsFenced = false
    var wordsIds = mutableListOf<String>()
        private set

    val waiting: Boolean
        get() = ids.values.any { it == WAITING }

    val playing: Boolean
        get() = ids.values.any { it == PLAYING || it == CONTINUING }

    val holding: Boolean
        get() = fenced && item != null && !blocked && !confirmed

    fun interrupt(newItem: String? = null) {
        fenced = true
        wordsFenced = true
        for (k in ids.keys.toList()) {
            ids[k] = STALE
        }
        item = newItem
        confirmed = false
        blocked = false
        turnFresh = false
        openResponse = null
        flushPlaying = true
        flushWaiting = true
    }

    private fun replaceStates(targets: Set<Int>, replacement: Int) {
        for ((k, v) in ids.entries) {
            if (v in targets) ids[k] = replacement
        }
    }

    fun takeFlush(): Pair<Boolean, Boolean> {
        val res = flushPlaying to flushWaiting
        flushPlaying = false
        flushWaiting = false
        return res
    }

    fun onEvent(event: JSONObject) {
        when (event.optString("type", "")) {
            "input_audio_buffer.speech_started" -> {
                val itId = identifier(event.opt("item_id"))
                if (itId != null) {
                    if (itId in items) return
                    check(items.size < MAX_IDS) { "Too many caller input identities" }
                    items.add(itId)
                }
                interrupt(itId)
            }
            "hatch.voice.turn_started" -> {
                val itId = identifier(event.opt("item_id"))
                val curItem = item
                if (curItem == null || itId == null || identifier(event.opt("submission_message_id")) == null) {
                    return
                }
                if (itId != curItem) {
                    flushWaiting = flushWaiting || waiting
                    flushPlaying = flushPlaying || ids.values.any { it == CONTINUING }
                    replaceStates(setOf(WAITING, CONTINUING), STALE)
                    blocked = true
                    turnFresh = false
                    return
                }
                val hadReply = waiting || playing
                replaceStates(setOf(WAITING, CONTINUING), PLAYING)
                confirmed = true
                blocked = false
                turnFresh = !hadReply
            }
            "hatch.voice.input_suppressed" -> {
                if (item != null && identifier(event.opt("item_id")) == item) {
                    interrupt(null)
                }
            }
            "response.created", "response.done", "response.completed" -> {
                val kind = event.optString("type", "")
                if (kind == "response.created") {
                    wordsFenced = false
                    wordsIds = mutableListOf()
                }
                val respId = identifier(event.optJSONObject("response")?.opt("id"))
                if (respId != null) {
                    if (kind == "response.created") {
                        openResponse = respId
                    } else if (respId == openResponse) {
                        openResponse = null
                    }
                }
            }
        }
    }

    fun wordsVerdict(): Int {
        if (wordsFenced) return VERDICT_DROP
        if (wordsIds.isNotEmpty()) {
            val states = wordsIds.mapNotNull { ids[it] }.toSet()
            if (PLAYING in states || CONTINUING in states) return VERDICT_PLAY
            return if (WAITING in states) VERDICT_HOLD else VERDICT_DROP
        }
        if (fenced && (item == null || blocked)) return VERDICT_DROP
        return if (holding) VERDICT_HOLD else VERDICT_PLAY
    }

    fun audioVerdict(event: JSONObject): Int {
        val respId = providerId(event) ?: return if (fenced) VERDICT_DROP else VERDICT_PLAY
        val existing = ids[respId]
        if (existing != null) {
            return when (existing) {
                WAITING -> VERDICT_HOLD
                STALE -> VERDICT_DROP
                else -> VERDICT_PLAY
            }
        }
        check(ids.size < MAX_IDS) { "Too many provider response identities" }
        val state = when {
            !fenced -> PLAYING
            item == null || blocked -> STALE
            confirmed -> {
                flushPlaying = flushPlaying || playing
                replaceStates(setOf(PLAYING, CONTINUING), STALE)
                val s = if (turnFresh) PLAYING else CONTINUING
                turnFresh = false
                s
            }
            else -> {
                flushWaiting = flushWaiting || waiting
                replaceStates(setOf(WAITING), STALE)
                WAITING
            }
        }
        ids[respId] = state
        wordsIds.add(respId)
        return when (state) {
            WAITING -> VERDICT_HOLD
            STALE -> VERDICT_DROP
            else -> VERDICT_PLAY
        }
    }
}

class RealtimeVoiceCall(
    private val session: LinkSession,
    private val deviceId: String,
    private val silenceTimer: CallSilenceTimer? = null,
    threadId: String? = null,
    private val screen: Boolean = false,
    private val halfDuplex: Boolean = true,
    micThreshold: Int = 0,
    idleTimeoutSec: Double = 45.0,
    overallTimeoutSec: Double = 300.0,
    readyTimeoutSec: Double = 35.0,
    cleanupTimeoutSec: Double = 10.0,
    speechTimeoutSec: Double? = null,
    speechAfterBytes: Long = 0,
    collectMicStats: Boolean = false,
    private val device: String? = null,
    private val timezone: String? = null,
    onRemoteCleanupFailed: ((callId: String, bodyBytes: ByteArray) -> Unit)? = null,
    private val onEvent: (VoiceCallEvent) -> Unit = {},
) {
    init {
        require(device == null || device.matches(Regex("[a-z0-9-]{1,31}"))) { "Invalid device" }
        require(timezone == null || timezone.matches(Regex("[A-Za-z0-9_+/-]{1,63}"))) { "Invalid timezone" }
    }

    companion object {
        const val SAMPLE_RATE = 24000
        const val FRAME_SAMPLES = 960
        const val FRAME_BYTES = FRAME_SAMPLES * 2 // 1920 bytes = 40 ms
        const val FRAME_MS = 40L
        const val CATCH_UP_RATE = 3.0
        const val MAX_AUDIO_BYTES = SAMPLE_RATE * 2 * 4
        const val MAX_PLAYBACK_BYTES = SAMPLE_RATE * 2 * 5
        const val SETTLE_MS = 200L
        const val MAX_DEVICE_LATENCY_MS = 2_000L

        fun pcmRms(pcm: ByteArray): Int {
            if (pcm.size < 2) return 0
            val count = pcm.size / 2
            var sumSq = 0.0
            val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) {
                val s = bb.short.toDouble()
                sumSq += s * s
            }
            return sqrt(sumSq / count).toInt()
        }

        fun extractAudioFromEvent(event: JSONObject): ByteArray? {
            val encoded = when (event.opt("type")) {
                "continuous_audio_video.delta" -> {
                    if (event.isNull("audio_delta")) return null
                    val audio = requireNotNull(event.optJSONObject("audio_delta")) { "Invalid audio delta" }
                    if (!audio.isNull("format")) {
                        val format = requireNotNull(audio.optJSONObject("format")) { "Invalid audio format" }
                        val type = if (format.has("type")) format.opt("type") else ""
                        require((type == "" || type == "audio/pcm") && (format.opt("rate") as? Number)?.toDouble() == 24000.0) {
                            "Expected PCM16LE mono 24 kHz"
                        }
                    }
                    require(!audio.has("num_channels") || (audio.opt("num_channels") as? Number)?.toDouble() == 1.0) { "Expected mono" }
                    audio.opt("audio_frames")
                }
                "response.output_audio.delta", "response.audio.delta" -> event.opt("delta")
                else -> return null
            }
            require(encoded is String && encoded.length <= (MAX_AUDIO_BYTES + 2) / 3 * 4 && encoded.length % 4 == 0) {
                "Invalid or oversized audio delta"
            }
            val pcm = Base64.getDecoder().decode(encoded)
            require(pcm.size % 2 == 0 && pcm.size <= MAX_AUDIO_BYTES) { "Invalid PCM16 length" }
            return pcm
        }
    }

    private val admission = CallAdmission(session, threadId, cleanupTimeoutSec, onRemoteCleanupFailed)
    private val idleMs = timeoutMs(idleTimeoutSec)
    private val overallMs = timeoutMs(overallTimeoutSec)
    private val readyMs = timeoutMs(readyTimeoutSec)
    private val mic = MicInput(micThreshold, collectMicStats, speechTimeoutSec, speechAfterBytes)
    private val turns = VoiceTurns(onEvent)
    private val ready = CompletableDeferred<Unit>()
    private val stop = CompletableDeferred<String>()
    private lateinit var playback: VoicePlayback
    @Volatile private var ended = false

    val callId get() = admission.id
    val admissionSent get() = admission.sent
    val threadId get() = admission.threadId
    val sessionId get() = admission.sessionId
    val endCallAcknowledged get() = admission.acknowledged
    val mediaDrainIncomplete get() = admission.drainIncomplete
    val cleanupError get() = admission.cleanupError
    val cleanupCancelled get() = admission.cleanupCancelled
    val micStats get() = mic.stats
    val held get() = ::playback.isInitialized && synchronized(playback) { playback.held }
    var advisoryErrorCount = 0
        private set
    var reason: String? = null
        private set

    fun requestHangup(reason: String = "user_hangup") {
        stop.complete(reason)
    }

    suspend fun bargeIn() {
        if (!::playback.isInitialized) return
        val response: String?
        val failure: Throwable?
        synchronized(playback) {
            response = playback.response
            failure = runCatching { playback.interrupt() }.exceptionOrNull()
        }
        try {
            if (response != null && !ended) {
                try {
                    withTimeoutOrNull(1_000) {
                        send(JSONObject().put("type", "response.cancel").put("response_id", response))
                    }
                } catch (_: IOException) { /* Cancelling remote work is best effort. */ }
            }
        } finally {
            if (failure != null && (ended || !stop.completeExceptionally(failure))) throw failure
        }
    }

    suspend fun run(source: VoicePcmSource, sink: VoicePcmSink, realtimeInput: Boolean = source.realtime): String {
        var workers: Job? = null
        return admission.runOnce(release = {
            ended = true
            workers?.cancel()
            val joined = withTimeoutOrNull(minOf(1_000, admission.timeout)) { workers?.join(); true }
            if (::playback.isInitialized) synchronized(playback) { playback.flush() }
            if (joined == null) throw SocketTimeoutException("Voice worker shutdown timed out")
        }) {
            val started = monotonicMs()
            source.wakePreRollBytes?.let(mic::armWake)
            playback = VoicePlayback(sink, halfDuplex, onEvent, inputLatency = { source.inputLatencyMs })
            if (stop.isCompleted) return@runOnce stop.await()
            // A suspended capture finalizer cannot delay explicit end-call past the join bound.
            val owner = SupervisorJob()
            workers = owner
            val scope = CoroutineScope(currentCoroutineContext() + owner)
            val receiver = scope.async { receive() }
            val input = scope.async { input(source, realtimeInput) }
            val output = scope.async { play() }
            val watchdog = scope.async { watchdog(started) }
            select<String> {
                input.onAwait { it }
                output.onAwait { it }
                receiver.onAwait { it }
                watchdog.onAwait { it }
                stop.onAwait { it }
            }.also { reason = it }
        }
    }

    private suspend fun send(event: JSONObject, check: (() -> Unit)? = null) {
        val stream = admission.stream ?: throw IOException("Voice stream not open")
        stream.sendBody((event.toString() + "\n").encodeToByteArray(), beforeEncryptCheck = check)
    }

    private suspend fun receive(): String {
        val stream = session.openStreamRequest(
            "POST", "/voice/realtime?call_id=$callId",
            headers = listOf(NoiseHeader("Content-Type", "application/x-ndjson; charset=utf-8")),
        )
        admission.stream = stream
        val start = JSONObject()
            .put("type", "hatch.voice.call.start")
            .put("call_id", callId)
            .put("device_id", deviceId)
            .put("call_media_type", "audio")
            .put("proactive_greeting_enabled", false)
        threadId?.let { start.put("thread_id", it) }
        device?.let { start.put("device", it) }
        timezone?.let { start.put("timezone", it) }
        if (!screen) start.put("screen", false)
        admission.sent = true
        send(start)
        send(JSONObject().put("type", "hatch.voice.capability.offer").put("end_call_stop", 1))
        stream.waitResponse()
        var result = "remote_end"
        stream.readNdjson { event ->
            val keep = synchronized(playback) { handle(event) }
            if (!keep) result = "remote_stop"
            keep
        }
        if (!ready.isCompleted) throw IOException("Voice stream ended before readiness")
        ended = true
        playback.drain()
        return result
    }

    private fun handle(event: JSONObject): Boolean {
        val kind = event.opt("type") as? String ?: throw IOException("Voice event has no type")
        when (kind) {
            "error" -> {
                val error = requireNotNull(event.optJSONObject("error")) { "Invalid voice error event" }
                if (!ready.isCompleted || error.opt("code") == "session_dead") throw IOException("Voice session failed")
                advisoryErrorCount++
                return true
            }
            "hatch.voice.session" -> {
                admission.confirm(event)
                playback.active()
                ready.complete(Unit)
                onEvent(VoiceCallEvent.Ready)
            }
            "hatch.voice.switch_input_hold" -> {
                val held = event.opt("held") as? Boolean ?: throw IOException("Invalid input hold event")
                playback.hold(held)
            }
            "input_audio_buffer.speech_started" -> {
                playback.active()
                silenceTimer?.speech()
            }
            "conversation.item.added" -> {
                val item = event.optJSONObject("item")
                val control = item?.opt("call_id") as? String
                if (control != null && control.codePointCount(0, control.length) in 1..128 &&
                    item.opt("type") == "session_control" && item.optString("name").trim().equals("stop", true)) {
                    require(ready.isCompleted) { "Stop received before voice readiness" }
                    return false
                }
            }
            "hatch.voice.turn_started", "hatch.voice.turn_settled" -> {
                if (turns.turn(event)) {
                    playback.active()
                    if (kind == "hatch.voice.turn_started") silenceTimer?.speech()
                }
            }
            "response.created", "response.done", "response.completed" -> {
                playback.active()
                turns.response(kind, event.optJSONObject("response"))
            }
            "response.output_audio_transcript.delta" -> {
                val text = event.opt("delta") as? String
                if (!text.isNullOrEmpty()) playback.words(VoiceCallEvent.TranscriptDelta(turns.latestResponseId, text), text)
            }
            "response.output_audio_transcript.done" -> {
                val text = event.opt("transcript") as? String
                if (text != null) playback.words(VoiceCallEvent.TranscriptDone(turns.latestResponseId, text), text)
            }
        }
        playback.event(event)
        val pcm = extractAudioFromEvent(event)
        if (pcm != null && pcm.isNotEmpty()) playback.audio(event, pcm, ready.isCompleted, turns.latestResponseId)
        return true
    }

    private class Gated : Exception()

    private suspend fun input(source: VoicePcmSource, realtime: Boolean): Nothing {
        ready.await()
        val live = realtime && source.backlogBytes() == null
        val activity = SpeechActivity()
        var next = monotonicMs()
        var position = 0L
        var eof = false
        while (true) {
            currentCoroutineContext().ensureActive()
            if (ended) awaitCancellation()
            val raw = if (eof) null else source.nextFrame()
            eof = raw == null
            val bytes = raw ?: ByteArray(FRAME_BYTES)
            require(bytes.size in 2..FRAME_BYTES && bytes.size % 2 == 0) { "Expected 1-960 PCM16LE samples" }
            val start = position
            if (!eof) position += bytes.size
            if (realtime && !eof && synchronized(playback) { playback.gated }) {
                activity.reset()
                onEvent(VoiceCallEvent.AudioLevel(0, speaking = true))
                yield()
                continue
            }
            while (ended || synchronized(playback) { playback.gated }) delay(FRAME_MS)
            val epoch = synchronized(playback) { playback.epoch }
            val frame = mic.prepare(bytes, eof, monotonicMs())
            synchronized(playback) {
                if (frame.active) playback.active()
                onEvent(VoiceCallEvent.AudioLevel(frame.rms, playback.speaking))
            }
            if (activity.update(frame.rms, bytes.size / 2)) silenceTimer?.speech()
            if (eof || !live) delay(next - monotonicMs())
            yield()
            if (ended || synchronized(playback) { epoch != playback.epoch || playback.gated }) continue
            var started = 0L
            try {
                send(JSONObject()
                    .put("type", "input_audio_buffer.append")
                    .put("audio", Base64.getEncoder().encodeToString(frame.pcm))
                    .put("send_timestamp_ms", System.currentTimeMillis())) {
                    synchronized(playback) {
                        if (ended || epoch != playback.epoch || playback.gated) throw Gated()
                        started = monotonicMs()
                    }
                }
            } catch (_: Gated) {
                continue
            }
            mic.sent(frame, eof, start)
            val duration = bytes.size * FRAME_MS / FRAME_BYTES
            val backlog = source.backlogBytes()
            val sent = monotonicMs()
            next = when {
                backlog != null -> maxOf(next + if (backlog > FRAME_BYTES) (duration / CATCH_UP_RATE).toLong() else duration, sent - duration)
                live && !eof || started - next > FRAME_MS / 4 || sent - next > duration -> sent + duration
                else -> next + duration
            }
        }
    }

    private suspend fun play(): Nothing {
        var speaking = false
        while (true) {
            val wait = synchronized(playback) {
                val step = playback.play()
                if (speaking != playback.speaking) {
                    speaking = playback.speaking
                    onEvent(VoiceCallEvent.AudioLevel(0, speaking))
                }
                step
            }
            if (wait > 0) delay(wait) else yield()
        }
    }

    private suspend fun watchdog(started: Long): String {
        while (true) {
            val now = monotonicMs()
            val elapsed = now - started
            if (elapsed >= overallMs) return "overall_timeout"
            if (!ready.isCompleted && elapsed >= readyMs) throw SocketTimeoutException("Voice readiness timed out")
            synchronized(playback) {
                playback.observe()
                if (ready.isCompleted) {
                    val expired = silenceTimer?.expired(turns.busy || turns.working || playback.held || playback.speaking, now)
                        ?: (!turns.busy && now - playback.lastActivity() >= idleMs)
                    if (expired) return "idle_timeout"
                }
            }
            if (mic.noSpeech) return "no_speech"
            delay(minOf(100L, idleMs, overallMs - elapsed, if (ready.isCompleted) Long.MAX_VALUE else readyMs - elapsed))
        }
    }
}
