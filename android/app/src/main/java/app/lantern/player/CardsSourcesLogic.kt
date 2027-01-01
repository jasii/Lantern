package app.lantern.player

/**
 * Plain models and helpers for the Free sources and Print sheet pages of the Cards screen.
 * Wording and rules follow the web `lib/sources.ts`, `lib/printSheet.ts` and `lib/cardJobs.ts`.
 */

/** A server answer that was not a success: [status] is 0 when the server never answered. */
class ApiStatusError(val status: Int, val detail: String, message: String) : Exception(message)

/** The status of a failed call: [ApiStatusError]'s, else 0 (no answer). */
fun statusOf(e: Throwable): Int = (e as? ApiStatusError)?.status ?: 0

fun detailOf(e: Throwable): String = (e as? ApiStatusError)?.detail.orEmpty()

// ---- Free sources ----

class SourceOption(val id: String, val name: String)

val SOURCE_LIST: List<SourceOption> = listOf(SourceOption("librivox", "LibriVox"), SourceOption("archive", "Internet Archive"))

fun sourceName(id: String): String = SOURCE_LIST.firstOrNull { it.id == id }?.name ?: id

data class SourceResult(
    val id: String,
    val source: String,
    val title: String,
    val author: String,
    val description: String,
    val language: String,
    /** Seconds, or null when the source did not say. */
    val duration: Double?,
    val coverUrl: String?,
    val trackCount: Int?,
)

data class SourcePage(val results: List<SourceResult>, val page: Int, val hasMore: Boolean)

/** The duration, and the number of parts, of a result on one line; "" when the source did not say. */
fun lengthText(duration: Double?, trackCount: Int?): String {
    val time = if (duration != null && !duration.isNaN() && duration > 0) trackTimeText(duration) else ""
    val parts = if (trackCount != null && trackCount > 0) countText(trackCount, "part") else ""
    return listOf(time, parts).filter { it.isNotEmpty() }.joinToString(" · ")
}

/** The author, language and length of a result on one line. */
fun resultMeta(r: SourceResult): String =
    listOf(r.author, r.language, lengthText(r.duration, r.trackCount)).filter { it.isNotBlank() }.joinToString(" · ")

/** Words for a search that failed. [status] 0 means the request never got an answer. */
fun searchProblem(source: String, status: Int, detail: String = ""): String = when {
    status == 0 || status >= 500 -> "Couldn't reach ${sourceName(source)}. Try again."
    status == 400 -> detail.ifBlank { "Type a title or an author to search for." }
    else -> detail.ifBlank { "The search did not work. Try again." }
}

/** Words for an import that did not start. */
fun importProblem(status: Int, detail: String = ""): String = when (status) {
    409 -> detail.ifBlank { "Another free-audio import is running. Wait for it to finish or stop it." }
    422 -> detail.ifBlank { "That item can't be imported." }
    else -> detail.ifBlank { "The import did not start. Try again." }
}

fun searchEmptyMessage(source: String, q: String): String = "Nothing found for \"${q.trim()}\" on ${sourceName(source)}. Try fewer or different words."

/** What a free source knew about the audio, to fill in the Create page. */
data class DraftPrefill(
    val title: String = "",
    val author: String = "",
    val description: String = "",
    val language: String = "",
    val coverUrl: String? = null,
    /** "Pictures from track names" was on for it. */
    val autoIcons: Boolean = false,
    val category: String = "",
    val age: String = "",
    /** A copy of a card: what follows is how that card was split, pictured and ordered. */
    val duplicate: Boolean = false,
    /** Tracks whose own split choice starts on. */
    val splitTracks: List<String> = emptyList(),
    /** Chosen pictures of whole tracks, and of the tracks a split makes. */
    val trackIcons: List<PrefillIcon> = emptyList(),
    val pieceIcons: List<PrefillIcon> = emptyList(),
    /** Where every track goes, or null for the files' order. */
    val order: List<TrackRef>? = null,
)

/** One chosen picture in a prefill. [piece] is null for a whole track. */
data class PrefillIcon(val trackId: String, val iconId: String, val iconUrl: String?, val piece: PieceKey? = null)

/** The tracks of a copy as they start out: split, and with the pictures the original had. */
fun prefillTracks(p: DraftPrefill, tracks: List<EditTrack>): List<EditTrack> {
    if (!p.duplicate) return tracks
    val whole = p.trackIcons.associateBy { it.trackId }
    val pieces = p.pieceIcons.groupBy { it.trackId }
    return tracks.map { t ->
        val icon = whole[t.id]
        t.copy(
            split = if (t.id in p.splitTracks) true else t.split,
            iconId = icon?.iconId ?: t.iconId,
            iconUrl = icon?.iconUrl ?: t.iconUrl,
            pieces = t.pieces + pieces[t.id].orEmpty().mapNotNull { i ->
                i.piece?.let { it to PieceEdit(iconId = i.iconId, iconUrl = i.iconUrl) }
            },
        )
    }
}

/** The draft a finished free-source job made, ready to review. */
data class DraftStart(val draftId: String, val prefill: DraftPrefill = DraftPrefill())

