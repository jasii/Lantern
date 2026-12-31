package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeedLogicTest {
    @Test fun clampsToRange() {
        assertEquals(0.5f, snapSpeed(0.1f), 0f)
        assertEquals(2f, snapSpeed(5f), 0f)
        assertEquals(0.5f, snapSpeed(0.5f), 0f)
        assertEquals(2f, snapSpeed(2f), 0f)
    }

    @Test fun snapsToFiveHundredths() {
        assertEquals(1.35f, snapSpeed(1.349f), 0.0001f)
        assertEquals(1.35f, snapSpeed(1.36f), 0.0001f)
        assertEquals(1f, snapSpeed(1.01f), 0.0001f)
        assertEquals(0.75f, snapSpeed(0.76f), 0.0001f)
    }

    @Test fun badValuesFallBackToOne() {
        assertEquals(1f, snapSpeed(Float.NaN), 0f)
        assertEquals(1f, snapSpeed(Float.POSITIVE_INFINITY), 0f)
    }

    @Test fun presetsAreAlreadySnapped() {
        PLAYBACK_SPEEDS.forEach { assertEquals(it, snapSpeed(it), 0.0001f) }
    }

    @Test fun formatsWithoutTrailingZeros() {
        assertEquals("1x", formatSpeed(1f))
        assertEquals("1.5x", formatSpeed(1.5f))
        assertEquals("1.35x", formatSpeed(1.35f))
        assertEquals("0.75x", formatSpeed(0.75f))
        assertEquals("0.5x", formatSpeed(0.5f))
        assertEquals("2x", formatSpeed(2f))
        assertEquals("1.05x", formatSpeed(1.05f))
    }
}
