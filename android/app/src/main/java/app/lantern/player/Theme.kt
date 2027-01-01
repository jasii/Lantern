package app.lantern.player

import androidx.compose.ui.unit.em
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.Typography

/** Background and text colours of one category pill or chip (web `.cat-0` to `.cat-5`). */
data class CategoryColors(val bg: Color, val ink: Color)

data class LanternPalette(
    val bg: Color,
    val surface: Color,
    val alt: Color,
    val accent: Color,
    val accentInk: Color,
    val ink: Color,
    val muted: Color,
    val pixelBg: Color,
    val activeTrackBg: Color,
    val colorScheme: ColorScheme,
    val border: Color = Color(0xFFF0D9B0),
    val accentFill: Color = accent,
    val onAccent: Color = Color.White,
    val meterTrack: Color = border,
    val dangerInk: Color = Color(0xFFB91C1C),
    val okInk: Color = Color(0xFF15803D),
    /** Six category colours, indexed by [categoryColorSlot]. */
    val categories: List<CategoryColors> = emptyList(),
    val isNight: Boolean = false,
) {
    fun categoryColors(category: String): CategoryColors =
        categories.getOrElse(categoryColorSlot(category)) { CategoryColors(alt, accentInk) }
}

// Colours below are copied from the web themes in frontend/src/styles.css (Light, Dark, Night, AMOLED).
private val LightCategories = listOf(
    CategoryColors(Color(0xFFFFE3DA), Color(0xFFA8330C)),
    CategoryColors(Color(0xFFFFF0B8), Color(0xFF6E4A00)),
    CategoryColors(Color(0xFFD9F5D0), Color(0xFF1D6A2A)),
    CategoryColors(Color(0xFFD6ECFF), Color(0xFF0B5394)),
    CategoryColors(Color(0xFFEBDCFF), Color(0xFF5B2A9E)),
    CategoryColors(Color(0xFFFFDCEC), Color(0xFFA3185B)),
)
private val DarkCategories = listOf(
    CategoryColors(Color(0x33FF6B3D), Color(0xFFFF9A7A)),
    CategoryColors(Color(0x2EFFCD3C), Color(0xFFFFD75E)),
    CategoryColors(Color(0x2E5AD264), Color(0xFF8BE28F)),
    CategoryColors(Color(0x335AAAFF), Color(0xFF7CC4FF)),
    CategoryColors(Color(0x38AA78FF), Color(0xFFC9A6FF)),
    CategoryColors(Color(0x33FF6EAF), Color(0xFFFF9CCB)),
)
private val NightCategories = listOf(
    CategoryColors(Color(0x33FF9466), Color(0xFFFFA98A)),
    CategoryColors(Color(0x2BFFD75E), Color(0xFFFFE07A)),
    CategoryColors(Color(0x2B6EDC82), Color(0xFF99E8A0)),
    CategoryColors(Color(0x336EAFFF), Color(0xFF8CCAFF)),
    CategoryColors(Color(0x38B48CFF), Color(0xFFCFB2FF)),
    CategoryColors(Color(0x33FF7DB9), Color(0xFFFFA6D0)),
)

