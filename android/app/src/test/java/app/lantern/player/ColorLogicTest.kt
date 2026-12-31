package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorLogicTest {
    @Test fun convertsBothWays() {
        assertEquals(Hsl(0, 100, 50), hexToHsl("#ff0000"))
        assertEquals(Hsl(120, 100, 25), hexToHsl("#008000"))
        assertEquals(Hsl(0, 0, 100), hexToHsl("#ffffff"))
        assertEquals("#0000ff", hslToHex(Hsl(240, 100, 50)))
        assertEquals("#808080", hslToHex(Hsl(0, 0, 50)))
    }

    @Test fun swatchesSurviveTheTrip() {
        SWATCHES.forEach { (name, hex) ->
            val back = hslToHex(hexToHsl(hex))
            listOf(1, 3, 5).forEach { i ->
                val off = hex.substring(i, i + 2).toInt(16) - back.substring(i, i + 2).toInt(16)
                assertTrue("$name $hex became $back", off in -4..4)
            }
        }
    }

    @Test fun mixingKeepsTheLetterReadable() {
        assertEquals(Hsl(200, 45, SHADE_MAX), mixable(Hsl(200, 3, 95)))
        assertEquals(Hsl(10, 80, SHADE_MIN), mixable(Hsl(10, 80, 2)))
    }

    @Test fun knowsAMixedColour() {
        assertFalse(isCustomColour(""))
        assertFalse(isCustomColour("#E8590C"))
        assertTrue(isCustomColour("#123456"))
    }
}
