package app.lantern.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Quick-pick speeds shown as chips under the slider. */
val SPEED_PRESETS = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)

/**
 * Fine playback speed control: a 0.50x to 2.00x slider in 0.05 steps with a live readout, preset chips
 * and a Reset button. Shared by the Settings card and the player's speed popup.
 */
@Composable
fun SpeedControl(
    speed: Float,
    palette: LanternPalette,
    onSpeed: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val current = snapSpeed(speed)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(
                formatSpeed(current),
                color = palette.ink,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 22.sp,
                modifier = Modifier.weight(1f).semantics { contentDescription = "Playback speed ${formatSpeed(current)}" },
            )
            TextButton(
                onClick = { onSpeed(1f) },
                enabled = current != 1f,
                modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Reset speed to 1x" },
            ) {
                Text("Reset", fontWeight = FontWeight.Bold, color = if (current != 1f) palette.accentInk else palette.muted)
            }
        }
        Slider(
            value = current,
            onValueChange = { onSpeed(snapSpeed(it)) },
            valueRange = MIN_SPEED..MAX_SPEED,
            steps = Math.round((MAX_SPEED - MIN_SPEED) / SPEED_STEP) - 1,
            colors = SliderDefaults.colors(
                thumbColor = palette.accent,
                activeTrackColor = palette.accent,
                inactiveTrackColor = palette.meterTrack,
                activeTickColor = palette.accent,
                inactiveTickColor = palette.meterTrack,
            ),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                contentDescription = "Playback speed slider"
                stateDescription = formatSpeed(current)
            },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            SPEED_PRESETS.forEach { v ->
                SpeedChip(v, selected = current == v, palette = palette, modifier = Modifier.weight(1f)) { onSpeed(v) }
            }
        }
    }
}

@Composable
private fun SpeedChip(speed: Float, selected: Boolean, palette: LanternPalette, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        color = if (selected) palette.accent.copy(alpha = 0.18f) else palette.alt,
        contentColor = if (selected) palette.accentInk else palette.ink,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, if (selected) palette.accent else palette.border),
        modifier = modifier
            .heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = "Speed ${formatSpeed(speed)}" },
    ) {
        Row(
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 2.dp),
        ) {
            if (selected) {
                Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(14.dp))
            }
            Text(
                formatSpeed(speed),
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Bold,
                maxLines = 1,
                modifier = Modifier.padding(start = if (selected) 2.dp else 0.dp),
            )
        }
    }
}
