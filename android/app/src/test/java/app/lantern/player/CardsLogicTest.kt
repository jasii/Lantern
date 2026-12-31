package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CardsLogicTest {
    private fun track(id: String, duration: Double = 60.0, title: String = "T$id", chapters: Int = 0) =
        DraftTrack(id, "$id.mp3", duration, title, chapters >= 2, chapters)

    private fun edit(id: String, duration: Double = 60.0, iconNum: Int? = null, hasChapters: Boolean = false) =
        EditTrack(id, "$id.mp3", duration, "T$id", "T$id", hasChapters, if (hasChapters) 3 else 0, iconNum)

    // ---- Validation reason ----

    @Test fun blockerSaysWhyInOrder() {
        assertEquals("Add audio", makeBlocker("Title", 0, false))
        assertEquals("Wait for the audio to finish uploading", makeBlocker("Title", 0, true))
        assertEquals("Add a title", makeBlocker("   ", 2, false))
        assertEquals("Wait for the audio to finish uploading", makeBlocker("Title", 2, true))
        assertEquals("", makeBlocker(" Title ", 2, false))
    }

    // ---- Duration and size text ----

    @Test fun trackTimeReadsLikeTheWeb() {
        assertEquals("0 s", trackTimeText(0.0))
        assertEquals("45 s", trackTimeText(45.0))
        assertEquals("3 min 20 s", trackTimeText(200.0))
        assertEquals("5 min", trackTimeText(300.0))
        assertEquals("45 min", trackTimeText(2700.0))
        assertEquals("1 h 5 min", trackTimeText(3900.0))
        assertEquals("2 h", trackTimeText(7200.0))
        assertEquals("0 s", trackTimeText(-5.0))
        assertEquals("0 s", trackTimeText(Double.NaN))
    }

    @Test fun totalDurationAddsTracksAndIgnoresBadOnes() {
        assertEquals(0.0, totalDuration(emptyList()), 0.0)
        assertEquals(150.0, totalDuration(listOf(edit("a", 100.0), edit("b", 50.0), edit("c", Double.NaN))), 0.0)
        assertEquals("2 min 30 s", trackTimeText(totalDuration(listOf(edit("a", 100.0), edit("b", 50.0)))))
    }

    @Test fun sizeAndCountText() {
        assertEquals("1 KB", sizeText(10))
        assertEquals("480 KB", sizeText(480L * 1024))
        assertEquals("12.4 MB", sizeText((12.4 * 1024 * 1024).toLong()))
        assertEquals("1.2 GB", sizeText((1.2 * 1024 * 1024 * 1024).toLong()))
        assertEquals("1 track", trackCountText(1))
        assertEquals("12 tracks", trackCountText(12))
    }

    // ---- Reorder ----

    @Test fun reorderMovesAndClamps() {
        val l = listOf("a", "b", "c", "d")
        assertEquals(listOf("b", "a", "c", "d"), reorder(l, 0, 1))
        assertEquals(listOf("a", "c", "d", "b"), reorder(l, 1, 3))
        assertEquals(listOf("d", "a", "b", "c"), reorder(l, 3, -4))
        assertEquals(listOf("b", "c", "d", "a"), reorder(l, 0, 99))
        assertEquals(l, reorder(l, 2, 2))
        assertEquals(l, reorder(l, 9, 0))
        assertEquals(l, reorder(l, -1, 0))
        assertEquals(emptyList<String>(), reorder(emptyList<String>(), 0, 1))
    }

    // ---- Tracks ----

    @Test fun mergeKeepsEditsAndAddsNewLast() {
        val first = mergeTracks(emptyList(), listOf(track("1"), track("2")))
        val edited = first.map { if (it.id == "1") it.copy(title = "Mine", iconNum = 7) else it }
        val merged = mergeTracks(edited, listOf(track("1", title = "Changed"), track("2"), track("3")))
        assertEquals(listOf("1", "2", "3"), merged.map { it.id })
        assertEquals("Mine", merged[0].title)
        assertEquals(7, merged[0].iconNum)
        assertEquals("T3", merged[2].guess)
    }

    @Test fun mergeSkipsRemovedTracks() {
        val merged = mergeTracks(emptyList(), listOf(track("1"), track("2")), removed = setOf("1"))
        assertEquals(listOf("2"), merged.map { it.id })
    }

    @Test fun iconFollowsPositionUntilChosen() {
        assertEquals(3, shownIconNum(edit("a"), 3))
        assertEquals(100, shownIconNum(edit("a"), 130))
        assertEquals(42, shownIconNum(edit("a", iconNum = 42), 3))
        assertEquals(100, defaultIconNum(101))
    }

    @Test fun chaptersSwitchOnlyMattersForFilesWithChapters() {
        assertFalse(anyChapters(listOf(edit("a"))))
        assertTrue(anyChapters(listOf(edit("a"), edit("b", hasChapters = true))))
        val form = CardForm(title = "T")
        assertFalse(makeRequest(form, listOf(edit("a")), split = true, normalise = false, cover = CoverChoice.AUTO).splitChapters)
        assertTrue(makeRequest(form, listOf(edit("a", hasChapters = true)), split = true, normalise = true, cover = CoverChoice.AUTO).splitChapters)
    }

    @Test fun makeRequestTrimsText() {
        val r = makeRequest(
            CardForm(" Title ", " A ", " Story ", "4-7 ", " English", " d "),
            listOf(edit("a").copy(title = "  ")), split = false, normalise = true, cover = CoverChoice.GENERATED,
        )
        assertEquals(CardForm("Title", "A", "Story", "4-7", "English", "d"), r.form)
        assertEquals("", r.tracks[0].title)
        assertEquals("generated", r.cover.wire)
        assertEquals(null, CoverChoice.AUTO.wire)
    }

    // ---- Files ----

    @Test fun audioAndZipAreAccepted() {
        assertTrue(isAudioOrZip("Chapter 1.MP3"))
        assertTrue(isAudioOrZip("book.m4b"))
        assertTrue(isAudioOrZip("all.zip"))
        assertFalse(isAudioOrZip("cover.jpg"))
        assertFalse(isAudioOrZip("notes.txt"))
    }

    @Test fun filesSortByNumberAndNoteWhatWasLeftOut() {
        val pick = listOf("10.mp3", "2.mp3", "cover.jpg", ".hidden", "1.mp3").map { PickedAudio("content://$it", it, 1) }
        val (accepted, skipped) = sortOutFiles(pick)
        assertEquals(listOf("1.mp3", "2.mp3", "10.mp3"), accepted.map { it.name })
        assertEquals(listOf("cover.jpg"), skipped)
        assertEquals("", skippedNotice(emptyList()))
        assertTrue(skippedNotice(listOf("cover.jpg")).startsWith("Left out cover.jpg: not audio."))
        assertTrue(skippedNotice(listOf("a", "b")).startsWith("Left out 2 files:"))
    }

    // ---- Upload problems ----

    @Test fun uploadProblemsNameTheFile() {
        assertTrue(uploadProblem("a.mp3", 0).startsWith("a.mp3: could not reach the server"))
        assertTrue(uploadProblem("a.mp3", 413).startsWith("a.mp3 is too big"))
        assertEquals("a.mp3 is not an audio file Lantern can read.", uploadProblem("a.mp3", 415))
        assertEquals("a.mp3 looks broken", uploadProblem("a.mp3", 415, "a.mp3 looks broken"))
        assertEquals("a.mp3 is not an audio file Lantern can read.", uploadProblem("a.mp3", 415, "Not audio"))
        assertTrue(uploadProblem("a.mp3", 503).contains("ffmpeg"))
        assertEquals("a.mp3: Draft is full", uploadProblem("a.mp3", 400, "Draft is full"))
        assertEquals("a.mp3: the upload failed. Try again.", uploadProblem("a.mp3", 500))
    }

    @Test fun uploadPercentNeedsASize() {
        assertEquals(0, uploadPercent(500, null))
        assertEquals(0, uploadPercent(500, 0))
        assertEquals(50, uploadPercent(500, 1000))
        assertEquals(100, uploadPercent(5000, 1000))
    }

    // ---- Jobs ----

    private fun job(
        kind: String = "import", status: String = "running", total: Int = 4, done: Int = 1, created: Int = 0, error: Int = 0,
        results: List<JobResult> = emptyList(), createdAt: Double = 0.0, finishedAt: Double? = null, id: String = "j",
    ) = ImportJob(id, "", status, total, done, JobCounts(created, 0, error), results, emptyList(), null, emptyList(), kind, createdAt, null, finishedAt)

    private fun line(status: String, slug: String? = null, message: String? = null) = JobResult("d", "My card", status, slug, null, message)

    @Test fun createJobTextWhileRunning() {
        assertEquals("Converting audio, 2 of 4 tracks", jobStatusText(job("create", total = 5, done = 2)))
        assertEquals("Getting ready", jobStatusText(job("create", total = 1, done = 0)))
        assertEquals("Card from audio", jobTitle(job("create")))
        assertEquals("Create", jobKindLabel(job("create")))
    }

    @Test fun createJobTextWhenFinished() {
        val ok = job("create", "done", created = 1, results = listOf(line("created", "my-card")))
        assertEquals("Card ready", jobStatusText(ok))
        assertEquals("Card from audio: My card", jobTitle(ok))
        assertEquals("my-card", openableSlug(ok))
        val bad = job("create", "done", error = 1, results = listOf(line("error", message = "Disk full")))
        assertEquals("Not made: Disk full", jobStatusText(bad))
        assertTrue(jobFailed(bad))
        assertEquals("Disk full", jobProblem(bad))
        // A create job's end line does not repeat the problem.
        assertEquals("Not made: Disk full", jobEndLine(bad))
        assertEquals("Stopped. Your audio is kept, so you can try again.", jobStatusText(job("create", "cancelled")))
        assertEquals("Stopped early when the server restarted.", jobStatusText(job("create", "interrupted")))
    }

    @Test fun importJobText() {
        assertEquals("1 of 4 books done", jobStatusText(job(total = 4, done = 1)))
        assertEquals("Import from Audiobookshelf", jobTitle(job()))
        assertEquals("2 cards made, 1 failed", jobStatusText(job(status = "done", created = 2, error = 1)))
        assertEquals("Stopped. 1 card made.", jobStatusText(job(status = "cancelled", created = 1)))
        assertEquals("Stopped early. 0 cards made.", jobStatusText(job(status = "interrupted")))
        assertEquals("Import", jobKindLabel(job()))
        val bad = job(status = "done", created = 0, error = 1, results = listOf(line("error", message = "No audio")))
        assertEquals("0 cards made, 1 failed No audio", jobEndLine(bad))
    }

    @Test fun sourceJobText() {
        assertEquals("Downloading audio, 1 of 2 files", jobStatusText(job("source", total = 3, done = 1)))
        assertEquals("Audio ready to review", jobStatusText(job("source", "done", results = listOf(line("created")))))
        assertEquals("Free source", jobKindLabel(job("source")))
    }

    @Test fun openableOnlyForExactlyOneCard() {
        assertEquals("", openableSlug(job(results = listOf(line("created", "a"), line("created", "b")))))
        assertEquals("", openableSlug(job(results = listOf(line("exists", "a")))))
        assertEquals("a", openableSlug(job(results = listOf(line("created", "a"), line("error")))))
    }

    @Test fun stripListsRunningThenFailedAndLeavesSuccessesOut() {
        val ok = job(id = "ok", status = "done", created = 1, createdAt = 5.0, finishedAt = 6.0)
        val badOld = job(id = "old", status = "done", error = 1, createdAt = 1.0, finishedAt = 2.0)
        val badNew = job(id = "new", status = "interrupted", createdAt = 60.0, finishedAt = 70.0)
        val running = job(id = "run", createdAt = 50.0)
        assertEquals(listOf("run", "new", "old"), stripJobs(listOf(ok, badOld, running, badNew)).map { it.id })
    }

    @Test fun stripKeepsAFinishedSourceWaitingForReview() {
        val waiting = job("source", "done", id = "s", results = listOf(JobResult("d", "T", "created", null, null, null, draftId = "d1")))
        assertTrue(needsAttention(waiting))
        assertEquals(listOf("s"), stripJobs(listOf(waiting)).map { it.id })
        assertTrue(stripJobs(listOf(waiting), setOf("s")).isEmpty())
    }

    @Test fun stripDropsDismissedFailuresButNeverARunningJob() {
        val bad = job(id = "bad", status = "interrupted")
        val run = job(id = "run")
        assertEquals(listOf("run"), stripJobs(listOf(bad, run), setOf("bad", "run")).map { it.id })
    }

    @Test fun aStoppedOrFinishedCardIsNotListed() {
        assertFalse(needsAttention(job("create", "done", created = 1, results = listOf(line("created", "a")))))
        assertFalse(needsAttention(job("create", "cancelled")))
    }

    @Test fun resultsAreAskedForOnlyForFailuresAndFinishedSources() {
        assertFalse(mayNeedAttention(job("create", "done", created = 1)))
        assertTrue(mayNeedAttention(job("source", "done")))
        assertFalse(mayNeedAttention(job("source", "running")))
        assertTrue(mayNeedAttention(job("import", "done", error = 1)))
    }

    @Test fun onlyAnImportIsPickedUpByTheImportPage() {
        assertEquals(null, runningJobId(listOf(job("create", "running", id = "c"))))
        assertEquals("i", runningJobId(listOf(job("create", "running", id = "c"), job("import", "running", id = "i"))))
    }

    // ---- Start screen and the import list ----

    @Test fun newCardRowsAreInOrder() {
        assertEquals(listOf("Files", "Free stories", "Podcasts", "Audiobookshelf"), newCardRows(serverAdmin = true).map { it.title })
    }

    @Test fun importBarAndEmptyWording() {
        assertEquals("0 selected", selectedText(0))
        assertEquals("Review and import", reviewButtonText(0))
        assertEquals("Review and import (1 book)", reviewButtonText(1))
        assertEquals("Review and import (3 books)", reviewButtonText(3))
        assertEquals("No books match your search.", booksEmptyMessage("x", ABS_SHOW_ALL))
        assertEquals("Every book here is already a card.", booksEmptyMessage("", ABS_SHOW_NEW))
        assertEquals("No books here yet.", booksEmptyMessage("", ABS_SHOW_ALL))
    }

    @Test fun bookPagesAreTwentyFour() {
        assertEquals(24, ABS_PAGE_SIZE)
        val books = (1..50).toList()
        assertEquals(24, pageOf(books, 1, ABS_PAGE_SIZE).items.size)
        assertEquals(3, pageOf(books, 1, ABS_PAGE_SIZE).pages)
        assertEquals(2, pageOf(books, 3, ABS_PAGE_SIZE).items.size)
    }

    @Test fun originalCardJobWords() {
        assertEquals("Book from a card", jobTitle(job("original")))
        assertEquals("From a card", jobKindLabel(job("original")))
        assertEquals("Getting ready", jobStatusText(job("original", total = 1, done = 0)))
        assertEquals("Downloading audio, 1 of 3 tracks", jobStatusText(job("original")))
        assertEquals("Stopped. Nothing was kept.", jobStatusText(job("original", status = "cancelled")))
        assertEquals("Stopped early when the server restarted. Hold the card to your phone again.", jobStatusText(job("original", status = "interrupted")))
        val done = job("original", status = "done", created = 1, results = listOf(line("created", slug = "s")))
        assertEquals("Book ready", jobStatusText(done))
        assertEquals("Book from a card: My card", jobTitle(done))
        assertFalse(needsAttention(done))
        val bad = job("original", status = "done", error = 1, results = listOf(line("error", message = "No audio")))
        assertEquals("Not added: No audio", jobEndLine(bad))
        assertTrue(needsAttention(bad))
    }

    @Test fun thePictureIsNamedAfterWhereItCameFrom() {
        assertEquals("Picture from YouTube", pictureName(DraftCover(true, "upload", "youtube")))
        assertEquals("Picture from the podcast", pictureName(DraftCover(true, "upload", "podcast")))
        assertEquals("Your picture", pictureName(DraftCover(true, "upload")))
        assertEquals("Your picture", pictureName(DraftCover(true, "upload", "something new")))
    }

    @Test fun duplicateJobsSayHowFarTheCopyIs() {
        assertEquals("Copying audio, 3 of 12 files", jobStatusText(job(kind = "duplicate", total = 13, done = 3)))
        assertEquals("Copying audio, 3 of 12…", copyProgressText(job(kind = "duplicate", total = 13, done = 3)))
        assertEquals("Copying audio…", copyProgressText(null))
        assertEquals("Copy of a card", jobTitle(job(kind = "duplicate")))
        assertEquals("Copy", jobKindLabel(job(kind = "duplicate")))
        val made = JobResult("s", "Bears", "created", null, null, null, draftId = "d")
        val ready = job(kind = "duplicate", status = "done", created = 1, results = listOf(made))
        assertEquals("Copy ready", jobEndLine(ready))
        assertTrue(mayNeedAttention(ready))
        assertTrue(needsAttention(ready))
        val failed = job(kind = "duplicate", status = "done", error = 1, results = listOf(JobResult("s", "Bears", "error", null, null, "Too big.")))
        assertEquals("Not copied: Too big.", jobEndLine(failed))
    }

    @Test fun picturesFromACopiedCardAreNamedSo() {
        assertEquals("Picture from the original card", pictureName(DraftCover(true, "upload", "card")))
        assertEquals("ai", CoverChoice.AI.wire)
    }
}
