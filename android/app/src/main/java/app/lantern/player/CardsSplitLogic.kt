package app.lantern.player

/**
 * Plain models and helpers for splitting a track, the new card page's labels and dragging tracks into order.
 * Wording and rules follow the web.
 */

/** A track longer than this is cut into parts when split. */
const val LONG_TRACK_SECONDS = 1800.0

/** Files all longer than this look like a book each. */
const val BOOK_SECONDS = 1200.0

/** A start a person typed, or one that is sent to the server. [start] in seconds. */
data class TimeMark(val title: String, val start: Double)

/** One track of the card as the server would make it. */
data class PlanTrack(
    val trackId: String,
    val title: String,
    val start: Double,
    val end: Double,
    /** The title without the person's own one for this piece. */
    val guess: String = title,
    /** The title says nothing, such as "Part 3". */
    val unnamed: Boolean = false,
    /** The library picture the card will get when nothing was chosen. */
    val icon: TrackIcon? = null,
    /** Whether the server says which picture it will be (an older one does not). */
    val iconKnown: Boolean = false,
)

/** The card's tracks, and whether the server can name tracks from their audio. */
data class DraftPlan(val tracks: List<PlanTrack>, val canName: Boolean = false)

/** How many pieces to make from the pauses. */
enum class PauseAmount(val wire: String, val label: String) { LOW("low", "Fewer"), MEDIUM("medium", "Normal"), HIGH("high", "More pieces") }

/** [state] is "none", "running", "done" or "error". */
data class PauseSearch(val state: String, val message: String, val options: Map<PauseAmount, List<Mark>>)

// ---- Splitting ----

/** A track's own choice, else the "Split by chapters" switch. */
fun isSplit(t: EditTrack, splitAll: Boolean): Boolean = t.split ?: splitAll

/** Whether making the card would cut this track. */
fun wouldCut(t: EditTrack, splitAll: Boolean): Boolean =
    isSplit(t, splitAll) && (t.splitMarks || t.hasChapters || t.duration > LONG_TRACK_SECONDS)

/** Whether the card's tracks differ from the list, so the server is asked what they will be. */
fun needsPlan(tracks: List<EditTrack>, splitAll: Boolean): Boolean {
    val all = splitAll && anyChapters(tracks)
    return tracks.any { wouldCut(it, all) }
}

/** The line under a track: "3:12", "46 min, 9 chapters" or "6 tracks". [pieces] is from the plan, when there is one. */
fun trackLine(t: EditTrack, splitAll: Boolean, pieces: Int?): String {
    val count = pieces ?: if (wouldCut(t, splitAll) && t.hasChapters) t.chapterCount else 1
    if (count > 1) return countText(count, "track")
    val time = if (t.duration < 600) playerClock((t.duration * 1000).toLong()) else trackTimeText(t.duration)
    return if (t.hasChapters) "$time, ${countText(t.chapterCount, "chapter")}" else time
}

// ---- Typed times ----

/** A line that had a time on it but could not be used. [line] counts from 1. */
data class OddLine(val line: Int, val text: String, val why: String)

data class TimesResult(val marks: List<TimeMark>, val odd: List<OddLine>)

/** The most tracks one file can be cut into. */
const val MARKS_MAX = 500

// Anything shaped like a time; whether it is one is checked afterwards.
private val SHAPE = Regex("""(?<![\d:])\d+(?::\d+)+(?:\.\d+)?(?![\d:])""")
private val TIME = Regex("""(?:(\d{1,2}):([0-5]\d):([0-5]\d)|(\d{1,3}):([0-5]\d))(?:\.\d+)?""")

/** The bullet or "1." a pasted list starts its lines with. */
private val BULLET = Regex("""^(?:[-–—*•·‣▪◦+>]+|\d{1,3}[.)](?=\s))\s*""")
private val LEADING = Regex("""^(?:[\s\-–—:|.,;=~•·*]|\(\s*\)|\[\s*\])+""")
private val TRAILING = Regex("""(?:[\s\-–—:|,;=~•·*]|\(\s*\)|\[\s*\])+$""")
private val OPENING = Regex("""[(\[]\s*$""")
private val CLOSING = Regex("""^\s*[)\]]""")
private val RANGE_END = Regex("""^\s*[-–—]\s*\d+(?::\d+)+(?:\.\d+)?""")

