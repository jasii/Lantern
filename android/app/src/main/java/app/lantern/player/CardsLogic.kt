package app.lantern.player

import java.util.Locale

/**
 * Plain models and helpers for the server admin's Cards page: making a card from uploaded audio, and the jobs list.
 * Wording and rules follow the web `lib/cardsCreate.ts` and `lib/cardJobs.ts`.
 */

/** The number icons are 1 to 100; a track further down the list has none of its own. */
const val NUMBER_ICON_MAX = 100

/** The longest texts the server takes for a new card. */
const val CARD_TITLE_MAX = 200
const val CARD_AUTHOR_MAX = 200
const val CARD_CATEGORY_MAX = 200
const val CARD_AGE_MAX = 200
const val CARD_LANGUAGE_MAX = 50
const val CARD_DESCRIPTION_MAX = 5000
const val CARD_TRACK_TITLE_MAX = 200

val AUDIO_EXTENSIONS = listOf(".mp3", ".m4a", ".m4b", ".aac", ".ogg", ".opus", ".flac", ".wav")

/** What the system file picker is asked for. */
val AUDIO_PICK_TYPES = arrayOf("audio/*", "application/zip", "application/x-zip-compressed")

/** The cover picture choices the server's `coverDraft` knows. */
enum class CoverChoice(val wire: String?) {
    AUTO(null),
    UPLOAD("upload"),
    EMBEDDED("embedded"),
    GENERATED("generated"),
    NONE("none"),
    AI("ai"),
}

/** A track as the server sent it. [title] is a guess from the file name, or the file's own title tag for one file. */
data class DraftTrack(
    val id: String,
    val name: String,
    /** Seconds. */
    val duration: Double,
    val title: String,
    val hasChapters: Boolean,
    val chapterCount: Int,
    val chapters: List<Mark> = emptyList(),
    /** Its chapters were set by a person, not read from the file. */
    val splitMarks: Boolean = false,
)

/** A piece of a track: a chapter, or one found by its pauses or typed times. Seconds. */
data class Mark(val title: String, val start: Double, val end: Double)

/** [source] is "upload", "embedded" or null when there is no cover. */
data class DraftCover(
    val available: Boolean,
    val source: String?,
    /** The source an import took the "upload" picture from; null for a picture a person sent. */
    val from: String? = null,
    /** Which pictures the draft holds. */
    val ai: Boolean = false,
    val embedded: Boolean = false,
    val upload: Boolean = false,
)

/** What the draft's own picture is called: where an import got it, else "Your picture". */
fun pictureName(cover: DraftCover): String = when (cover.from) {
    "card" -> "Picture from the original card"
    "youtube" -> "Picture from YouTube"
    "podcast" -> "Picture from the podcast"
    "librivox" -> "Picture from LibriVox"
    "archive" -> "Picture from the Internet Archive"
    else -> "Your picture"
}

data class DraftReply(
    val draftId: String,
    val tracks: List<DraftTrack>,
    val cover: DraftCover,
    /** Its audio is podcast episodes, so the card can be refreshed later. */
    val podcast: Boolean = false,
    /** What is known about the audio, or null. */
    val prefill: DraftPrefill? = null,
)

/** A track as the form holds it. [title] is what the person typed; [guess] is what the server suggested. */
data class EditTrack(
    val id: String,
    val name: String,
    val duration: Double,
    val guess: String,
    val title: String,
    val hasChapters: Boolean,
    val chapterCount: Int,
    /** 1 to 100, or null for the number icon of the track's position. */
    val iconNum: Int? = null,
    /** A chosen library picture, never beside [iconNum]. */
    val iconId: String? = null,
    val iconUrl: String? = null,
    /** This track's own choice about splitting, or null to follow "Split by chapters". */
    val split: Boolean? = null,
    val splitMarks: Boolean = false,
    val chapters: List<Mark> = emptyList(),
    /** How many chapters the file itself has, as far as this phone has seen (0 when a person's marks hid them). */
    val fileChapters: Int = 0,
    /** What was set for the tracks a split makes of this file. */
    val pieces: Map<PieceKey, PieceEdit> = emptyMap(),
)

/** The details a card is made with. */
data class CardForm(
    val title: String = "",
    val author: String = "",
    val category: String = "",
    val age: String = "",
    val language: String = "",
    val description: String = "",
)

