package app.lantern.player

/*
 * Pure logic for "Keep my shelf on this phone": which books to keep, add and remove, and the words for the
 * Downloads screen. Nothing here touches Android or the network, so it is unit tested directly.
 *
 * Rules in short:
 *  - Only books this person's phone saved by itself (auto-saved) are ever removed by it.
 *  - A book saved by hand by anybody on this phone, the book playing now and a book with listening not yet sent
 *    to the server are never removed.
 *  - A failed or empty read of the library or shelf removes nothing.
 *  - A book removed by hand stays away while it is still wanted.
 */

/** Size choices for the books kept for you, in GB. */
val SHELF_LIMIT_CHOICES_GB = listOf(2, 5, 10, 20)

const val DEFAULT_SHELF_LIMIT_GB = 5

/** The phone always keeps at least this much free; no new book is fetched into it. */
const val SHELF_RESERVE_BYTES = 1024L * 1024L * 1024L

/** Used for a book whose size nothing knows (no manifest size, no archive size, no length). */
const val SHELF_UNKNOWN_BOOK_BYTES = 50L * 1024L * 1024L

fun shelfLimitOrDefault(gb: Int): Int = if (gb in SHELF_LIMIT_CHOICES_GB) gb else DEFAULT_SHELF_LIMIT_GB

fun shelfLimitBytes(gb: Int): Long = shelfLimitOrDefault(gb).toLong() * 1024L * 1024L * 1024L

fun shelfLimitLabel(gb: Int): String = "$gb GB"

/** Whether auto-save runs at all for this person: switched on, and a child only where the server allows downloads. */
fun shelfSyncActive(enabled: Boolean, adult: Boolean, mode: String?): Boolean =
    enabled && (adult || mode != "off")

/** Whether a child may save books at all: the rules are known and are not "off". Unknown rules allow nothing. */
fun childMayKeepBooks(mode: String?): Boolean = mode != null && mode != "off"

/**
 * Whether the state of the auto-save may be shown: the same rule as the car. On a shared (home) device nothing
 * about it shows until somebody has been chosen at "Who's listening?", even though a run may already have finished
 * for the signed-in person.
 */
fun shelfStatusMayShow(homeDevice: Boolean, personChosen: Boolean): Boolean =
    carAccessOpen(signedIn = true, homeDevice = homeDevice, personChosen = personChosen)

/** A run belongs to the person who started it: it stops as soon as the signed-in person is somebody else. */
fun sameShelfPerson(started: String?, stored: String?, api: String?): Boolean =
    started != null && started == stored && started == api

/**
 * The books to keep, best first. A story-locked child gets that one book, a curated child their shelf in the
 * parent's order, everybody else Continue listening and then Up Next. Never the whole library.
 */
fun shelfCandidates(view: ChildView, cards: List<LanternCard>): List<LanternCard> {
    val visible = carVisibleCards(view, cards)
    return when (view) {
        ChildView.Open -> (continueListening(visible) + upNextCards(visible)).distinctBy { it.slug }
        ChildView.Shelf, is ChildView.Story -> visible
    }
}

/** What a book will take: the offline manifest's size when known, else the card's archive size, else its length at 128 kbps. */
fun estimateBookBytes(manifestBytes: Long?, card: LanternCard): Long =
    manifestBytes?.takeIf { it > 0 }
        ?: card.archiveSize.takeIf { it > 0 }
        ?: (card.totalDurationSec * 16_000.0).toLong().takeIf { it > 0 }
        ?: SHELF_UNKNOWN_BOOK_BYTES

/**
 * Whether what was read can be trusted to remove things. A read that failed, an empty library, or an empty
 * shelf for a child on a curated shelf or story lock is never taken as "remove everything".
 */
fun shelfReadTrusted(readOk: Boolean, view: ChildView, libraryCount: Int, visibleCount: Int): Boolean =
    readOk && libraryCount > 0 && (view == ChildView.Open || visibleCount > 0)

data class ShelfWant(val slug: String, val bytes: Long)

