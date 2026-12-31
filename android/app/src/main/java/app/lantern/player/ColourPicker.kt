package app.lantern.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private fun colourOf(hex: String): Color = Color(android.graphics.Color.parseColor(hex))

private val HUES = listOf(0, 60, 120, 180, 240, 300, 359).map { colourOf(hslToHex(Hsl(it, 80, 50))) }

/**
 * The colours to pick from, the chosen one ringed and ticked, and sliders for any other. [value] is "" for the automatic
 * colour, which is [automatic]. Each swatch has a 48dp touch target, its name as the label and the radio-button role; the
 * row wraps when the width cannot hold them all. Shared by the family and admin editors.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColourPicker(value: String, automatic: String, palette: LanternPalette, onPick: (String) -> Unit) {
    var mixing by rememberSaveable { mutableStateOf(false) }
    // The sliders keep their own place, because a hex value can't hold it exactly. A colour picked elsewhere moves them.
    var mixed by remember { mutableStateOf<Hsl?>(null) }
    val custom = isCustomColour(value)
    val shown = value.ifEmpty { automatic }
    val hsl = mixed?.takeIf { hslToHex(it).equals(shown, true) } ?: remember(shown) { hexToHsl(shown) }
    fun mix(change: (Hsl) -> Hsl) {
        val next = change(mixable(hsl))
        mixed = next
        onPick(hslToHex(next))
    }

    FlowRow(modifier = Modifier.fillMaxWidth().selectableGroup()) {
        SWATCHES.forEach { (name, hex) ->
            val on = value.equals(hex, true)
            Box(
                modifier = Modifier.size(48.dp).clip(CircleShape)
                    .selectable(selected = on, role = Role.RadioButton, onClick = { onPick(hex) })
                    .semantics { contentDescription = name },
                contentAlignment = Alignment.Center,
            ) { Swatch(on, palette, Modifier.background(remember(hex) { colourOf(hex) }, CircleShape)) }
        }
        Box(
            modifier = Modifier.size(48.dp).clip(CircleShape)
                .clickable(role = Role.Button) { mixing = !mixing }
                .semantics {
                    contentDescription = if (custom) "Custom color, chosen" else "Custom color"
                    stateDescription = if (mixing) "Open" else "Closed"
                },
            contentAlignment = Alignment.Center,
        ) {
            Swatch(custom, palette, if (custom) Modifier.background(colourOf(value), CircleShape) else Modifier.background(Brush.sweepGradient(HUES), CircleShape))
        }
    }
    if (mixing) {
        val shade = mixable(hsl)
        MixSlider("Hue", hsl.h, 0..359, HUES, palette) { h -> mix { it.copy(h = h) } }
        MixSlider(
            "Shade", hsl.l.coerceIn(SHADE_MIN, SHADE_MAX), SHADE_MIN..SHADE_MAX,
            listOf(SHADE_MIN, 40, SHADE_MAX).map { colourOf(hslToHex(shade.copy(l = it))) }, palette,
        ) { l -> mix { it.copy(l = l) } }
    }
    if (value.isEmpty()) Text("Picked automatically until you choose one.", color = palette.muted, fontSize = 13.sp)
    else TextButton(onClick = { onPick("") }) { Text("Use the automatic color") }
}

@Composable
private fun Swatch(on: Boolean, palette: LanternPalette, fill: Modifier) {
    Box(
        modifier = Modifier.size(36.dp).border(2.dp, if (on) palette.ink else Color.Transparent, CircleShape).padding(4.dp).then(fill),
        contentAlignment = Alignment.Center,
    ) {
        if (on) Icon(Icons.Default.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
    }
}

/** A slider over the colours it can give. */
@Composable
private fun MixSlider(label: String, value: Int, range: IntRange, stops: List<Color>, palette: LanternPalette, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, color = palette.ink, fontSize = 14.sp, modifier = Modifier.width(48.dp))
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(14.dp).background(Brush.horizontalGradient(stops), CircleShape))
            Slider(
                value = value.toFloat(), onValueChange = { onChange(it.toInt()) }, valueRange = range.first.toFloat()..range.last.toFloat(),
                colors = SliderDefaults.colors(thumbColor = palette.ink, activeTrackColor = Color.Transparent, inactiveTrackColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
            )
        }
    }
}
