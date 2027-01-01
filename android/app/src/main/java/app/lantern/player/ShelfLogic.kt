package app.lantern.player

/** How long the logo is held to ask for the parent PIN (web `LONG_PRESS_MS`). */
const val LONG_PRESS_MS = 1500L

/** Cards for the kid shelf: only ones that can play, unfinished stories first, then A to Z (web `shelfCards`). */
fun shelfCards(cards: List<LanternCard>): List<LanternCard> =
    cards.filter { it.tracks.isNotEmpty() }
        .sortedWith(
            compareByDescending<LanternCard> { it.isInProgress() }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.title },
        )
