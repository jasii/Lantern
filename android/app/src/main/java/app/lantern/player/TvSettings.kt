package app.lantern.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** Idle seconds before the burn-in screen takes over; 0 turns it off. */
val GUARD_CHOICES = listOf(0, 25, 60, 300)

fun <T> List<T>.after(current: T): T = this[(indexOf(current) + 1) % size]

private fun guardLabel(seconds: Int) = when {
    seconds == 0 -> "Off"
    seconds < 60 -> "After $seconds seconds"
    else -> "After ${seconds / 60} min"
}

@Composable
fun TvSettings(
    api: LanternApi,
    playingCard: LanternCard?,
    controller: androidx.media3.session.MediaController?,
    palette: LanternPalette,
    themeMode: AppThemeMode,
    onCycleTheme: () -> Unit,
    guardSec: Int,
    onCycleGuard: () -> Unit,
    recapStatus: RecapStatus?,
    onToggleRecap: () -> Unit,
    onShowRecap: () -> Unit,
    onRefresh: suspend () -> String,
    onSignOut: () -> Unit,
    /** A child's session: only the sleep timer and Switch profile. */
    kid: Boolean,
    /** Compose state from the caller: this device has a home-device token. */
    homeDevice: Boolean,
    /** Back to "Who's listening?": ends this session and keeps the device token. */
    onSwitchProfile: () -> Unit,
    me: MeInfo?,
    /** Moves the account to another household; returns an error message, or null when it worked. */
    onSwitchHousehold: suspend (HouseholdInfo) -> String?,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var refreshStatus by remember { mutableStateOf("") }
    val update = rememberUpdateCheck()
    var showDownloads by rememberSaveable { mutableStateOf(false) }
    if (showDownloads) {
        TvDownloadsPage(palette = palette, adult = !kid, onBack = { showDownloads = false })
        return
    }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }

    LazyColumn(modifier = Modifier.width(620.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            val left = if (SleepTimer.choice > 0) " (${SleepTimer.leftMin} min left)" else ""
            SettingRow("Sleep timer", SleepTimer.label(SleepTimer.choice) + left, palette, Modifier.focusRequester(first)) {
                SleepTimer.set(SleepTimer.CHOICES.after(SleepTimer.choice))
            }
        }
        if (homeDevice) item { SettingRow("Switch profile", "Back to Who's listening?", palette, onClick = onSwitchProfile) }
        item(key = "downloads_row") { SettingRow("Downloads and storage", "Saved books and the cache", palette) { showDownloads = true } }
        if (!kid) {
        if (playingCard != null && playingCard.isStories()) {
            item(key = "speed_${playingCard.slug}") {
                var speed by remember(playingCard.slug) { mutableStateOf(api.speedFor(playingCard)) }
                SettingRow("Playback speed: ${playingCard.title}", formatSpeed(speed), palette) {
                    val next = PLAYBACK_SPEEDS.after(speed)
                    speed = next
                    api.setSpeed(playingCard.slug, next)
                    controller?.setPlaybackSpeed(next)
                }
            }
        }
        item { SettingRow("Theme", themeMode.label, palette, onClick = onCycleTheme) }
        item {
            var autoplay by remember { mutableStateOf(api.autoplay) }
            SettingRow("Autoplay when opening a book", if (autoplay) "On" else "Off", palette) {
                autoplay = !autoplay
                api.autoplay = autoplay
            }
        }
        item {
            var evenVolume by remember { mutableStateOf(api.evenVolume) }
            Column {
                SettingRow("Even volume", if (evenVolume) "On" else "Off", palette) {
                    evenVolume = !evenVolume
                    api.evenVolume = evenVolume
                }
                Text(
                    "Quiet books are turned up and loud ones down",
                    color = palette.muted,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(start = 16.dp, top = 4.dp),
                )
            }
        }
        if (recapStatus?.available != false) item { SettingRow("Lantern Recap", if (recapStatus?.enabled != false) "On" else "Off", palette, onClick = onToggleRecap) }
        if (recapStatus?.canRestore == true) {
            item { SettingRow("Show Recap", "Your ${recapStatus.year} in stories", palette, onClick = onShowRecap) }
        }
        item { SettingRow("Screen guard (OLED)", guardLabel(guardSec), palette, onClick = onCycleGuard) }
        if (homeDevice) item {
            var autoOn by remember { mutableStateOf(api.autoProfile != null && api.autoProfile == api.savedUser?.id) }
            SettingRow("Open this profile automatically", if (autoOn) "On" else "Off", palette) {
                autoOn = !autoOn
                api.autoProfile = if (autoOn) api.savedUser?.id else null
            }
        }
        val households = me?.households.orEmpty()
        if (households.size > 1) item {
            var message by remember { mutableStateOf("") }
            val active = households.firstOrNull { it.id == me?.activeHouseholdId }
            SettingRow("Family", message.ifEmpty { active?.name.orEmpty() }, palette) {
                val next = households[(households.indexOfFirst { it.id == me?.activeHouseholdId } + 1) % households.size]
                scope.launch { message = onSwitchHousehold(next) ?: "" }
            }
        }
        item {
            SettingRow("Refresh library", refreshStatus, palette) {
                refreshStatus = "Refreshing..."
                scope.launch { refreshStatus = onRefresh() }
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingRow("Check for updates", update.status, palette, onClick = update.run)
                update.percent?.let { UpdateProgress(it, palette) }
            }
        }
        item { SettingRow("Sign out", "${api.savedUser?.username.orEmpty()} on ${api.serverUrl.substringAfter("://")}", palette, onClick = onSignOut) }
        item {
            Text(
                "Lantern version ${Updater.installedVersion(context)}",
                color = palette.muted,
                fontSize = 14.sp,
                modifier = Modifier.padding(start = 16.dp, top = 8.dp),
            )
        }
        }
    }
}

@Composable
internal fun SettingRow(
    label: String,
    value: String,
    palette: LanternPalette,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .tvFocusRing(focused, palette, shape)
            .clip(shape)
            .background(palette.surface)
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = palette.ink, fontSize = 18.sp, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold)
        Text(value, color = palette.muted, fontSize = 15.sp)
    }
}
