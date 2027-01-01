package app.lantern.player

import kotlin.math.roundToInt

const val MIN_SPEED = 0.5f
const val MAX_SPEED = 2f
const val SPEED_STEP = 0.05f

/** Clamps to 0.50..2.00 and snaps to the nearest 0.05 step; non-finite values fall back to 1x. */
fun snapSpeed(value: Float): Float {
    if (value.isNaN() || value.isInfinite()) return 1f
    val clamped = value.coerceIn(MIN_SPEED, MAX_SPEED)
    return (clamped * 20f).roundToInt() / 20f
}

/** "1.35x", "1.5x", "1x": at most two decimals, trailing zeros dropped. */
fun formatSpeed(speed: Float): String {
    val hundredths = (snapSpeed(speed) * 100f).roundToInt()
    val whole = hundredths / 100
    val frac = hundredths % 100
    if (frac == 0) return "${whole}x"
    val digits = frac.toString().padStart(2, '0').trimEnd('0')
    return "$whole.${digits}x"
}
