package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AbsLogicTest {
    private fun item(id: String, added: Boolean = false) = AbsItem(id, "T$id", "A", "", 60.0, added, null, null)

    private fun row(
        id: String = "1", title: String = "Title", description: String = "", source: String = "", skipped: Boolean = false,
        problem: String? = null, suggestion: AbsSuggestion? = null, trackTitles: Map<String, String> = emptyMap(), language: String = "",
    ) = ReviewRow(id, null, title, "Author", "", "", description, source, language, CollectionChoice.None, skipped, suggestion, null, trackTitles, null, problem)

    private fun sugg(language: String = "", collection: CollectionRef? = null) =
        AbsSuggestion("New", "Writer", "Stories", "4-7", "About", collection, language)

    @Test fun addressRules() {
        assertEquals("", checkAddress("https://abs.example.com"))
        assertEquals("", checkAddress(" http://10.0.0.2:13378/audio "))
        assertEquals(ABS_ADDRESS_HINT, checkAddress("abs.example.com"))
        assertEquals(ABS_ADDRESS_HINT, checkAddress("ftp://abs.example.com"))
        assertEquals(ABS_ADDRESS_HINT, checkAddress(""))
        assertTrue(checkAddress("https://user:pw@abs.example.com").isNotEmpty())
        assertTrue(checkAddress("https://abs.example.com/?key=1").contains("query"))
        assertTrue(checkAddress("https://abs.example.com/#x").isNotEmpty())
    }

    @Test fun sourceFormValidation() {
        assertEquals("Give the server a name", sourceFieldsValid(" ", "https://a.b", "k", true))
        assertEquals(ABS_ADDRESS_HINT, sourceFieldsValid("n", "nope", "k", true))
        assertEquals("Paste an API key", sourceFieldsValid("n", "https://a.b", " ", true))
        // Editing keeps the stored key when the box is empty.
        assertEquals("", sourceFieldsValid("n", "https://a.b", "", false))
    }

    @Test fun sourceStatusLines() {
        val s = AbsSource("1", "n", "https://a.b", true, null, null)
        assertEquals("Not tested yet", sourceStatus(s))
        assertEquals("Not tested yet · No key", sourceStatus(s.copy(hasKey = false)))
        assertEquals("Last problem: bad key", sourceStatus(s.copy(lastError = "bad key", lastOkAt = 5.0)))
        assertEquals("Last connected 5m ago", sourceStatus(s.copy(lastOkAt = 1000.0), nowSec = 1300.0))
        assertEquals("Last connected just now", sourceStatus(s.copy(lastOkAt = 1000.0), nowSec = 1010.0))
    }

    @Test fun testNotices() {
        assertEquals("S: connected as sam.", testNotice("S", AbsTestResult(true, "sam", "")))
        assertEquals("S: connected.", testNotice("S", AbsTestResult(true, "", "")))
        assertEquals("S: Unreachable", testNotice("S", AbsTestResult(false, "", "Unreachable")))
    }

    @Test fun selectionAcrossPages() {
        val a = item("a"); val b = item("b"); val done = item("c", added = true)
        var sel: AbsSelection = emptyMap()
        sel = toggleItem(sel, a, true)
        assertTrue(sel.containsKey("a"))
        assertFalse(allPicked(sel, listOf(a, b, done)))
        // Select all ticks the pickable books only, and a second tap clears them.
        sel = togglePage(sel, listOf(a, b, done))
        assertEquals(setOf("a", "b"), sel.keys)
        assertTrue(allPicked(sel, listOf(a, b, done)))
        sel = togglePage(sel, listOf(a, b, done))
        assertTrue(sel.isEmpty())
        assertFalse(allPicked(emptyMap(), listOf(done)))
        assertEquals(listOf(a, b), pickable(listOf(a, b, done)))
    }

    @Test fun pageCounts() {
        assertEquals(1, pageCount(0, 24))
        assertEquals(1, pageCount(24, 24))
        assertEquals(2, pageCount(25, 24))
        assertEquals(5, pageCount(5, 0))
    }

    @Test fun itemsQuery() {
        assertEquals("page=1&limit=24&sort=title&added=all", absItemsQuery(1, "", AbsFilterKind.NONE, "", "all", "title"))
        assertEquals(
            "page=3&limit=24&sort=author&added=new&q=the%20big%20book&series=s%201",
            absItemsQuery(3, " the big book ", AbsFilterKind.SERIES, "s 1", "new", "author"),
        )
        // A filter kind without a value adds nothing.
        assertEquals("page=1&limit=24&sort=title&added=all", absItemsQuery(1, "", AbsFilterKind.AUTHOR, "", "all", "title"))
    }

    @Test fun suggestionsApplyOnRequest() {
        val response = SuggestResponse(
            true, emptyList(), emptyList(), emptyList(), emptyList(),
            listOf(
                SuggestEntry("1", false, null, AbsMeta("Meta", "Meta Author", "Source desc", " English "), null, sugg("French", CollectionRef("c1", "Bedtime", null)), true, null, emptyList(), emptyMap(), null),
                SuggestEntry("2", false, null, null, "Couldn't read", null, false, null, emptyList(), emptyMap(), null),
            ),
        )
        val rows = initialRows(listOf(item("1"), item("2"), item("3")), response)
        assertEquals("Meta", rows[0].title)
        assertEquals("English", rows[0].language)
        assertEquals("Source desc", rows[0].description)
        assertEquals("", rows[0].category)
        assertEquals("Couldn't read", rows[1].problem)
        assertEquals("This book wasn't checked", rows[2].problem)
        assertEquals(1, suggestionCount(rows))
        val accepted = acceptAll(rows)[0]
        assertEquals("New", accepted.title)
        assertEquals("Stories", accepted.category)
        assertEquals("French", accepted.language)
        assertEquals(CollectionChoice.Existing("c1"), accepted.collection)
        // A blank language suggestion keeps the current one; a new name becomes a new collection.
        val kept = applySuggestion(row(language = "German", suggestion = sugg("", CollectionRef(null, null, "Fresh"))))
        assertEquals("German", kept.language)
        assertEquals(CollectionChoice.New("Fresh"), kept.collection)
        // No AI suggestion: nothing changes.
        assertEquals(row(), applySuggestion(row()))
    }

    @Test fun aiSuggestionsAreIgnoredWhenTheAiDidNotAnswer() {
        val response = SuggestResponse(
            false, emptyList(), emptyList(), emptyList(), emptyList(),
            listOf(SuggestEntry("1", false, null, AbsMeta("M", "A", "", ""), null, sugg(), false, "AI is off", emptyList(), emptyMap(), null)),
        )
        val r = initialRows(listOf(item("1")), response)[0]
        assertNull(r.suggestion)
        assertEquals("AI is off", r.aiError)
        assertFalse(hasSuggestion(r))
        assertTrue(hasSuggestion(r.copy(trackTitles = mapOf("1" to "One"))))
    }

    @Test fun trackTitleSuggestions() {
        val loaded = listOf(PreviewTrack(1, "Track 1", 10.0), PreviewTrack(2, "Track 2", 10.0), PreviewTrack(3, "Track 3", 10.0))
        val suggested = mapOf("1" to "The Start", "2" to "The Middle")
        assertEquals(listOf(1, 2), pendingTracks(loaded, emptyMap(), suggested).map { it.num })
        // A title already typed stays.
        val applied = applySuggestedTitles(loaded, mapOf(2 to "Mine"), suggested)
        assertEquals(mapOf(2 to "Mine", 1 to "The Start"), applied)
        assertTrue(pendingTracks(loaded, applied, suggested).isEmpty())
    }

    @Test fun titleChangesOnlyKeepRealChanges() {
        val loaded = listOf(PreviewTrack(1, "One", 1.0), PreviewTrack(2, "Two", 1.0), PreviewTrack(3, "Three", 1.0))
        assertEquals(mapOf("2" to "Second"), titleChanges(loaded, mapOf(1 to "One", 2 to " Second ", 3 to "  ")))
        assertTrue(titleChanges(loaded, emptyMap()).isEmpty())
    }

    @Test fun reloadedTracksKeepTheListWhenSame() {
        val a = listOf(PreviewTrack(1, "One", 1.0))
        assertTrue(withLoadedTracks(a, listOf(PreviewTrack(1, "One", 2.0))) === a)
        val b = listOf(PreviewTrack(1, "Renamed", 1.0))
        assertEquals(b, withLoadedTracks(a, b))
    }

    @Test fun batchSettings() {
        val rows = listOf(row("1"), row("2", skipped = true))
        // A language for all skips books left out; a collection goes to every row.
        assertEquals(listOf("French", ""), setLanguageForAll(rows, "French").map { it.language })
        assertEquals(listOf(CollectionChoice.Existing("c"), CollectionChoice.Existing("c")), setCollectionForAll(rows, CollectionChoice.Existing("c")).map { it.collection })
        assertNull(collectionBody(CollectionChoice.None))
        assertNull(collectionBody(CollectionChoice.New("  ")))
        assertEquals(CollectionRef(null, null, "Fresh"), collectionBody(CollectionChoice.New(" Fresh ")))
        assertEquals(CollectionRef("c", null, null), collectionBody(CollectionChoice.Existing("c")))
    }

    @Test fun households() {
        assertEquals(listOf("all"), householdsBody(EVERYONE))
        val one = toggleHousehold(EVERYONE, "h1", true)
        assertFalse(one.all)
        assertEquals(listOf("h1"), householdsBody(one))
        assertEquals(listOf("h1", "h2"), toggleHousehold(one, "h2", true).ids)
        assertEquals(listOf("h1"), toggleHousehold(toggleHousehold(one, "h2", true), "h2", false).ids)
        assertTrue(householdsBody(toggleHousehold(one, "h1", false)).isEmpty())
    }

    @Test fun jobItemsSendOnlyRealOverrides() {
        val rows = listOf(
            row("1", title = " Kept ", description = "Same as source", source = "Same as source"),
            row("2", description = "Typed", source = "Other"),
            row("3", skipped = true),
            row("4", problem = "Can't read"),
        )
        val items = jobItems(rows)
        assertEquals(listOf("1", "2"), items.map { it.itemId })
        // A description left as Audiobookshelf has it is not an override; blank fields are left out.
        assertEquals(mapOf("title" to "Kept", "author" to "Author"), items[0].overrides)
        assertEquals("Typed", items[1].overrides["description"])
        assertEquals(2, readyRows(rows).size)
    }

    private fun job(status: String, results: List<JobResult>, items: List<String>, done: Int = results.size, total: Int = items.size) =
        ImportJob(
            "j", "s", status, total, done, JobCounts(results.count { it.status == "created" }, results.count { it.status == "exists" }, results.count { it.status == "error" }),
            results, items.map { JobItemBody(it, emptyMap(), null) }, CollectionRef(null, null, "Batch"), listOf("all"),
        )

    private fun result(id: String, status: String, slug: String? = null) = JobResult(id, "T$id", status, slug, null, null)

    @Test fun retryTakesFailedAndUnreachedBooks() {
        val results = listOf(result("1", "created", "one"), result("2", "error"), result("3", "exists"))
        val finished = job("done", results, listOf("1", "2", "3", "4"))
        // A finished job retries only failures: book 4 is not in the results but the job is done.
        assertEquals(listOf("2"), retryBody(finished).items.map { it.itemId })
        val stopped = job("cancelled", results, listOf("1", "2", "3", "4"))
        assertEquals(listOf("2", "4"), retryBody(stopped).items.map { it.itemId })
        val running = job("running", results, listOf("1", "2", "3", "4"))
        assertEquals(listOf("2"), retryBody(running).items.map { it.itemId })
        val body = retryBody(stopped)
        assertEquals("s", body.sourceId)
        assertEquals(listOf("all"), body.households)
        assertEquals(CollectionRef(null, null, "Batch"), body.batchCollection)
    }

    @Test fun progressAndSummary() {
        assertEquals(0, percent(0, 0))
        assertEquals(33, percent(1, 3))
        assertEquals(100, percent(5, 3))
        val results = listOf(result("1", "created"), result("2", "exists"), result("3", "error"))
        assertEquals("Making cards: 2 of 4 done. 1 made, 1 already cards, 1 failed.", jobSummary(job("running", results, listOf("1", "2", "3", "4"), done = 2)))
        assertEquals("All done. 1 made, 1 already cards, 1 failed.", jobSummary(job("done", results, listOf("1", "2", "3"))))
        assertEquals("Stopped. 0 made.", jobSummary(job("cancelled", emptyList(), listOf("1"))))
        assertEquals("Stopped early. 0 made.", jobSummary(job("interrupted", emptyList(), listOf("1"))))
    }

    @Test fun runningJobIsResumed() {
        val old = job("done", emptyList(), listOf("1"))
        val live = job("running", emptyList(), listOf("1")).copy(id = "live")
        assertEquals("live", runningJobId(listOf(old, live)))
        assertNull(runningJobId(listOf(old)))
        assertNull(runningJobId(emptyList()))
    }

    @Test fun choicesAreSentOncePerCreatedCard() {
        val results = listOf(result("1", "created", "one"), result("2", "error", "two"), result("3", "created", null), result("4", "created", "four"), result("5", "created", "five"))
        val titled = BookChoices(titles = mapOf("1" to "A"))
        val choices = mapOf("1" to titled, "2" to titled, "3" to titled, "4" to BookChoices(), "5" to BookChoices(icons = mapOf(2 to TrackIconPick.Library("i", "u"))))
        val todo = choicesToApply(results, choices, emptySet())
        assertEquals(listOf("1", "5"), todo.map { it.first })
        assertEquals("one", todo[0].second)
        assertTrue(choicesToApply(results, choices, setOf("1", "5")).isEmpty())
        val pic = mapOf("1" to BookChoices(picture = PickedPicture("content://x", "image/png")))
        assertEquals(listOf("1"), choicesToApply(results, pic, emptySet()).map { it.first })
    }

    @Test fun iconPicksFollowTheTracks() {
        val loaded = listOf(PreviewTrack(1, "One", 1.0, "/i/1"), PreviewTrack(2, "Two", 1.0, null))
        val pick = TrackIconPick.Library("star", "/icons/star")
        var icons = withIconPick(emptyMap(), 1, pick)
        icons = withIconPick(icons, 7, TrackIconPick.Upload("content://a", "a.png"))
        val c = bookChoices(loaded, mapOf(2 to " Second "), icons, null)
        assertEquals(mapOf(1 to pick), c.icons)
        assertEquals(mapOf("2" to "Second"), c.titles)
        assertTrue(bookChoices(loaded, emptyMap(), emptyMap(), null).isEmpty)
        assertTrue(withIconPick(icons, 1, null).containsKey(1).not())
    }

    @Test fun trackIconShowsPickElseNumberIcon() {
        val t = PreviewTrack(3, "Three", 1.0, "/i/3")
        assertEquals("/i/3", trackIconModel(t, null))
        assertEquals("/x", trackIconModel(t, TrackIconPick.Library("a", "/x")))
        assertEquals("content://p", trackIconModel(t, TrackIconPick.Upload("content://p", "p.png")))
        assertEquals(null, trackIconModel(t.copy(iconUrl = null), null))
    }

    @Test fun detailSummaryJoinsWhatIsKnown() {
        val d = AbsDetail("1", "T", "", listOf("A", "B"), listOf("N"), listOf(AbsSeriesRef("Saga", "2"), AbsSeriesRef("Other", "")), emptyList(), "", "1999", 60.0, emptyList(), emptyList(), false, null)
        assertEquals("A, B · Read by N · Saga #2, Other · 1999", detailSummary(d))
        assertEquals("", detailSummary(d.copy(authors = emptyList(), narrators = emptyList(), series = emptyList(), year = "")))
        assertEquals("A · Saga", itemSubtitle(item("1").copy(series = "Saga")))
    }

    @Test fun noAudiobookshelfTab() {
        // The Audiobookshelf tab moved to the Cards page; the admin tabs no longer list it.
        assertTrue(familyTabs(null, true).none { it.label == "Audiobookshelf" })
    }
}
