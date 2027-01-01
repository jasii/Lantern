package app.lantern.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue

/** What the new card page holds, kept through a turn of the phone. Uploads in flight are not. */
internal class CardDraftState {
    var draftId by mutableStateOf("")
    var tracks by mutableStateOf<List<EditTrack>>(emptyList())
    var removed by mutableStateOf<Set<String>>(emptySet())
    var form by mutableStateOf(CardForm())
    var titleTouched by mutableStateOf(false)
    var split by mutableStateOf(false)
    var normalise by mutableStateOf(false)
    var coverChoice by mutableStateOf(CoverChoice.AUTO)
    var hasEmbeddedCover by mutableStateOf(false)
    var jobId by mutableStateOf<String?>(null)

    /** The audio is podcast episodes, whether the card is to be refreshed later (when it can be), and by itself. */
    var podcast by mutableStateOf(false)
    var follow by mutableStateOf(true)
    var autoUpdate by mutableStateOf(false)

    /** "Pictures from track names", and what the server last matched, by track id (asked for again, not saved). */
    var autoIcons by mutableStateOf(false)
    var matches by mutableStateOf<Map<String, TrackIcon>>(emptyMap())
    var matched by mutableStateOf(false)
    var matchProblem by mutableStateOf(false)
    var matchAgain by mutableStateOf(0)

    /** Where every track goes once tracks of a split file were moved, else null and the files' order counts. */
    var order by mutableStateOf<List<TrackRef>?>(null)

    /** Which split files were opened or closed by hand, by track id. */
    var expanded by mutableStateOf<Map<String, Boolean>>(emptyMap())

    /** The page open over the card: "", "details", "cover", "track:id" or "split:id". */
    var sub by mutableStateOf("")

    /** What was typed in each track's times box. */
    var times by mutableStateOf<Map<String, String>>(emptyMap())

    fun track(id: String): EditTrack? = tracks.firstOrNull { it.id == id }

    fun change(id: String, how: (EditTrack) -> EditTrack) {
        tracks = tracks.map { if (it.id == id) how(it) else it }
    }

    /** Takes the order a move of [moved] leaves. */
    fun arranged(moved: List<CardTrack>) {
        val splitAll = split && anyChapters(tracks)
        val next = orderAfter(tracks, order, moved, needsPlan(tracks, split), splitAll)
        tracks = next.files
        order = next.order
    }

    /** One step back from a page over the card; false on the card itself. */
    fun stepBack(): Boolean {
        if (sub.isEmpty()) return false
        sub = if (sub.startsWith("split:")) "track:" + sub.removePrefix("split:") else ""
        return true
    }
}

/** The chapters themselves are left out: the draft is read from the server again. */
private fun savedTrack(t: EditTrack): ArrayList<Any?> =
    arrayListOf(t.id, t.name, t.duration, t.guess, t.title, t.hasChapters, t.chapterCount, t.iconNum, t.split, t.splitMarks, t.fileChapters, t.iconId, t.iconUrl, ArrayList(t.pieces.map { (k, e) -> arrayListOf<Any?>(k.startMs, k.endMs, e.title, e.iconNum, e.iconId, e.iconUrl) }))

private fun restoredTrack(l: List<Any?>) = EditTrack(
    l[0] as String, l[1] as String, l[2] as Double, l[3] as String, l[4] as String, l[5] as Boolean, l[6] as Int,
    iconNum = l[7] as Int?, split = l[8] as Boolean?, splitMarks = l[9] as Boolean, fileChapters = l[10] as Int,
    iconId = l[11] as String?, iconUrl = l[12] as String?,
    // State saved by an older app ends before this.
    pieces = (l.getOrNull(13) as List<*>?).orEmpty().associate { row ->
        val p = row as List<*>
        PieceKey(p[0] as Long, p[1] as Long) to PieceEdit(p[2] as String, p[3] as Int?, p[4] as String?, p[5] as String?)
    },
)

internal val CardDraftSaver: Saver<CardDraftState, Any> = listSaver(
    save = { s ->
        val f = s.form
        listOf(
            s.draftId, ArrayList(s.tracks.map(::savedTrack)), ArrayList(s.removed),
            arrayListOf(f.title, f.author, f.category, f.age, f.language, f.description),
            s.titleTouched, s.split, s.normalise, s.coverChoice.name, s.hasEmbeddedCover, s.jobId.orEmpty(), s.sub, HashMap(s.times), s.podcast, s.follow, s.autoIcons, HashMap(s.expanded),
            s.order?.let { o -> ArrayList(o.map { arrayListOf<Any?>(it.trackId, it.cut.startMs, it.cut.endMs) }) },
            s.autoUpdate,
        )
    },
    restore = { l ->
        @Suppress("UNCHECKED_CAST")
        CardDraftState().apply {
            draftId = l[0] as String
            tracks = (l[1] as List<List<Any?>>).map(::restoredTrack)
            removed = (l[2] as List<String>).toSet()
            val f = l[3] as List<String>
            form = CardForm(f[0], f[1], f[2], f[3], f[4], f[5])
            titleTouched = l[4] as Boolean
            split = l[5] as Boolean
            normalise = l[6] as Boolean
            coverChoice = CoverChoice.valueOf(l[7] as String)
            hasEmbeddedCover = l[8] as Boolean
            jobId = (l[9] as String).ifEmpty { null }
            // The list of tracks was once a page of its own.
            sub = (l[10] as String).takeIf { it != "preview" }.orEmpty()
            times = l[11] as Map<String, String>
            podcast = l[12] as Boolean
            follow = l[13] as Boolean
            autoIcons = l[14] as Boolean
            expanded = (l.getOrNull(15) as Map<String, Boolean>?).orEmpty()
            order = (l.getOrNull(16) as List<List<Any?>>?)?.map { TrackRef(it[0] as String, PieceKey(it[1] as Long, it[2] as Long)) }
            autoUpdate = l.getOrNull(17) as Boolean? ?: false
        }
    },
)