data class ShelfSyncInput(
    /** Best first, already limited to what this person may download. */
    val wanted: List<ShelfWant>,
    /** This person's auto-saved books on the phone, with the bytes each takes. */
    val autoSaved: Map<String, Long>,
    /** Books this person saved by hand. They are kept as they are and never count against the limit. */
    val handSavedHere: Set<String>,
    /** Books anybody (this person or another) saved by hand on this phone. */
    val handSavedByAnyone: Set<String>,
    /** Auto-saved books this person removed by hand. */
    val dismissed: Set<String>,
    val playing: String?,
    /** Books with listening not yet sent to the server. */
    val unsynced: Set<String>,
    val limitBytes: Long,
    val freeBytes: Long,
    val reserveBytes: Long = SHELF_RESERVE_BYTES,
    val trusted: Boolean,
)

data class ShelfSyncPlan(
    val add: List<String>,
    val remove: List<String>,
    /** Books wanted that did not fit the limit or the free space. */
    val didntFit: List<String>,
    /** Books to forget about having been removed by hand: they are no longer wanted. */
    val undismiss: Set<String>,
)

/**
 * Decides what to add and remove. Wanted books are taken in order; a book that does not fit (the limit, or the
 * free space beyond the reserve for a book not on the phone yet) is skipped and a later, smaller book may still fit.
 * Books that must stay (playing, unsynced, saved by hand by anybody) count against the limit first.
 */
fun planShelfSync(input: ShelfSyncInput): ShelfSyncPlan {
    if (!input.trusted) return ShelfSyncPlan(emptyList(), emptyList(), emptyList(), emptySet())
    val pinned = input.autoSaved.keys.filter {
        it == input.playing || it in input.unsynced || it in input.handSavedByAnyone
    }.toSet()
    var used = pinned.sumOf { input.autoSaved[it] ?: 0L }
    var fresh = 0L
    val room = input.freeBytes - input.reserveBytes
    val keep = LinkedHashSet<String>(pinned)
    val add = mutableListOf<String>()
    val didntFit = mutableListOf<String>()
    for (w in input.wanted) {
        if (w.slug in input.dismissed || w.slug in input.handSavedHere || w.slug in pinned) continue
        val present = w.slug in input.autoSaved
        val bytes = if (present) input.autoSaved.getValue(w.slug) else w.bytes
        val fitsLimit = used + bytes <= input.limitBytes
        val fitsDisk = present || fresh + bytes <= room
        if (!fitsLimit || !fitsDisk) {
            didntFit += w.slug
            continue
        }
        used += bytes
        keep += w.slug
        if (!present) {
            fresh += bytes
            add += w.slug
        }
    }
    val remove = input.autoSaved.keys.filter { it !in keep }
    val stillWanted = input.wanted.map { it.slug }.toSet()
    return ShelfSyncPlan(add, remove, didntFit, input.dismissed.filter { it !in stillWanted }.toSet())
}

data class TurnOffPlan(val remove: List<String>, val makeHandSaved: List<String>)

/**
 * Switching "Keep my shelf" off. With [removeThem] the auto-saved books go (except those that must stay); every
 * auto-saved book that stays becomes an ordinary saved one, so nothing removes it later.
 */
fun planTurnOff(
    autoSaved: Set<String>,
    handSavedByAnyone: Set<String>,
    playing: String?,
    unsynced: Set<String>,
    removeThem: Boolean,
): TurnOffPlan {
    val remove = if (removeThem) autoSaved.filter { it != playing && it !in unsynced && it !in handSavedByAnyone } else emptyList()
    return TurnOffPlan(remove, autoSaved.filter { it !in remove })
}

/** The one state line under the setting. [waiting] is Wi-Fi (or a connection) that is not there while books wait. */
fun shelfStatusLine(
    books: Int,
    bytes: Long,
    didntFit: Int,
    waiting: Boolean,
    wifiOnly: Boolean,
    unfinished: Int,
): String = when {
    waiting && unfinished > 0 -> if (wifiOnly) "Waiting for Wi-Fi" else "Waiting for a connection"
    didntFit > 0 -> "Full: $didntFit ${if (didntFit == 1) "book" else "books"} didn't fit"
    books == 0 -> "Nothing to keep yet"
    else -> "$books ${if (books == 1) "book" else "books"}, ${formatBytes(bytes)}"
}
