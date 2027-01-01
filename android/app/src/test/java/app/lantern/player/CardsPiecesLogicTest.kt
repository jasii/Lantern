package app.lantern.player

import androidx.compose.runtime.saveable.SaverScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardsPiecesLogicTest {
    private fun file(id: String, duration: Double = 600.0, chapters: Int = 0) =
        EditTrack(id, "$id.mp3", duration, guess = id, title = id, hasChapters = chapters > 0, chapterCount = chapters)

    private fun plan(id: String, n: Int, unnamed: Boolean = false) =
        List(n) { PlanTrack(id, "Part ${it + 1}", it * 10.0, it * 10.0 + 10, unnamed = unnamed) }

    @Test fun piecesAreNumberedAcrossTheCard() {
        val tracks = listOf(file("a", chapters = 8), file("b"))
        val rows = fileTracks(tracks, true, plan("a", 8) + plan("b", 1))
        assertEquals(listOf(1, 9), rows.map { it.first })
        assertTrue(rows[0].grouped)
        assertFalse(rows[1].grouped)
        // Before the plan arrives the chapters are counted.
        assertEquals(listOf(1, 9), fileTracks(tracks, true, null).map { it.first })
        // A plan from before the split was taken off does not count.
        assertEquals(listOf(1, 2), fileTracks(tracks, false, plan("a", 8)).map { it.first })
    }

    @Test fun anEmptyEditIsRemoved() {
        val key = PieceKey(0, 10_000)
        val named = withPiece(file("a"), key) { it.copy(title = "One ") }
        assertEquals("One ", named.pieces[key]?.title)
        assertTrue(withPiece(named, key) { it.copy(title = " ") }.pieces.isEmpty())
        val icon = withPiece(named, key) { pieceWithNumber(it, 4) }
        assertEquals(4, withPiece(icon, key) { it.copy(title = "") }.pieces[key]?.iconNum)
        assertEquals("x", pieceWithPicture(PieceEdit(iconNum = 3), TrackIcon("x", "u")).iconId)
    }

    @Test fun namesAndPicturesOfPieces() {
        val p = PlanTrack("a", "Mine", 1.2344, 9.0, guess = "Part 1", icon = TrackIcon("m", "match"), iconKnown = true)
        assertEquals(PieceKey(1234, 9000), pieceKey(p))
        assertEquals("Part 1", pieceName(file("a"), p))
        assertEquals("Mine", pieceName(withPiece(file("a"), pieceKey(p)) { it.copy(title = "Mine") }, p))
        assertEquals("match", piecePicture(null, p, true))
        assertNull(piecePicture(null, p, false))
        assertNull(piecePicture(PieceEdit(iconNum = 2), p, true))
        assertEquals("u", piecePicture(PieceEdit(iconId = "x", iconUrl = "u"), p, false))
        assertEquals("match", shownPicture(file("a"), false, true, emptyMap(), p))
    }

    @Test fun onlyFiveHundredAreSentTheCurrentOnesFirst() {
        val edits = (0L..600L).associate { PieceKey(it, it + 1) to PieceEdit("t") }
        val current = setOf(PieceKey(600, 601))
        val sent = piecesToSend(edits, current)
        assertEquals(PIECES_MAX, sent.size)
        assertTrue(PieceKey(600, 601) in sent)
    }

    @Test fun groupsOpenUpToThirtyAndCloseWhileDragging() {
        assertTrue(piecesOpen(30, null))
        assertFalse(piecesOpen(31, null))
        assertTrue(piecesOpen(31, true))
        assertEquals("Show the 8 tracks", showPiecesText(8, false))
        assertEquals("Hide the 8 tracks", showPiecesText(8, true))
        val files = fileTracks(listOf(file("a", chapters = 3)), true, plan("a", 3, unnamed = true))
        val cards = cardTracks(files, null)
        val open = cardRows(cards, emptyMap(), canName = true, splitAll = true)
        assertEquals(5, open.size)
        assertEquals(3, (open[1] as CardRow.Naming).offer)
        assertEquals(1, cardRows(cards, emptyMap(), dragShape(cards, emptyMap(), open[0].key), canName = true).size)
        assertEquals(4, cardRows(cards, emptyMap(), splitAll = true).size)
    }

    @Test fun namingWords() {
        assertEquals("Name 1 track with AI", nameButtonText(1))
        assertEquals("Name 5 tracks with AI", nameButtonText(5))
        assertEquals("Naming track 3… 2 of 5", namingText(3, 2, 5))
        assertEquals("", unheardText(0))
        assertEquals("No name could be heard for 2 tracks.", unheardText(2))
    }

    @Test fun namingLeavesTypedNamesAlone() = runBlocking {
        val pieces = plan("a", 4, unnamed = true)
        val typed = mutableSetOf(pieceKey(pieces[0]))
        val written = mutableMapOf<PieceKey, String>()
        val asked = mutableListOf<Double>()
        val end = nameInTurn(
            pieces, named = { it in typed },
            ask = {
                asked += it.start
                // Typed while the server was listening.
                if (it.start == 10.0) typed += pieceKey(it)
                Result.success(if (it.start == 20.0) "" else "Heard")
            },
            onStep = { _, _ -> }, write = { k, t -> written[k] = t },
        )
        assertEquals(listOf(10.0, 20.0, 30.0), asked)
        assertEquals(mapOf(pieceKey(pieces[3]) to "Heard"), written)
        assertEquals(1, end.unheard)
        assertNull(end.failure)
    }

    @Test fun aFailureStopsNaming() = runBlocking {
        var asked = 0
        val end = nameInTurn(plan("a", 3), { false }, { asked++; Result.failure(IllegalStateException("busy")) }, { _, _ -> }, { _, _ -> })
        assertEquals(1, asked)
        assertEquals("busy", end.failure?.message)
    }

    @Test fun savedStateKeepsPieceEditsAndReadsOlderState() {
        val state = CardDraftState()
        val key = PieceKey(0, 5000)
        state.tracks = listOf(withPiece(file("a"), key) { PieceEdit("One", iconId = "x", iconUrl = "u") })
        state.expanded = mapOf("a" to false)
        @Suppress("UNCHECKED_CAST")
        val saved = with(CardDraftSaver) { SaverScope { true }.save(state) } as List<Any?>
        val back = CardDraftSaver.restore(saved)!!
        assertEquals(state.tracks[0].pieces, back.tracks[0].pieces)
        assertEquals(state.expanded, back.expanded)

        @Suppress("UNCHECKED_CAST")
        val older = saved.take(15).toMutableList().also { l ->
            l[1] = (l[1] as List<List<Any?>>).map { it.take(13) }
            l[10] = "preview"
        }
        val old = CardDraftSaver.restore(older)!!
        assertTrue(old.tracks[0].pieces.isEmpty())
        assertTrue(old.expanded.isEmpty())
        assertEquals("", old.sub)
    }
}
