package app.lantern.player

import java.util.Locale

/** "Recently added" only earns a row when the library is bigger than one screen of cards (web `showRecentlyAdded`). */
const val RECENT_MIN_CARDS = 8

fun showRecentlyAdded(cardCount: Int): Boolean = cardCount > RECENT_MIN_CARDS

/** Stroke lengths of a progress ring: the filled arc and the remaining gap (web `ringDash`). */
data class RingDash(val filled: Double, val gap: Double)

fun ringDash(fraction: Float, radius: Double): RingDash {
    val circumference = 2 * Math.PI * radius
    val f = if (fraction.isNaN() || fraction.isInfinite()) 0.0 else fraction.toDouble().coerceIn(0.0, 1.0)
    val filled = f * circumference
    return RingDash(filled, circumference - filled)
}

/** Whole percent shown in the middle of the ring. */
fun ringPercent(fraction: Float): Int =
    if (fraction.isNaN() || fraction.isInfinite()) 0 else Math.round(fraction.coerceIn(0f, 1f) * 100)

/** What the grid says when nothing matches: it repeats the search so the cause is clear (web `emptyMessage`). */
fun emptyMessage(query: String): String {
    val q = query.trim()
    return if (q.isNotEmpty()) "No cards match \"$q\"." else "No matching cards found."
}

/** Category name as shown on a pill: "stories" gives "Stories". */
fun categoryLabel(category: String): String =
    category.trim().ifEmpty { "story" }.replaceFirstChar { it.titlecase(Locale.ROOT) }

fun upNextLabel(card: LanternCard): String = if (card.inUpNext) "Remove from Up Next" else "Add to Up Next"

/** Sort keys in the order the sort menu lists them, with the web's labels. */
val SORT_LABELS = linkedMapOf(
    "title" to "Sort: Title",
    "most_played" to "Sort: Most Played",
    "recent" to "Sort: Recently Played",
    "duration" to "Sort: Longest",
)

data class InfoRow(val label: String, val value: String, val parentOnly: Boolean)

/**
 * The rows of the card details sheet. Rows without a value are left out; parent-only rows
 * (Version, Card ID) are left out unless [parent] is set. [addedText] is the formatted date.
 */
fun infoRows(card: LanternCard, parent: Boolean, addedText: String? = null): List<InfoRow> {
    val languages = card.languageCodes().joinToString(", ") { languageLabel(it) }
    val minutes = (card.tracks.sumOf { it.duration } / 60).toInt()
    val rows = listOf(
        InfoRow("Author", card.author, false),
        InfoRow("Category", if (card.category.isBlank()) "" else categoryLabel(card.category), false),
        InfoRow("Age", card.age, false),
        InfoRow("Languages", languages, false),
        InfoRow("Tracks", if (card.tracks.isEmpty()) "" else "${card.tracks.size} · $minutes m", false),
        InfoRow("Collections", card.collections.joinToString(", "), false),
        InfoRow("Added", addedText.orEmpty(), false),
        InfoRow("Version", card.version, true),
        InfoRow("Card ID", card.cardId, true),
    )
    return rows.filter { it.value.isNotBlank() && (parent || !it.parentOnly) }
}

/** The "Continue listening" row: started and not finished, the one listened to last first. Shared by the phone and the car. */
fun continueListening(cards: List<LanternCard>): List<LanternCard> =
    cards.filter { it.isInProgress() }.sortedByDescending { it.progress?.updatedAt ?: 0.0 }

/** The "Up Next" row: the cards the person queued, A to Z. Shared by the phone and the car. */
fun upNextCards(cards: List<LanternCard>): List<LanternCard> =
    cards.filter { it.inUpNext }.sortedBy { it.title.lowercase() }

/** Cards per page of a library list, the same as the web library. */
const val LIBRARY_PAGE_SIZE = 24

/** One page of a list; [page] is 1-based and already clamped to the real range. */
data class PageSlice<T>(val items: List<T>, val page: Int, val pages: Int)

/** A page past the end (a filter shrank the list) counts as the last page, one below 1 as the first. */
fun <T> pageOf(list: List<T>, page: Int, size: Int = LIBRARY_PAGE_SIZE): PageSlice<T> {
    val pages = maxOf(1, (list.size + size - 1) / size)
    val current = page.coerceIn(1, pages)
    return PageSlice(list.drop((current - 1) * size).take(size), current, pages)
}

/** The age groups of the Age filter, youngest first (web `AGE_GROUPS`). */
val AGE_GROUPS: Map<String, AgeRange> = linkedMapOf(
    "0-2" to AgeRange(0.0, 2.0),
    "3-5" to AgeRange(3.0, 5.0),
    "6-8" to AgeRange(6.0, 8.0),
    "9+" to AgeRange(9.0, Double.POSITIVE_INFINITY),
)

