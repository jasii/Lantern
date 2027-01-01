package app.lantern.player

/** What the user picks under Appearance. The dark look itself comes from the separate dark style. */
enum class ThemeChoice(val label: String) {
    SYSTEM("Match system"),
    LIGHT("Light"),
    DARK("Dark"),
    SCHEDULE("Schedule");

    companion object {
        fun fromSaved(saved: String?): ThemeChoice? = entries.firstOrNull { it.name == saved?.uppercase() }
    }
}

/** The dark looks, in the order the chips show them. */
val DARK_STYLES = listOf(AppThemeMode.DARK, AppThemeMode.NIGHT, AppThemeMode.AMOLED)

const val DEFAULT_DARK_FROM = 20 * 60
const val DEFAULT_LIGHT_FROM = 7 * 60

data class ThemeSetting(val choice: ThemeChoice, val darkStyle: AppThemeMode)

/** Anything that is not a dark look falls back to plain Dark. */
fun darkStyleOrDefault(style: AppThemeMode?): AppThemeMode = if (style in DARK_STYLES) style!! else AppThemeMode.DARK

/**
 * Reads the saved theme. New installs have nothing saved and follow the system. Older versions saved one
 * of LIGHT, DARK, NIGHT or AMOLED under "theme_mode": Light stays Light, the rest become Dark mode with that dark style.
 */
fun migrateThemeSetting(savedChoice: String?, savedDarkStyle: String?, legacyMode: String?): ThemeSetting {
    val style = darkStyleOrDefault(AppThemeMode.entries.firstOrNull { it.name == savedDarkStyle?.uppercase() })
    ThemeChoice.fromSaved(savedChoice)?.let { return ThemeSetting(it, style) }
    val legacy = AppThemeMode.entries.firstOrNull { it.name == legacyMode?.uppercase() } ?: return ThemeSetting(ThemeChoice.SYSTEM, style)
    return if (legacy == AppThemeMode.LIGHT) ThemeSetting(ThemeChoice.LIGHT, style) else ThemeSetting(ThemeChoice.DARK, legacy)
}

/** True when [nowMinutes] (minutes since midnight) is inside the dark hours; the range may cross midnight. Equal times mean no dark hours. */
fun isScheduledDark(darkFrom: Int, lightFrom: Int, nowMinutes: Int): Boolean = when {
    darkFrom == lightFrom -> false
    darkFrom < lightFrom -> nowMinutes in darkFrom until lightFrom
    else -> nowMinutes >= darkFrom || nowMinutes < lightFrom
}

/** The palette mode to draw right now. */
fun effectiveThemeMode(
    choice: ThemeChoice,
    darkStyle: AppThemeMode,
    systemDark: Boolean,
    scheduleDarkFrom: Int,
    scheduleLightFrom: Int,
    nowMinutes: Int,
): AppThemeMode {
    val dark = when (choice) {
        ThemeChoice.SYSTEM -> systemDark
        ThemeChoice.LIGHT -> false
        ThemeChoice.DARK -> true
        ThemeChoice.SCHEDULE -> isScheduledDark(scheduleDarkFrom, scheduleLightFrom, nowMinutes)
    }
    return if (dark) darkStyleOrDefault(darkStyle) else AppThemeMode.LIGHT
}

/** "20:00" style label for a minutes-since-midnight value, in the device's 12/24h preference. */
fun formatClockMinutes(minutes: Int, is24Hour: Boolean): String {
    val h = (minutes / 60) % 24
    val m = minutes % 60
    if (is24Hour) return "%02d:%02d".format(h, m)
    val h12 = if (h % 12 == 0) 12 else h % 12
    return "%d:%02d %s".format(h12, m, if (h < 12) "AM" else "PM")
}
