package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardsSourcesLogicTest {
    private fun result(duration: Double? = null, tracks: Int? = null, author: String = "", language: String = "") =
        SourceResult("1", "librivox", "Title", author, "", language, duration, null, tracks)

    private fun card(slug: String, title: String = slug, author: String = "", vararg tracks: String) = LanternCard(
        slug, "$slug.7z", 0, title, author, "", "", "", "", null,
        tracks.mapIndexed { i, t -> LanternTrack(i + 1, t, 1.0, null, "") },
    )

    private fun job(kind: String = "source", status: String = "done", results: List<JobResult>) =
        ImportJob("j", "", status, 3, 3, JobCounts(1, 0, 0), results, emptyList(), null, emptyList(), kind)

    // ---- Selection cap ----

    @Test fun addStopsAtTheCap() {
        val full = (1..MAX_SHEET_CARDS).map { "c$it" }
        assertTrue(sheetFull(full))
        assertEquals(full, addSlug(full, "extra"))
        assertEquals(MAX_SHEET_CARDS, addSlug(full.dropLast(1), "extra").size)
    }

    @Test fun addAndToggleKeepOrderAndNoRepeats() {
        assertEquals(listOf("a", "b"), addSlug(listOf("a"), "b"))
        assertEquals(listOf("a"), addSlug(listOf("a"), "a"))
        assertEquals(listOf("a"), toggleSlug(listOf("a", "b"), "b"))
        assertEquals(listOf("a", "b"), toggleSlug(listOf("a"), "b"))
        val full = (1..MAX_SHEET_CARDS).map { "c$it" }
        assertEquals(full, toggleSlug(full, "new"))
        assertEquals(MAX_SHEET_CARDS - 1, toggleSlug(full, "c5").size)
    }

    @Test fun dropMissingKeepsOrder() {
        assertEquals(listOf("a", "c"), dropMissing(listOf("a", "b", "c"), setOf("a", "c")))
    }

    @Test fun sheetCountsAndBlocker() {
        assertEquals(0, pageCountFor(0))
        assertEquals(1, pageCountFor(9))
        assertEquals(2, pageCountFor(10))
        assertEquals(10, pageCountFor(90))
        assertEquals("No cards picked", sheetSummary(0))
        assertEquals("1 card, 1 page", sheetSummary(1))
        assertEquals("12 cards, 2 pages", sheetSummary(12))
        assertEquals("Pick at least one card", sheetBlocker(0))
        assertEquals("", sheetBlocker(3))
    }

    @Test fun pageCountHeaderReadsOnlySensibleValues() {
        assertEquals(3, pageCountHeader("3"))
        assertEquals(3, pageCountHeader(" 3 "))
        assertNull(pageCountHeader(null))
        assertNull(pageCountHeader("0"))
        assertNull(pageCountHeader("abc"))
        assertEquals("Made lantern-cards.pdf: 2 pages, 12 cards", sheetDoneText(null, 12))
        assertEquals("Made lantern-cards.pdf: 1 page, 1 card", sheetDoneText(1, 1))
    }

    @Test fun libraryPickerSearchesTitleAuthorAndTracks() {
        val cards = listOf(card("a", "Red Hen", "Ann"), card("b", "Moon", "Bo", "The Red Door"), card("c", "Sun", "Cy"))
        assertEquals(3, filterPrintCards(cards, "  ").size)
        assertEquals(listOf("a", "b"), filterPrintCards(cards, "red").map { it.slug })
        assertEquals(listOf("c"), filterPrintCards(cards, "CY").map { it.slug })
        assertTrue(filterPrintCards(cards, "zzz").isEmpty())
    }

    @Test fun pagingClampsToTheLastPage() {
        val list = (1..50).toList()
        assertEquals(3, sheetPageTotal(list.size))
        assertEquals(1, sheetPageTotal(0))
        assertEquals(24, sheetPageOf(list, 1).size)
        assertEquals(2, sheetPageOf(list, 3).size)
        assertEquals(sheetPageOf(list, 3), sheetPageOf(list, 9))
        assertEquals(sheetPageOf(list, 1), sheetPageOf(list, 0))
    }

    // ---- Error text ----

    @Test fun sheetErrorsAreNamed() {
        assertEquals(listOf("a", "b"), missingSlugs("Card not found: a, b"))
        assertTrue(missingSlugs("nope").isEmpty())
        assertTrue(sheetProblem(404, "Card not found: a, b").contains("a, b"))
        assertTrue(sheetProblem(404, "").contains("no longer in the library"))
        assertTrue(sheetProblem(422).contains("90 cards"))
        assertEquals("Only the server admin can print sheets.", sheetProblem(403))
        assertEquals("Boom", sheetProblem(500, "Boom"))
        assertEquals("The sheet could not be made. Try again.", sheetProblem(500))
        assertTrue(sheetProblem(0).contains("connection"))
    }

    @Test fun searchErrorsNameTheSource() {
        assertEquals("Couldn't reach LibriVox. Try again.", searchProblem("librivox", 502))
        assertEquals("Couldn't reach Internet Archive. Try again.", searchProblem("archive", 0))
        assertEquals("Type a title or an author to search for.", searchProblem("librivox", 400))
        assertEquals("Bad", searchProblem("librivox", 400, "Bad"))
        assertEquals("The search did not work. Try again.", searchProblem("librivox", 404))
        assertEquals("Nothing found for \"owl\" on LibriVox. Try fewer or different words.", searchEmptyMessage("librivox", " owl "))
    }

    @Test fun importErrorsAreNamed() {
        assertTrue(importProblem(409).contains("running"))
        assertEquals("That item can't be imported.", importProblem(422))
        assertEquals("Mine", importProblem(409, "Mine"))
        assertEquals("The import did not start. Try again.", importProblem(500))
    }

    @Test fun statusOfReadsApiErrorsOnly() {
        assertEquals(502, statusOf(ApiStatusError(502, "d", "m")))
        assertEquals("d", detailOf(ApiStatusError(502, "d", "m")))
        assertEquals(0, statusOf(RuntimeException("x")))
        assertEquals("", detailOf(RuntimeException("x")))
    }

    // ---- Duration text ----

    @Test fun lengthTextUsesTimeAndParts() {
        assertEquals("", lengthText(null, null))
        assertEquals("", lengthText(0.0, 0))
        assertEquals("1 h 5 min", lengthText(3900.0, null))
        assertEquals("1 part", lengthText(null, 1))
        assertEquals("5 min · 12 parts", lengthText(300.0, 12))
        assertEquals("", lengthText(Double.NaN, null))
    }

    @Test fun resultMetaSkipsBlanks() {
        assertEquals("Ann · English · 5 min · 2 parts", resultMeta(result(300.0, 2, "Ann", "English")))
        assertEquals("English", resultMeta(result(language = "English")))
        assertEquals("", resultMeta(result()))
        assertEquals("LibriVox", sourceName("librivox"))
        assertEquals("other", sourceName("other"))
    }

    // ---- Prefill mapping ----

    @Test fun prefillFillsTheFormAndLeavesTheRestAlone() {
        val base = CardForm(category = "Story", age = "4-7")
        val f = prefillForm(DraftPrefill(" A Title ", "Ann", " About it ", "English", "/c"), base)
        assertEquals(CardForm("A Title", "Ann", "Story", "4-7", "English", "About it"), f)
        assertEquals("", prefillForm(DraftPrefill()).title)
    }

    @Test fun prefillIsClampedToTheFormLimits() {
        val f = prefillForm(DraftPrefill(title = "t".repeat(300), description = "d".repeat(6000)))
        assertEquals(200, f.title.length)
        assertEquals(5000, f.description.length)
    }

    @Test fun finishedSourceJobGivesItsDraft() {
        val done = JobResult("1", "T", "created", null, null, null, "d1", DraftPrefill("T", "A", "", "English", "/api/admin/cards/drafts/d1/cover"))
        val d = sourceDraft(job(results = listOf(done)))
        assertEquals("d1", d?.draftId)
        assertEquals("A", d?.prefill?.author)
        assertEquals("/api/admin/cards/drafts/d1/cover", d?.prefill?.coverUrl)
    }

    @Test fun otherJobsGiveNoDraft() {
        val done = JobResult("1", "T", "created", null, null, null, "d1", null)
        assertEquals(DraftPrefill(), sourceDraft(job(results = listOf(done)))?.prefill)
        assertNull(sourceDraft(job(status = "running", results = listOf(done))))
        assertNull(sourceDraft(job(status = "cancelled", results = listOf(done))))
        assertNull(sourceDraft(job(kind = "create", results = listOf(done))))
        assertNull(sourceDraft(job(results = listOf(JobResult("1", "T", "error", null, null, "bad")))))
        assertNull(sourceDraft(job(results = emptyList())))
        assertNull(sourceDraft(job(results = listOf(JobResult("1", "T", "created", null, null, null, "", null)))))
    }

    @Test fun aDuplicateJobIsReviewedLikeASource() {
        val line = JobResult("s", "Bears", "created", null, null, null, draftId = "d1", prefill = DraftPrefill("Bears (copy)", duplicate = true))
        assertEquals("d1", sourceDraft(job("duplicate", results = listOf(line)))?.draftId)
        assertNull(sourceDraft(job("create", results = listOf(line))))
    }

    @Test fun aCopyStartsSplitAndPicturedAsTheCardWas() {
        val piece = PieceKey(0, 60_000)
        val prefill = DraftPrefill(
            category = "music", age = "4-7", duplicate = true, splitTracks = listOf("a"),
            trackIcons = listOf(PrefillIcon("b", "i1", "u1")), pieceIcons = listOf(PrefillIcon("a", "i2", "u2", piece)),
        )
        val (a, b) = prefillTracks(prefill, listOf(EditTrack("a", "a", 1.0, "a", "a", true, 2), EditTrack("b", "b", 1.0, "b", "b", false, 0)))
        assertEquals(true, a.split)
        assertEquals(PieceEdit(iconId = "i2", iconUrl = "u2"), a.pieces[piece])
        assertNull(b.split)
        assertEquals("i1", b.iconId)
        assertEquals("u1", b.iconUrl)
        val form = prefillForm(prefill)
        assertEquals("music", form.category)
        assertEquals("4-7", form.age)
        assertEquals("kept", prefillForm(DraftPrefill(), CardForm(category = "kept")).category)
    }
}
