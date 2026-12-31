package app.lantern.player

import kotlin.math.sin

/** The green button holds this many books. */
const val SCREEN_FREE_FAVORITES = 20

/** The books behind the green button: Up Next, or the start of the library (a child's shelf) when that is empty. */
fun screenFreeFavorites(cards: List<LanternCard>): List<LanternCard> =
    cards.filter { it.inUpNext }.ifEmpty { cards }.take(SCREEN_FREE_FAVORITES)

/** The favorite shown [step] books on from the one already [picked], round and round; the first one when none is. */
fun screenFreeFavorite(picked: Int?, step: Int, count: Int): Int? = when {
    count <= 0 -> null
    picked == null -> 0
    else -> (picked + step).mod(count)
}

/** How many of the ten volume dots are lit; any sound at all lights one. */
fun screenFreeVolumeDots(volumePct: Int): Int = ((volumePct + 9) / 10).coerceIn(0, 10)

/**
 * Where the picture and the buttons sit after [step] moves against burn-in: across and down, each from -1 to 1 around their
 * own place. It starts in place and, as the two never fall in step, does not settle into a path that repeats.
 */
fun screenFreeDrift(step: Int): Pair<Float, Float> = sin(step * 2.4f) to sin(step * 1.7f)
