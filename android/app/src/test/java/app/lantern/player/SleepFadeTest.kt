package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepFadeTest {
    @Test fun fullVolumeUntilTheLastMinute() {
        assertEquals(1f, fadeFactor(10 * 60_000L), 0f)
        assertEquals(1f, fadeFactor(FADE_MS), 0f)
    }

    @Test fun fallsInAStraightLine() {
        assertEquals(0.5f, fadeFactor(30_000L), 1e-6f)
        assertEquals(0.25f, fadeFactor(15_000L), 1e-6f)
    }

    @Test fun silentAtTheEnd() {
        assertEquals(0f, fadeFactor(0L), 0f)
        assertEquals(0f, fadeFactor(-500L), 0f)
    }

    @Test fun fadeScalesTheChosenVolume() {
        assertEquals(0.35f, fadedVolume(0.7f, 0.5f), 1e-6f)
        assertEquals(0.7f, fadedVolume(0.7f, 1f), 0f)
        assertEquals(0f, fadedVolume(0.7f, 0f), 0f)
    }

    @Test fun neverAboveTheChosenVolumeOrOutOfRange() {
        assertEquals(1f, fadedVolume(2f, 1f), 0f)
        assertEquals(0f, fadedVolume(-1f, 1f), 0f)
    }

    @Test fun fadeStaysUnderTheAccountMaximum() {
        val capped = 0.5f // account maximum 50%
        assertEquals(0.25f, sleepVolume(capped, 30_000L, timerOn = true), 1e-6f)
        assertEquals(0.5f, sleepVolume(capped, 5 * 60_000L, timerOn = true), 0f)
    }

    @Test fun noTimerRestoresTheChosenVolume() {
        assertEquals(0.5f, sleepVolume(0.5f, 0L, timerOn = false), 0f)
    }

    @Test fun endOfBookPausesWhenARepeatingBookWraps() {
        val all = androidx.media3.common.Player.REPEAT_MODE_ALL
        val rep = androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
        val auto = androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
        val seek = androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
        assertTrue(pauseAtBookWrap(SleepTimer.END_OF_BOOK, all, rep, 0))
        assertTrue(pauseAtBookWrap(SleepTimer.END_OF_BOOK, all, auto, 0))
        assertFalse(pauseAtBookWrap(SleepTimer.END_OF_BOOK, all, auto, 2))
        assertFalse(pauseAtBookWrap(SleepTimer.END_OF_BOOK, all, seek, 0))
        assertFalse(pauseAtBookWrap(SleepTimer.END_OF_BOOK, androidx.media3.common.Player.REPEAT_MODE_OFF, auto, 0))
        assertFalse(pauseAtBookWrap(SleepTimer.END_OF_CHAPTER, all, auto, 0))
        assertFalse(pauseAtBookWrap(15, all, rep, 0))
        val one = androidx.media3.common.Player.REPEAT_MODE_ONE
        assertTrue(pauseAtBookWrap(SleepTimer.END_OF_BOOK, one, rep, 1))
        assertFalse(pauseAtBookWrap(SleepTimer.END_OF_BOOK, one, auto, 0))
        assertFalse(pauseAtBookWrap(SleepTimer.END_OF_BOOK, one, seek, 0))
        assertFalse(pauseAtBookWrap(SleepTimer.END_OF_CHAPTER, one, rep, 0))
    }

    @Test fun repeatIsOnlyEverAllOrOff() {
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_ALL, repeatModeOf(true))
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_OFF, repeatModeOf(false))
    }
}
