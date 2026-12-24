package jp.nuits.muse.protocol

import jp.nuits.muse.protocol.RealtimeVoiceCall.Companion.FRAME_BYTES
import jp.nuits.muse.protocol.RealtimeVoiceCall.Companion.FRAME_MS
import jp.nuits.muse.protocol.RealtimeVoiceCall.Companion.MAX_PLAYBACK_BYTES
import jp.nuits.muse.protocol.RealtimeVoiceCall.Companion.SETTLE_MS
import jp.nuits.muse.protocol.RealtimeVoiceCall.Companion.pcmRms
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque

/** All gate, queue and nonblocking output operations share one lock with barge-in. */
internal class VoicePlayback(
    private val sink: VoicePcmSink,
    private val halfDuplex: Boolean,
    private val emit: (VoiceCallEvent) -> Unit,
    private val inputLatency: () -> Long = { 0L },
    private val clock: () -> Long = ::monotonicMs,
) {
    private val gate = ReplyGate()
    private sealed interface Held
    private class Audio(val id: String?) : Held { val data = ByteArrayOutputStream() }
    private class Words(val event: VoiceCallEvent, val providers: List<String>, val size: Int) : Held
    private class Frame(val pcm: ByteArray, val audible: Boolean, val id: String?)
    private val waiting = mutableListOf<Held>()
    private var waitingBytes = 0
    private var waitingTextBytes = 0
    private val queue = ArrayDeque<Frame>()
    private var queuedBytes = 0
    private var audibleFrames = 0
    private var receivedAudio = false
    private val sources = mutableMapOf<String, String?>()
    private val offsets = linkedMapOf<String?, Long>()
    private val remaining = ArrayDeque<Pair<Int, String?>>()
    private var audibleQueued = 0
    private var quietSinceAudible = 0L
    private var lastSeen = 0L
    private var lastMoved = 0L
    private var playingUntil = 0L
    private var outputUntil = 0L
    private var waited = 0L
    private var activity = clock()
    var held = false
        private set
    var epoch = 0
        private set

    fun hold(value: Boolean) {
        if (value != held) epoch++
        held = value
    }

    fun active() { activity = clock() }

    private fun outputLatencyMs(): Long = safeDeviceLatencyMs { sink.outputLatencyMs }
    private fun inputLatencyMs(): Long = safeDeviceLatencyMs(inputLatency)

    val response get() = gate.openResponse
    val audible get() = audibleFrames > 0 || audibleQueued > 0 || clock() < playingUntil
    val gated get() = held || halfDuplex && (audibleFrames > 0 || audibleQueued > 0 || clock() < playingUntil + inputLatencyMs())
    val speaking get() = audible || response != null

    fun interrupt() {
        gate.interrupt()
        applyFlush()
    }

    fun event(event: JSONObject) {
        val wasHolding = gate.holding
        val lastItem = gate.item
        gate.onEvent(event)
        applyFlush()
        if (wasHolding && !gate.holding) {
            if (gate.confirmed) {
                require(queuedBytes + waitingBytes <= MAX_PLAYBACK_BYTES) { "Voice playback buffer full" }
                for (held in waiting) when (held) {
                    is Audio -> enqueue(held.data.toByteArray(), held.id)
                    is Words -> emit(held.event)
                }
            }
            clearWaiting()
        }
        if (event.opt("type") == "hatch.voice.input_suppressed" && lastItem != null && gate.item == null) {
            emit(VoiceCallEvent.InputSuppressed)
        }
    }

    fun words(event: VoiceCallEvent, text: String) {
        when (gate.wordsVerdict()) {
            ReplyGate.VERDICT_PLAY -> emit(event)
            ReplyGate.VERDICT_HOLD -> {
                val size = text.encodeToByteArray().size
                require(waiting.size < 4096 && waitingTextBytes + size <= 65536) { "Unconfirmed voice reply buffer full" }
                waiting.add(Words(event, gate.wordsIds, size))
                waitingTextBytes += size
            }
        }
    }

    fun audio(event: JSONObject, pcm: ByteArray, ready: Boolean, latest: String?) {
        val quiet = !receivedAudio && waitingBytes == 0 && pcm.all { it == 0.toByte() }
        if (!ready) {
            require(quiet) { "Audio received before voice readiness" }
            return
        }
        val verdict = gate.audioVerdict(event)
        val provider = ReplyGate.providerId(event)
        val id = if (provider == null || verdict == ReplyGate.VERDICT_DROP) latest else {
            if (provider !in sources) sources[provider] = latest
            sources[provider]
        }
        applyFlush()
        if (quiet || verdict == ReplyGate.VERDICT_DROP) return
        if (verdict == ReplyGate.VERDICT_HOLD) {
            val last = waiting.lastOrNull() as? Audio
            val joins = last != null && last.id == id
            require((joins || waiting.size < 4096) && waitingBytes + pcm.size <= MAX_PLAYBACK_BYTES) {
                "Unconfirmed voice reply buffer full"
            }
            val slot = if (joins) last!! else Audio(id).also { waiting.add(it) }
            slot.data.write(pcm)
            waitingBytes += pcm.size
        } else enqueue(pcm, id)
    }

    private fun clearWaiting() {
        waiting.clear()
        waitingBytes = 0
        waitingTextBytes = 0
    }

    private fun enqueue(pcm: ByteArray, id: String?) {
        require(queuedBytes + pcm.size <= MAX_PLAYBACK_BYTES) { "Voice playback buffer full" }
        receivedAudio = true
        for (start in pcm.indices step FRAME_BYTES) {
            val part = pcm.copyOfRange(start, minOf(start + FRAME_BYTES, pcm.size))
            val audible = pcmRms(part) >= 300
            queue.addLast(Frame(part, audible, id))
            if (audible) {
                audibleFrames++
                if (halfDuplex) epoch++
                active()
            }
        }
        queuedBytes += pcm.size
        val offset = offsets.remove(id) ?: 0L
        offsets[id] = offset + pcm.size / 2
        if (offsets.size > ReplyGate.MAX_IDS) {
            val live = mutableSetOf(id)
            queue.mapTo(live) { it.id }
            remaining.mapTo(live) { it.second }
            waiting.filterIsInstance<Audio>().mapTo(live) { it.id }
            for ((source, response) in sources) if (gate.ids[source] != ReplyGate.STALE) live.add(response)
            (offsets.keys - live).take(offsets.size - ReplyGate.MAX_IDS).forEach { offsets.remove(it) }
        }
        emit(VoiceCallEvent.AudioChunk(id, offset, pcm))
    }

    private fun applyFlush() {
        val (playing, held) = gate.takeFlush()
        if (playing) flush()
        else if (held) {
            if (gate.holding) {
                waiting.removeAll { it !is Words || it.providers.isNotEmpty() &&
                    it.providers.all { source -> gate.ids[source] == ReplyGate.STALE } }
                waitingBytes = 0
                waitingTextBytes = waiting.sumOf { (it as Words).size }
            } else clearWaiting()
        }
    }

    private val room get() = sink.queueCapacityBytes.takeIf { it >= 2 * FRAME_BYTES }
    private fun duration(bytes: Int) = bytes.toLong() * FRAME_MS / FRAME_BYTES

    fun observe() {
        if (audibleQueued <= 0) return
        val now = clock()
        val audible = sink.queuedBytes - quietSinceAudible
        if (audible > 0) {
            if (audible < audibleQueued) lastMoved = now
            audibleQueued = audible.toInt()
            lastSeen = now
        } else {
            val finished = maxOf(now, lastSeen + duration(audibleQueued)) + outputLatencyMs()
            playingUntil = maxOf(playingUntil, finished + SETTLE_MS)
            audibleQueued = 0
        }
    }

    fun lastActivity(): Long {
        var last = maxOf(activity, playingUntil - SETTLE_MS)
        if (audibleQueued > 0) room?.let { last = maxOf(last, minOf(clock(), lastMoved + duration(it) + FRAME_MS)) }
        return last
    }

    private fun trimOutput(bytes: Int) {
        var count = bytes
        val kept = ArrayDeque<Pair<Int, String?>>()
        while (count > 0 && remaining.isNotEmpty()) {
            val (size, id) = remaining.removeLast()
            val keep = minOf(size, count)
            kept.addFirst(keep to id)
            count -= keep
        }
        remaining.clear()
        remaining.addAll(kept)
    }

    fun flush() {
        val queued = queue.map { it.id }
        var failure = runCatching { observe(); activity = minOf(clock(), lastActivity()) }.exceptionOrNull()
        val latency = outputLatencyMs()
        val flushedPlayingUntil = when {
            latency <= 0L -> 0L
            audibleQueued > 0 -> lastMoved + latency + SETTLE_MS
            else -> minOf(playingUntil, clock() + latency + SETTLE_MS)
        }
        clearWaiting()
        queue.clear()
        queuedBytes = 0
        audibleFrames = 0
        audibleQueued = 0
        quietSinceAudible = 0
        receivedAudio = false
        playingUntil = flushedPlayingUntil
        outputUntil = 0
        waited = 0
        val discarded = runCatching { sink.flushPcm() }
        if (failure == null) failure = discarded.exceptionOrNull()
        trimOutput(discarded.getOrDefault(0))
        val ids = (remaining.map { it.second } + queued).distinct()
        remaining.clear()
        if (ids.isNotEmpty()) {
            val notify = runCatching { emit(VoiceCallEvent.PlaybackFlushed(ids)) }
            if (failure == null) failure = notify.exceptionOrNull()
        }
        failure?.let { throw it }
    }

    /** Return the wait until the next attempt. A stalled device gets a real write, so it can fail. */
    fun play(): Long {
        observe()
        val next = queue.peekFirst() ?: return if (audibleQueued in 1..2 * FRAME_BYTES) 5 else 10
        val capacity = room
        if (capacity != null && waited <= duration(capacity) + FRAME_MS) {
            val need = sink.queuedBytes + next.pcm.size - capacity
            if (need > 0) {
                val step = duration(need).coerceIn(FRAME_MS / 4, FRAME_MS)
                waited += step
                return step
            }
        }
        waited = 0
        val pending = sink.writePcm(next.pcm).coerceAtLeast(0)
        queue.removeFirst()
        queuedBytes -= next.pcm.size
        remaining.addLast(next.pcm.size to next.id)
        trimOutput(pending)
        val now = clock()
        outputUntil = now + duration(pending)
        if (next.audible) {
            audibleFrames--
            playingUntil = outputUntil + outputLatencyMs() + SETTLE_MS
            activity = now
            quietSinceAudible = 0
            lastSeen = now
            lastMoved = now
            audibleQueued = if (capacity != null) pending else 0
        } else quietSinceAudible += next.pcm.size
        return if (capacity == null) duration(next.pcm.size) else 0L
    }

    suspend fun drain() {
        val latency = synchronized(this) { outputLatencyMs() }
        val deadline = synchronized(this) { maxOf(clock(), outputUntil) + latency + duration(MAX_PLAYBACK_BYTES) + SETTLE_MS }
        var heldBefore = 0
        while (true) {
            synchronized(this) {
                observe()
                val held = if (room != null) sink.queuedBytes.coerceAtLeast(0) else 0
                val now = clock()
                if (held > 0 || heldBefore > 0) {
                    val activeHeld = if (held > 0) held else heldBefore
                    outputUntil = maxOf(outputUntil, now + duration(activeHeld))
                    heldBefore = held
                }
                if (now >= deadline || queue.isEmpty() && now >= maxOf(playingUntil, outputUntil + latency) && held == 0) return
            }
            delay(FRAME_MS)
        }
    }
}
