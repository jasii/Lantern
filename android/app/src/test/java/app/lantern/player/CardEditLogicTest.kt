package app.lantern.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardEditLogicTest {
    private fun track(num: Int, title: String, original: String? = null, icon: String? = null) =
        LanternTrack(num, title, 60.0, icon, "http://x/$num.m4a", originalTitle = original)

    private fun card(vararg tracks: LanternTrack) = LanternCard(
        slug = "c", archiveName = "c.7z", archiveSize = 1, title = "Bear Tales", author = "A. Writer", cardId = "1",
        category = "stories", languages = "English", description = "Cosy", coverUrl = null, tracks = tracks.toList(),
        age = "4-7", source = "audiobookshelf",
    )

    @Test fun draftStartsFromCard() {
        val d = draftOf(card())
        assertEquals(CardDraft("Bear Tales", "A. Writer", "stories", "4-7", "English", "Cosy"), d)
    }

    @Test fun editBodyHasOnlyChangedTrimmedFields() {
        val before = draftOf(card())
        assertTrue(editBody(before, before).isEmpty())
        assertTrue(editBody(before, before.copy(title = "  Bear Tales  ")).isEmpty())
        assertEquals(mapOf("author" to "New", "age" to ""), editBody(before, before.copy(author = " New ", age = "")))
        assertEquals(mapOf("language" to "Spanish"), editBody(before, before.copy(language = "Spanish")))
    }

    @Test fun titleCannotBeEmpty() {
        assertEquals("The title can't be empty.", draftProblem(CardDraft(title = "  ")))
        assertEquals("", draftProblem(CardDraft(title = "x")))
    }

    @Test fun trackDraftHoldsTheShownTitles() {
        val c = card(track(1, "Plain"), track(2, "Mine", original = "Chapter 2"))
        assertEquals(mapOf(1 to "Plain", 2 to "Mine"), trackDraftOf(c))
    }

    @Test fun trackTitleChanges() {
        val c = card(track(1, "Plain"), track(2, "Mine", original = "Chapter 2"), track(3, "Three"))
        assertTrue(trackTitleChanges(c, trackDraftOf(c)).isEmpty())
        // Rename a plain track, change a renamed one, leave the third alone.
        assertEquals(mapOf("1" to "One", "2" to "Better"), trackTitleChanges(c, mapOf(1 to " One ", 2 to "Better", 3 to "Three")))
        // Emptying a field resets a renamed track and leaves a plain one be.
        assertEquals(mapOf("2" to ""), trackTitleChanges(c, mapOf(1 to "", 2 to "  ", 3 to "")))
        // Typing the original name back is a reset too.
        assertEquals(mapOf("2" to ""), trackTitleChanges(c, mapOf(2 to " Chapter 2 ")))
        // Spaces around the shown title change nothing.
        assertTrue(trackTitleChanges(c, mapOf(1 to "Plain ", 2 to " Mine")).isEmpty())
    }

    @Test fun titleResetOnlyWhenItDiffersFromTheOriginal() {
        assertFalse(canResetTitle(track(1, "Plain"), "Plain"))
        assertTrue(canResetTitle(track(1, "Plain"), "Other"))
        assertTrue(canResetTitle(track(1, "Plain"), ""))
        assertTrue(canResetTitle(track(2, "Mine", original = "Chapter 2"), "Mine"))
        assertFalse(canResetTitle(track(2, "Mine", original = "Chapter 2"), "Chapter 2"))
    }

    @Test fun iconRemovalDependsOnTheCardSource() {
        val abs = card()
        val other = card().copy(source = "")
        val number = track(1, "One").copy(iconDefault = true)
        val own = track(1, "One")
        val chosen = track(1, "One").copy(iconChosen = true)
        assertFalse(canRemoveIcon(abs, number))
        assertTrue(canRemoveIcon(abs, own))
        assertFalse(canRemoveIcon(other, own))
        assertTrue(canRemoveIcon(other, chosen))
    }

    @Test fun mergeOptionsIsCaseInsensitiveAndKeepsFirstSpelling() {
        assertEquals(listOf("English", "Dutch", "French"), mergeOptions(listOf(" English ", "", "Dutch"), listOf("english", "French")))
    }

    @Test fun suggestions() {
        val options = listOf("Stories", "Music", "History", "Sleep stories")
        assertEquals(options, suggestionsFor(options, ""))
        assertEquals(listOf("Stories", "History", "Sleep stories"), suggestionsFor(options, "sto"))
        assertEquals(listOf("Music"), suggestionsFor(options, "MUS"))
        // The exact match needs no suggestion.
        assertTrue(suggestionsFor(options, "music").isEmpty())
        assertEquals(2, suggestionsFor(options, "", limit = 2).size)
    }

    @Test fun pictureChecks() {
        assertEquals("", artProblem("image/png", 1000))
        assertEquals("", artProblem("image/webp", null))
        assertEquals("Choose a PNG, JPEG or WebP picture.", artProblem("image/gif", 10))
        assertEquals("Choose a PNG, JPEG or WebP picture.", artProblem(null, 10))
        assertEquals("That picture is over 10 MB.", artProblem("image/jpeg", MAX_ART_BYTES + 1))
        assertEquals("", artProblem("image/jpeg", MAX_ART_BYTES))
        assertEquals("Choose a PNG picture.", iconProblem("image/jpeg", 10))
        assertEquals("", iconProblem("image/png", 10))
    }

    @Test fun iconSearchPath() {
        assertEquals("/api/admin/icons?q=red+fox&page=2&page_size=60", iconsPath(" red fox ", 2))
    }

    @Test fun iconPagesDoNotRepeat() {
        fun icon(id: String) = LibraryIcon(id, "u/$id", listOf("", "t$id"), 1)
        val first = addPage(IconResults(), 1, IconPage(listOf(icon("a"), icon("b")), 3))
        assertTrue(hasMore(first))
        val second = addPage(first, 2, IconPage(listOf(icon("b"), icon("c")), 3))
        assertEquals(listOf("a", "b", "c"), second.items.map { it.id })
        assertFalse(hasMore(second))
        // A new search starts over.
        assertEquals(1, addPage(second, 1, IconPage(listOf(icon("z")), 1)).items.size)
        assertEquals("ta", iconLabel(icon("a")))
        assertEquals("Icon", iconLabel(LibraryIcon("x", "", emptyList(), 0)))
    }

    @Test fun exportWording() {
        assertEquals("Waiting to start…", jobMessage(ExportJob("1", "queued")))
        assertEquals("Working…", jobMessage(ExportJob("1", "running")))
        assertEquals("Packing", jobMessage(ExportJob("1", "running", step = "Packing")))
        assertEquals("The export failed. Try again.", jobMessage(ExportJob("1", "error")))
        assertEquals("No disk", jobMessage(ExportJob("1", "error", error = "No disk")))
        assertEquals("The export was canceled.", jobMessage(ExportJob("1", "cancelled")))
        assertEquals("Your card file is ready.", jobMessage(ExportJob("1", "done")))
    }

    @Test fun exportProgressAndFiles() {
        assertEquals(0, percent(-1.0))
        assertEquals(0, percent(Double.NaN))
        assertEquals(46, percent(0.456))
        assertEquals(100, percent(7.0))
        assertTrue(isFinished("done") && isFinished("error") && isFinished("cancelled"))
        assertFalse(isFinished("running") || isFinished("queued"))
        assertEquals("book.7z · 1.50 MB", fileLabel(ExportJob("1", "done", fileName = "book.7z", size = 1572864)))
        assertEquals("book.7z", fileLabel(ExportJob("1", "done", fileName = "book.7z")))
        assertEquals("512 B", exportSizeText(512))
        assertEquals("2.0 KB", exportSizeText(2048))
    }

    @Test fun exportResume() {
        assertEquals("fresh", resumeState(null))
        assertEquals("watch", resumeState(ExportJob("1", "running")))
        assertEquals("show", resumeState(ExportJob("1", "done")))
        assertEquals("fresh", resumeState(ExportJob("1", "error")))
        assertTrue(isAlreadyRunning("This card is already being exported"))
        assertFalse(isAlreadyRunning("Card not found"))
        assertFalse(isAlreadyRunning(null))
    }

    @Test fun editAppliedToCard() {
        val c = card(track(1, "Plain", icon = "old"), track(2, "Two"))
        val edit = EditedCard(
            "New title", "Auth", "music", "", "Spanish", "Desc", "http://x/cover.jpg",
            listOf(track(1, "Plain", icon = "new"), track(2, "Dos", original = "Two")),
            thumbUrl = "http://x/thumb.webp",
        )
        val out = c.withEdit(edit)
        assertEquals("New title", out.title)
        assertEquals("http://x/cover.jpg", out.coverUrl)
        assertEquals("http://x/thumb.webp", out.thumbUrl)
        assertEquals("http://x/thumb.webp", out.displayCoverUrl())
        assertEquals("New title.jpg", out.coverFileName())
        assertEquals("", out.age)
        assertEquals("new", out.tracks[0].iconUrl)
        assertEquals("Dos", out.tracks[1].title)
        assertEquals("Two", out.tracks[1].originalTitle)
        // The audio addresses stay: the edit's answer is not the source for them.
        assertEquals("http://x/2.m4a", out.tracks[1].audioUrl)
    }

    @Test fun displayCoverFallsBackToFullCover() {
        val c = card(track(1, "One")).copy(coverUrl = "http://x/full.jpg", thumbUrl = null)
        assertEquals("http://x/full.jpg", c.displayCoverUrl())
        assertEquals("Title_2_ Part_1.jpg", c.copy(title = "Title/2: Part*1").coverFileName())
        assertEquals("slug.jpg", c.copy(title = "   ", slug = "slug").coverFileName())
    }

    @Test fun onlyOurOwnCardsCanBeRearranged() {
        val two = card(track(1, "One"), track(2, "Two"))
        assertTrue(canRearrange(two))
        assertTrue(canRearrange(two.copy(source = "", cardId = "lnt123")))
        val original = two.copy(source = "")
        assertFalse(canRearrange(original))
        assertTrue(needsCopyToRearrange(original))
        assertFalse(canRearrange(card(track(1, "One"))))
        assertFalse(needsCopyToRearrange(card(track(1, "One")).copy(source = "")))
    }

    @Test fun aSavedOrderReplacesTheTracksAndMovesThePlace() {
        val before = card(track(1, "One"), track(2, "Two")).copy(progress = LanternProgress(1, 5.0, 60.0, false, 0.0))
        val edit = EditedCard("Bear Tales", "", "", "", "", "", null, listOf(track(1, "Two"), track(2, "One")), tracksChangedAt = 9.0)
        val after = before.withOrder(edit, listOf(2, 1))
        assertEquals(listOf("Two", "One"), after.tracks.map { it.title })
        assertEquals(2, after.progress?.trackNum)
        assertEquals(9.0, after.tracksChangedAt!!, 0.0)
    }

    @Test fun theTrackPlayingIsFoundAgainByLengthAndTitle() {
        fun t(num: Int, title: String, length: Double, start: Double? = null) =
            LanternTrack(num, title, length, null, "", startSec = start, endSec = start?.plus(length))
        val old = listOf(t(1, "Intro", 10.0), t(2, "Bear", 60.0), t(3, "Fox", 60.0))
        val new = listOf(t(1, "Fox", 60.0), t(2, "Intro", 10.0), t(3, "Bear", 60.0))
        assertEquals(2, sameTrack(old, 1, new))
        assertEquals(1, sameTrack(old, 0, new))
        // A renamed track is still found by its length.
        assertEquals(0, sameTrack(old, 0, listOf(t(1, "Hello", 10.0))))
        assertNull(sameTrack(old, 0, listOf(t(1, "Intro", 99.0))))
        // Chapters of one file are told apart by where they are in it.
        val chapters = listOf(t(1, "a", 30.0, 0.0), t(2, "a", 30.0, 30.0))
        assertEquals(0, sameTrack(chapters, 1, listOf(t(1, "a", 30.0, 30.0), t(2, "a", 30.0, 0.0))))
    }

    @Test fun anEditOrResetChangesWhetherTheDownloadAsks() {
        fun edit(hasEdits: Boolean) = EditedCard("Bear Tales", "", "", "", "", "", null, emptyList(), hasEdits = hasEdits)
        assertFalse(card().hasEdits)
        val edited = card().withEdit(edit(true))
        assertTrue(edited.hasEdits)
        assertFalse(edited.withEdit(edit(false)).hasEdits)
        assertTrue(card().withOrder(edit(true), emptyList()).hasEdits)
    }

    @Test fun theEditedCopyIsOfferedFirst() {
        assertEquals(listOf("edited", "original"), DOWNLOAD_CHOICES.map { it.mode })
    }

    @Test fun copyWording() {
        assertEquals("Waiting to start…", copyMessage(ExportJob("1", "queued")))
        assertEquals("Making your copy…", copyMessage(ExportJob("1", "running")))
        assertEquals("Packing", copyMessage(ExportJob("1", "running", step = "Packing")))
        assertEquals("Couldn't make your copy. Try again.", copyMessage(ExportJob("1", "error")))
        assertEquals("No disk", copyMessage(ExportJob("1", "error", error = "No disk")))
        assertEquals("The copy was canceled.", copyMessage(ExportJob("1", "cancelled")))
        assertEquals("Your copy is ready.", copyMessage(ExportJob("1", "done")))
    }

    @Test fun droppingBeforeTheStartAnswersStillCancels() = runBlocking {
        val answer = CompletableDeferred<Result<String>>()
        val cancelled = CompletableDeferred<String>()
        val run = EditedCopyRun(CoroutineScope(SupervisorJob() + Dispatchers.Default), { answer.await() }, { cancelled.complete(it) })
        run.drop()
        assertFalse(cancelled.isCompleted)
        answer.complete(Result.success("j1"))
        assertEquals("j1", withTimeout(5000) { cancelled.await() })
    }

    @Test fun aRefusedStartHasNothingToCancel() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var cancels = 0
        val run = EditedCopyRun(scope, { Result.failure(IllegalStateException("No")) }, { cancels++ })
        run.drop()
        assertTrue(run.id().isFailure)
        assertEquals(0, cancels)
    }
}