/** The request that starts the make job. */
data class MakeRequest(
    val form: CardForm,
    val tracks: List<EditTrack>,
    val splitChapters: Boolean,
    val normalise: Boolean,
    val cover: CoverChoice,
    /** Podcast audio: the card can get newer episodes later. */
    val followPodcast: Boolean = false,
    /** With [followPodcast]: new episodes are swapped in without asking. */
    val autoUpdate: Boolean = false,
    /** Tracks with no chosen icon get a picture that fits their name. */
    val autoIcons: Boolean = false,
    /** Where every track goes when they were moved, or null for the files' order. */
    val order: List<TrackRef>? = null,
)

val AGE_OPTIONS = listOf("0-3", "3-5", "4-7", "6-9", "8-12", "12+")

private fun lower(name: String) = name.lowercase(Locale.ROOT)

/** An audio file or a .zip of audio: what the server takes. */
fun isAudioOrZip(name: String): Boolean = AUDIO_EXTENSIONS.any { lower(name).endsWith(it) } || lower(name).endsWith(".zip")

/** Compares names with numbers read as numbers ("2" before "10"), ignoring case. */
val NaturalNameOrder: Comparator<String> = Comparator { a, b ->
    val x = lower(a)
    val y = lower(b)
    var i = 0
    var j = 0
    while (i < x.length && j < y.length) {
        if (x[i].isDigit() && y[j].isDigit()) {
            var ie = i
            while (ie < x.length && x[ie].isDigit()) ie++
            var je = j
            while (je < y.length && y[je].isDigit()) je++
            val nx = x.substring(i, ie).trimStart('0')
            val ny = y.substring(j, je).trimStart('0')
            if (nx.length != ny.length) return@Comparator nx.length.compareTo(ny.length)
            val c = nx.compareTo(ny)
            if (c != 0) return@Comparator c
            i = ie
            j = je
        } else {
            if (x[i] != y[j]) return@Comparator x[i].compareTo(y[j])
            i++
            j++
        }
    }
    (x.length - i).compareTo(y.length - j)
}

private val PROTECTED_EXTENSIONS = listOf(".aax", ".aaxc", ".aa", ".m4p")

fun isCopyProtected(name: String): Boolean = PROTECTED_EXTENSIONS.any { lower(name).endsWith(it) }

/** A picked file as the page knows it. */
data class PickedAudio(val uri: String, val name: String, val size: Long?)

/** Splits a pick into what to upload (sorted by name) and the names that are not audio. */
fun sortOutFiles(files: List<PickedAudio>): Pair<List<PickedAudio>, List<String>> {
    val accepted = files.filter { isAudioOrZip(it.name) }.sortedWith { a, b -> NaturalNameOrder.compare(a.name, b.name) }
    val skipped = files.filter { !isAudioOrZip(it.name) && !it.name.startsWith(".") }.map { it.name }
    return accepted to skipped
}

/** The line about files that were left out, or "". */
fun skippedNotice(skipped: List<String>): String = when {
    skipped.isEmpty() -> ""
    skipped.size == 1 && isCopyProtected(skipped[0]) -> "${skipped[0]} is copy-protected, so it can't be used. Use a copy without protection."
    else -> "Left out ${if (skipped.size == 1) skipped[0] else "${skipped.size} files"}: not audio. Audio files and .zip files of audio work."
}

/** The tracks after the server sent its list: what is already here keeps its edits and place, new ones go last. */
fun mergeTracks(current: List<EditTrack>, incoming: List<DraftTrack>, removed: Set<String> = emptySet()): List<EditTrack> {
    val sent = incoming.associateBy { it.id }
    val known = current.map { it.id }.toSet()
    val kept = current.map { t -> sent[t.id]?.let { withServerAudio(t, it) } ?: t }
    val added = incoming.filter { it.id !in known && it.id !in removed }.map {
        withServerAudio(EditTrack(it.id, it.name, it.duration, guess = it.title, title = it.title, hasChapters = it.hasChapters, chapterCount = it.chapterCount), it)
    }
    return kept + added
}

/** [t] with what the server knows about its audio; marks set by a person start out split. */
private fun withServerAudio(t: EditTrack, d: DraftTrack): EditTrack = t.copy(
    name = d.name, duration = d.duration, hasChapters = d.hasChapters, chapterCount = d.chapterCount, chapters = d.chapters,
    splitMarks = d.splitMarks, split = if (d.splitMarks && !t.splitMarks) true else t.split,
    fileChapters = if (!d.splitMarks && d.hasChapters) d.chapterCount else t.fileChapters,
)

/** A copy of the list with the item at [from] moved to [to] (clamped); the same order when nothing moves. */
fun <T> reorder(list: List<T>, from: Int, to: Int): List<T> {
    if (from !in list.indices) return list
    val target = to.coerceIn(0, list.size - 1)
    if (target == from) return list
    val next = list.toMutableList()
    val item = next.removeAt(from)
    next.add(target, item)
    return next
}

