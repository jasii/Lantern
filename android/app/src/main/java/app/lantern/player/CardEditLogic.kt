package app.lantern.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.net.URLEncoder
import java.util.Locale

/** Plain helpers for editing a card as a server admin. Wording and rules match the web (`lib/cardEdit.ts`, `artApi.ts`, `iconPicker.ts`, `exportJob.ts`). */

/** The details a server admin can edit on a card, as the form holds them. */
data class CardDraft(
    val title: String = "",
    val author: String = "",
    val category: String = "",
    val age: String = "",
    val language: String = "",
    val description: String = "",
)

/** The form's starting values: what the card shows now. */
fun draftOf(card: LanternCard) = CardDraft(
    title = card.title,
    author = card.author,
    category = card.category,
    age = card.age,
    language = card.languages,
    description = card.description,
)

/** Only the fields that changed, trimmed, keyed as the server wants them. Empty when nothing changed. */
fun editBody(before: CardDraft, after: CardDraft): Map<String, String> = buildMap {
    fun check(key: String, a: String, b: String) {
        val next = b.trim()
        if (next != a.trim()) put(key, next)
    }
    check("title", before.title, after.title)
    check("author", before.author, after.author)
    check("category", before.category, after.category)
    check("age", before.age, after.age)
    check("language", before.language, after.language)
    check("description", before.description, after.description)
}

/** Why the draft can't be saved, or "" when it can. */
fun draftProblem(draft: CardDraft): String = if (draft.title.trim().isEmpty()) "The title can't be empty." else ""

/** Track titles as the form holds them: displayed track number to the title in its field. */
typealias TrackDraft = Map<Int, String>

/** The form's starting titles: every track holds the title shown now, renamed or its own. */
fun trackDraftOf(card: LanternCard): TrackDraft = card.tracks.associate { it.num to it.title }

/**
 * Only the tracks whose title changed, trimmed, as the server wants them ("" resets a track). An emptied field, or the
 * track's own title typed back, returns the track to that title. Empty when nothing changed.
 */
fun trackTitleChanges(card: LanternCard, draft: TrackDraft): Map<String, String> = buildMap {
    for (t in card.tracks) {
        val next = (draft[t.num] ?: t.title).trim()
        if (next.isEmpty() || next == (t.originalTitle ?: t.title).trim()) {
            if (t.originalTitle != null) put(t.num.toString(), "")
        } else if (next != t.title.trim()) {
            put(t.num.toString(), next)
        }
    }
}

/** Whether the field holds something else than the track's own title, so there is something to reset. */
fun canResetTitle(track: LanternTrack, typed: String): Boolean = typed != (track.originalTitle ?: track.title)

/** Whether the track has an icon to take away: a number icon on Audiobookshelf cards is none, other cards only lose a chosen one. */
fun canRemoveIcon(card: LanternCard, track: LanternTrack): Boolean = if (card.isAbs()) !track.iconDefault else track.iconChosen

/** Joins lists of suggestions: trimmed, no blanks, case-insensitively unique (the first spelling wins). */
fun mergeOptions(vararg lists: List<String>): List<String> {
    val seen = LinkedHashMap<String, String>()
    for (list in lists) for (raw in list) {
        val value = raw.trim()
        if (value.isNotEmpty()) seen.putIfAbsent(value.lowercase(Locale.ROOT), value)
    }
    return seen.values.toList()
}

/** Languages offered next to the ones the library already uses (the web keeps the same list). */
val COMMON_LANGUAGES = listOf("English", "Spanish", "French", "German", "Italian", "Portuguese", "Dutch", "Chinese", "Japanese", "Korean", "Arabic", "Hindi")

/** Suggestions that contain what was typed, starts-with first. Everything while nothing is typed; the exact match is left out. */
fun suggestionsFor(options: List<String>, typed: String, limit: Int = 8): List<String> {
    val q = typed.trim().lowercase(Locale.ROOT)
    if (q.isEmpty()) return options.take(limit)
    val matches = options.filter { it.lowercase(Locale.ROOT).contains(q) && it.lowercase(Locale.ROOT) != q }
    val (starts, rest) = matches.partition { it.lowercase(Locale.ROOT).startsWith(q) }
    return (starts + rest).take(limit)
}

