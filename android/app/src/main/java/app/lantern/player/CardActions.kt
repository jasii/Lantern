package app.lantern.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The two shapes the card details sheet puts its actions in: a row of quick ones, and a list of the rest. */

/** One quick action. [on] accents the icon: the book is already there (Up Next, a shelf, this device). */
data class QuickAction(val label: String, val icon: ImageVector, val on: Boolean = false, val onClick: () -> Unit)

/** Quick actions side by side at equal widths. Alone, or with large text, each takes a full line instead. */
@Composable
fun QuickActions(actions: List<QuickAction>, palette: LanternPalette) {
    if (actions.isEmpty()) return
    if (actions.size == 1 || LocalDensity.current.fontScale >= 1.3f) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            actions.forEach { action ->
                QuickSurface(action, Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    ) {
                        QuickIcon(action, palette)
                        Text(action.label, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    }
                }
            }
        }
        return
    }
    Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        actions.forEach { action ->
            QuickSurface(action, Modifier.weight(1f).fillMaxHeight()) {
                Column(
                    modifier = Modifier.heightIn(min = 72.dp).padding(horizontal = 6.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    QuickIcon(action, palette)
                    Text(
                        action.label,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        lineHeight = 16.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickSurface(action: QuickAction, modifier: Modifier, content: @Composable () -> Unit) {
    Surface(
        onClick = action.onClick,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.semantics { role = Role.Button },
        content = content,
    )
}

@Composable
private fun QuickIcon(action: QuickAction, palette: LanternPalette) {
    Icon(
        action.icon,
        contentDescription = null,
        tint = if (action.on) palette.accentInk else MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.size(22.dp),
    )
}

/** One outlined box around a list of [ActionRow]s. */
@Composable
fun ActionGroup(palette: LanternPalette, rows: List<@Composable ColumnScope.() -> Unit>) {
    if (rows.isEmpty()) return
    Surface(
        color = palette.surface,
        contentColor = palette.ink,
        border = BorderStroke(1.dp, palette.border),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            rows.forEachIndexed { i, row ->
                if (i > 0) HorizontalDivider(color = palette.alt)
                row()
            }
        }
    }
}

/**
 * One row of an [ActionGroup] drawn on its own, so a long list can load its rows as they scroll in: [first] and [last]
 * round the box's corners, and every other row gets the line above it.
 */
fun Modifier.groupSlice(first: Boolean, last: Boolean, palette: LanternPalette): Modifier {
    val top = if (first) 16.dp else 0.dp
    val bottom = if (last) 16.dp else 0.dp
    return fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom)).drawBehind {
        val line = 1.dp.toPx()
        val radius = 16.dp.toPx()
        // The box reaches past the row where it goes on, and the clip above cuts it off there.
        val from = if (first) line / 2 else -2 * radius
        val to = if (last) size.height - line / 2 else size.height + 2 * radius
        drawRect(palette.surface)
        if (!first) drawLine(palette.alt, Offset(line, line / 2), Offset(size.width - line, line / 2), line)
        drawRoundRect(
            palette.border, Offset(line / 2, from), Size(size.width - line, to - from),
            CornerRadius(radius - line / 2), style = Stroke(line),
        )
    }
}

/** Where an [ActionRow]'s text starts, so what opens under a row lines up with it. */
val ACTION_ROW_TEXT_START = 52.dp

/** An action in an [ActionGroup]: icon, name and, when it helps, a line below that also says how it went. */
@Composable
fun ActionRow(
    title: String,
    icon: ImageVector,
    palette: LanternPalette,
    hint: String = "",
    hintIsError: Boolean = false,
    enabled: Boolean = true,
    /** For a row that deletes something. */
    danger: Boolean = false,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit = {},
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, contentDescription = null, tint = if (danger) palette.dangerInk else palette.accentInk, modifier = Modifier.size(22.dp).alpha(if (enabled) 1f else 0.5f))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = if (danger) palette.dangerInk else palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.alpha(if (enabled) 1f else 0.5f))
            if (hint.isNotEmpty()) {
                Text(
                    hint,
                    color = if (hintIsError) palette.dangerInk else palette.muted,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        trailing()
    }
}
