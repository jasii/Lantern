package app.lantern.player

/**
 * The tracks a split file becomes on the new card page: what a person set for each, how the card's tracks are numbered,
 * and naming them from their audio. Wording follows the web.
 */

/** A piece is known by where it starts and ends, so going back to an earlier split brings its edits back. */
data class PieceKey(val startMs: Long, val endMs: Long)

/** What a person set for one piece; a blank [title] keeps the server's guess. */
data class PieceEdit(val title: String = "", val iconNum: Int? = null, val iconId: String? = null, val iconUrl: String? = null) {
    val empty: Boolean get() = title.isBlank() && iconNum == null && iconId == null
}

/** Groups up to this many pieces start out open. */
const val PIECES_OPEN_MAX = 30

/** The most piece edits the server takes for one file. */
const val PIECES_MAX = 500

fun pieceKey(p: PlanTrack): PieceKey = PieceKey(Math.round(p.start * 1000), Math.round(p.end * 1000))

/** [t] with the piece's edit changed; an edit that becomes empty is removed. */
fun withPiece(t: EditTrack, key: PieceKey, how: (PieceEdit) -> PieceEdit): EditTrack {
    val next = how(t.pieces[key] ?: PieceEdit()).let { if (it.title.isBlank()) it.copy(title = "") else it }
    return t.copy(pieces = if (next.empty) t.pieces - key else t.pieces + (key to next))
}

fun pieceWithPicture(e: PieceEdit, icon: TrackIcon): PieceEdit = e.copy(iconNum = null, iconId = icon.id, iconUrl = icon.url)

/** The number [n] chosen, or nothing chosen when null. */
fun pieceWithNumber(e: PieceEdit, n: Int?): PieceEdit = e.copy(iconNum = n, iconId = null, iconUrl = null)

/** The name a piece has now: the person's own, else the server's guess. */
fun pieceName(t: EditTrack, p: PlanTrack): String = t.pieces[pieceKey(p)]?.title.orEmpty().ifBlank { p.guess }

/** The picture a piece shows, or null for a number. */
fun piecePicture(edit: PieceEdit?, p: PlanTrack, auto: Boolean): String? = when {
    edit?.iconUrl != null -> edit.iconUrl
    edit?.iconNum != null || !auto -> null
    else -> p.icon?.url
}

/** What is sent as `pieces`: at most [PIECES_MAX], those of the current plan first. */
fun piecesToSend(edits: Map<PieceKey, PieceEdit>, current: Set<PieceKey>): Map<PieceKey, PieceEdit> =
    if (edits.size <= PIECES_MAX) edits
    else edits.entries.sortedByDescending { it.key in current }.take(PIECES_MAX).associate { it.key to it.value }

/** One file of the draft as the card will have it: its first track's number and how many tracks it becomes. */
data class FileTracks(val track: EditTrack, val first: Int, val count: Int, val planned: List<PlanTrack>) {
    /** Shown as a group with a row for each piece. */
    val grouped: Boolean get() = planned.size > 1
}

/** The files with their tracks numbered across the whole card. Until the plan arrives, chapters are counted. */
fun fileTracks(tracks: List<EditTrack>, splitAll: Boolean, plan: List<PlanTrack>?): List<FileTracks> {
    val byFile = plan.orEmpty().groupBy { it.trackId }
    var next = 1
    return tracks.map { t ->
        val cut = wouldCut(t, splitAll)
        // The reply comes in the card's order; a file's own pieces go by time.
        val rows = byFile[t.id].orEmpty().sortedBy { it.start }
        // A plan from before the split was taken off no longer counts.
        val planned = if (!cut && rows.size > 1) emptyList() else rows
        val count = when {
            planned.isNotEmpty() -> planned.size
            cut && t.hasChapters -> maxOf(1, t.chapterCount)
            else -> 1
        }
        FileTracks(t, next, count, planned).also { next += count }
    }
}

/** What decides where the files are cut: a change stops a naming run and drops a plan that could not be renewed. */
fun cutOf(t: EditTrack, splitAll: Boolean): Any = listOf(t.id, wouldCut(t, splitAll), t.splitMarks, t.chapters)

/** The person's choice for a group, else open when it is short enough. */
fun piecesOpen(count: Int, choice: Boolean?): Boolean = choice ?: (count <= PIECES_OPEN_MAX)

fun showPiecesText(count: Int, open: Boolean): String = "${if (open) "Hide" else "Show"} the $count tracks"

// ---- Naming pieces from their audio ----

/** The pieces a run would name: they say nothing and have no name of the person's own. */
fun toName(t: EditTrack, planned: List<PlanTrack>): List<PlanTrack> =
    planned.filter { it.unnamed && t.pieces[pieceKey(it)]?.title.isNullOrBlank() }

fun nameButtonText(n: Int): String = "Name ${countText(n, "track")} with AI"

const val NAMING_NOTE = "Sends the first minute or so of each track to your AI service, which listens and suggests a name."

/** [number] is the track's number on the card, [step] of [of] its place in the run. */
fun namingText(number: Int, step: Int, of: Int): String = "Naming track $number… $step of $of"

/** The line after a run, or "" when all were named. */
fun unheardText(n: Int): String = if (n > 0) "No name could be heard for ${countText(n, "track")}." else ""

/** How a run ended: how many answers were empty, and the failure that stopped it. */
data class NamingEnd(val unheard: Int, val failure: Throwable? = null)

/**
 * Names [pieces] one after another, writing each answer at once. [named] says whether a piece has a name of the person's
 * own by now: such a piece is neither asked about nor written over. The first failure stops the run.
 */
suspend fun nameInTurn(
    pieces: List<PlanTrack>,
    named: (PieceKey) -> Boolean,
    ask: suspend (PlanTrack) -> Result<String>,
    onStep: (index: Int, piece: PlanTrack) -> Unit,
    write: (PieceKey, String) -> Unit,
): NamingEnd {
    var unheard = 0
    for ((i, piece) in pieces.withIndex()) {
        val key = pieceKey(piece)
        if (named(key)) continue
        onStep(i, piece)
        val answer = ask(piece)
        val title = answer.getOrElse { return NamingEnd(unheard, it) }.trim().take(CARD_TRACK_TITLE_MAX)
        if (title.isEmpty()) unheard++ else if (!named(key)) write(key, title)
    }
    return NamingEnd(unheard)
}

/** A naming run in progress on one file; [piece] is the one being listened to. */
data class NamingRun(val trackId: String, val cut: Any, val piece: PieceKey, val step: Int, val of: Int)

/** How the last run on a file ended; it counts while the file is cut the same way. */
data class NamingNote(val cut: Any, val text: String, val failed: Boolean)
