package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardsSplitLogicTest {
    private fun edit(id: String, duration: Double = 60.0, chapters: Int = 0, split: Boolean? = null, marks: Boolean = false) =
        EditTrack(id, "$id.mp3", duration, "T$id", "T$id", chapters >= 2, chapters, split = split, splitMarks = marks)

    private fun starts(text: String, duration: Double = 0.0) = parseTimes(text, duration).marks.map { it.start to it.title }

    // ---- Typed times (the cases of web `times.test.ts`) ----

    @Test fun readsBothShapesOfTime() {
        assertEquals(listOf(0.0 to "Intro", 3753.0 to "Chapter two"), starts("0:00 Intro\n1:02:33 Chapter two"))
        assertEquals(listOf(4500.0 to "Late"), starts("75:00 Late"))
    }

    @Test fun timesBeforeOrAfterTextWithBulletsDashesAndBrackets() {
        assertEquals(
            listOf(0.0 to "Intro", 200.0 to "The bear", 300.0 to "Home", 430.0 to "Bed", 480.0 to "Night"),
            starts("- 0:00 - Intro\n• The bear (3:20)\n3. Home – 5:00\n[07:10] Bed\n* 8:00 | Night"),
        )
    }

    @Test fun keepsNumbersInTheNameAndDropsTheEndOfARange() {
        assertEquals("101 Dalmatians", starts("0:00 101 Dalmatians")[0].second)
        assertEquals(listOf(0.0 to "Intro"), starts("0:00 - 3:20 Intro"))
        assertEquals(listOf(120.0 to ""), starts("2:00"))
    }

    @Test fun ignoresLinesWithoutATimeAndSortsByTime() {
        val r = parseTimes("Chapters\n\n5:00 B\nby someone\n0:00 A")
        assertEquals(listOf("A", "B"), r.marks.map { it.title })
        assertTrue(r.odd.isEmpty())
    }

    @Test fun saysWhichLinesAreOdd() {
        val r = parseTimes("0:00 A\n1:75 B\n9:00 C\n0:00 D\n1:2:3:4 E", 300.0)
        assertEquals(listOf("A"), r.marks.map { it.title })
        assertEquals(listOf(2 to "not a time", 3 to "past the end", 4 to "same time as another line", 5 to "not a time"), r.odd.map { it.line to it.why })
        assertEquals("1 time found.\nLine 2, not a time: 1:75 B", timesSummary(parseTimes("0:00 A\n1:75 B")))
    }

    @Test fun titlesAreCutToTheLimit() {
        assertEquals(200, parseTimes("0:00 " + "x".repeat(300)).marks.single().title.length)
    }

    @Test fun piecesMatchTheServer() {
        val late = piecesOfTimes(listOf(TimeMark("A", 30.0), TimeMark("", 60.0)), 100.0)
        assertEquals(listOf(Mark("Intro", 0.0, 30.0), Mark("A", 30.0, 60.0), Mark("Part 3", 60.0, 100.0)), late)
        assertEquals(listOf(Mark("A", 0.0, 10.0), Mark("B", 10.0, 20.0)), piecesOfTimes(listOf(TimeMark("A", 1.0), TimeMark("B", 10.0)), 20.0))
    }

    // ---- Plan and labels ----

    @Test fun onlyWhatCanBeCutAsksForAPlan() {
        assertFalse(needsPlan(listOf(edit("a", 100.0)), splitAll = true))
        assertFalse(needsPlan(listOf(edit("a", chapters = 3)), splitAll = false))
        assertTrue(needsPlan(listOf(edit("a", chapters = 3)), splitAll = true))
        assertTrue(needsPlan(listOf(edit("a", chapters = 3, split = true)), splitAll = false))
        assertTrue(needsPlan(listOf(edit("a", 100.0, split = true, marks = true)), splitAll = false))
        assertFalse(needsPlan(listOf(edit("a", chapters = 3, split = false)), splitAll = true))
    }

    @Test fun trackLines() {
        assertEquals("3:12", trackLine(edit("a", 192.0), false, null))
        assertEquals("46 min, 9 chapters", trackLine(edit("a", 2760.0, chapters = 9), false, null))
        assertEquals("9 tracks", trackLine(edit("a", 2760.0, chapters = 9), true, null))
        assertEquals("6 tracks", trackLine(edit("a", 2760.0), true, 6))
    }

    @Test fun pageHints() {
        assertEquals("Category, age, language", detailsHint(CardForm()))
        assertEquals("Music, ages 4-7, English", detailsHint(CardForm(category = "Music", age = "4-7", language = "English")))
        assertEquals("Loudness evened out", soundHint(true, false))
        assertEquals("Loudness evened out, 2 tracks split", soundHint(true, false, 2))
        assertEquals("Split by chapters", soundHint(false, true, 1))
        assertEquals("Files stay as they are", soundHint(false, false))
        assertEquals("Add a title", makeHint(" ", 1))
        assertEquals("", makeHint("", 0))
    }

    @Test fun longFilesLookLikeSeparateBooks() {
        val books = listOf(edit("a", 1300.0), edit("b", 1400.0))
        assertTrue(looksLikeSeparateBooks(books, anyRemoved = false, uploading = false))
        assertFalse(looksLikeSeparateBooks(books, anyRemoved = true, uploading = false))
        assertFalse(looksLikeSeparateBooks(books + edit("c", 60.0), anyRemoved = false, uploading = false))
        assertFalse(looksLikeSeparateBooks(books.take(1), anyRemoved = false, uploading = false))
    }

    // ---- Limits ----

    @Test fun textIsCutToWhatTheServerTakes() {
        val long = "x".repeat(6000)
        val r = makeRequest(CardForm(long, long, long, long, long, long), listOf(edit("a").copy(title = long)), false, false, CoverChoice.AUTO)
        val f = r.form
        assertEquals(listOf(200, 200, 200, 200, 50, 5000), listOf(f.title, f.author, f.category, f.age, f.language, f.description).map { it.length })
        assertEquals(200, r.tracks[0].title.length)
    }

    @Test fun serverListKeepsEditsAndTakesNewMarks() {
        val kept = edit("a", chapters = 3).copy(title = "Mine", fileChapters = 3)
        val sent = DraftTrack("a", "a.mp3", 60.0, "Ta", true, 2, listOf(Mark("x", 0.0, 1.0), Mark("y", 1.0, 2.0)), splitMarks = true)
        val t = mergeTracks(listOf(kept), listOf(sent)).single()
        assertEquals("Mine", t.title)
        assertEquals(true, t.split)
        assertEquals(3, t.fileChapters)
        assertNull(mergeTracks(listOf(kept), listOf(sent.copy(splitMarks = false))).single().split)
    }

    @Test fun copyProtectedFilesAreNamed() {
        assertEquals(
            "Book.AAX is copy-protected, so it can't be used. Use a copy without protection.",
            skippedNotice(sortOutFiles(listOf(PickedAudio("u", "Book.AAX", 1))).second),
        )
    }

    // ---- The split player's bar ----

    @Test fun cutsSitAtTheShareOfTheWidth() {
        assertEquals(listOf(25f, 50f), sectionCuts(listOf(0.0, 15.0, 30.0), 60.0, 100f, 6f))
    }

    @Test fun crowdedCutsAreLeftOut() {
        assertEquals(listOf(10f, 16f), sectionCuts(listOf(0.0, 2.0, 10.0, 14.0, 16.0, 97.0), 100.0, 100f, 6f))
        assertEquals(emptyList<Float>(), sectionCuts(listOf(0.0, 100.0), 100.0, 100f, 6f))
    }

    @Test fun noCutsWithoutALengthOrAWidth() {
        assertEquals(emptyList<Float>(), sectionCuts(listOf(0.0, 15.0), 0.0, 100f, 6f))
        assertEquals(emptyList<Float>(), sectionCuts(listOf(0.0, 15.0), 60.0, 0f, 6f))
    }

    @Test fun findsThePlayingSection() {
        val starts = listOf(5.0, 30.0, 90.0)
        assertEquals(0, sectionAt(starts, 0.0))
        assertEquals(0, sectionAt(starts, 29.9))
        assertEquals(1, sectionAt(starts, 29.96))
        assertEquals(1, sectionAt(starts, 30.0))
        assertEquals(2, sectionAt(starts, 500.0))
        assertEquals(-1, sectionAt(emptyList(), 5.0))
    }

    // ---- Dragging ----

    private val rows = listOf(RowSpan("a", 0, 50), RowSpan("b", 50, 100), RowSpan("c", 150, 50))

    @Test fun theRowUnderTheMiddleIsTheTarget() {
        assertEquals("b", dragTarget(60f, "a", rows)?.key)
        assertEquals("c", dragTarget(160f, "a", rows)?.key)
        assertNull(dragTarget(20f, "a", rows))
        assertNull(dragTarget(500f, "a", rows))
    }

    @Test fun swappingLandsAtTheRightTop() {
        assertEquals(100, swappedTop(rows[0], rows[1]))
        assertEquals(50, swappedTop(rows[2], rows[1]))
    }

    @Test fun scrollsFasterNearerTheEdge() {
        assertEquals(0f, autoScrollStep(200f, 250f, 0, 1000, 100f, 10f))
        assertEquals(-5f, autoScrollStep(50f, 100f, 0, 1000, 100f, 10f))
        assertEquals(10f, autoScrollStep(990f, 1100f, 0, 1000, 100f, 10f))
    }

    @Test fun aRowOnlyTakesAPlaceThatIsOnScreen() {
        val low = RowSpan("short", 800, 60)
        assertTrue(landsInView(low, RowSpan("tall", 860, 130), 0, 1000))
        assertFalse(landsInView(low, RowSpan("tall", 900, 130), 0, 1000))
        val high = RowSpan("short", 100, 60)
        assertTrue(landsInView(high, RowSpan("tall", 0, 100), 0, 1000))
        assertFalse(landsInView(high, RowSpan("tall", -30, 130), 0, 1000))
        // Taller than the screen, it cannot be whole.
        assertTrue(landsInView(RowSpan("huge", -300, 1200), RowSpan("next", 900, 200), 0, 1000))
    }
}