fun totalDuration(tracks: List<EditTrack>): Double = tracks.sumOf { if (it.duration.isNaN()) 0.0 else maxOf(0.0, it.duration) }

/** "45 s", "3 min 20 s", "45 min", "1 h 5 min": one track or a whole card. */
fun trackTimeText(seconds: Double): String {
    val total = Math.round(maxOf(0.0, if (seconds.isNaN()) 0.0 else seconds)).toInt()
    if (total < 60) return "$total s"
    if (total < 600) return if (total % 60 != 0) "${total / 60} min ${total % 60} s" else "${total / 60} min"
    val minutes = Math.round(total / 60.0).toInt()
    val h = minutes / 60
    val m = minutes % 60
    return if (h > 0) "$h h${if (m > 0) " $m min" else ""}" else "$m min"
}

/** "480 KB", "12.4 MB", "1.2 GB". */
fun sizeText(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
    else -> "${maxOf(1L, Math.round(bytes / 1024.0))} KB"
}

/** "1 track", "12 tracks". */
fun trackCountText(n: Int): String = countText(n, "track")

/** Why "Make card" is off, in plain words, or "" when it is ready. */
fun makeBlocker(title: String, tracks: Int, uploading: Boolean): String = when {
    tracks == 0 -> if (uploading) "Wait for the audio to finish uploading" else "Add audio"
    title.isBlank() -> "Add a title"
    uploading -> "Wait for the audio to finish uploading"
    else -> ""
}

/** The number a track shows by default: its place in the list, up to the last number icon. */
fun defaultIconNum(position: Int): Int = minOf(position, NUMBER_ICON_MAX)

/** Which number icon a track shows: its own choice, else its position (1-based). */
fun shownIconNum(track: EditTrack, position: Int): Int = track.iconNum ?: defaultIconNum(position)

/** Whether any track is a file with chapters (the "Split by chapters" switch only matters then). */
fun anyChapters(tracks: List<EditTrack>): Boolean = tracks.any { it.hasChapters && !it.splitMarks }

/** The form with text trimmed and cut to what the server takes, as it is sent. */
fun tidyForm(f: CardForm): CardForm = CardForm(
    f.title.trim().take(CARD_TITLE_MAX),
    f.author.trim().take(CARD_AUTHOR_MAX),
    f.category.trim().take(CARD_CATEGORY_MAX),
    f.age.trim().take(CARD_AGE_MAX),
    f.language.trim().take(CARD_LANGUAGE_MAX),
    f.description.trim().take(CARD_DESCRIPTION_MAX),
)

/** The request for the make job. A track whose title was cleared keeps the guessed one (the server does that for a blank title). */
fun makeRequest(form: CardForm, tracks: List<EditTrack>, split: Boolean, normalise: Boolean, cover: CoverChoice, plan: List<PlanTrack>? = null, order: List<TrackRef>? = null): MakeRequest {
    val current = plan.orEmpty().groupBy({ it.trackId }, ::pieceKey)
    val sent = tracks.map { t ->
        val pieces = piecesToSend(t.pieces, current[t.id].orEmpty().toSet()).mapValues { (_, e) -> e.copy(title = e.title.trim().take(CARD_TRACK_TITLE_MAX)) }
        t.copy(title = t.title.trim().take(CARD_TRACK_TITLE_MAX), pieces = pieces)
    }
    return MakeRequest(tidyForm(form), sent, split && anyChapters(tracks), normalise, cover, order = order?.take(ORDER_MAX))
}

/** A line for a failed upload that names the file. [detail] is the server's message when it sent one. */
fun uploadProblem(file: String, status: Int, detail: String = ""): String {
    val said = detail.trim()
    return when (status) {
        0 -> "$file: could not reach the server. Check the connection and try again."
        413 -> "$file is too big. A file can be up to 2 GB, and a card up to 4 GB and 300 files."
        415 -> if (said.isNotEmpty() && said.contains(file)) said else "$file is not an audio file Lantern can read."
        503 -> "This server can't read audio yet because ffmpeg is missing. Ask whoever runs the server to install it."
        else -> if (said.isNotEmpty()) "$file: $said" else "$file: the upload failed. Try again."
    }
}

/** Whole percent of an upload: 0 when the size is not known. */
fun uploadPercent(sent: Long, size: Long?): Int = if (size != null && size > 0) minOf(100L, sent * 100 / size).toInt() else 0

