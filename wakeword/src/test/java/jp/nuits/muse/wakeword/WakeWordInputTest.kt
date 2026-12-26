package jp.nuits.muse.wakeword

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class WakeWordInputTest {
    private class Detector(private val fireAt: Int = 1) : WakeDetector {
        var resets = 0
        var count = 0
        override fun reset() { resets++; count = 0 }
        override fun feed24k(pcm24k: ShortArray, frames: Int): Boolean {
            assertEquals(pcm24k.size, frames)
            count++
            return count == fireAt
        }
    }

    @Test fun finiteAudioPausesAtCapacityAndRetainsTheLastSecondBeforeDetection() = runBlocking {
        val detector = Detector(26)
        val frames = ArrayDeque(List(2300) { ByteArray(1920) { _ -> it.toByte() } })
        val result = detector.listenForCalls({ frames.removeFirstOrNull() }, realtime = false) { input ->
            assertEquals(48000, input.preRollBytes)
            repeat(2350) { yield() }
            assertEquals(91 * 48000, input.backlogBytes())
            for (index in 1 until 2300) {
                val pcm = input.nextFrame()!!
                assertEquals(index.toByte(), pcm.first())
                assertEquals(1920, pcm.size)
            }
            assertNull(input.nextFrame())
            "remote_stop"
        }
        assertEquals("remote_stop", result)
        assertEquals(1, detector.resets)
        assertEquals(26, detector.count)
    }

    @Test fun liveOverflowIsExplicitAndCannotTriggerAnotherCall() = runBlocking {
        val detector = Detector()
        val failure = runCatching {
            detector.listenForCalls({ ByteArray(1920) }, realtime = true) { input ->
                repeat(2300) { yield() }
                input.nextFrame()
                error("partial capture replayed")
            }
        }.exceptionOrNull()
        assertTrue(failure is WakeWordBacklogException)
        assertEquals(1, detector.resets)
    }

    @Test fun failedCleanupAndCancellationStopListeningAndNoWakeNeverInvokes() = runBlocking {
        val detector = Detector()
        val reason = detector.listenForCalls({ null }, false) { error("call before wake") }
        assertEquals("no_wake_word", reason)
        var calls = 0
        val refused = runCatching {
            detector.listenForCalls({ ByteArray(2) }, true) {
                if (++calls == 2) error("no ACK")
                "remote_end"
            }
        }.exceptionOrNull()
        assertEquals("no ACK", refused?.message)
        assertEquals(2, calls)
        assertEquals(3, detector.resets)
        val timedOut = runCatching {
            detector.listenForCalls({ awaitCancellation() }, true, 30) { error("unexpected") }
        }.exceptionOrNull()
        assertTrue(timedOut is TimeoutCancellationException)
        val cancelled = runCatching {
            detector.listenForCalls({ ByteArray(2) }, true) { throw CancellationException("stop") }
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        assertEquals(5, detector.resets)
    }

    @Test fun disablingListeningCancelsTheWakeCallAndStopsCapture() = runBlocking {
        val detector = Detector()
        val started = CompletableDeferred<Unit>()
        var captureStopped = false
        var callStopped = false
        val listener = launch {
            detector.listenForCalls({
                if (detector.count == 0) ByteArray(2)
                else try { awaitCancellation() } finally { captureStopped = true }
            }, realtime = true) {
                started.complete(Unit)
                try { awaitCancellation() } finally { callStopped = true }
            }
        }
        withTimeout(2000) { started.await() }
        listener.cancelAndJoin()
        assertTrue(captureStopped)
        assertTrue(callStopped)
        assertEquals(1, detector.resets)
    }

    @Test fun detectorFailureDuringAdmissionNeverStartsCall() = runBlocking {
        val broken = object : WakeDetector {
            override fun reset() {}
            override fun feed24k(pcm24k: ShortArray, frames: Int): Boolean = error("detector unavailable")
        }
        val failure = runCatching { broken.listenForCalls({ ByteArray(2) }, true) { error("admitted") } }.exceptionOrNull()
        assertEquals("detector unavailable", failure?.message)
    }
}
