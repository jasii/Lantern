package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeLogicTest {
    private fun eff(choice: ThemeChoice, style: AppThemeMode = AppThemeMode.DARK, sys: Boolean = false, now: Int = 12 * 60, from: Int = 20 * 60, light: Int = 7 * 60) =
        effectiveThemeMode(choice, style, sys, from, light, now)

    @Test
    fun matchSystemFollowsSystem() {
        assertEquals(AppThemeMode.LIGHT, eff(ThemeChoice.SYSTEM, sys = false))
        assertEquals(AppThemeMode.NIGHT, eff(ThemeChoice.SYSTEM, AppThemeMode.NIGHT, sys = true))
    }

    @Test
    fun lightAndDarkIgnoreSystem() {
        assertEquals(AppThemeMode.LIGHT, eff(ThemeChoice.LIGHT, sys = true))
        assertEquals(AppThemeMode.AMOLED, eff(ThemeChoice.DARK, AppThemeMode.AMOLED, sys = false))
    }

    @Test
    fun lightStyleStoredAsDarkStyleFallsBackToDark() {
        assertEquals(AppThemeMode.DARK, eff(ThemeChoice.DARK, AppThemeMode.LIGHT))
    }

    @Test
    fun scheduleCrossingMidnight() {
        assertEquals(AppThemeMode.DARK, eff(ThemeChoice.SCHEDULE, now = 21 * 60))
        assertEquals(AppThemeMode.DARK, eff(ThemeChoice.SCHEDULE, now = 0))
        assertEquals(AppThemeMode.DARK, eff(ThemeChoice.SCHEDULE, now = 6 * 60 + 59))
        assertEquals(AppThemeMode.LIGHT, eff(ThemeChoice.SCHEDULE, now = 7 * 60))
        assertEquals(AppThemeMode.LIGHT, eff(ThemeChoice.SCHEDULE, now = 19 * 60 + 59))
        assertEquals(AppThemeMode.DARK, eff(ThemeChoice.SCHEDULE, now = 20 * 60))
    }

    @Test
    fun scheduleWithinOneDay() {
        assertTrue(isScheduledDark(60, 300, 60))
        assertTrue(isScheduledDark(60, 300, 299))
        assertFalse(isScheduledDark(60, 300, 300))
        assertFalse(isScheduledDark(60, 300, 30))
    }

    @Test
    fun equalTimesMeanAlwaysLight() {
        assertFalse(isScheduledDark(480, 480, 480))
        assertFalse(isScheduledDark(480, 480, 0))
    }

    @Test
    fun nothingSavedFollowsSystem() {
        assertEquals(ThemeSetting(ThemeChoice.SYSTEM, AppThemeMode.DARK), migrateThemeSetting(null, null, null))
        assertEquals(ThemeChoice.SYSTEM, migrateThemeSetting(null, null, "nonsense").choice)
    }

    @Test
    fun legacyValuesMigrate() {
        assertEquals(ThemeSetting(ThemeChoice.LIGHT, AppThemeMode.DARK), migrateThemeSetting(null, null, "LIGHT"))
        assertEquals(ThemeSetting(ThemeChoice.DARK, AppThemeMode.DARK), migrateThemeSetting(null, null, "DARK"))
        assertEquals(ThemeSetting(ThemeChoice.DARK, AppThemeMode.NIGHT), migrateThemeSetting(null, null, "NIGHT"))
        assertEquals(ThemeSetting(ThemeChoice.DARK, AppThemeMode.AMOLED), migrateThemeSetting(null, null, "amoled"))
    }

    @Test
    fun newValuesWinOverLegacy() {
        assertEquals(ThemeSetting(ThemeChoice.SCHEDULE, AppThemeMode.NIGHT), migrateThemeSetting("SCHEDULE", "NIGHT", "AMOLED"))
        assertEquals(AppThemeMode.DARK, migrateThemeSetting("DARK", "LIGHT", null).darkStyle)
    }

    @Test
    fun clockLabels() {
        assertEquals("20:00", formatClockMinutes(20 * 60, true))
        assertEquals("8:00 PM", formatClockMinutes(20 * 60, false))
        assertEquals("12:05 AM", formatClockMinutes(5, false))
        assertEquals("12:30 PM", formatClockMinutes(12 * 60 + 30, false))
    }
}
