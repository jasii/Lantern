package app.lantern.player

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** Per-child rules the server sends in `/api/auth/me` for a Child profile. */
data class ChildLimits(
    val storyLock: Boolean = false,
    val storyLockSlug: String? = null,
    val curated: Boolean = false,
    /** Off, chosen or any; null when the server did not say, which a child's app treats as not allowed. */
    val castMode: String? = null,
)

/** What a signed-in person gets to see: the usual app, a child's curated shelf, or a single locked story. */
sealed class ChildView {
    data object Open : ChildView()
    data object Shelf : ChildView()
    data class Story(val slug: String?) : ChildView()
}

/** Story lock wins over a curated shelf; adults and children without rules get the usual app (web `childView`). */
fun childView(role: String?, rules: ChildLimits?): ChildView {
    if (role != "kid" || rules == null) return ChildView.Open
    if (rules.storyLock) return ChildView.Story(rules.storyLockSlug?.ifBlank { null })
    if (rules.curated) return ChildView.Shelf
    return ChildView.Open
}

/** The one book a story-locked child sees, or null when it is not in the library (yet). */
fun storyCard(cards: List<LanternCard>, slug: String?): LanternCard? =
    if (slug == null) null else cards.firstOrNull { it.slug == slug && it.tracks.isNotEmpty() }

/** A curated shelf keeps the order the parent chose (the server sends it that way); the usual kid shelf sorts. */
fun shelfList(cards: List<LanternCard>, curated: Boolean): List<LanternCard> =
    if (curated) cards.filter { it.tracks.isNotEmpty() } else shelfCards(cards)

const val LOCKED_DETAIL = "Locked to one audiobook"
const val NOT_ON_SHELF_DETAIL = "Not on your shelf"

val REFUSAL_MESSAGES = mapOf(
    LOCKED_DETAIL to "This player is set to one story. Ask a grown-up to pick a different one.",
    NOT_ON_SHELF_DETAIL to "That story isn't on your shelf. Ask a grown-up to add it.",
)

/** The friendly text for a server refusal about which books a child may play, or null for any other error. */
fun refusalMessage(detail: String?): String? = detail?.let { REFUSAL_MESSAGES[it.trim()] }

