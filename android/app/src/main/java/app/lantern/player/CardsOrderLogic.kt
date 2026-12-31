package app.lantern.player

/**
 * The order of every track on a new card: the tracks in their arranged order, the rows that show them, and moving
 * them. [arrange] does what the server and the web do.
 */

/** A track as `order` names it: its file and where it is cut from. */
data class TrackRef(val trackId: String, val cut: PieceKey)

/** The most entries the server takes in `order`. */
const val ORDER_MAX = 500

/** How close a start and an end have to be to mean the same cut. */
private const val CUT_TOLERANCE_MS = 50L

/**
 * The planned tracks ([outputs], files in order and each file's pieces by time) as [order] puts them. A track no entry
 * names follows the one that came before it; for a file that stays whole, its id is enough.
 */
fun arrange(outputs: List<PlanTrack>, order: List<TrackRef>?): List<PlanTrack> {
    if (order.isNullOrEmpty()) return outputs
    val perFile = outputs.groupingBy { it.trackId }.eachCount()
    val at = outputs.indices.groupBy { outputs[it].trackId }
    val keys = outputs.map(::pieceKey)
    val taken = BooleanArray(outputs.size)
    val result = mutableListOf<Int>()
    for (ref in order) {
        val i = at[ref.trackId].orEmpty().firstOrNull {
            !taken[it] && (perFile[ref.trackId] == 1 ||
                (Math.abs(keys[it].startMs - ref.cut.startMs) <= CUT_TOLERANCE_MS && Math.abs(keys[it].endMs - ref.cut.endMs) <= CUT_TOLERANCE_MS))
        } ?: continue
        taken[i] = true
        result += i
    }
    for (i in outputs.indices) if (!taken[i]) result.add(if (i == 0) 0 else result.indexOf(i - 1) + 1, i)
    return result.map { outputs[it] }
}

/** A file as one track, for when there is no plan for it. */
private fun wholeTrack(t: EditTrack) = PlanTrack(t.id, "", 0.0, t.duration)

/** One track of the card. A split file the plan does not know yet is one of these for all its [width] tracks. */
data class CardTrack(val file: FileTracks, val piece: PlanTrack, val number: Int, val width: Int, val id: String) {
    val trackId: String get() = file.track.id
    val ref: TrackRef get() = TrackRef(trackId, pieceKey(piece))
}

/** The card's tracks in their arranged order, numbered. Ids go by file and cut, so they hold through a move. */
fun cardTracks(files: List<FileTracks>, order: List<TrackRef>?): List<CardTrack> {
    val byId = files.associateBy { it.track.id }
    val arranged = arrange(files.flatMap { f -> f.planned.ifEmpty { listOf(wholeTrack(f.track)) } }, order)
    val seen = mutableMapOf<String, Int>()
    var next = 1
    return arranged.mapNotNull { piece ->
        val file = byId[piece.trackId] ?: return@mapNotNull null
        val width = if (file.grouped) 1 else file.count
        val cut = pieceKey(piece)
        var id = if (file.grouped) "piece-${piece.trackId}-${cut.startMs}-${cut.endMs}" else "file-${piece.trackId}"
        val nth = seen.merge(id, 1, Int::plus) ?: 1
        if (nth > 1) id += "-$nth"
        CardTrack(file, piece, next, width, id).also { next += width }
    }
}

/** Neighbouring tracks of one split file; every other track is on its own. */
private fun runsOf(tracks: List<CardTrack>): List<List<CardTrack>> {
    val runs = mutableListOf<MutableList<CardTrack>>()
    for (t in tracks) {
        val last = runs.lastOrNull()
        if (last != null && t.file.grouped && last[0].trackId == t.trackId) last += t else runs += mutableListOf(t)
    }
    return runs
}

/** The rows of the new card page's track list, each a lazy item of its own. All but [Naming] can be moved. */
sealed class CardRow(val key: String, val tracks: List<CardTrack>) {
    /** A file that is one track, or a split one still waiting for its plan. */
    class File(val track: CardTrack) : CardRow(track.id, listOf(track))

    /** The header over a run of a split file's tracks. */
    class Run(run: List<CardTrack>, val open: Boolean) : CardRow(RUN_KEY + run[0].id, run) {
        val file: FileTracks get() = tracks[0].file
    }

    /** [alone] when no track of its file is beside it, so it says which file it is from. */
    class Piece(val track: CardTrack, val alone: Boolean) : CardRow(track.id, listOf(track))

    /** [offer] is how many tracks the button would name. */
    class Naming(val file: FileTracks, val offer: Int, val note: NamingNote?) : CardRow("name-${file.track.id}", emptyList())
}

private const val RUN_KEY = "run-"

/** What stays one row while something is dragged: track id to the number of its block. Taken as the drag starts. */
data class DragShape(val blocks: Map<String, Int>)

