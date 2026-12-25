package jp.nuits.muse.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechActivityTest {
    @Test fun quietSpeechCountsAfter80msInBothCallModes() {
        for (ms in listOf(20L, 40L)) {
            val activity = SpeechActivity()
            repeat(50) { assertFalse(activity.update(60, ms.toInt() * 24)) }
            repeat((80 / ms).toInt() - 1) { assertFalse(activity.update(154, ms.toInt() * 24)) }
            assertTrue(activity.update(120, ms.toInt() * 24))
        }
    }

    @Test fun partialFramesCountActualSamples() {
        val activity = SpeechActivity()
        repeat(19) { assertFalse(activity.update(154, 100)) }
        assertTrue(activity.update(154, 20))
    }

    @Test fun isolatedPeaksAndPlaybackDoNotBridgeSpeech() {
        val activity = SpeechActivity()
        assertFalse(activity.update(600, 960))
        assertFalse(activity.update(48, 960))
        assertFalse(activity.update(200, 960))
        activity.reset()
        assertFalse(activity.update(220, 960))
        assertTrue(activity.update(210, 960))
    }
}