/** The draft a finished free-source or duplicate job made, or null (still running, stopped, or another job). */
fun sourceDraft(job: ImportJob): DraftStart? {
    if ((job.kind != "source" && job.kind != "duplicate") || job.status != "done") return null
    val line = job.results.firstOrNull() ?: return null
    val id = line.draftId
    return if (line.status == "created" && !id.isNullOrEmpty()) DraftStart(id, line.prefill ?: DraftPrefill()) else null
}

/** The Create form after a source's details are put in: what the source did not say stays blank. */
fun prefillForm(p: DraftPrefill, base: CardForm = CardForm()): CardForm = base.copy(
    title = p.title.trim().take(CARD_TITLE_MAX),
    author = p.author.trim().take(CARD_AUTHOR_MAX),
    description = p.description.trim().take(CARD_DESCRIPTION_MAX),
    language = p.language.trim().take(CARD_LANGUAGE_MAX),
    category = p.category.trim().take(CARD_CATEGORY_MAX).ifEmpty { base.category },
    age = p.age.trim().take(CARD_AGE_MAX).ifEmpty { base.age },
)

// ---- Print sheet ----

const val MAX_SHEET_CARDS = 90
const val CARDS_PER_PAGE = 9
const val SHEET_FILE = "lantern-cards.pdf"

/** The cache folder the PDF is saved in; `res/xml/file_paths.xml` shares it through the FileProvider. */
const val SHEET_DIR = "print-sheets"
const val SHEET_PAGE_SIZE = 24

enum class Paper(val wire: String, val label: String) {
    LETTER("letter", "Letter"),
    A4("a4", "A4"),
}

fun sheetFull(slugs: List<*>): Boolean = slugs.size >= MAX_SHEET_CARDS

/** The list with [slug] added at the end. The same list when it is already there or the sheet is full. */
fun addSlug(slugs: List<String>, slug: String): List<String> = if (slug in slugs || sheetFull(slugs)) slugs else slugs + slug

fun removeSlug(slugs: List<String>, slug: String): List<String> = slugs.filter { it != slug }

fun toggleSlug(slugs: List<String>, slug: String): List<String> = if (slug in slugs) removeSlug(slugs, slug) else addSlug(slugs, slug)

/** The picked slugs the library still has. */
fun dropMissing(slugs: List<String>, known: Set<String>): List<String> = slugs.filter { it in known }

fun pageCountFor(cards: Int): Int = (maxOf(0, cards) + CARDS_PER_PAGE - 1) / CARDS_PER_PAGE

/** "3 cards", "1 card". */
fun cardCount(n: Int): String = countText(n, "card")

/** "12 cards, 2 pages". */
fun sheetSummary(n: Int): String = if (n == 0) "No cards picked" else "${cardCount(n)}, ${countText(pageCountFor(n), "page")}"

/** Why Download is off, or "". */
fun sheetBlocker(n: Int): String = if (n == 0) "Pick at least one card" else ""

/** "Card not found: a, b" from the server, as the list of slugs. */
fun missingSlugs(detail: String): List<String> {
    val m = Regex("^Card not found:\\s*(.+)$").find(detail.trim()) ?: return emptyList()
    return m.groupValues[1].split(",").map { it.trim() }.filter { it.isNotEmpty() }
}

fun sheetProblem(status: Int, detail: String = ""): String = when (status) {
    404 -> {
        val missing = missingSlugs(detail)
        if (missing.isNotEmpty()) "These cards are no longer in the library: ${missing.joinToString(", ")}. They were removed from your picks. Try again."
        else "A picked card is no longer in the library. Remove it and try again."
    }
    422 -> "A sheet holds $MAX_SHEET_CARDS cards at most. Remove some and try again."
    403 -> "Only the server admin can print sheets."
    0 -> "The sheet could not be made. Check the connection and try again."
    else -> detail.ifBlank { "The sheet could not be made. Try again." }
}

/** The page count the server reports, or null when the header is missing or odd. */
fun pageCountHeader(value: String?): Int? = value?.trim()?.toIntOrNull()?.takeIf { it > 0 }

/** "2 pages" for the line after the PDF is made; falls back to the count worked out from the cards. */
fun sheetDoneText(pages: Int?, cards: Int): String = "Made $SHEET_FILE: ${countText(pages ?: pageCountFor(cards), "page")}, ${cardCount(cards)}"

/** The cards that match [query] by title or author (a blank query matches all). */
fun filterPrintCards(cards: List<LanternCard>, query: String): List<LanternCard> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return cards
    return cards.filter { it.title.lowercase().contains(q) || it.author.lowercase().contains(q) || it.tracks.any { t -> t.title.lowercase().contains(q) } }
}

/** How many pages of [size] hold [total] items (at least 1). */
fun sheetPageTotal(total: Int, size: Int = SHEET_PAGE_SIZE): Int = maxOf(1, (total + size - 1) / size)

/** The items on 1-based [page]; a page past the end is clamped to the last one. */
fun <T> sheetPageOf(list: List<T>, page: Int, size: Int = SHEET_PAGE_SIZE): List<T> {
    val p = page.coerceIn(1, sheetPageTotal(list.size, size))
    return list.drop((p - 1) * size).take(size)
}
