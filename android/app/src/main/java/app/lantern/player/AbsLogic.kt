package app.lantern.player

import java.net.URI

/**
 * Plain models and helpers for the server admin's Audiobookshelf tab. Wording and rules follow the web
 * `lib/absSources.ts` and `lib/absImport.ts`. An API key is never part of these models: the server only says whether one exists.
 */

data class AbsSource(
    val id: String,
    val name: String,
    val baseUrl: String,
    val hasKey: Boolean,
    val lastOkAt: Double?,
    val lastError: String?,
)

data class AbsLibrary(val id: String, val name: String)

data class AbsItem(
    val id: String,
    val title: String,
    val author: String,
    val series: String,
    val duration: Double,
    val added: Boolean,
    val cardSlug: String?,
    /** Full address of the cover, which our server streams. */
    val coverUrl: String?,
)

data class AbsItemPage(val items: List<AbsItem>, val total: Int, val page: Int, val limit: Int, val truncated: Boolean)

data class AbsSeriesRef(val name: String, val sequence: String)
data class AbsChapter(val title: String, val start: Double, val end: Double)
data class AbsPart(val index: Int, val title: String, val duration: Double)

data class AbsDetail(
    val id: String,
    val title: String,
    val subtitle: String,
    val authors: List<String>,
    val narrators: List<String>,
    val series: List<AbsSeriesRef>,
    val genres: List<String>,
    val description: String,
    val year: String,
    val duration: Double,
    val chapters: List<AbsChapter>,
    val tracks: List<AbsPart>,
    val added: Boolean,
    val coverUrl: String?,
)

data class AbsNamed(val id: String, val name: String)
data class AbsFilterOptions(val authors: List<AbsNamed> = emptyList(), val series: List<AbsNamed> = emptyList())

/** Result of "Test": [ok] with the Audiobookshelf user name, or [error]. */
data class AbsTestResult(val ok: Boolean, val username: String, val error: String)

/** What the browser filters by: nothing, one author or one series. */
enum class AbsFilterKind(val label: String, val param: String) {
    NONE("Nothing", ""),
    AUTHOR("Author", "author"),
    SERIES("Series", "series"),
}

val ABS_ADDED_OPTIONS: List<Pair<String, String>> = listOf("all" to "All books", "new" to "Not added yet", "added" to "Already added")
val ABS_SORT_OPTIONS: List<Pair<String, String>> = listOf("title" to "Title", "author" to "Author", "added" to "Newest in Audiobookshelf", "duration" to "Length")

const val ABS_PAGE_SIZE = 24

/** The query string for a page of books. A search ignores the sort, like the web. */
fun absItemsQuery(page: Int, search: String, filter: AbsFilterKind, filterValue: String, added: String, sort: String): String = buildList {
    add("page=$page")
    add("limit=$ABS_PAGE_SIZE")
    add("sort=${encodeQuery(sort)}")
    add("added=${encodeQuery(added)}")
    if (search.isNotBlank()) add("q=${encodeQuery(search.trim())}")
    if (filter != AbsFilterKind.NONE && filterValue.isNotEmpty()) add("${filter.param}=${encodeQuery(filterValue)}")
}.joinToString("&")