/** Dragging a header moves runs whole; dragging anything else passes only the closed ones as one. */
fun dragShape(tracks: List<CardTrack>, expanded: Map<String, Boolean>, key: String): DragShape {
    val header = key.startsWith(RUN_KEY)
    val whole = runsOf(tracks).filter { it.size > 1 && (header || !piecesOpen(it[0].file.count, expanded[it[0].trackId])) }
    return DragShape(whole.flatMapIndexed { i, run -> run.map { it.id to i } }.toMap())
}

fun cardRows(
    tracks: List<CardTrack>,
    expanded: Map<String, Boolean>,
    drag: DragShape? = null,
    canName: Boolean = false,
    naming: NamingRun? = null,
    ends: Map<String, NamingNote> = emptyMap(),
    splitAll: Boolean = false,
): List<CardRow> {
    val alone = runsOf(tracks).filter { it.size == 1 && it[0].file.grouped }.map { it[0].id }.toSet()
    fun single(t: CardTrack) = if (t.file.grouped) CardRow.Piece(t, t.id in alone) else CardRow.File(t)

    if (drag != null) {
        val rows = mutableListOf<CardRow>()
        var i = 0
        while (i < tracks.size) {
            val block = drag.blocks[tracks[i].id]
            var end = i + 1
            while (block != null && end < tracks.size && drag.blocks[tracks[end].id] == block) end++
            rows += if (block != null) CardRow.Run(tracks.subList(i, end), open = false) else single(tracks[i])
            i = end
        }
        return rows
    }

    val runs = runsOf(tracks)
    val withRun = runs.filter { it.size > 1 }.map { it[0].trackId }.toSet()
    val offered = mutableSetOf<String>()
    return buildList {
        /** The naming button, once for a file. */
        fun offer(file: FileTracks) {
            val id = file.track.id
            if (!offered.add(id)) return
            val count = if (canName) toName(file.track, file.planned).size else 0
            val note = ends[id]?.takeIf { it.cut == cutOf(file.track, splitAll) && it.text.isNotEmpty() }
            if (count > 0 || note != null || naming?.trackId == id) add(CardRow.Naming(file, count, note))
        }
        for (run in runs) {
            val file = run[0].file
            if (run.size > 1) {
                val open = piecesOpen(file.count, expanded[file.track.id])
                add(CardRow.Run(run, open))
                // A closed first run has no offer, nor does a later one stand in for it.
                if (open) offer(file) else offered.add(file.track.id)
                if (open) run.forEach { add(CardRow.Piece(it, alone = false)) }
            } else {
                add(single(run[0]))
                if (file.grouped && file.track.id !in withRun) offer(file)
            }
        }
    }
}

/** How many tracks a header stands for: "8 tracks", or "3 of its 8 tracks" when the file is in more than one place. */
fun runText(run: Int, total: Int): String = if (run == total) countText(total, "track") else "$run of its ${countText(total, "track")}"

/** The rows that can be moved. */
fun movable(rows: List<CardRow>): List<CardRow> = rows.filter { it !is CardRow.Naming }

/** The tracks after the movable row at [from] is put at [to]. */
fun movedTracks(rows: List<CardRow>, from: Int, to: Int): List<CardTrack> = reorder(movable(rows), from, to).flatMap { it.tracks }

/** The tracks after the row [key] moves one place up (-1) or down (1), or null when it cannot. */
fun movedBy(tracks: List<CardTrack>, expanded: Map<String, Boolean>, key: String, by: Int): List<CardTrack>? {
    val rows = movable(cardRows(tracks, expanded, dragShape(tracks, expanded, key)))
    val from = rows.indexOfFirst { it.key == key }
    if (from < 0 || from + by !in rows.indices) return null
    return movedTracks(rows, from, from + by)
}

/** The files in the order their first tracks have. */
private fun filesAs(files: List<EditTrack>, ids: List<String>): List<EditTrack> {
    val byId = files.associateBy { it.id }
    val first = ids.distinct().mapNotNull { byId[it] }
    return first + files.filter { it.id !in ids }
}

data class CardOrder(val files: List<EditTrack>, val order: List<TrackRef>?)

/**
 * What a move leaves. With nothing split ([planned] false) the files themselves move; else `order` names every track.
 * While a split file still waits for its plan, its tracks cannot be named, so only whole files move, and only before
 * anything else was arranged.
 */
fun orderAfter(files: List<EditTrack>, order: List<TrackRef>?, moved: List<CardTrack>, planned: Boolean, splitAll: Boolean): CardOrder {
    val ids = moved.map { it.trackId }
    if (!planned) return CardOrder(filesAs(files, ids), null)
    if (moved.none { it.file.planned.isEmpty() && wouldCut(it.file.track, splitAll) }) return CardOrder(files, moved.map { it.ref }.take(ORDER_MAX))
    val together = ids.filterIndexed { i, id -> i == 0 || ids[i - 1] != id }.size == ids.distinct().size
    return if (order == null && together) CardOrder(filesAs(files, ids), null) else CardOrder(files, order)
}

/** Once nothing is split, the files take the order that was shown and `order` goes. */
fun unsplitOrder(files: List<EditTrack>, order: List<TrackRef>): List<EditTrack> =
    filesAs(files, arrange(files.map(::wholeTrack), order).map { it.trackId })
