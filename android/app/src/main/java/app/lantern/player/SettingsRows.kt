package app.lantern.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Coffee
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** A group of settings: its name, then one panel with a row per setting. Nothing when it has no rows. */
@Composable
internal fun SettingsSection(title: String, palette: LanternPalette, rows: List<@Composable ColumnScope.() -> Unit>) {
    if (rows.isEmpty()) return
    Column(modifier = Modifier.padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GroupHeading(title, palette)
        ActionGroup(palette, rows)
    }
}

/** The name above a group of rows. */
@Composable
internal fun GroupHeading(title: String, palette: LanternPalette, modifier: Modifier = Modifier) {
    Text(
        title,
        color = palette.ink,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 17.sp,
        fontFamily = HeadingFont,
        modifier = modifier.padding(start = 4.dp).semantics { heading() },
    )
}

/**
 * One setting in a [SettingsSection]. With [checked] the whole row is a switch; otherwise [onClick] makes it a button,
 * and [chevron] marks one that opens another page. [content] goes below the text.
 */
@Composable
internal fun SettingRow(
    title: String,
    palette: LanternPalette,
    detail: String = "",
    checked: Boolean? = null,
    onCheckedChange: (Boolean) -> Unit = {},
    onClick: (() -> Unit)? = null,
    /** A short value at the right edge, before the chevron. */
    value: String = "",
    chevron: Boolean = false,
    /** A picture of what the tap does, for a row that acts right away. */
    actionIcon: ImageVector? = null,
    /** Set for a row that opens in place: whether it is open now. */
    expanded: Boolean? = null,
    enabled: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val tap = when {
        checked != null -> Modifier.toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
        onClick != null -> Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        else -> Modifier
    }
    val state = if (expanded == null) Modifier else Modifier.semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
    Column(modifier = Modifier.fillMaxWidth().then(tap).then(state).padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.heightIn(min = if (tap === Modifier) 0.dp else 32.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            leading?.invoke()
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, lineHeight = 20.sp)
                if (detail.isNotEmpty()) Text(detail, color = palette.muted, fontSize = 13.sp, lineHeight = 18.sp)
            }
            if (value.isNotEmpty()) Text(value, color = palette.muted, fontSize = 13.sp)
            if (checked != null) LanternSwitch(checked = checked, onCheckedChange = null, enabled = enabled)
            if (expanded != null) Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null, tint = palette.muted, modifier = Modifier.size(24.dp))
            if (actionIcon != null) Icon(actionIcon, contentDescription = null, tint = palette.muted, modifier = Modifier.size(24.dp))
            if (chevron) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = palette.muted, modifier = Modifier.size(24.dp))
        }
        content?.invoke(this)
    }
}

/**
 * One choice of a few short ones, on a single line: joined segments, the chosen one tinted like a chosen [LanternChip].
 * Looks 40dp tall but takes taps over 48dp. With large text the choices become chips that wrap.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun <T> LanternSegments(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    if (LocalDensity.current.fontScale > 1.15f) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.selectableGroup()) {
            options.forEach { (value, label) -> LanternChip(label, selected = value == selected) { onSelect(value) } }
        }
        return
    }
    Box(contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxWidth().height(40.dp).background(scheme.surfaceVariant, RoundedCornerShape(12.dp)))
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 3.dp).selectableGroup()) {
            options.forEach { (value, label) ->
                val on = value == selected
                val taps = remember { MutableInteractionSource() }
                val shape = RoundedCornerShape(10.dp)
                Box(
                    // Longer names get more of the line.
                    modifier = Modifier.weight(label.length + 6f).height(48.dp)
                        .selectable(selected = on, interactionSource = taps, indication = null, role = Role.RadioButton, onClick = { onSelect(value) }),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = shape,
                        color = if (on) scheme.secondaryContainer else scheme.surfaceVariant,
                        contentColor = if (on) scheme.secondary else scheme.onSurface,
                        border = if (on) BorderStroke(1.5.dp, scheme.primary) else null,
                        modifier = Modifier.fillMaxWidth().height(34.dp).clip(shape).indication(taps, ripple()),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(label, fontSize = 13.sp, letterSpacing = 0.sp, maxLines = 1, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

/** Opens [url] in the browser; false when no browser opens. */
internal fun openLink(context: Context, url: String): Boolean =
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess

private fun noBrowser(url: String) = "Couldn't open a browser. Visit ${url.substringAfter("://")}"

/** A row that opens a web page; if no browser opens, it shows the address instead. */
@Composable
internal fun LinkRow(title: String, url: String, detail: String, palette: LanternPalette) {
    val context = LocalContext.current.applicationContext
    var failed by remember(url) { mutableStateOf(false) }
    SettingRow(
        title, palette,
        detail = if (failed) noBrowser(url) else detail,
        actionIcon = Icons.AutoMirrored.Filled.OpenInNew,
        onClick = { failed = !openLink(context, url) },
    )
}

/** The Ko-fi link: a tinted box with a filled button, so it stands out from the rows around it. */
@Composable
internal fun SupportSection(palette: LanternPalette) {
    val context = LocalContext.current.applicationContext
    var failed by remember { mutableStateOf(false) }
    Column(modifier = Modifier.padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GroupHeading("Support Lantern", palette)
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = palette.ink,
            border = BorderStroke(1.dp, palette.accent),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (failed) noBrowser(TIP_URL) else "Hello! I started Lantern for my own toddler, and I'm so glad your family is using it too. If you'd like to say thanks, you can leave a tip on Ko-fi.",
                    fontSize = 15.sp, lineHeight = 20.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                LanternButton(onClick = { failed = !openLink(context, TIP_URL) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Icon(Icons.Default.Coffee, contentDescription = null, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("Buy me a coffee", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/** The name of a player layout, for its row in Settings. */
internal fun playerLayoutName(layout: PlayerLayout): String = PLAYER_PRESETS.firstOrNull { it.id == layout.preset }?.label ?: "Custom"

/** The adult's own player controls, opened from Settings. Leaving with changes asks whether to save them. */
@Composable
internal fun PlayerLayoutPage(api: LanternApi, palette: LanternPalette, onSaved: () -> Unit, onBack: () -> Unit) {
    // Keyed on the profile so a switch of profile starts from that profile's layout.
    val owner = api.savedUser?.id
    var draft by remember(owner) { mutableStateOf(api.savedUser?.playerLayout ?: STANDARD_PLAYER_LAYOUT) }
    var saved by remember(owner) { mutableStateOf(draft) }
    var status by remember(owner) { mutableStateOf("") }
    var busy by remember(owner) { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun save(thenLeave: Boolean) {
        busy = true
        scope.launch {
            api.saveMyPlayerLayout(draft).fold(
                { draft = it; saved = it; status = "Saved"; onSaved(); if (thenLeave) onBack() },
                { status = friendlyError(it, "Couldn't save") },
            )
            busy = false
        }
    }
    val back = { if (busy) Unit else if (draft != saved) leaving = true else onBack() }
    BackHandler(onBack = back)
    if (leaving) {
        AlertDialog(
            onDismissRequest = { leaving = false },
            title = { Text("Save your player layout?") },
            confirmButton = { TextButton(onClick = { leaving = false; save(thenLeave = true) }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { leaving = false; onBack() }) { Text("Don't save") } },
        )
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TextButton(onClick = back, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to Settings") }
            SettingCard("Player layout", if (status == "Saved") status else "Which controls your player shows", palette) {
                Spacer(Modifier.height(4.dp))
                PlayerLayoutEditor(draft, palette, onChange = { draft = it; status = "" }, enabled = !busy)
            }
        }
        // Below the list, so it is in reach whichever switch was changed.
        if (draft != saved) {
            HorizontalDivider(color = palette.border)
            if (status.isNotEmpty()) {
                Text(status, color = palette.dangerInk, fontSize = 13.sp, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite })
            }
            LanternButton(
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).heightIn(min = 48.dp),
                onClick = { save(thenLeave = false) },
            ) { Text(if (busy) "Saving..." else "Save layout") }
        }
    }
}
