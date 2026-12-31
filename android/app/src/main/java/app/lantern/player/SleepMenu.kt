package app.lantern.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

/** Sleep timer choices on the moon chip: every timer the app offers, same wording as Settings. */
val SLEEP_MENU_CHOICES = listOf(15, 30, 45, 60, 90, SleepTimer.END_OF_CHAPTER, SleepTimer.END_OF_BOOK)

fun sleepMenuLabel(choice: Int): String = when (choice) {
    SleepTimer.END_OF_CHAPTER -> "End of chapter"
    SleepTimer.END_OF_BOOK -> "End of book"
    else -> "$choice min"
}

/** What the running timer has left, for the Off row ("30 min left", "Until end of book"). */
fun sleepMenuLeft(choice: Int, leftMin: Int): String = when {
    choice == SleepTimer.OFF -> ""
    choice > 0 -> "$leftMin min left"
    else -> "Until ${sleepMenuLabel(choice).lowercase()}"
}

/**
 * Moon chip that opens the Lantern sleep timer card in place, with no trip through Settings, so it also
 * works while the device is locked. Shows the minutes left while a timer in minutes runs. One shared
 * composable for the mini player and the full player. [idleTint] colours the moon while no timer runs: the
 * player's artwork panel is dark in every theme, so it passes a light tone there.
 */
@Composable
fun SleepMenuChip(palette: LanternPalette, modifier: Modifier = Modifier, idleTint: Color = palette.muted) {
    var open by remember { mutableStateOf(false) }
    val on = SleepTimer.choice != SleepTimer.OFF
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        IconButton(
            onClick = { open = true },
            modifier = Modifier.semantics {
                contentDescription = if (on) "Sleep timer, ${SleepTimer.status()}" else "Sleep timer"
            },
        ) {
            Icon(Icons.Default.Bedtime, contentDescription = null, tint = if (on) palette.accent else idleTint, modifier = Modifier.size(22.dp))
        }
        if (SleepTimer.choice > 0) {
            Text("${SleepTimer.leftMin}m", color = palette.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(end = 4.dp))
        }
        if (open) SleepMenuCard(palette, onDismiss = { open = false })
    }
}

/** Puts the card above the chip when there is room (the mini player sits at the bottom), else below. */
internal class SleepMenuPosition(private val gapPx: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val x = (anchorBounds.right - popupContentSize.width).coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
        val above = anchorBounds.top - popupContentSize.height - gapPx
        val y = if (above >= 0) above else (anchorBounds.bottom + gapPx).coerceAtMost((windowSize.height - popupContentSize.height).coerceAtLeast(0))
        return IntOffset(x, y)
    }
}

/** Shared Lantern popup card: surface, 1dp border, 16dp radius, focusable so outside tap and back dismiss it. */
@Composable
fun LanternPopupCard(
    palette: LanternPalette,
    positionProvider: PopupPositionProvider,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = 240.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Popup(
        popupPositionProvider = positionProvider,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Surface(
            color = palette.surface,
            contentColor = palette.ink,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, palette.border),
            shadowElevation = 8.dp,
            modifier = modifier,
        ) {
            Column(
                modifier = Modifier.width(width).heightIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun SleepMenuCard(palette: LanternPalette, onDismiss: () -> Unit) {
    val gap = with(LocalDensity.current) { 8.dp.roundToPx() }
    LanternPopupCard(palette, remember(gap) { SleepMenuPosition(gap) }, onDismiss) {
        Text(
            "Sleep timer",
            color = palette.ink,
            fontFamily = HeadingFont,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 18.sp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
        )
        if (SleepTimer.choice != SleepTimer.OFF) {
            SleepMenuRow(
                icon = Icons.Default.Close,
                label = "Off",
                detail = sleepMenuLeft(SleepTimer.choice, SleepTimer.leftMin),
                selected = false,
                palette = palette,
                role = Role.Button,
            ) {
                SleepTimer.set(SleepTimer.OFF)
                onDismiss()
            }
        }
        SLEEP_MENU_CHOICES.forEach { choice ->
            SleepMenuRow(
                icon = if (choice > 0) Icons.Default.Schedule else Icons.Default.Bedtime,
                label = sleepMenuLabel(choice),
                detail = "",
                selected = SleepTimer.choice == choice,
                palette = palette,
                role = Role.RadioButton,
            ) {
                SleepTimer.set(choice)
                onDismiss()
            }
        }
    }
}

@Composable
private fun SleepMenuRow(
    icon: ImageVector,
    label: String,
    detail: String,
    selected: Boolean,
    palette: LanternPalette,
    role: Role,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .padding(horizontal = 8.dp)
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(if (selected) palette.accent.copy(alpha = 0.14f) else Color.Transparent)
            .selectable(selected = selected, role = role, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = if (selected) palette.accentInk else palette.muted, modifier = Modifier.size(22.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                label,
                color = if (selected) palette.accentInk else palette.ink,
                fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Medium,
                fontSize = 16.sp,
            )
            if (detail.isNotEmpty()) Text(detail, color = palette.muted, fontSize = 13.sp)
        }
        if (selected) Icon(Icons.Default.Check, contentDescription = "Selected", tint = palette.accentInk, modifier = Modifier.size(20.dp))
    }
}