// ---- Track order ----

/** Made in Lantern, or an Audiobookshelf book: the cards whose tracks can be put in another order. */
private fun ownsOrder(card: LanternCard) = card.isAbs() || card.cardId.startsWith("lnt")

fun canRearrange(card: LanternCard): Boolean = ownsOrder(card) && card.tracks.size >= 2

/** An original card with tracks to move: only a copy of it can be rearranged. */
fun needsCopyToRearrange(card: LanternCard): Boolean = !ownsOrder(card) && card.tracks.size >= 2

/**
 * The card after its tracks were saved in [order] (the track numbers it had before, in their new order): the returned
 * tracks replace the old ones, and the saved place moves with its track.
 */
fun LanternCard.withOrder(edit: EditedCard, order: List<Int>): LanternCard {
    val place = progress?.let { p -> order.indexOf(p.trackNum).takeIf { it >= 0 }?.let { p.copy(trackNum = it + 1) } ?: p }
    return withEdit(edit).copy(tracks = edit.tracks, progress = place, tracksChangedAt = edit.tracksChangedAt ?: tracksChangedAt)
}

/**
 * Where the track at [index] of [old] is in [new], the same card with its tracks rearranged: the same stretch of the
 * one file, else the same length and title, the nearest when several match. Null when it is gone.
 */
fun sameTrack(old: List<LanternTrack>, index: Int, new: List<LanternTrack>): Int? {
    val t = old.getOrNull(index) ?: return null
    fun near(a: Double, b: Double) = Math.abs(a - b) < 0.05
    val start = t.startSec
    val long = new.indices.filter { i ->
        val n = new[i]
        if (start != null) n.startSec != null && near(n.startSec, start) && near(n.duration, t.duration) else near(n.duration, t.duration)
    }
    val named = long.filter { new[it].title == t.title }
    return named.ifEmpty { long }.minByOrNull { Math.abs(it - index) }
}

// ---- Pictures ----

val IMAGE_TYPES = listOf("image/png", "image/jpeg", "image/webp")
const val MAX_ART_BYTES = 10L * 1024 * 1024

/** Why this picture can't be uploaded as art, or "" when it can. [size] is null when the device didn't say. */
fun artProblem(mime: String?, size: Long?): String {
    if (mime == null || mime !in IMAGE_TYPES) return "Choose a PNG, JPEG or WebP picture."
    if (size != null && size > MAX_ART_BYTES) return "That picture is over 10 MB."
    return ""
}

/** Why this picture can't be a track icon, or "" when it can (icons are PNG, as on the web). */
fun iconProblem(mime: String?, size: Long?): String =
    if (mime != "image/png") "Choose a PNG picture." else artProblem(mime, size)

// ---- Icon library ----

const val ICON_PAGE_SIZE = 60
const val SEARCH_DELAY_MS = 300L

fun iconsPath(query: String, page: Int): String =
    "/api/admin/icons?q=${URLEncoder.encode(query.trim(), "UTF-8")}&page=$page&page_size=$ICON_PAGE_SIZE"

/** What the icon picker shows: the icons loaded so far, and which page was loaded last. */
data class IconResults(val items: List<LibraryIcon> = emptyList(), val total: Int = 0, val page: Int = 0)

/** Adds a page to the results; an icon already shown is not listed twice. */
fun addPage(results: IconResults, page: Int, data: IconPage): IconResults {
    if (page <= 1) return IconResults(data.items, data.total, page)
    val have = results.items.map { it.id }.toSet()
    return IconResults(results.items + data.items.filter { it.id !in have }, data.total, page)
}

fun hasMore(results: IconResults): Boolean = results.items.size < results.total && results.page > 0

/** The accessible name of an icon. */
fun iconLabel(icon: LibraryIcon): String = icon.titles.firstOrNull { it.isNotBlank() } ?: "Icon"

// ---- Export as card file ----

data class ExportMode(val mode: String, val label: String, val hint: String)

