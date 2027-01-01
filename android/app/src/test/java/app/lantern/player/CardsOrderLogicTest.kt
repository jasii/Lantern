package app.lantern.player

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CardsOrderLogicTest {
    private fun file(id: String, chapters: Int = 0) =
        EditTrack(id, "$id.mp3", 600.0, guess = id, title = id, hasChapters = chapters > 0, chapterCount = chapters)

    private fun whole(id: String) = PlanTrack(id, id, 0.0, 600.0)
    private fun cut(id: String, n: Int) = PlanTrack(id, "$id$n", (n - 1) * 10.0, n * 10.0)
    private fun ref(p: PlanTrack) = TrackRef(p.trackId, pieceKey(p))

    private val a = whole("A")
    private val b1 = cut("B", 1)
    private val b2 = cut("B", 2)
    private val b3 = cut("B", 3)
    private val c = whole("C")
    private val outputs = listOf(a, b1, b2, b3, c)

    private fun names(list: List<PlanTrack>) = list.map { it.title }
    private fun arranged(vararg order: PlanTrack) = names(arrange(outputs, order.map(::ref)))

    @Test fun aFullOrderIsKept() {
        assertEquals(listOf("B2", "A", "B1", "B3", "C").map { it }, arranged(b2, a, b1, b3, c))
    }

    @Test fun unmatchedTracksFollowTheOneBeforeThem() {
        assertEquals(listOf("A", "B1", "B2", "C", "B3"), arranged(c, b3))
    }

    @Test fun oldCutsAreSkipped() {
        val old = PlanTrack("B", "old", 5.0, 17.0)
        assertEquals(listOf("C", "A", "B1", "B2", "B3"), arranged(c, old, a))
    }

    @Test fun repeatsAndUnknownIdsAreSkipped() {
        assertEquals(listOf("C", "A", "B1", "B2", "B3"), arranged(c, c, whole("Z"), a, c))
        assertEquals(names(outputs), names(arrange(outputs, null)))
        assertEquals(names(outputs), names(arrange(outputs, emptyList())))
    }

    @Test fun cutsMatchWithinTolerance() {
        val near = TrackRef("B", PieceKey(20_040, 29_960))
        val far = TrackRef("B", PieceKey(20_060, 30_000))
        assertEquals("B3", arrange(outputs, listOf(near))[4 - 1].title)
        assertEquals(listOf("A", "B1", "B2", "B3", "C"), names(arrange(outputs, listOf(far))))
        // A whole file goes by its id.
        assertEquals("C", arrange(outputs, listOf(TrackRef("C", PieceKey(1, 2)))).last().title)
    }

    // A is whole, B is split in three, C is whole.
    private val tracks = listOf(file("A"), file("B", chapters = 3), file("C"))
    private val files = fileTracks(tracks, true, outputs)
    private fun cards(order: List<TrackRef>? = null) = cardTracks(files, order)

    private fun show(rows: List<CardRow>) = rows.map { r ->
        when (r) {
            is CardRow.File -> r.track.piece.title
            is CardRow.Run -> "[" + runText(r.tracks.size, r.file.count) + "]"
            is CardRow.Piece -> r.track.piece.title + if (r.alone) "*" else ""
            is CardRow.Naming -> "name"
        }
    }

    private fun titles(list: List<CardTrack>) = list.map { it.piece.title }

    @Test fun runsHeadersAndLonePieces() {
        assertEquals(listOf("A", "[3 tracks]", "name", "B1", "B2", "B3", "C"), show(cardRows(cards(), emptyMap(), canName = false, ends = note())))
        val split = cards(listOf(b1, b2, a, b3, c).map(::ref))
        assertEquals(listOf("[2 of its 3 tracks]", "name", "B1", "B2", "A", "B3*", "C"), show(cardRows(split, emptyMap(), ends = note())))
        val apart = cards(listOf(b1, a, b2, c, b3).map(::ref))
        assertEquals(listOf("B1*", "name", "A", "B2*", "C", "B3*"), show(cardRows(apart, emptyMap(), ends = note())))
        assertEquals(listOf("A", "[3 tracks]", "C"), show(cardRows(cards(), mapOf("B" to false), ends = note())))
        assertEquals(listOf(1, 2, 3, 4, 5), split.map { it.number })
    }

    private fun note() = mapOf("B" to NamingNote(cutOf(tracks[1], false), "done", false))

    @Test fun keysHoldThroughAMove() {
        val before = cards().associate { it.piece.title to it.id }
        val after = cards(listOf(b3, c, b1, a, b2).map(::ref)).associate { it.piece.title to it.id }
        assertEquals(before, after)
        val rows = cardRows(cards(listOf(b1, b2, a, b3, c).map(::ref)), emptyMap(), ends = note())
        assertEquals(rows.size, rows.map { it.key }.toSet().size)
    }

    @Test fun movingAPiecePassesAClosedRunAsOne() {
        val closed = mapOf("B" to false)
        assertEquals(listOf("B1", "B2", "B3", "A", "C"), titles(movedBy(cards(), closed, cards()[0].id, 1)!!))
        assertEquals(listOf("B1", "A", "B2", "B3", "C"), titles(movedBy(cards(), emptyMap(), cards()[0].id, 1)!!))
        assertNull(movedBy(cards(), closed, cards()[0].id, -1))
    }

    @Test fun movingAHeaderMovesItsRun() {
        val order = listOf(a, b1, b2, c, b3).map(::ref)
        val header = cardRows(cards(order), emptyMap()).first { it is CardRow.Run }.key
        assertEquals(listOf("B1", "B2", "A", "C", "B3"), titles(movedBy(cards(order), emptyMap(), header, -1)!!))
        assertEquals(listOf("A", "C", "B1", "B2", "B3"), titles(movedBy(cards(order), emptyMap(), header, 1)!!))
    }

    @Test fun draggingShowsPlainRows() {
        val order = listOf(a, b1, b2, c, b3).map(::ref)
        val list = cards(order)
        val piece = dragShape(list, emptyMap(), list.last().id)
        assertEquals(listOf("A", "B1", "B2", "C", "B3*"), show(cardRows(list, emptyMap(), piece, ends = note())))
        val header = dragShape(list, emptyMap(), cardRows(list, emptyMap()).first { it is CardRow.Run }.key)
        val rows = cardRows(list, emptyMap(), header, ends = note())
        assertEquals(listOf("A", "[2 of its 3 tracks]", "C", "B3*"), show(rows))
        // Dropped between the lone piece's neighbours, the run joins it.
        assertEquals(listOf("A", "C", "B1", "B2", "B3"), titles(movedTracks(rows, 1, 2)))
    }

    @Test fun aMoveWithNothingSplitMovesTheFiles() {
        val plain = listOf(file("A"), file("C"))
        val moved = cardTracks(fileTracks(plain, false, null), null).reversed()
        val next = orderAfter(plain, null, moved, planned = false, splitAll = false)
        assertEquals(listOf("C", "A"), next.files.map { it.id })
        assertNull(next.order)
        val split = orderAfter(tracks, null, listOf(cards()[4]) + cards().take(4), planned = true, splitAll = true)
        assertEquals(tracks, split.files)
        assertEquals(listOf("C", "A", "B", "B", "B"), split.order!!.map { it.trackId })
        assertEquals(listOf("C", "B", "A"), unsplitOrder(tracks, listOf(c, b3, a, b1).map(::ref)).map { it.id })
    }

    @Test fun savedStateKeepsTheOrder() {
        val state = CardDraftState()
        state.tracks = tracks
        state.order = listOf(b2, a).map(::ref)
        @Suppress("UNCHECKED_CAST")
        val saved = with(CardDraftSaver) { SaverScope { true }.save(state) } as List<Any?>
        assertEquals(state.order, CardDraftSaver.restore(saved)!!.order)
        assertNull(CardDraftSaver.restore(saved.take(16))!!.order)
    }
}
