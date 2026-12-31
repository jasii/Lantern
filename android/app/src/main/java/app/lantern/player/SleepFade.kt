package app.lantern.player

/** The volume falls to zero over the last minute of the sleep timer (web `FADE_MS`). */
const val FADE_MS = 60_000L

/** Volume multiplier: 1 until the last [fadeMs], then falling in a straight line to 0 (web `fadeFactor`). */
fun fadeFactor(remainingMs: Long, fadeMs: Long = FADE_MS): Float = when {
    remainingMs <= 0L -> 0f
    remainingMs >= fadeMs -> 1f
    else -> remainingMs.toFloat() / fadeMs
}

/**
 * The real player volume: the chosen volume (0 to 1, already capped by the account's maximum)
 * times the fade, so the fade never lifts the volume above what the parent allows.
 */
fun fadedVolume(base: Float, factor: Float): Float = (base * factor).coerceIn(0f, 1f)

/**
 * The volume the player should have for a sleep timer with [remainingMs] left. [baseVolume] is the
 * chosen volume, already capped by the account maximum; with no timer ([timerOn] false) or no time
 * inside the fade window it is returned unchanged, which is also what restoring after the timer uses.
 */
fun sleepVolume(baseVolume: Float, remainingMs: Long, timerOn: Boolean): Float =
    if (!timerOn) baseVolume.coerceIn(0f, 1f) else fadedVolume(baseVolume, fadeFactor(remainingMs))

/**
 * "End of book" while the book repeats: the book never reaches its end, so the timer pauses at the moment it wraps
 * from the last item back to the first. That is an automatic move to item 0 (a book of several items), or a repeat of
 * the one item (a single-file book without chapters). A seek or a new queue is not a wrap. While one track repeats
 * there is no wrap to wait for, so it pauses as the track starts over.
 */
fun pauseAtBookWrap(choice: Int, repeatMode: Int, transitionReason: Int, newIndex: Int): Boolean =
    choice == SleepTimer.END_OF_BOOK &&
        ((repeatMode == androidx.media3.common.Player.REPEAT_MODE_ONE &&
            transitionReason == androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) ||
            (repeatMode == androidx.media3.common.Player.REPEAT_MODE_ALL &&
                (transitionReason == androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT ||
                    (transitionReason == androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && newIndex == 0))))
