package app.lantern.player

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepeatLogicTest {
    private val off = Player.REPEAT_MODE_OFF
    private val all = Player.REPEAT_MODE_ALL
    private val one = Player.REPEAT_MODE_ONE

    @Test fun pressCyclesOffCardTrackOff() {
        assertEquals(all, nextRepeatMode(off))
        assertEquals(one, nextRepeatMode(all))
        assertEquals(off, nextRepeatMode(one))
    }

    @Test fun everyStateHasItsOwnWords() {
        assertEquals("Repeat off", repeatLabel(off))
        assertEquals("Repeating card", repeatLabel(all))
        assertEquals("Repeating track", repeatLabel(one))
        assertEquals(3, listOf(off, all, one).map { repeatDescription(it) }.toSet().size)
    }

    @Test fun sameBookKeepsItsRepeatAndAnotherStartsOff() {
        assertEquals(one, repeatModeForStart("a", "a", one))
        assertEquals(all, repeatModeForStart("a", "a", all))
        assertEquals(off, repeatModeForStart("a", "b", one))
        assertEquals(off, repeatModeForStart(null, "b", one))
        assertEquals(all, repeatModeForStart("a", "b", one, linkRepeats = true))
    }

    @Test fun buttonShowsForTheLayoutOrWhileRepeatIsOn() {
        assertTrue(showRepeatButton(true, off))
        assertFalse(showRepeatButton(false, off))
        assertTrue(showRepeatButton(false, all))
        assertTrue(showRepeatButton(false, one))
    }
}
