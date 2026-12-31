package app.lantern.player

/* When the saved library (see [LibraryStore]) may be shown and played from, without Android types so it can be tested. */

/** How long a tap on a book from the saved copy waits for the fresh library, which has the newest listening position. */
const val SAVED_RESUME_WAIT_MS = 3_000L

/** What is on screen is only the saved copy: no fresh answer has arrived. */
fun showingSavedLibrary(fresh: Boolean, hasCards: Boolean): Boolean = !fresh && hasCards

/**
 * Whether the saved copy may go on screen. Never over a fresh answer or a list that is already there, not before a
 * child's rules are known, and not with no connection, where only downloaded books show.
 */
fun maySavedLibraryShow(fresh: Boolean, hasCards: Boolean, kid: Boolean, rulesLoaded: Boolean, offline: Boolean, hasNetwork: Boolean): Boolean =
    !fresh && !hasCards && (!kid || rulesLoaded) && !offline && hasNetwork

/**
 * The first refresh could not reach the server: the saved copy goes, so no connection looks as it always has. Not
 * while [retrying]: a server that is only slow to reach must not make the books vanish and come back.
 */
fun dropSavedLibrary(firstAnswer: Boolean, showingSaved: Boolean, connectionFailure: Boolean, retrying: Boolean): Boolean =
    firstAnswer && showingSaved && connectionFailure && !retrying

/** An open book missing from the list is closed only once the list can be trusted to hold it. */
fun mayCloseMissingBook(loaded: Boolean, fresh: Boolean, hasCards: Boolean): Boolean =
    !showingSavedLibrary(fresh, hasCards) && (loaded || hasCards)

/** The card to resume after the wait: the fresh one when it arrived (null when the book is gone), else [tapped]. */
fun cardToResume(fresh: Boolean, tapped: LanternCard, cards: List<LanternCard>): LanternCard? =
    if (fresh) cards.firstOrNull { it.slug == tapped.slug } else tapped