private fun timeSeconds(time: String): Int? {
    val g = TIME.matchEntire(time)?.groupValues ?: return null
    return if (g[1].isNotEmpty()) g[1].toInt() * 3600 + g[2].toInt() * 60 + g[3].toInt() else g[4].toInt() * 60 + g[5].toInt()
}

private fun edges(s: String): String = s.replaceFirst(LEADING, "").replaceFirst(TRAILING, "")

/**
 * One mark per line with a time (before or after the title): "0:00 Intro", "Chapter two (1:02:33)". Lines without one
 * are left out. The marks come back in time order; [duration] in seconds (0 when unknown) rejects times past the end.
 */
fun parseTimes(text: String, duration: Double = 0.0): TimesResult {
    val found = mutableListOf<Pair<OddLine, TimeMark>>()
    val odd = mutableListOf<OddLine>()
    text.lines().forEachIndexed { i, raw ->
        val line = raw.trim().replaceFirst(BULLET, "")
        val time = SHAPE.find(line) ?: return@forEachIndexed
        fun bad(why: String) { odd += OddLine(i + 1, raw.trim(), why) }
        val start = timeSeconds(time.value) ?: return@forEachIndexed bad("not a time")
        if (duration > 0 && start >= duration) return@forEachIndexed bad("past the end")
        var before = line.substring(0, time.range.first)
        var rest = line.substring(time.range.last + 1)
        // "(3:20)" and "[7:10]": the brackets go with the time.
        if (OPENING.containsMatchIn(before) && CLOSING.containsMatchIn(rest)) {
            before = before.replaceFirst(OPENING, "")
            rest = rest.replaceFirst(CLOSING, "")
        }
        // "0:00 - 3:20 Name": the second time of a range is not part of the name.
        rest = rest.replaceFirst(RANGE_END, "")
        val title = "${edges(before)} ${edges(rest)}".trim().take(CARD_TRACK_TITLE_MAX)
        found += OddLine(i + 1, raw.trim(), "same time as another line") to TimeMark(title, start.toDouble())
    }
    val marks = mutableListOf<TimeMark>()
    for ((line, mark) in found.sortedBy { it.second.start }) {
        if (marks.isNotEmpty() && mark.start - marks.last().start < 1) odd += line else marks += mark
    }
    return TimesResult(marks, odd.sortedBy { it.line })
}

/** "14 times found." and the lines that were left out. [pieces] is how many tracks they make. */
fun timesSummary(r: TimesResult, pieces: Int = r.marks.size): String {
    val found = "${countText(r.marks.size, "time")} found." + if (pieces > MARKS_MAX) " At most $MARKS_MAX tracks." else ""
    if (r.odd.isEmpty()) return found
    val shown = r.odd.take(5).joinToString("") { "\nLine ${it.line}, ${it.why}: ${it.text}" }
    return found + shown + if (r.odd.size > 5) "\nand ${r.odd.size - 5} more" else ""
}

/** The pieces the server makes of typed times: "Intro" before a late first one, "Part N" for a blank name. */
fun piecesOfTimes(marks: List<TimeMark>, duration: Double): List<Mark> {
    if (marks.isEmpty()) return emptyList()
    val starts = if (marks[0].start > 1) listOf(TimeMark("Intro", 0.0)) + marks else listOf(marks[0].copy(start = 0.0)) + marks.drop(1)
    return starts.mapIndexed { i, m -> Mark(m.title.ifBlank { "Part ${i + 1}" }, m.start, starts.getOrNull(i + 1)?.start ?: duration) }
}

/** Chapters as the lines of the times box. */
fun timesText(chapters: List<Mark>): String = chapters.joinToString("\n") { "${playerClock((it.start * 1000).toLong())} ${it.title}".trim() }

fun useTracksText(n: Int): String = if (n > 1) "Use these $n tracks" else "Use these tracks"

// ---- The split player's bar ----