// ---- Jobs ----

fun isRunning(job: ImportJob): Boolean = job.status == "running"

private fun endedAt(job: ImportJob): Double = job.finishedAt ?: job.updatedAt ?: job.createdAt

/** A finished job whose results are worth asking for: it failed, or a free source may be waiting for review. */
fun mayNeedAttention(job: ImportJob): Boolean =
    !isRunning(job) && (jobFailed(job) || ((job.kind == "source" || job.kind == "duplicate") && job.status == "done"))

/** A finished job a person still has to deal with: it failed, or a free source is waiting for "Review and make". */
fun needsAttention(job: ImportJob): Boolean = !isRunning(job) && (jobFailed(job) || sourceDraft(job) != null)

/** The in-progress strip: every running job (newest first), then finished jobs that need attention (newest first), minus dismissed ones. */
fun stripJobs(jobs: List<ImportJob>, dismissed: Set<String> = emptySet()): List<ImportJob> =
    jobs.filter { isRunning(it) }.sortedByDescending { it.createdAt } +
        jobs.filter { !isRunning(it) && it.id !in dismissed && needsAttention(it) }.sortedByDescending { endedAt(it) }

/** What the job is, in a few words. A finished card names itself once its results are known. */
fun jobTitle(job: ImportJob): String {
    val first = job.results.firstOrNull()?.title.orEmpty()
    return when (job.kind) {
        "create" -> if (first.isNotEmpty()) "Card from audio: $first" else "Card from audio"
        "source" -> {
            val from = if (isPodcastJob(job)) "Podcast" else if (job.sourceId == YOUTUBE_SOURCE) "YouTube" else "Free audio"
            first.ifEmpty { from } // the row already carries the kind as a label
        }
        "original" -> if (first.isNotEmpty()) "Book from a card: $first" else "Book from a card"
        "duplicate" -> if (first.isNotEmpty()) "Copy of a card: $first" else "Copy of a card"
        else -> "Import from Audiobookshelf"
    }
}

/** The short label on a job row. */
fun jobKindLabel(job: ImportJob): String = when (job.kind) {
    "create" -> "Create"
    "source" -> if (isPodcastJob(job)) "Podcast" else if (job.sourceId == YOUTUBE_SOURCE) "YouTube" else "Free source"
    "original" -> "From a card"
    "duplicate" -> "Copy"
    else -> "Import"
}

private const val PODCAST_REFRESH = "podcast-refresh"
private const val YOUTUBE_SOURCE = "youtube"

private fun isPodcastJob(job: ImportJob): Boolean = job.sourceId == "podcast" || job.sourceId == PODCAST_REFRESH

/** The progress line while it runs, or how it ended. */
fun jobStatusText(job: ImportJob): String {
    val running = isRunning(job)
    when (job.kind) {
        "create" -> {
            if (running) return if (job.total > 1) "Converting audio, ${job.done} of ${job.total - 1} tracks" else "Getting ready"
            if (job.status == "cancelled") return "Stopped. Your audio is kept, so you can try again."
            if (job.status == "interrupted") return "Stopped early when the server restarted."
            val line = job.results.firstOrNull()
            if (line?.status == "created") return "Card ready"
            if (line?.status == "waiting") return SENT_FOR_APPROVAL
            return if (!line?.message.isNullOrEmpty()) "Not made: ${line?.message}" else if (job.counts.error > 0) "Not made" else "Done"
        }
        "source" -> {
            if (running) return if (job.total > 1) "Downloading audio, ${job.done} of ${countText(job.total - 1, "file")}" else "Getting ready"
            if (job.status == "cancelled") return if (job.sourceId == PODCAST_REFRESH) "Stopped. The card was not changed." else "Stopped. Nothing was kept."
            if (job.status == "interrupted") return "Stopped early when the server restarted."
            val line = job.results.firstOrNull()
            if (line?.status == "refreshed") return newEpisodesText(line.added)
            if (line?.status == "same") return line.message ?: "No new episodes yet."
            if (line?.status == "created") {
                val missed = line.failed.size
                return if (missed == 0) "Audio ready to review" else "Audio ready to review. ${failedHeading(missed, jobFileCount(job))}."
            }
            return if (!line?.message.isNullOrEmpty()) "Not added: ${line?.message}" else "Not added"
        }
        "original" -> {
            if (running) return if (job.total > 1) "Downloading audio, ${job.done} of ${job.total - 1} tracks" else "Getting ready"
            if (job.status == "cancelled") return "Stopped. Nothing was kept."
            if (job.status == "interrupted") return "Stopped early when the server restarted. Hold the card to your phone again."
            val line = job.results.firstOrNull()
            if (line?.status == "created") return "Book ready"
            if (line?.status == "waiting") return SENT_FOR_APPROVAL
            return if (!line?.message.isNullOrEmpty()) "Not added: ${line?.message}" else "Not added"
        }
        "duplicate" -> {
            if (running) return if (job.total > 1) "Copying audio, ${job.done} of ${countText(job.total - 1, "file")}" else "Getting ready"
            if (job.status == "cancelled") return "Stopped. Nothing was kept."
            if (job.status == "interrupted") return "Stopped early when the server restarted."
            val line = job.results.firstOrNull()
            if (line?.status == "created") return "Copy ready"
            return if (!line?.message.isNullOrEmpty()) "Not copied: ${line?.message}" else "Not copied"
        }
    }
    val (created, _, error) = job.counts
    if (running) return "${job.done} of ${countText(job.total, "book")} done"
    val made = "${countText(created, "card")} made"
    val failed = if (error > 0) ", $error failed" else ""
    return when (job.status) {
        "cancelled" -> "Stopped. $made$failed."
        "interrupted" -> "Stopped early. $made$failed."
        else -> "$made$failed"
    }
}

