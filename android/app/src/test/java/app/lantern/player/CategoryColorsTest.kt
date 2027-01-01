package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryColorsTest {
    @Test
    fun commonNamesHaveFixedSlots() {
        assertEquals(0, categoryColorSlot("story"))
        assertEquals(5, categoryColorSlot("music"))
        assertEquals(4, categoryColorSlot("Sleep"))
        assertEquals(3, categoryColorSlot("  ALL "))
        assertEquals(1, categoryColorSlot("up_next"))
    }

    @Test
    fun otherNamesMatchTheWebHash() {
        assertEquals(WEB_BEDTIME, categoryColorSlot("Bedtime"))
        assertEquals(WEB_AUDIOBOOKS, categoryColorSlot("  Audiobooks "))
        assertEquals(WEB_LANGUAGES, categoryColorSlot("Languages"))
        assertEquals(WEB_HELLO, categoryColorSlot("héllo"))
        assertEquals(WEB_EMOJI, categoryColorSlot("😀 fun"))
    }

    @Test
    fun slotIsAlwaysInRange() {
        listOf("", "x", "a very long category name with many letters", "日本語").forEach {
            assertTrue(categoryColorSlot(it) in 0..5)
        }
    }

    @Test
    fun savedAmoledIsItsOwnTheme() {
        assertEquals(AppThemeMode.AMOLED, AppThemeMode.fromSaved("AMOLED"))
        assertEquals(AppThemeMode.AMOLED, AppThemeMode.fromSaved("amoled"))
        assertEquals(AppThemeMode.NIGHT, AppThemeMode.fromSaved("NIGHT"))
        assertEquals(AppThemeMode.DARK, AppThemeMode.fromSaved("DARK"))
        assertEquals(AppThemeMode.LIGHT, AppThemeMode.fromSaved(null))
        assertEquals(AppThemeMode.LIGHT, AppThemeMode.fromSaved("nonsense"))
    }

    private companion object {
        // Slots computed by the web `categoryClass` (frontend/src/lib/theme.ts).
        const val WEB_BEDTIME = 3
        const val WEB_AUDIOBOOKS = 3
        const val WEB_LANGUAGES = 2
        const val WEB_HELLO = 5
        const val WEB_EMOJI = 0
    }
}