fun lanternPaletteFor(mode: AppThemeMode): LanternPalette = when (mode) {
    AppThemeMode.LIGHT -> LanternPalette(
        bg = Color(0xFFFFF6E6),
        surface = Color(0xFFFFFFFF),
        alt = Color(0xFFFFECCD),
        accent = Color(0xFFE9611C),
        accentInk = Color(0xFFB33609),
        ink = Color(0xFF2A2150),
        muted = Color(0xFF5B5478),
        pixelBg = Color(0xFF151419),
        activeTrackBg = Color(0xFFFFE3DA),
        border = Color(0xFFF0D9B0),
        accentFill = Color(0xFFCC4015),
        onAccent = Color.White,
        meterTrack = Color(0xFFF0DFBD),
        dangerInk = Color(0xFFB91C1C),
        okInk = Color(0xFF15803D),
        categories = LightCategories,
        colorScheme = lightColorScheme(
            // accent-fill, deeper than the brand orange so white label text passes 4.5:1.
            primary = Color(0xFFCC4015),
            onPrimary = Color.White,
            secondary = Color(0xFFA8330C),
            secondaryContainer = Color(0xFFFFE3DA),
            onSecondaryContainer = Color(0xFF2A2150),
            // The clock picker's AM/PM, which is stock pink otherwise.
            tertiaryContainer = Color(0xFFFFE3DA),
            onTertiaryContainer = Color(0xFF2A2150),
            surfaceVariant = Color(0xFFFFECCD),
            onSurfaceVariant = Color(0xFF5B5478),
            primaryContainer = Color(0xFFFFE3DA),
            onPrimaryContainer = Color(0xFF2A2150),
            background = Color(0xFFFFF6E6),
            surface = Color(0xFFFFFFFF),
            // Dialogs, menus and sheets: without these they fall back to the stock lavender.
            surfaceContainerLowest = Color(0xFFFFFFFF),
            surfaceContainerLow = Color(0xFFFFFFFF),
            surfaceContainer = Color(0xFFFFFFFF),
            surfaceContainerHigh = Color(0xFFFFFFFF),
            surfaceContainerHighest = Color(0xFFFFECCD),
            onBackground = Color(0xFF2A2150),
            onSurface = Color(0xFF2A2150),
            outline = Color(0xFFF0D9B0),
            outlineVariant = Color(0xFFF0D9B0),
            error = Color(0xFFB91C1C),
        ),
    )
    AppThemeMode.DARK -> LanternPalette(
        bg = Color(0xFF141418),
        surface = Color(0xFF1D1D24),
        alt = Color(0xFF272731),
        accent = Color(0xFFFF6B3D),
        accentInk = Color(0xFFFF8A62),
        ink = Color(0xFFF3EFE8),
        muted = Color(0xFFA6A095),
        pixelBg = Color(0xFF0E0D12),
        activeTrackBg = Color(0x2EF25C2A),
        border = Color(0xFF333340),
        accentFill = Color(0xFFFF6B3D),
        onAccent = Color(0xFF1A0F0A),
        meterTrack = Color(0xFF333340),
        dangerInk = Color(0xFFFCA5A5),
        okInk = Color(0xFF86EFAC),
        categories = DarkCategories,
        colorScheme = darkColorScheme(
            primary = Color(0xFFFF6B3D),
            onPrimary = Color(0xFF1A0F0A),
            secondary = Color(0xFFFF8A62),
            secondaryContainer = Color(0xFF3A2219),
            onSecondaryContainer = Color(0xFFF3EFE8),
            // The clock picker's AM/PM, which is stock pink otherwise.
            tertiaryContainer = Color(0xFF3A2219),
            onTertiaryContainer = Color(0xFFF3EFE8),
            surfaceVariant = Color(0xFF272731),
            onSurfaceVariant = Color(0xFFA6A095),
            primaryContainer = Color(0xFF3A2219),
            onPrimaryContainer = Color(0xFFF3EFE8),
            background = Color(0xFF141418),
            surface = Color(0xFF1D1D24),
            surfaceContainerLowest = Color(0xFF1D1D24),
            surfaceContainerLow = Color(0xFF1D1D24),
            surfaceContainer = Color(0xFF1D1D24),
            surfaceContainerHigh = Color(0xFF1D1D24),
            surfaceContainerHighest = Color(0xFF272731),
            onBackground = Color(0xFFF3EFE8),
            onSurface = Color(0xFFF3EFE8),
            outline = Color(0xFF333340),
            outlineVariant = Color(0xFF333340),
            error = Color(0xFFFCA5A5),
        ),
    )
    // Deep navy, used for bedtime.
    AppThemeMode.NIGHT -> LanternPalette(
        bg = Color(0xFF0E1433),
        surface = Color(0xFF182046),
        alt = Color(0xFF222B5C),
        accent = Color(0xFFFF9466),
        accentInk = Color(0xFFFFA27A),
        ink = Color(0xFFF4F1FF),
        muted = Color(0xFFAAB2DC),
        pixelBg = Color(0xFF090D24),
        activeTrackBg = Color(0x2EFF9466),
        border = Color(0xFF323D75),
        accentFill = Color(0xFFFF9466),
        onAccent = Color(0xFF2A0F05),
        meterTrack = Color(0xFF2D3868),
        dangerInk = Color(0xFFFCA5A5),
        okInk = Color(0xFF86EFAC),
        categories = NightCategories,
        isNight = true,
        colorScheme = darkColorScheme(
            primary = Color(0xFFFF9466),
            onPrimary = Color(0xFF2A0F05),
            secondary = Color(0xFFFFA27A),
            secondaryContainer = Color(0xFF2A2F5E),
            onSecondaryContainer = Color(0xFFF4F1FF),
            // The clock picker's AM/PM, which is stock pink otherwise.
            tertiaryContainer = Color(0xFF2A2F5E),
            onTertiaryContainer = Color(0xFFF4F1FF),
            surfaceVariant = Color(0xFF222B5C),
            onSurfaceVariant = Color(0xFFAAB2DC),
            primaryContainer = Color(0xFF2A2F5E),
            onPrimaryContainer = Color(0xFFF4F1FF),
            background = Color(0xFF0E1433),
            surface = Color(0xFF182046),
            surfaceContainerLowest = Color(0xFF182046),
            surfaceContainerLow = Color(0xFF182046),
            surfaceContainer = Color(0xFF182046),
            surfaceContainerHigh = Color(0xFF182046),
            surfaceContainerHighest = Color(0xFF222B5C),
            onBackground = Color(0xFFF4F1FF),
            onSurface = Color(0xFFF4F1FF),
            outline = Color(0xFF323D75),
            outlineVariant = Color(0xFF323D75),
            error = Color(0xFFFCA5A5),
        ),
    )
    // Pure black background and near-black surfaces for OLED screens (web `[data-theme="amoled"]`).
    AppThemeMode.AMOLED -> LanternPalette(
        bg = Color(0xFF000000),
        surface = Color(0xFF0A0A0C),
        alt = Color(0xFF141418),
        accent = Color(0xFFFF6B3D),
        accentInk = Color(0xFFFF8A62),
        ink = Color(0xFFF3EFE8),
        muted = Color(0xFFA6A095),
        pixelBg = Color(0xFF000000),
        activeTrackBg = Color(0x2EF25C2A),
        border = Color(0xFF25252D),
        accentFill = Color(0xFFFF6B3D),
        onAccent = Color(0xFF1A0F0A),
        meterTrack = Color(0xFF25252D),
        dangerInk = Color(0xFFFCA5A5),
        okInk = Color(0xFF86EFAC),
        categories = DarkCategories,
        colorScheme = darkColorScheme(
            primary = Color(0xFFFF6B3D),
            onPrimary = Color(0xFF1A0F0A),
            secondary = Color(0xFFFF8A62),
            secondaryContainer = Color(0xFF2A1810),
            onSecondaryContainer = Color(0xFFF3EFE8),
            // The clock picker's AM/PM, which is stock pink otherwise.
            tertiaryContainer = Color(0xFF2A1810),
            onTertiaryContainer = Color(0xFFF3EFE8),
            surfaceVariant = Color(0xFF141418),
            onSurfaceVariant = Color(0xFFA6A095),
            primaryContainer = Color(0xFF2A1810),
            onPrimaryContainer = Color(0xFFF3EFE8),
            background = Color(0xFF000000),
            surface = Color(0xFF0A0A0C),
            surfaceContainerLowest = Color(0xFF0A0A0C),
            surfaceContainerLow = Color(0xFF0A0A0C),
            surfaceContainer = Color(0xFF0A0A0C),
            surfaceContainerHigh = Color(0xFF0A0A0C),
            surfaceContainerHighest = Color(0xFF141418),
            onBackground = Color(0xFFF3EFE8),
            onSurface = Color(0xFFF3EFE8),
            outline = Color(0xFF25252D),
            outlineVariant = Color(0xFF25252D),
            error = Color(0xFFFCA5A5),
        ),
    )
}

