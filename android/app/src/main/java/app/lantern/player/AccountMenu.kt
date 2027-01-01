package app.lantern.player

import androidx.compose.material3.Badge
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SwitchAccount
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupPositionProvider

/** Opens just under the avatar, right edges aligned, clamped inside the window. */
private class AccountMenuPosition(private val gapPx: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val x = (anchorBounds.right - popupContentSize.width).coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
        val y = (anchorBounds.bottom + gapPx).coerceAtMost((windowSize.height - popupContentSize.height).coerceAtLeast(0))
        return IntOffset(x, y)
    }
}

/**
 * Lantern account card under the avatar. The caller decides which rows show (accountMenuLayout) and
 * passes the row actions; [lock] is null when there is nothing to lock. Rows dismiss before acting.
 */
@Composable
fun AccountMenuCard(
    palette: LanternPalette,
    name: String,
    roleLabel: String,
    avatar: String? = null,
    color: String? = null,
    photoUrl: String? = null,
    showSettings: Boolean,
    showFamily: Boolean,
    showAdmin: Boolean,
    showCards: Boolean,
    showSwitch: Boolean = false,
    lockLabel: String?,
    lockEnabled: Boolean,
    onDismiss: () -> Unit,
    onSettings: () -> Unit,
    onFamily: () -> Unit,
    onAdmin: () -> Unit,
    onCards: () -> Unit,
    onLock: () -> Unit,
    onSwitch: () -> Unit = {},
    /** Cards waiting for the server admin, shown as a number on the Cards row. */
    cardsWaiting: Int = 0,
    /** Opens the tip page; the row only shows with it. */
    onSupport: (() -> Unit)? = null,
    onHideSupport: () -> Unit = {},
) {
    val gap = with(LocalDensity.current) { 8.dp.roundToPx() }
    LanternPopupCard(palette, remember(gap) { AccountMenuPosition(gap) }, onDismiss, width = 288.dp) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AvatarView(name, avatar, color, photoUrl, 40.dp, description = null)
            Column(modifier = Modifier.weight(1f).semantics(mergeDescendants = true) { heading() }) {
                Text(name, color = palette.ink, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (roleLabel.isNotEmpty()) Text(roleLabel, color = palette.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (showSwitch) SwitchPill(palette) { onDismiss(); onSwitch() }
        }
        val any = showSettings || showFamily || showAdmin || showCards
        if (any) HorizontalDivider(color = palette.border, modifier = Modifier.padding(vertical = 4.dp))
        if (showSettings) AccountMenuRow(Icons.Default.Settings, "Settings", palette, true) { onDismiss(); onSettings() }
        if (showFamily) AccountMenuRow(Icons.Default.Groups, "Family", palette, true) { onDismiss(); onFamily() }
        if (showAdmin) AccountMenuRow(Icons.Default.AdminPanelSettings, "Admin", palette, true) { onDismiss(); onAdmin() }
        if (showCards) AccountMenuRow(Icons.Default.AddCircleOutline, "Cards", palette, true, badge = waitingBadge(cardsWaiting)) { onDismiss(); onCards() }
        if (onSupport != null) Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { AccountMenuRow(Icons.Default.FavoriteBorder, "Support Lantern", palette, true) { onDismiss(); onSupport() } }
            IconButton(onClick = onHideSupport, modifier = Modifier.padding(end = 8.dp).size(48.dp)) {
                Icon(Icons.Default.Close, contentDescription = "Hide Support Lantern", tint = palette.muted, modifier = Modifier.size(18.dp))
            }
        }
        if (lockLabel != null) {
            HorizontalDivider(color = palette.border, modifier = Modifier.padding(vertical = 4.dp))
            AccountMenuRow(Icons.Default.Lock, lockLabel, palette, lockEnabled) { onDismiss(); onLock() }
        }
    }
}

@Composable
private fun AccountMenuRow(icon: ImageVector, label: String, palette: LanternPalette, enabled: Boolean, badge: String? = null, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .padding(horizontal = 8.dp)
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = if (enabled) palette.accentInk else palette.muted, modifier = Modifier.size(22.dp))
        Text(label, color = if (enabled) palette.ink else palette.muted, fontWeight = FontWeight.Medium, fontSize = 16.sp)
        if (badge != null) {
            Spacer(Modifier.weight(1f))
            Badge(Modifier.semantics { contentDescription = "$badge waiting for you" }) { Text(badge) }
        }
    }
}

/** Tonal pill beside the name: back to Who's listening?, same action as Settings > Switch profile. */
@Composable
private fun SwitchPill(palette: LanternPalette, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(palette.alt)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Switch profile" }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Default.SwitchAccount, contentDescription = null, tint = palette.accentInk, modifier = Modifier.size(20.dp))
        Text("Switch", color = palette.accentInk, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1)
    }
}
