package app.lantern.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Picks what the player shows for one profile: preset chips (accent tint and a check when chosen) and a switch per
 * control. Choosing a preset fills the switches; changing a switch moves the layout to Custom. Used for a child in
 * the child editor and for the signed-in adult in Settings. [who] is whose player it is, when it is not your own.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlayerLayoutEditor(
    layout: PlayerLayout,
    palette: LanternPalette,
    onChange: (PlayerLayout) -> Unit,
    enabled: Boolean = true,
    who: String? = null,
) {
    val presets = PLAYER_PRESETS.map { it.id to it.label } + (PLAYER_PRESET_CUSTOM to "Custom")
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.selectableGroup(),
        ) {
            presets.forEach { (id, label) ->
                LanternChip(label, selected = layout.preset == id, enabled = enabled) {
                    if (id == PLAYER_PRESET_CUSTOM) onChange(layout.copy(preset = id)) else onChange(applyPlayerPreset(id))
                }
            }
        }
        PLAYER_PRESETS.firstOrNull { it.id == layout.preset }?.let { Text(it.hint, color = palette.muted, fontSize = 13.sp) }
        PlayerFlag.entries.filter { flagApplies(layout, it) }.forEach { flag ->
            val on = layout.flag(flag)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .toggleable(value = on, enabled = enabled, role = Role.Switch, onValueChange = { onChange(togglePlayerFlag(layout, flag, it)) }),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(flag.label, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text(flag.hint, color = palette.muted, fontSize = 12.sp)
                }
                LanternSwitch(checked = on, onCheckedChange = null, enabled = enabled)
            }
        }
        Text("Play, pause and the title always show." + if (who != null) " This is the player $who sees." else "", color = palette.muted, fontSize = 12.sp)
        PlayerPreview(layout, palette)
    }
}