/**
 * Baloo 2 for headings and titles, same as the web `--font-display`. One variable font file;
 * each weight picks its own point on the weight axis. Licence: assets/OFL-Baloo2.txt.
 */
@OptIn(ExperimentalTextApi::class)
val HeadingFont = FontFamily(
    listOf(
        FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold, FontWeight.ExtraBold,
    ).map { w ->
        Font(
            R.font.baloo2_variable,
            weight = w,
            variationSettings = FontVariation.Settings(FontVariation.weight(w.weight)),
        )
    },
)

/** Material text styles: display, headline and title use Baloo 2; body and label keep the system face. */
fun lanternTypography(): Typography {
    val base = Typography()
    fun TextStyle.heading() = copy(fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold)
    return base.copy(
        displayLarge = base.displayLarge.heading(),
        displayMedium = base.displayMedium.heading(),
        displaySmall = base.displaySmall.heading(),
        headlineLarge = base.headlineLarge.heading(),
        headlineMedium = base.headlineMedium.heading(),
        headlineSmall = base.headlineSmall.heading(),
        titleLarge = base.titleLarge.heading(),
        titleMedium = base.titleMedium.copy(fontFamily = HeadingFont, fontWeight = FontWeight.Bold),
        titleSmall = base.titleSmall.copy(fontFamily = HeadingFont, fontWeight = FontWeight.Bold),
        // Button and chip labels.
        labelLarge = base.labelLarge.copy(fontWeight = FontWeight.Bold),
    )
}

/** The face of the "Lantern" wordmark, same as the web header. Licence: assets/OFL-Dongle.txt. */
val WordmarkFont = FontFamily(Font(R.font.dongle_regular))

val WordmarkStyle = TextStyle(
    lineHeight = 1.em,
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
    platformStyle = PlatformTextStyle(includeFontPadding = false),
)