/** Reads `detail` out of a 403 body such as `{"detail":"Not on your shelf"}`; null when there is none. */
fun refusalDetail(body: String?): String? {
    if (body.isNullOrBlank()) return null
    return Regex("\"detail\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(body)?.groupValues?.get(1)
}

/**
 * Why a play failed, when the HTTP body is gone (the player session drops it): compares the card that failed
 * with the rules the server reports now. Null means the rules do not explain it (an ordinary load error).
 */
fun refusalAfterFailure(slug: String?, rules: ChildLimits?, shelfSlugs: Set<String>): String? {
    if (slug == null || rules == null) return null
    if (rules.storyLock && rules.storyLockSlug != slug) return REFUSAL_MESSAGES[LOCKED_DETAIL]
    if (!rules.storyLock && rules.curated && slug !in shelfSlugs) return REFUSAL_MESSAGES[NOT_ON_SHELF_DETAIL]
    return null
}

/** Whether the More books view still offers a card for "Add to shelf". */
fun canAddToShelf(card: LanternCard): Boolean = !card.onShelf

/** The same card with `onShelf` set, after "Add to shelf" worked. */
fun markOnShelf(cards: List<LanternCard>, slug: String): List<LanternCard> =
    cards.map { if (it.slug == slug) it.copy(onShelf = true) else it }

/** Only books that can play are listed in More books. */
fun moreBooksList(cards: List<LanternCard>): List<LanternCard> = cards.filter { it.tracks.isNotEmpty() }

/** How long More books stays open without a touch or key press. */
const val MORE_BOOKS_IDLE_MS = 5 * 60_000L

/** Milliseconds left before More books closes by itself; never negative. */
fun idleLeftMs(lastTouchMs: Long, nowMs: Long, limitMs: Long = MORE_BOOKS_IDLE_MS): Long =
    (limitMs - (nowMs - lastTouchMs)).coerceAtLeast(0L)

/** A leftover browse unlock should end when More books is not open (the app was closed during it). */
fun shouldEndStaleUnlock(parentUnlocked: Boolean, moreBooksOpen: Boolean, view: ChildView): Boolean =
    parentUnlocked && !moreBooksOpen && view != ChildView.Open

/** The top bar offers search, filters and Recap only when nothing limits what the person sees. */
fun showBrowsing(view: ChildView): Boolean = view == ChildView.Open

/** "More books" belongs on a curated shelf only (a story lock has no browsing at all). */
fun showMoreBooks(view: ChildView): Boolean = view == ChildView.Shelf

// ---- Birthday and age ----

/** A card's age range; [max] is infinite when it is open ended ("8+"). */
data class AgeRange(val min: Double, val max: Double)

// What JavaScript counts as white space, so a range reads exactly as in the web app.
private const val JS_SPACE = "[\t\n\u000B\u000C\r \u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff]"
private val AGE_PREFIX = Regex("^ages?$JS_SPACE+")
private val AGE_YEARS = Regex("$JS_SPACE*(years?|yrs?)(?![A-Za-z0-9_])\\.?($JS_SPACE+old(?![A-Za-z0-9_]))?")
private val AGE_RANGE = Regex("([0-9]+)(?:$JS_SPACE*(?:-|–|—|to)$JS_SPACE*([0-9]+)|$JS_SPACE*(\\+|and (?:up|over|older)))?")
private val AGE_TRIM = Regex("^$JS_SPACE+|$JS_SPACE+(?![\\s\\S])")

/** The range typed on a card ("3-8", "Ages 4 to 7", "8+", "5"), or null when it can't be understood (web `parseAge`). */
fun parseAge(raw: String?): AgeRange? {
    val text = (raw ?: "").replace(AGE_TRIM, "").lowercase().replaceFirst(AGE_PREFIX, "").replace(AGE_YEARS, "")
    val found = AGE_RANGE.matchEntire(text) ?: return null
    val (low, high, open) = found.destructured
    val min = low.toDouble()
    val max = if (open.isNotEmpty()) Double.POSITIVE_INFINITY else high.ifEmpty { low }.toDouble()
    return if (min <= max) AgeRange(min, max) else null
}

/** Age in whole years. Someone born on 29 February has their birthday on 1 March in other years. */
fun ageOn(birthday: LocalDate, on: LocalDate): Int {
    val beforeBirthday = on.monthValue < birthday.monthValue || (on.monthValue == birthday.monthValue && on.dayOfMonth < birthday.dayOfMonth)
    return on.year - birthday.year - if (beforeBirthday) 1 else 0
}

/** "YYYY-MM-DD" as a date, or null. */
fun parseBirthday(text: String?): LocalDate? = text?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

/** The date picker works in UTC milliseconds: a day is its midnight in UTC, whatever the device's time zone. */
fun pickerMillis(date: LocalDate): Long = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

fun pickedDate(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()

/** "Age 6: 84 books fit. 40 have no age and are hidden." [filterOn] false says they would be. */
fun ageCountsLine(age: Int, cards: List<LanternCard>, filterOn: Boolean): String {
    val ranges = cards.map { parseAge(it.age) }
    val fit = ranges.count { it != null && age >= it.min && age <= it.max }
    val unknown = ranges.count { it == null }
    val line = "Age $age: $fit ${if (fit == 1) "book fits" else "books fit"}."
    if (unknown == 0) return line
    val verb = if (unknown == 1) "has" else "have"
    val hidden = if (!filterOn) "would be hidden" else if (unknown == 1) "is hidden" else "are hidden"
    return "$line $unknown $verb no age and $hidden."
}