private fun encodeQuery(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

/** Books ticked so far, by id. Kept across pages, so each entry carries what the review step needs. */
typealias AbsSelection = Map<String, AbsItem>

fun toggleItem(selection: AbsSelection, item: AbsItem, on: Boolean): AbsSelection =
    if (on) selection + (item.id to item) else selection - item.id

/** Books already made into cards can't be picked again. */
fun pickable(items: List<AbsItem>): List<AbsItem> = items.filter { !it.added }

fun allPicked(selection: AbsSelection, items: List<AbsItem>): Boolean {
    val rows = pickable(items)
    return rows.isNotEmpty() && rows.all { selection.containsKey(it.id) }
}

/** Select-all for one page: ticks every pickable book on it, or clears them when they are all ticked already. */
fun togglePage(selection: AbsSelection, items: List<AbsItem>): AbsSelection {
    val on = !allPicked(selection, items)
    var next = selection
    for (item in pickable(items)) next = toggleItem(next, item, on)
    return next
}

fun pageCount(total: Int, limit: Int): Int = maxOf(1, Math.ceil(total.toDouble() / maxOf(1, limit)).toInt())

const val ABS_ADDRESS_HINT = "The address must start with http:// or https://"

/** Same rule as the server: http(s) address, nothing after the host and path. Returns an error line, or "". */
fun checkAddress(raw: String): String {
    val uri = try {
        URI(raw.trim())
    } catch (e: Exception) {
        return ABS_ADDRESS_HINT
    }
    val scheme = uri.scheme?.lowercase()
    if ((scheme != "http" && scheme != "https") || uri.host.isNullOrEmpty()) return ABS_ADDRESS_HINT
    if (uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null) return "The address can't contain a login, query or fragment"
    return ""
}

/** The status line under a server: the last problem, the last good connection, or "Not tested yet". */
fun sourceStatus(s: AbsSource, nowSec: Double = System.currentTimeMillis() / 1000.0): String {
    val head = when {
        !s.lastError.isNullOrBlank() -> "Last problem: ${s.lastError}"
        s.lastOkAt != null -> "Last connected ${agoText(s.lastOkAt, nowSec).let { if (it == "Just now") "just now" else it }}"
        else -> "Not tested yet"
    }
    return if (s.hasKey) head else "$head · No key"
}

/** The line after "Test": connected, or what went wrong. */
fun testNotice(name: String, r: AbsTestResult): String =
    if (r.ok) "$name: connected${if (r.username.isNotEmpty()) " as ${r.username}" else ""}." else "$name: ${r.error}"

/** The PATCH/POST body fields for a server. An empty key keeps the stored one (it is sent empty, like the web). */
fun sourceFieldsValid(name: String, address: String, key: String, isNew: Boolean): String = when {
    name.isBlank() -> "Give the server a name"
    checkAddress(address).isNotEmpty() -> checkAddress(address)
    isNew && key.isBlank() -> "Paste an API key"
    else -> ""
}

/** "Title, author, series" under a book. */
fun itemSubtitle(i: AbsItem): String = listOf(i.author, i.series).filter { it.isNotBlank() }.joinToString(" · ")

/** The line under a book's details. */
fun detailSummary(d: AbsDetail): String = listOf(
    d.authors.joinToString(", "),
    if (d.narrators.isEmpty()) "" else "Read by ${d.narrators.joinToString(", ")}",
    d.series.joinToString(", ") { if (it.sequence.isNotEmpty()) "${it.name} #${it.sequence}" else it.name },
    d.year,
).filter { it.isNotBlank() }.joinToString(" · ")

// ---- Import: suggestions, review rows and the job ----

data class CollectionRef(val id: String?, val name: String?, val newName: String?)

data class AbsSuggestion(
    val title: String,
    val author: String,
    val category: String,
    val age: String,
    val description: String,
    val collection: CollectionRef?,
    val language: String,
)

/** A track the card will have; [iconUrl] is the number icon it shows until another is chosen (none above 100). */
data class PreviewTrack(val num: Int, val title: String, val duration: Double, val iconUrl: String? = null)

data class AbsMeta(val title: String, val author: String, val description: String, val language: String)

data class SuggestEntry(
    val itemId: String,
    val added: Boolean,
    val cardSlug: String?,
    val metadata: AbsMeta?,
    val error: String?,
    val suggestion: AbsSuggestion?,
    val ai: Boolean,
    val aiError: String?,
    val tracks: List<PreviewTrack>,
    val trackTitles: Map<String, String>,
    val trackError: String?,
)

data class SuggestResponse(
    val aiReady: Boolean,
    val languages: List<String>,
    val categories: List<String>,
    val ageRanges: List<String>,
    val collections: List<AbsNamed>,
    val items: List<SuggestEntry>,
)

/** One collection choice: none, an existing one by key, or a new name. */
sealed class CollectionChoice {
    object None : CollectionChoice()
    data class Existing(val id: String) : CollectionChoice()
    data class New(val name: String) : CollectionChoice()
}

data class ReviewRow(
    val itemId: String,
    val coverUrl: String?,
    val title: String,
    val author: String,
    val category: String,
    val age: String,
    val description: String,
    /** The description Audiobookshelf has: the form starts with it, and it is only sent when changed. */
    val sourceDescription: String,
    val language: String,
    val collection: CollectionChoice,
    /** Left out of this batch for now; it can be put back. */
    val skipped: Boolean,
    val suggestion: AbsSuggestion?,
    val aiError: String?,
    /** Suggested track titles by track number; nothing changes until they are accepted. */
    val trackTitles: Map<String, String>,
    val trackError: String?,
    /** The book couldn't be read from Audiobookshelf, so it can't be made into a card. */
    val problem: String?,
)

fun choiceFromSuggestion(s: CollectionRef?): CollectionChoice = when {
    s == null -> CollectionChoice.None
    !s.id.isNullOrEmpty() -> CollectionChoice.Existing(s.id)
    !s.newName.isNullOrEmpty() -> CollectionChoice.New(s.newName)
    else -> CollectionChoice.None
}

/** Rows start with what Audiobookshelf says. Suggestions are applied on request. */
fun initialRows(picked: List<AbsItem>, response: SuggestResponse): List<ReviewRow> {
    val byId = response.items.associateBy { it.itemId }
    return picked.map { item ->
        val entry = byId[item.id]
        val meta = entry?.metadata
        ReviewRow(
            itemId = item.id,
            coverUrl = item.coverUrl,
            title = meta?.title ?: item.title,
            author = meta?.author ?: item.author,
            category = "",
            age = "",
            description = meta?.description.orEmpty(),
            sourceDescription = meta?.description.orEmpty(),
            language = meta?.language?.trim().orEmpty(),
            collection = CollectionChoice.None,
            skipped = false,
            suggestion = if (entry?.ai == true) entry.suggestion else null,
            aiError = entry?.aiError,
            trackTitles = entry?.trackTitles.orEmpty(),
            trackError = entry?.trackError,
            problem = if (entry != null) entry.error else "This book wasn't checked",
        )
    }
}

fun applySuggestion(row: ReviewRow): ReviewRow {
    val s = row.suggestion ?: return row
    // A blank language suggestion keeps the current one.
    return row.copy(
        title = s.title, author = s.author, category = s.category, age = s.age, description = s.description,
        collection = choiceFromSuggestion(s.collection), language = s.language.ifEmpty { row.language },
    )
}

fun acceptAll(rows: List<ReviewRow>): List<ReviewRow> = rows.map { applySuggestion(it) }

/** A book has a suggestion when the AI made one, or track titles are suggested. */
fun hasSuggestion(row: ReviewRow): Boolean = row.suggestion != null || row.trackTitles.isNotEmpty()
fun suggestionCount(rows: List<ReviewRow>): Int = rows.count { hasSuggestion(it) }

/** Track title boxes by track number; "" means keep the title the track has. */
typealias TrackTitles = Map<Int, String>

/** The tracks as the server sent them, by book, so opening a track list needs no request. */
fun initialTracks(response: SuggestResponse): Map<String, List<PreviewTrack>> =
    response.items.filter { it.tracks.isNotEmpty() }.associate { it.itemId to it.tracks }

/** The tracks whose suggested name is waiting: a suggestion exists and the title box is empty. */
fun pendingTracks(loaded: List<PreviewTrack>, titles: TrackTitles, suggested: Map<String, String>): List<PreviewTrack> =
    loaded.filter { !suggested[it.num.toString()].isNullOrEmpty() && titles[it.num].orEmpty().isBlank() }

/** Puts the suggested names in the title boxes. A title the admin already typed stays. */
fun applySuggestedTitles(loaded: List<PreviewTrack>, titles: TrackTitles, suggested: Map<String, String>): TrackTitles {
    val out = titles.toMutableMap()
    for (t in pendingTracks(loaded, titles, suggested)) out[t.num] = suggested.getValue(t.num.toString())
    return out
}

/** Only titles that were typed and differ from the loaded ones, trimmed, by track number as the server wants them. */
fun titleChanges(loaded: List<PreviewTrack>, titles: TrackTitles): Map<String, String> {
    val out = linkedMapOf<String, String>()
    for (t in loaded) {
        val next = titles[t.num].orEmpty().trim()
        if (next.isNotEmpty() && next != t.title) out[t.num.toString()] = next
    }
    return out
}

/** A freshly loaded track list: typed titles stay, the list behind them is replaced. */
fun withLoadedTracks(current: List<PreviewTrack>, loaded: List<PreviewTrack>): List<PreviewTrack> {
    val same = loaded.size == current.size && loaded.indices.all { loaded[it].num == current[it].num && loaded[it].title == current[it].title }
    return if (same) current else loaded
}

fun setLanguageForAll(rows: List<ReviewRow>, language: String): List<ReviewRow> = rows.map { if (it.skipped) it else it.copy(language = language) }
fun setCollectionForAll(rows: List<ReviewRow>, choice: CollectionChoice): List<ReviewRow> = rows.map { it.copy(collection = choice) }

/** The request body's collection, or null when none (or a new name left empty). */
fun collectionBody(choice: CollectionChoice): CollectionRef? = when (choice) {
    is CollectionChoice.Existing -> CollectionRef(choice.id, null, null)
    is CollectionChoice.New -> choice.name.trim().takeIf { it.isNotEmpty() }?.let { CollectionRef(null, null, it) }
    CollectionChoice.None -> null
}

/** Who the new cards are shared with: every household, or the ticked ones. */
data class HouseholdChoice(val all: Boolean, val ids: List<String>)

val EVERYONE = HouseholdChoice(true, emptyList())

fun householdsBody(c: HouseholdChoice): List<String> = if (c.all) listOf("all") else c.ids

fun toggleHousehold(c: HouseholdChoice, id: String, on: Boolean): HouseholdChoice =
    HouseholdChoice(false, if (on) c.ids.filter { it != id } + id else c.ids.filter { it != id })

data class JobItemBody(val itemId: String, val overrides: Map<String, String>, val collection: CollectionRef?)

/** Books that will be made: readable, and not left out. */
fun readyRows(rows: List<ReviewRow>): List<ReviewRow> = rows.filter { it.problem == null && !it.skipped }

private val OVERRIDE_KEYS = listOf("title", "author", "category", "age", "description", "language")

fun jobItems(rows: List<ReviewRow>): List<JobItemBody> = readyRows(rows).map { r ->
    val overrides = linkedMapOf<String, String>()
    for (key in OVERRIDE_KEYS) {
        val value = when (key) {
            "title" -> r.title
            "author" -> r.author
            "category" -> r.category
            "age" -> r.age
            "description" -> r.description
            else -> r.language
        }.trim()
        // A description left as Audiobookshelf has it is not an override: a refresh keeps following it.
        if (value.isNotEmpty() && !(key == "description" && value == r.sourceDescription.trim())) overrides[key] = value
    }
    JobItemBody(r.itemId, overrides, collectionBody(r.collection))
}

data class JobResult(
    val itemId: String,
    val title: String,
    val status: String,
    val slug: String?,
    val cardId: String?,
    val message: String?,
    /** A free-source job: the draft it filled, and what the source knew about the audio. */
    val draftId: String? = null,
    val prefill: DraftPrefill? = null,
    /** A source job: the files it could not get, and whether it can try them all again. */
    val failed: List<FailedFile> = emptyList(),
    val canRetry: Boolean = false,
    /** A podcast refresh: how many episodes are new. */
    val added: Int = 0,
)

data class JobCounts(val created: Int, val exists: Int, val error: Int)

data class ImportJob(
    val id: String,
    val sourceId: String,
    /** running, done, cancelled or interrupted. */
    val status: String,
    val total: Int,
    val done: Int,
    val counts: JobCounts,
    val results: List<JobResult>,
    val items: List<JobItemBody>,
    val batchCollection: CollectionRef?,
    val households: List<String>,
    /** "import" (Audiobookshelf), "create" (a card from uploaded audio), "source" (a free source) or "original" (an original card). */
    val kind: String = "import",
    val createdAt: Double = 0.0,
    val updatedAt: Double? = null,
    val finishedAt: Double? = null,
    /** A line about a running job: why it is slow. */
    val note: String? = null,
)

fun percent(done: Int, total: Int): Int = if (total > 0) minOf(100, Math.round(done * 100f / total)) else 0
fun percent(job: ImportJob): Int = percent(job.done, job.total)

/** What to send to try again just the books that failed, or never got reached. */
data class RetryBody(val sourceId: String, val items: List<JobItemBody>, val batchCollection: CollectionRef?, val households: List<String>)

fun retryBody(job: ImportJob): RetryBody {
    val failed = job.results.filter { it.status == "error" }.map { it.itemId }.toSet()
    // A cancelled or interrupted job also leaves books that were never reached.
    val reached = job.results.map { it.itemId }.toSet()
    val items = job.items.filter { it.itemId in failed || (job.status != "running" && job.status != "done" && it.itemId !in reached) }
    return RetryBody(job.sourceId, items, job.batchCollection, job.households)
}

fun jobSummary(job: ImportJob): String {
    val (created, exists, error) = job.counts
    val parts = mutableListOf("$created made")
    if (exists > 0) parts += "$exists already cards"
    if (error > 0) parts += "$error failed"
    val head = when (job.status) {
        "running" -> "Making cards: ${job.done} of ${job.total} done"
        "done" -> "All done"
        "cancelled" -> "Stopped"
        else -> "Stopped early"
    }
    return "$head. ${parts.joinToString(", ")}."
}

/** The job to open on arriving: one that is still running. */
fun runningJobId(jobs: List<ImportJob>): String? = jobs.firstOrNull { it.status == "running" && it.kind == "import" }?.id

/** An icon picked for a track before its card exists: from the icon library, or a PNG chosen on the phone (by its content address). */
sealed class TrackIconPick {
    data class Library(val id: String, val url: String) : TrackIconPick()
    data class Upload(val uri: String, val name: String) : TrackIconPick()
}

/** A picture chosen for a book's card instead of its cover (content address and type). */
data class PickedPicture(val uri: String, val mime: String)

/** Everything chosen for a book that can only be put on the card once it exists: track titles, track icons and a picture. */
data class BookChoices(
    val titles: Map<String, String> = emptyMap(),
    val icons: Map<Int, TrackIconPick> = emptyMap(),
    val picture: PickedPicture? = null,
) {
    val isEmpty: Boolean get() = titles.isEmpty() && icons.isEmpty() && picture == null
}

/** The choices to send for one book: changed titles, picked icons for tracks that exist, and the picture. */
fun bookChoices(loaded: List<PreviewTrack>, titles: TrackTitles, icons: Map<Int, TrackIconPick>, picture: PickedPicture?): BookChoices {
    val nums = loaded.map { it.num }.toSet()
    return BookChoices(titleChanges(loaded, titles), icons.filterKeys { it in nums }, picture)
}

/** Picks (or with null puts back the number icon on) one track. */
fun withIconPick(icons: Map<Int, TrackIconPick>, num: Int, pick: TrackIconPick?): Map<Int, TrackIconPick> =
    if (pick == null) icons - num else icons + (num to pick)

/** What to draw for a track's icon: the pick, else the number icon the server gave it. */
fun trackIconModel(track: PreviewTrack, pick: TrackIconPick?): String? = when (pick) {
    is TrackIconPick.Library -> pick.url
    is TrackIconPick.Upload -> pick.uri
    null -> track.iconUrl
}

/** Books whose card exists and that have choices not sent yet: (book, card slug, choices). */
fun choicesToApply(results: List<JobResult>, choices: Map<String, BookChoices>, tried: Set<String>): List<Triple<String, String, BookChoices>> =
    results.mapNotNull { r ->
        val c = choices[r.itemId]
        if (r.status == "created" && r.slug != null && c != null && !c.isEmpty && r.itemId !in tried) Triple(r.itemId, r.slug, c) else null
    }
