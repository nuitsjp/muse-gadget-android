package jp.nuits.muse.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoicePlaybackTest {
    private var now = 1000L
    private var writes = 0
    private val sink = object : VoicePcmSink {
        override val queueCapacityBytes = 3840
        override var queuedBytes = 0
        override fun writePcm(pcm: ByteArray): Int {
            check(queuedBytes + pcm.size <= queueCapacityBytes) { "stalled" }
            writes++
            queuedBytes += pcm.size
            return queuedBytes
        }
        override fun flushPcm() = queuedBytes.also { queuedBytes = 0 }
    }
    private val events = mutableListOf<VoiceCallEvent>()
    private val playback = VoicePlayback(sink, true, { events.add(it) }) { now }
    private val sound = ByteArray(1920) { 2 }
    private val quiet = ByteArray(1920)
    private fun provider(id: String) = JSONObject().put("type", "continuous_audio_video.delta").put("response_id", id)
    private fun hear() = playback.event(JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "i"))
    private fun confirm() = playback.event(JSONObject().put("type", "hatch.voice.turn_started").put("item_id", "i")
        .put("submission_message_id", "m"))
    private fun create(id: String) = playback.event(JSONObject().put("type", "response.created")
        .put("response", JSONObject().put("id", id)))
    private fun words(id: String, text: String) = playback.words(VoiceCallEvent.TranscriptDelta(id, text), text)

    @Test fun onlyCurrentProviderWordsAndAudioSurviveReplacement() {
        hear()
        create("a")
        words("a", "drop")
        playback.audio(provider("one"), sound, true, "a")
        create("b")
        words("b", "keep")
        playback.audio(provider("two"), sound, true, "b")
        playback.audio(provider("two"), quiet, true, "c")
        playback.audio(provider("one"), sound, true, "a")
        assertTrue(events.isEmpty())
        confirm()
        assertEquals(VoiceCallEvent.TranscriptDelta("b", "keep"), events.first())
        val accepted = events.last() as VoiceCallEvent.AudioChunk
        assertEquals("b", accepted.responseId)
        assertArrayEquals(sound + quiet, accepted.pcm)
        playback.play()
        playback.interrupt()
        assertEquals(VoiceCallEvent.PlaybackFlushed(listOf("b")), events.last())
        playback.audio(provider("two"), sound, true, "b")
        words("b", "late")
        assertEquals(3, events.size)
        assertFalse(playback.gated)
    }

    @Test fun audibleTailEndsWhileQuietAudioStillQueued() {
        playback.audio(provider("p"), sound, true, null)
        playback.audio(provider("p"), quiet, true, "second")
        playback.play()
        playback.play()
        assertTrue(playback.gated)
        sink.queuedBytes = quiet.size
        now += 40
        playback.observe()
        now += 201
        assertFalse(playback.gated)
        assertEquals(quiet.size, sink.queuedBytes)
        val chunks = events.filterIsInstance<VoiceCallEvent.AudioChunk>()
        assertEquals(960L, chunks.last().offset)
        assertNull(chunks.last().responseId)
    }

    @Test fun aFullOutputGetsOneBoundedWaitAndThenARealWrite() {
        sink.queuedBytes = sink.queueCapacityBytes
        playback.audio(provider("p"), sound, true, "r")
        var total = 0L
        assertThrows(IllegalStateException::class.java) {
            repeat(8) { total += playback.play() }
        }
        assertEquals(160L, total)
        assertEquals(0, writes)
        playback.flush()
        assertEquals(VoiceCallEvent.PlaybackFlushed(listOf("r")), events.last())
    }

    @Test fun heldTextCountBytesAndPcmLimitsAreEnforcedWithoutTruncation() {
        hear()
        create("a")
        words("a", "é".repeat(32768))
        assertThrows(IllegalArgumentException::class.java) { words("a", "x") }
        playback.flush()
        repeat(4096) { words("a", "a") }
        assertThrows(IllegalArgumentException::class.java) { words("a", "x") }
        playback.flush()
        val audio = provider("one")
        repeat(125) { playback.audio(audio, sound, true, "a") }
        assertThrows(IllegalArgumentException::class.java) { playback.audio(audio, sound, true, "a") }
        confirm()
        assertThrows(IllegalArgumentException::class.java) { playback.audio(audio, sound, true, "a") }
    }

    @Test fun defaultFalseWakeGuardStartsAfterThePreRollAndOnlyForVoiceActivation() {
        val wake = MicInput(0, false)
        val manual = MicInput(0, false)
        wake.armWake(48_000)
        repeat(150) { index ->
            val data = if (index < 25) sound else quiet
            val frame = wake.prepare(data, false, 40L * index)
            assertFalse(wake.noSpeech)
            wake.sent(frame, false, 1920L * index)
            manual.sent(frame, false, 1920L * index)
        }
        assertTrue(wake.noSpeech)
        assertFalse(manual.noSpeech)
    }

    @Test fun discardedSpeechDoesNotOpenOrExtendTheMicTail() {
        val input = MicInput(500, true)
        val soft = ByteArray(1920) { if (it % 2 == 0) 1 else 0 }
        input.prepare(sound, false, now) // Discarded while waiting for the send lock.
        assertArrayEquals(quiet, input.prepare(soft, false, now + 40).pcm)
        input.sent(input.prepare(sound, false, now + 80))
        input.prepare(sound, false, now + 440)
        assertArrayEquals(soft, input.prepare(soft, false, now + 480).pcm)
        assertArrayEquals(quiet, input.prepare(soft, false, now + 481).pcm)
        assertEquals(960L, input.stats!!.sentSamples)
    }

    @Test fun micThresholdIsCheckedBeforeCapture() {
        for (threshold in listOf(-1, 32768)) {
            assertThrows(IllegalArgumentException::class.java) { MicInput(threshold, false) }
        }
        assertFalse(MicInput(0, false).prepare(quiet, false, now).muted)
        assertTrue(MicInput(32767, false).prepare(sound, false, now).muted)
    }

    @Test fun microphoneStatsAndFalseWakeIgnorePrerollAndEof() {
        val input = MicInput(500, true, 0.08, 1920)
        val first = input.prepare(sound, false, now)
        input.sent(first, false, 0)
        assertFalse(input.prepare(quiet, false, now + 400).muted)
        val muted = input.prepare(quiet, false, now + 401)
        assertTrue(muted.muted)
        input.sent(muted, false, 1920)
        assertFalse(input.noSpeech)
        input.sent(input.prepare(quiet, true, now + 441), true, 3840)
        assertTrue(input.noSpeech)
        assertEquals(1920L, input.stats!!.sentSamples)
        assertEquals(960L, input.stats.mutedSamples)
        assertEquals(1L, input.stats.belowThresholdFrames)
        assertEquals(0.5, input.stats.mutedFraction, 0.0)
    }

    @Test fun deviceOutputAndInputLatencyExtendHalfDuplexGateFlushAndDrain() = kotlinx.coroutines.runBlocking {
        var t = 1000L
        val latSink = object : VoicePcmSink {
            override val queueCapacityBytes = 3840
            override var queuedBytes = 0
            override var outputLatencyMs = 300L
            override fun writePcm(pcm: ByteArray): Int {
                queuedBytes += pcm.size
                return queuedBytes
            }
            override fun flushPcm() = queuedBytes.also { queuedBytes = 0 }
        }
        var inLat = 150L
        val pb = VoicePlayback(latSink, true, {}, inputLatency = { inLat }) { t }
        pb.audio(provider("p"), sound, true, "r")
        pb.play()
        // Frame duration 40ms + outputLatency 300ms + settle 200ms = 540ms; plus inputLatency 150ms = 690ms
        latSink.queuedBytes = 0
        t += 40
        pb.observe()
        // At t = 1040, finished = 1040 + 300 = 1340, playingUntil = 1540; gated until 1540 + 150 = 1690
        t = 1689
        assertTrue(pb.gated)
        t = 1690
        assertFalse(pb.gated)

        // flush() preserves outputLatency + settle for hardware-buffered audio
        pb.audio(provider("p2"), sound, true, "r2")
        pb.play()
        pb.flush()
        // lastMoved = 1690, playingUntil = 1690 + 300 + 200 = 2190, gated until 2190 + 150 = 2340
        t = 2339
        assertTrue(pb.gated)
        t = 2340
        assertFalse(pb.gated)

        // Clamping at MAX_DEVICE_LATENCY_MS (2000ms) and negative/throwing values
        latSink.outputLatencyMs = 99_999L
        inLat = -50L
        assertEquals(2_000L, safeDeviceLatencyMs { latSink.outputLatencyMs })
        assertEquals(0L, safeDeviceLatencyMs { inLat })
        assertEquals(0L, safeDeviceLatencyMs { error("boom") })
    }
}
