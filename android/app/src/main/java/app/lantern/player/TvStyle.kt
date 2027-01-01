package app.lantern.player

import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * The TV look of one focusable item: a thin web-style border while idle, a thick accent ring and a
 * soft lift while focused. Used by every TV tile, row and chip so focus is always easy to see.
 */
fun Modifier.tvFocusRing(
    focused: Boolean,
    palette: LanternPalette,
    shape: Shape = RoundedCornerShape(14.dp),
    ringColor: androidx.compose.ui.graphics.Color = palette.accent,
): Modifier =
    this
        .shadow(if (focused) 10.dp else 0.dp, shape, clip = false, ambientColor = ringColor, spotColor = ringColor)
        .border(if (focused) 4.dp else 1.dp, if (focused) ringColor else palette.border, shape)