/** The progress line where a card was duplicated from: [ImportJob.total] is the files and one more step. */
fun copyProgressText(job: ImportJob?): String =
    if (job != null && job.total > 1) "Copying audio, ${job.done} of ${job.total - 1}…" else "Copying audio…"

/** The card to open when a job made exactly one, or "". */
fun openableSlug(job: ImportJob): String {
    val made = job.results.filter { it.status == "created" && !it.slug.isNullOrEmpty() }
    return if (made.size == 1) made[0].slug.orEmpty() else ""
}

/** True when something went wrong that a person should read about. */
fun jobFailed(job: ImportJob): Boolean = !isRunning(job) && (job.counts.error > 0 || job.status == "interrupted")

/** The first error message in the results, or "". */
fun jobProblem(job: ImportJob): String = job.results.firstOrNull { it.status == "error" && !it.message.isNullOrEmpty() }?.message.orEmpty()

/** The line under a finished job row: how it ended, with the first error for an import. */
fun jobEndLine(job: ImportJob): String {
    val text = jobStatusText(job)
    val problem = jobProblem(job)
    return if (!isRunning(job) && jobFailed(job) && problem.isNotEmpty() && job.kind != "create" && job.kind != "original" && job.kind != "duplicate") "$text $problem" else text
}

// ---- The Cards start screen ----

/** The pages of the Cards screen. */
enum class CardsPage { START, CREATE, IMPORT, SOURCES, PODCASTS, YOUTUBE, PRINT, REVIEW }

/** A parent makes cards from their own audio; every other page is the server admin's. */
fun allowedCardsPage(page: CardsPage, serverAdmin: Boolean): CardsPage =
    if (serverAdmin || page == CardsPage.CREATE) page else CardsPage.START

/** A row on the Cards start page that leads to a way of making cards. [CardsPage.CREATE] opens the file picker first. */
class CardsSourceRow(val title: String, val hint: String, val page: CardsPage)

/** "New card from". */
fun newCardRows(serverAdmin: Boolean, youtube: Boolean = false): List<CardsSourceRow> = listOfNotNull(
    CardsSourceRow("Files", "Audio files or a .zip", CardsPage.CREATE),
    CardsSourceRow("Free stories", "Public-domain audiobooks", CardsPage.SOURCES),
    CardsSourceRow("Podcasts", "Pick episodes", CardsPage.PODCASTS),
    CardsSourceRow("YouTube", "Paste a link", CardsPage.YOUTUBE).takeIf { youtube },
    CardsSourceRow("Audiobookshelf", "One book or many", CardsPage.IMPORT),
).filter { allowedCardsPage(it.page, serverAdmin) == it.page }

/** Books already in the library are hidden by "Not yet added"; the toggle has two states on the Cards page. */
const val ABS_SHOW_ALL = "all"
const val ABS_SHOW_NEW = "new"

/** The words when a book list is empty, matching the filter. */
fun booksEmptyMessage(search: String, added: String): String = when {
    search.isNotBlank() -> "No books match your search."
    added == ABS_SHOW_NEW -> "Every book here is already a card."
    else -> "No books here yet."
}

/** "N selected" and the import button text for the sticky bar. */
fun selectedText(n: Int): String = "$n selected"

fun reviewButtonText(n: Int): String = if (n > 0) "Review and import (${countText(n, "book")})" else "Review and import"