val EXPORT_MODES = listOf(
    ExportMode("tracks", "Match Lantern tracks", "One file per track as shown, chapters split, converted to .m4a."),
    ExportMode("files", "Keep the original files", "No splitting or converting."),
)

const val EXPORT_POLL_MS = 1000L

/** Whether the job will not change any more. */
fun isFinished(status: String): Boolean = status == "done" || status == "error" || status == "cancelled"

/** Progress bar value, 0 to 100, always a whole number inside the range. */
fun percent(progress: Double): Int =
    if (progress.isNaN() || progress.isInfinite()) 0 else Math.round(progress.coerceIn(0.0, 1.0) * 100).toInt()

/** What to tell the person about a job, in one line. */
fun jobMessage(job: ExportJob): String = when (job.status) {
    "queued" -> "Waiting to start…"
    "cancelled" -> "The export was canceled."
    "error" -> job.error.ifBlank { "The export failed. Try again." }
    "done" -> "Your card file is ready."
    else -> job.step.ifBlank { "Working…" }
}

/** A file size as the web shows it next to a download. */
fun exportSizeText(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
}

/** The file name with its size, as shown by the save button. */
fun fileLabel(job: ExportJob): String =
    listOfNotNull(job.fileName.ifBlank { null }, job.size?.let { exportSizeText(it) }).joinToString(" · ")

/** What a reopened dialog does with the card's latest job: keep watching it, show its result, or start fresh. */
fun resumeState(job: ExportJob?): String = when {
    job == null -> "fresh"
    !isFinished(job.status) -> "watch"
    job.status == "done" -> "show"
    else -> "fresh"
}

/** A refused start because this card is already being exported (HTTP 409 from the server). */
fun isAlreadyRunning(message: String?): Boolean = message?.contains("already being exported", ignoreCase = true) == true

/** The card with an edit's answer applied: new details, cover and, track by track, new titles and icons. */
fun LanternCard.withEdit(edit: EditedCard): LanternCard {
    val byNum = edit.tracks.associateBy { it.num }
    return copy(
        title = edit.title.ifBlank { title },
        author = edit.author,
        category = edit.category.ifBlank { category },
        age = edit.age,
        languages = edit.languages.ifBlank { languages },
        description = edit.description,
        coverUrl = edit.coverUrl ?: coverUrl,
        hasEdits = edit.hasEdits,
        thumbUrl = if (edit.coverUrl != null) edit.thumbUrl else edit.thumbUrl ?: thumbUrl,
        tracks = tracks.map { t ->
            byNum[t.num]?.let { n -> t.copy(title = n.title, iconUrl = n.iconUrl, originalTitle = n.originalTitle, iconDefault = n.iconDefault, iconChosen = n.iconChosen) } ?: t
        },
    )
}

// ---- Download a card with its edits ----

/** The two ways to download an edited card; `mode` is "edited" or "original". */
val DOWNLOAD_CHOICES = listOf(
    ExportMode("edited", "With my edits", "A fresh copy with your titles, pictures and details. Audio files are numbered 01, 02, so they stay in order."),
    ExportMode("original", "Original", "The card file exactly as it was added."),
)

/** What to tell the person about a copy being made, in one line. */
fun copyMessage(job: ExportJob): String = when (job.status) {
    "queued" -> "Waiting to start…"
    "cancelled" -> "The copy was canceled."
    "error" -> job.error.ifBlank { "Couldn't make your copy. Try again." }
    "done" -> "Your copy is ready."
    else -> job.step.ifBlank { "Making your copy…" }
}

/**
 * One request for an edited copy. It runs in [scope], which must outlive the screen, so that [drop] can cancel the
 * job on the server even when the start request has not answered yet.
 */
class EditedCopyRun(
    private val scope: CoroutineScope,
    start: suspend () -> Result<String>,
    private val cancel: suspend (String) -> Unit,
) {
    private val started = scope.async { start() }

    /** The job's id, once the server has answered. */
    suspend fun id(): Result<String> = started.await()

    /** Cancels the job, as soon as its id is known. */
    fun drop() {
        scope.launch { started.await().onSuccess { cancel(it) } }
    }
}
