package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavedLibraryLogicTest {
    @get:Rule val folder = TemporaryFolder()

    private fun card(slug: String, author: String = "") = LanternCard(
        slug = slug, archiveName = "", archiveSize = 0L, title = slug, author = author, cardId = "", version = "",
        category = "stories", languages = "en", description = "", coverUrl = null, tracks = emptyList(),
    )

    @Test fun savedCopyShowsOnlyWhenNothingElseCan() {
        assertTrue(maySavedLibraryShow(fresh = false, hasCards = false, kid = false, rulesLoaded = false, offline = false, hasNetwork = true))
        assertTrue(maySavedLibraryShow(fresh = false, hasCards = false, kid = true, rulesLoaded = true, offline = false, hasNetwork = true))
        assertFalse(maySavedLibraryShow(fresh = true, hasCards = false, kid = false, rulesLoaded = true, offline = false, hasNetwork = true))
        assertFalse(maySavedLibraryShow(fresh = false, hasCards = true, kid = false, rulesLoaded = true, offline = false, hasNetwork = true))
        assertFalse(maySavedLibraryShow(fresh = false, hasCards = false, kid = true, rulesLoaded = false, offline = false, hasNetwork = true))
        assertFalse(maySavedLibraryShow(fresh = false, hasCards = false, kid = false, rulesLoaded = true, offline = true, hasNetwork = true))
        assertFalse(maySavedLibraryShow(fresh = false, hasCards = false, kid = false, rulesLoaded = true, offline = false, hasNetwork = false))
    }

    @Test fun savedCopyIsDroppedOnlyWhenTheFirstRefreshCannotConnect() {
        assertTrue(dropSavedLibrary(firstAnswer = true, showingSaved = true, connectionFailure = true, retrying = false))
        assertFalse(dropSavedLibrary(firstAnswer = true, showingSaved = true, connectionFailure = true, retrying = true))
        assertFalse(dropSavedLibrary(firstAnswer = true, showingSaved = true, connectionFailure = false, retrying = false))
        assertFalse(dropSavedLibrary(firstAnswer = false, showingSaved = true, connectionFailure = true, retrying = false))
        assertFalse(dropSavedLibrary(firstAnswer = true, showingSaved = false, connectionFailure = true, retrying = false))
    }

    @Test fun aMissingBookWaitsForTheFreshAnswer() {
        assertFalse(mayCloseMissingBook(loaded = false, fresh = false, hasCards = false))
        assertFalse(mayCloseMissingBook(loaded = false, fresh = false, hasCards = true))
        assertFalse(mayCloseMissingBook(loaded = true, fresh = false, hasCards = true))
        assertTrue(mayCloseMissingBook(loaded = true, fresh = false, hasCards = false))
        assertTrue(mayCloseMissingBook(loaded = true, fresh = true, hasCards = true))
    }

    @Test fun resumeUsesTheFreshCard() {
        val tapped = card("a", "old")
        val newer = card("a", "new")
        assertEquals(newer, cardToResume(true, tapped, listOf(card("b"), newer)))
        assertNull(cardToResume(true, tapped, listOf(card("b"))))
        assertEquals(tapped, cardToResume(false, tapped, listOf(newer)))
    }

    @Test fun storeKeepsOneCopyPerKeyAndForgets() {
        val store = LibraryStore(folder.newFolder("library"))
        assertNull(store.load("k"))
        store.save("k", null, "{\"cards\":[]}", store.ticket())
        assertEquals(SavedAnswer(null, "{\"cards\":[]}"), store.load("k"))
        store.save("k", "W/\"ab\"", "two\nlines", store.ticket())
        assertEquals(SavedAnswer("W/\"ab\"", "two\nlines"), store.load("k"))
        // The same text under another ETag is written again.
        store.save("k", "W/\"cd\"", "two\nlines", store.ticket())
        assertEquals("W/\"cd\"", store.load("k")?.etag)
        store.forget("k")
        assertNull(store.load("k"))
        // The same body again after forgetting is written again.
        store.save("k", "W/\"cd\"", "two\nlines", store.ticket())
        assertEquals("two\nlines", store.load("k")?.body)
    }

    @Test fun aRequestFromBeforeForgettingWritesNothing() {
        val store = LibraryStore(folder.newFolder("library"))
        val ticket = store.ticket()
        store.forget("k")
        store.save("k", null, "late", ticket)
        assertNull(store.load("k"))
        store.save("k", null, "other person", store.ticket()) { false }
        assertNull(store.load("k"))
    }

    @Test fun aCorruptFileIsNoCopy() {
        val dir = folder.newFolder("library")
        java.io.File(dir, "k.json.gz").writeText("not gzip")
        assertNull(LibraryStore(dir).load("k"))
        // No ETag line at all.
        java.util.zip.GZIPOutputStream(java.io.File(dir, "old.json.gz").outputStream()).use { it.write("{}".toByteArray()) }
        assertNull(LibraryStore(dir).load("old"))
    }

    @Test fun onlyTheMatchingHeldAnswerIsAskedAbout() {
        val held = HeldLibrary("k", "W/\"ab\"", "parsed")
        assertEquals(held, heldFor(held, "k", all = false))
        assertNull(heldFor(held, "other", all = false))
        assertNull(heldFor(held, null, all = false))
        assertNull(heldFor(held, "k", all = true))
        assertNull(heldFor<String>(null, "k", all = false))
    }
}