/**
 * Where to cut a bar [width] pixels wide between the sections starting at [starts] (seconds, in order), of a track
 * [duration] seconds long. A cut closer than [minWidth] to the one before it or to either end is left out.
 */
fun sectionCuts(starts: List<Double>, duration: Double, width: Float, minWidth: Float): List<Float> {
    if (duration <= 0 || width <= 0) return emptyList()
    val cuts = mutableListOf<Float>()
    for (start in starts.drop(1)) {
        val x = (width * (start / duration)).toFloat()
        if (x - (cuts.lastOrNull() ?: 0f) >= minWidth && width - x >= minWidth) cuts += x
    }
    return cuts
}

/** A seek can land just before the start it was aimed at. */
private const val SECTION_TOLERANCE_SECONDS = 0.05

/** The section playing at [seconds]: the last one started, the first before that, -1 when there are none. */
fun sectionAt(starts: List<Double>, seconds: Double): Int =
    if (starts.isEmpty()) -1 else starts.indexOfLast { it <= seconds + SECTION_TOLERANCE_SECONDS }.coerceAtLeast(0)

// ---- The new card page ----

/** What is filled in under Details, or what can be. */
fun detailsHint(f: CardForm): String =
    listOf(f.category.trim(), f.age.trim().let { if (it.isEmpty()) "" else "ages $it" }, f.language.trim())
        .filter { it.isNotEmpty() }.joinToString(", ").ifEmpty { "Category, age, language" }

/** What is switched on under "Sound and splitting". */
fun soundHint(normalise: Boolean, split: Boolean, ownSplits: Int = 0): String {
    val pieces = when {
        split -> "split by chapters"
        ownSplits > 0 -> if (ownSplits == 1) "1 track split" else "$ownSplits tracks split"
        else -> ""
    }
    return listOf(if (normalise) "loudness evened out" else "", pieces).filter { it.isNotEmpty() }.joinToString(", ")
        .replaceFirstChar { it.uppercase() }.ifEmpty { "Files stay as they are" }
}

/** Why the button is off, once there is audio to make a card of. */
fun makeHint(title: String, tracks: Int): String = if (tracks > 0 && title.isBlank()) "Add a title" else ""

/** Two or more long files, none taken off: probably a book each. */
fun looksLikeSeparateBooks(tracks: List<EditTrack>, anyRemoved: Boolean, uploading: Boolean): Boolean =
    !anyRemoved && !uploading && tracks.size in 2..50 && tracks.all { it.duration > BOOK_SECONDS }

// ---- Dragging tracks into order ----

/** Where a row is in the list, in pixels. */
data class RowSpan(val key: String, val top: Int, val height: Int)

/** The row the dragged one's middle is over, or null. */
fun dragTarget(middle: Float, dragged: String, rows: List<RowSpan>): RowSpan? =
    rows.firstOrNull { it.key != dragged && middle >= it.top && middle < it.top + it.height }

/** Where the dragged row lands when it takes [target]'s place. */
fun swappedTop(dragged: RowSpan, target: RowSpan): Int =
    if (target.top > dragged.top) target.top + target.height - dragged.height else target.top

/**
 * Whether the dragged row would be on screen in [target]'s place, whole on the side it moves to (or filling the screen).
 * A list drops a row it cannot show, and the drag with it.
 */
fun landsInView(dragged: RowSpan, target: RowSpan, viewTop: Int, viewBottom: Int): Boolean {
    val top = swappedTop(dragged, target)
    val bottom = top + dragged.height
    return if (target.top > dragged.top) bottom <= viewBottom || top <= viewTop else top >= viewTop || bottom >= viewBottom
}

/** How far to scroll this frame for a row dragged near the top (negative) or bottom edge. */
fun autoScrollStep(top: Float, bottom: Float, viewTop: Int, viewBottom: Int, edge: Float, max: Float): Float = when {
    edge <= 0 -> 0f
    top < viewTop + edge -> -max * ((viewTop + edge - top) / edge).coerceAtMost(1f)
    bottom > viewBottom - edge -> max * ((bottom - (viewBottom - edge)) / edge).coerceAtMost(1f)
    else -> 0f
}
