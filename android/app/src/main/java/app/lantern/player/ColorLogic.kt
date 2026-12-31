package app.lantern.player

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Strong colours, in rainbow order, the same as on the web: a white letter reads on all of them. */
val SWATCHES: List<Pair<String, String>> = listOf(
    "Red" to "#d6303a",
    "Orange" to "#e8590c",
    "Gold" to "#b7791f",
    "Green" to "#2f8a40",
    "Teal" to "#0c8599",
    "Blue" to "#1971c2",
    "Indigo" to "#364fc7",
    "Purple" to "#7048e8",
    "Plum" to "#9c36b5",
    "Pink" to "#c2255c",
    "Brown" to "#8a5a3c",
)

/** Lighter than this, a white letter is lost; darker, every hue looks black. */
const val SHADE_MIN = 20
const val SHADE_MAX = 60
private const val SATURATION_MIN = 45

/** Hue in degrees, saturation and lightness in percent. */
data class Hsl(val h: Int, val s: Int, val l: Int)

/** Whether a chosen colour is one of a person's own mixing, not a swatch. */
fun isCustomColour(hex: String): Boolean = hex.isNotEmpty() && SWATCHES.none { it.second.equals(hex, true) }

/** The "#rrggbb" as hue, saturation and lightness. */
fun hexToHsl(hex: String): Hsl {
    val (r, g, b) = listOf(1, 3, 5).map { hex.substring(it, it + 2).toInt(16) / 255.0 }
    val hi = max(r, max(g, b))
    val lo = min(r, min(g, b))
    val d = hi - lo
    val l = (hi + lo) / 2
    if (d == 0.0) return Hsl(0, 0, (l * 100).roundToInt())
    val h = when (hi) {
        r -> (g - b) / d + (if (g < b) 6 else 0)
        g -> (b - r) / d + 2
        else -> (r - g) / d + 4
    }
    return Hsl((h * 60).roundToInt() % 360, (d / (1 - abs(2 * l - 1)) * 100).roundToInt(), (l * 100).roundToInt())
}

fun hslToHex(c: Hsl): String {
    val l = c.l / 100.0
    val a = c.s / 100.0 * min(l, 1 - l)
    fun part(n: Int): String {
        val k = (n + c.h / 30.0) % 12
        val value = l - a * max(-1.0, min(min(k - 3, 9 - k), 1.0))
        return (value * 255).roundToInt().toString(16).padStart(2, '0')
    }
    return "#${part(0)}${part(8)}${part(4)}"
}

/** The colour a slider moves from: never so gray that moving the hue shows nothing, nor too light or dark for the letter. */
fun mixable(c: Hsl): Hsl = c.copy(s = max(c.s, SATURATION_MIN), l = c.l.coerceIn(SHADE_MIN, SHADE_MAX))
