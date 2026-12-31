package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdminLogicTest {
    @Test
    fun hourLabels() {
        assertEquals("12 am to 1 am", hourText(0))
        assertEquals("11 am to 12 pm", hourText(11))
        assertEquals("12 pm to 1 pm", hourText(12))
        assertEquals("7 pm to 8 pm", hourText(19))
        assertEquals("11 pm to 12 am", hourText(23))
    }

    @Test
    fun durations() {
        assertEquals("0m", durationText(0.0))
        assertEquals("<1m", durationText(20.0))
        assertEquals("42m", durationText(42 * 60.0))
        assertEquals("1h 5m", durationText(65 * 60.0))
    }

    @Test
    fun counts() {
        assertEquals("1 play", countText(1, "play"))
        assertEquals("3 plays", countText(3, "play"))
    }

    @Test
    fun clocks() {
        assertEquals("07:30", normalizeClock("7:30"))
        assertEquals("19:05", normalizeClock(" 19:05 "))
        assertEquals("", normalizeClock(""))
        assertNull(normalizeClock("24:00"))
        assertNull(normalizeClock("7pm"))
        assertNull(normalizeClock("12:60"))
    }

    @Test
    fun clockMinutesReadsTimes() {
        assertEquals(19 * 60 + 30, clockMinutes("19:30"))
        assertEquals(7 * 60, clockMinutes("7:00"))
        assertNull(clockMinutes(""))
        assertNull(clockMinutes("7pm"))
    }

    @Test
    fun quietPair() {
        assertTrue(quietPairValid("", ""))
        assertTrue(quietPairValid("19:30", "07:00"))
        assertFalse(quietPairValid("19:30", ""))
    }
}
