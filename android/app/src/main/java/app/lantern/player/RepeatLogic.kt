package app.lantern.player

import androidx.media3.common.Player

/** What a press of the phone player's repeat button does: off, then the whole card, then the track, then off. */
fun nextRepeatMode(mode: Int): Int = when (mode) {
    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
    else -> Player.REPEAT_MODE_OFF
}

/** The words on the repeat button for [mode]. */
fun repeatLabel(mode: Int): String = when (mode) {
    Player.REPEAT_MODE_ALL -> "Repeating card"
    Player.REPEAT_MODE_ONE -> "Repeating track"
    else -> "Repeat off"
}

/** What a screen reader says for the repeat button: the state, and what a press does. */
fun repeatDescription(mode: Int): String = when (mode) {
    Player.REPEAT_MODE_ALL -> "Repeating card. Press to repeat the track"
    Player.REPEAT_MODE_ONE -> "Repeating track. Press to turn repeat off"
    else -> "Repeat off. Press to repeat the card"
}

/**
 * The repeat mode for a book being put in the player. Repeat belongs to the loaded book: a track of the book already
 * loaded ([loadedSlug] is [startSlug]) keeps [currentMode]; any other book starts with repeat only if its link says so.
 */
fun repeatModeForStart(loadedSlug: String?, startSlug: String, currentMode: Int, linkRepeats: Boolean = false): Int =
    if (loadedSlug != null && loadedSlug == startSlug) currentMode else repeatModeOf(linkRepeats)

/** The repeat button shows when the layout has it, or whenever repeat is on, so a linked card's repeat can always be turned off. */
fun showRepeatButton(layoutShowsRepeat: Boolean, mode: Int): Boolean = layoutShowsRepeat || mode != Player.REPEAT_MODE_OFF