/** The age groups a card's range overlaps; none when its age is missing or can't be read. */
fun ageGroupsOf(card: LanternCard): List<String> {
    val age = parseAge(card.age) ?: return emptyList()
    return AGE_GROUPS.filterValues { age.min <= it.max && age.max >= it.min }.keys.toList()
}

/** The age groups that at least one of the cards is in, youngest first. */
fun availableAges(cards: List<LanternCard>): List<String> {
    val used = cards.flatMapTo(mutableSetOf()) { ageGroupsOf(it) }
    return AGE_GROUPS.keys.filter { it in used }
}

/** The chosen age group, or "all" when no card is in it any more. */
fun activeAge(cards: List<LanternCard>, age: String): String = if (age in availableAges(cards)) age else "all"

fun ageGroupLabel(age: String): String = if (age == "all") "All Ages" else "Ages $age"

/**
 * The library's search, category, language, age and sort (web `filterCards`), shared by the library and
 * the child's "More books". [collection] narrows the "collections" category to one collection.
 */
fun filterLibraryCards(
    cards: List<LanternCard>,
    category: String,
    collection: String?,
    language: String,
    query: String,
    sort: String,
    age: String = "all",
): List<LanternCard> {
    val q = query.trim().lowercase()
    return cards.filter { c ->
        (category == "all" ||
            (category == "up_next" && c.inUpNext) ||
            (category == "collections" && (collection?.let { it in c.collections } ?: c.collections.isNotEmpty())) ||
            c.category.equals(category, ignoreCase = true)) &&
            (language == "all" || language in c.languageCodes()) &&
            (age == "all" || age in ageGroupsOf(c)) &&
            (q.isEmpty() ||
                c.title.lowercase().contains(q) ||
                c.author.lowercase().contains(q) ||
                c.cardId.lowercase().contains(q) ||
                c.collections.any { it.lowercase().contains(q) } ||
                c.tracks.any { it.title.lowercase().contains(q) })
    }.let { list ->
        when (sort) {
            "most_played" -> list.sortedByDescending { it.totalListenSec }
            "recent" -> list.sortedByDescending { it.progress?.updatedAt ?: 0.0 }
            "duration" -> list.sortedByDescending { it.totalDurationSec }
            else -> list.sortedBy { it.title.lowercase() }
        }
    }
}

// ---- Books for a child's age ----

/** The books in one child's age range, as `GET /api/library` lists them under `ageShelves`. */
data class AgeShelf(val childId: String, val name: String, val slugs: List<String>)

/** The shelves of one library load and who it was made for. [shelves] is null when the server sends none (an older one). */
data class AgeShelves(val userId: String?, val shelves: List<AgeShelf>?)

/** The shelves to show [userId]; a previous person's are never theirs. */
fun shelvesFor(loaded: AgeShelves?, userId: String?): List<AgeShelf> =
    loaded?.takeIf { userId != null && it.userId == userId }?.shelves.orEmpty()

/**
 * A shuffled order that only depends on [seed] and each card's slug, so adding or removing a card never
 * moves the others around.
 */
fun shuffled(cards: List<LanternCard>, seed: String): List<LanternCard> =
    cards.sortedWith(compareBy<LanternCard> { shuffleHash(seed, it.slug) }.thenBy { it.slug })

/** FNV-1a with a final mix, so near-identical slugs still land far apart. */
private fun shuffleHash(seed: String, slug: String): Long {
    var h = -3750763034362895579L
    for (c in "$seed/$slug") h = (h xor c.code.toLong()) * 1099511628211L
    h = (h xor (h ushr 33)) * -49064778989728563L
    h = (h xor (h ushr 33)) * -4265267296055464877L
    return h xor (h ushr 33)
}

private val SHUFFLE_SALT = kotlin.random.Random.nextLong()

/** New with each app start and each day. */
fun shuffleSeed(today: java.time.LocalDate = java.time.LocalDate.now(), salt: Long = SHUFFLE_SALT): String = "$salt:$today"

/** One age row of the home screen. */
data class AgeRow(val childId: String, val name: String, val cards: List<LanternCard>)

/** The shelves as rows of the cards at hand, every book that can play, shuffled. Empty rows are left out. */
fun ageRows(shelves: List<AgeShelf>, cards: List<LanternCard>, seed: String): List<AgeRow> {
    val bySlug = cards.filter { it.tracks.isNotEmpty() }.associateBy { it.slug }
    return shelves.map { shelf -> AgeRow(shelf.childId, shelf.name, shuffled(shelf.slugs.distinct().mapNotNull { bySlug[it] }, seed)) }
        .filter { it.cards.isNotEmpty() }
}

/** The child's own "Picked for you" books: none on a curated shelf, or when fewer than two match. */
fun pickedForYou(shelves: List<AgeShelf>, userId: String?, cards: List<LanternCard>, curated: Boolean, seed: String): List<LanternCard> {
    if (curated) return emptyList()
    val row = ageRows(shelves.filter { it.childId == userId }, cards, seed).firstOrNull()
    return row?.cards?.takeIf { it.size >= 2 }.orEmpty()
}
