package app.lantern.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.cast.MediaRouteButton
import androidx.media3.cast.rememberMediaRouteButtonState

private const val INTRO_PREF = "cast_intro_shown"

/**
 * The cast button for the top bar of the library, the shelf and the player. Nothing shows on a phone that cannot cast,
 * or for a child who may not (see [castButtonKind]). Adults and children allowed any device get Google's standard
 * button and dialog; a child with chosen devices gets our own list, which holds only those devices. [family] is the
 * family's device list, which gives the chosen devices their names.
 */
@Composable
fun CastButton(palette: LanternPalette, rights: CastRights, family: List<CastDeviceInfo>) {
    val kind = castButtonKind(Casting.available, rights)
    if (kind == CastButtonKind.NONE) return
    val context = LocalContext.current
    val nearby = rememberNearbyCastDevices()
    val visible = if (kind == CastButtonKind.OWN_PICKER) allowedNearby(nearby.devices, family) else nearby.devices
    var picker by remember { mutableStateOf(false) }
    var stopAsk by remember { mutableStateOf(false) }
    val casting = Casting.device

    // Most casting apps tint the button with the app bar's colours; this one follows the accent like the other icons.
    CompositionLocalProvider(LocalContentColor provides palette.accent) {
        if (kind == CastButtonKind.STANDARD) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                MediaRouteButton(Modifier.size(48.dp), rememberMediaRouteButtonState())
            }
        } else {
            val label = when {
                casting != null -> "Casting to ${casting.name}. Stop casting"
                Casting.connecting -> "Connecting to a speaker or TV"
                else -> "Play on a speaker or TV"
            }
            IconButton(
                onClick = { if (casting != null) stopAsk = true else if (!Casting.connecting) picker = true },
                modifier = Modifier.size(48.dp),
            ) {
                when {
                    Casting.connecting && casting == null -> LoadingSpinner(palette, size = 22, modifier = Modifier.semantics { contentDescription = label })
                    casting != null -> Icon(Icons.Default.CastConnected, contentDescription = label, tint = palette.accent)
                    else -> Icon(Icons.Default.Cast, contentDescription = label, tint = palette.accent)
                }
            }
        }
    }

    if (picker) CastPicker(palette, visible, onPick = { picker = false; nearby.connect(it.deviceId) }, onDismiss = { picker = false })
    if (stopAsk && casting != null) AlertDialog(
        onDismissRequest = { stopAsk = false },
        title = { Text("Casting to ${casting.name}") },
        confirmButton = { TextButton(onClick = { stopAsk = false; Casting.stopCasting(context) }) { Text("Stop casting", color = palette.dangerInk) } },
        dismissButton = { TextButton(onClick = { stopAsk = false }) { Text("Keep casting") } },
    )

    // One short introduction, the first time a device this person can use is found on this phone.
    val prefs = remember { context.getSharedPreferences("lantern_prefs", android.content.Context.MODE_PRIVATE) }
    var shown by remember { mutableStateOf(prefs.getBoolean(INTRO_PREF, false)) }
    val intro = if (casting == null && !picker) introTarget(visible, shown) else null
    fun introDone() { shown = true; prefs.edit().putBoolean(INTRO_PREF, true).apply() }
    if (intro != null) AlertDialog(
        onDismissRequest = { introDone() },
        title = { Text("Play on ${intro.name}") },
        text = { Text("Tap the cast button at the top of the screen to play your books on a speaker or TV.") },
        confirmButton = { TextButton(onClick = { introDone() }) { Text("Got it") } },
    )
}

/** The devices a child may play to that are near right now, or a plain line when there are none. */
@Composable
private fun CastPicker(palette: LanternPalette, devices: List<CastDeviceInfo>, onPick: (CastDeviceInfo) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Play on") },
        text = {
            if (devices.isEmpty()) {
                Text(CAST_NO_NEARBY_TEXT, color = palette.muted)
            } else Column(Modifier.fillMaxWidth()) {
                devices.forEach { d ->
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = "Play on ${d.name}") { onPick(d) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(Icons.Default.Cast, contentDescription = null, tint = palette.accent)
                        Text(d.name, color = palette.ink, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

/** "Casting to Kitchen speaker", shown on the mini player while a cast runs. */
@Composable
fun CastingLine(palette: LanternPalette, device: CastDeviceInfo, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(Icons.Default.CastConnected, contentDescription = null, tint = palette.accent, modifier = Modifier.size(14.dp))
        Text("Casting to ${device.name}", fontSize = 12.sp, color = palette.accent, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** On the player screen: where the book is playing and a way to stop casting. Leaving the screen never stops it. */
@Composable
fun CastingBanner(palette: LanternPalette, device: CastDeviceInfo) {
    val context = LocalContext.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Default.CastConnected, contentDescription = null, tint = palette.accent)
        Text("Casting to ${device.name}", color = palette.ink, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), maxLines = 2)
        TextButton(onClick = { Casting.stopCasting(context) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Stop casting", color = palette.dangerInk, fontWeight = FontWeight.SemiBold)
        }
    }
}
