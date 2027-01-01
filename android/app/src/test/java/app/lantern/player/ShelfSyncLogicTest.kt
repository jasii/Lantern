package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShelfSyncLogicTest {
    private val gb = 1024L * 1024L * 1024L

    private fun card(slug: String, progress: LanternProgress? = null, upNext: Boolean = false, onShelf: Boolean = true, tracks: Int = 1, size: Long = 1, minutes: Double = 0.0) =
        LanternCard(
            slug = slug, archiveName = "$slug.7z", archiveSize = size, title = slug, author = "", cardId = "",
            category = "stories", languages = "en", description = "", coverUrl = null,
            tracks = List(tracks) { LanternTrack(it + 1, "t", 100.0, null, "http://s/$slug/$it") },
            progress = progress, inUpNext = upNext, onShelf = onShelf, totalDurationSec = minutes * 60,
        )

    private fun started(at: Double) = LanternProgress(1, 40.0, 100.0, false, at)

    private fun input(
        wanted: List<ShelfWant> = emptyList(),
        auto: Map<String, Long> = emptyMap(),
        handHere: Set<String> = emptySet(),
        handAny: Set<String> = emptySet(),
        dismissed: Set<String> = emptySet(),
        playing: String? = null,
        unsynced: Set<String> = emptySet(),
        limit: Long = 5 * gb,
        free: Long = 100 * gb,
        trusted: Boolean = true,
    ) = ShelfSyncInput(wanted, auto, handHere, handAny, dismissed, playing, unsynced, limit, free, SHELF_RESERVE_BYTES, trusted)

    private fun want(slug: String, gbs: Double) = ShelfWant(slug, (gbs * gb).toLong())

    // ---- What is wanted ----

    @Test
    fun adultGetsContinueListeningThenUpNext() {
        val cards = listOf(
            card("a", upNext = true), card("b", progress = started(10.0)), card("c", progress = started(20.0)),
            card("d", progress = started(5.0), upNext = true), card("e"),
        )
        // Continue listening, last listened first, then Up Next A to Z without repeats. "e" (neither) is never kept.
        assertEquals(listOf("c", "b", "d", "a"), shelfCandidates(ChildView.Open, cards).map { it.slug })
    }

    @Test
    fun curatedChildGetsShelfInTheParentsOrderOnly() {
        val cards = listOf(card("z"), card("m", onShelf = false), card("a"), card("empty", tracks = 0))
        assertEquals(listOf("z", "a"), shelfCandidates(ChildView.Shelf, cards).map { it.slug })
    }

    @Test
    fun storyLockedChildGetsThatBookOnly() {
        val cards = listOf(card("a"), card("b"))
        assertEquals(listOf("b"), shelfCandidates(ChildView.Story("b"), cards).map { it.slug })
        assertTrue(shelfCandidates(ChildView.Story(null), cards).isEmpty())
    }

    @Test
    fun wholeLibraryIsNeverWanted() {
        val cards = List(30) { card("c$it") }
        assertTrue(shelfCandidates(ChildView.Open, cards).isEmpty())
    }

    @Test
    fun bookSizeUsesTheBestKnownSource() {
        val c = card("a", size = 300, minutes = 10.0)
        assertEquals(900L, estimateBookBytes(900L, c))
        assertEquals(300L, estimateBookBytes(null, c))
        assertEquals(300L, estimateBookBytes(0L, c))
        assertEquals((600.0 * 16_000).toLong(), estimateBookBytes(null, card("a", size = 0, minutes = 10.0)))
        assertEquals(SHELF_UNKNOWN_BOOK_BYTES, estimateBookBytes(null, card("a", size = 0)))
    }

    // ---- Adding ----

    @Test
    fun addsInOrderUntilTheLimit() {
        val plan = planShelfSync(input(wanted = listOf(want("a", 2.0), want("b", 2.0), want("c", 2.0)), limit = 5 * gb))
        assertEquals(listOf("a", "b"), plan.add)
        assertEquals(listOf("c"), plan.didntFit)
        assertTrue(plan.remove.isEmpty())
    }

    @Test
    fun aLaterSmallerBookMayStillFit() {
        val plan = planShelfSync(input(wanted = listOf(want("a", 2.0), want("big", 4.0), want("small", 1.0)), limit = 5 * gb))
        assertEquals(listOf("a", "small"), plan.add)
        assertEquals(listOf("big"), plan.didntFit)
    }

    @Test
    fun theLimitCountsOnlyAutoSavedBooks() {
        // 4 GB of hand-saved books and a 2 GB limit: the auto-save still has all of its 2 GB.
        val plan = planShelfSync(input(wanted = listOf(want("a", 1.0), want("mine", 3.0)), handHere = setOf("mine"), handAny = setOf("mine"), limit = 2 * gb))
        assertEquals(listOf("a"), plan.add)
        assertTrue(plan.didntFit.isEmpty())
    }

    @Test
    fun handSavedBookIsNotSavedAgainNorRemoved() {
        val plan = planShelfSync(input(wanted = listOf(want("mine", 1.0)), handHere = setOf("mine"), handAny = setOf("mine")))
        assertTrue(plan.add.isEmpty() && plan.remove.isEmpty())
    }

    @Test
    fun keepsOneGbFreeOnThePhone() {
        // 3 GB free, 1 GB reserve: 2 GB of room for new books.
        val plan = planShelfSync(input(wanted = listOf(want("a", 1.5), want("b", 1.0), want("c", 0.5)), free = 3 * gb))
        assertEquals(listOf("a", "c"), plan.add)
        assertEquals(listOf("b"), plan.didntFit)
    }

    @Test
    fun fullPhoneAddsNothing() {
        val plan = planShelfSync(input(wanted = listOf(want("a", 0.1)), free = SHELF_RESERVE_BYTES))
        assertTrue(plan.add.isEmpty())
        assertEquals(listOf("a"), plan.didntFit)
    }

    @Test
    fun booksAlreadyOnThePhoneNeedNoFreeSpace() {
        val plan = planShelfSync(input(wanted = listOf(want("a", 1.0)), auto = mapOf("a" to gb), free = 0L))
        assertTrue(plan.add.isEmpty() && plan.remove.isEmpty() && plan.didntFit.isEmpty())
    }

    // ---- Removing ----

    @Test
    fun removesAutoSavedBooksNoLongerWanted() {
        val plan = planShelfSync(input(wanted = listOf(want("a", 1.0)), auto = mapOf("a" to gb, "old" to gb)))
        assertEquals(listOf("old"), plan.remove)
    }

    @Test
    fun handSavedBookIsNeverRemovedEvenByAnotherPerson() {
        // Auto-saved for this person, but somebody else on the phone saved it by hand.
        val plan = planShelfSync(input(auto = mapOf("shared" to gb, "old" to gb), handAny = setOf("shared")))
        assertEquals(listOf("old"), plan.remove)
    }

    @Test
    fun playingBookIsKept() {
        val plan = planShelfSync(input(auto = mapOf("now" to gb, "old" to gb), playing = "now"))
        assertEquals(listOf("old"), plan.remove)
    }

    @Test
    fun bookWithUnsyncedListeningIsKept() {
        val plan = planShelfSync(input(auto = mapOf("owed" to gb), unsynced = setOf("owed")))
        assertTrue(plan.remove.isEmpty())
    }

    @Test
    fun keptBooksCountAgainstTheLimitFirst() {
        // The playing book is no longer wanted but stays; its 3 GB leaves 2 GB of a 5 GB limit.
        val plan = planShelfSync(input(wanted = listOf(want("a", 1.5), want("b", 1.5)), auto = mapOf("now" to 3 * gb), playing = "now"))
        assertEquals(listOf("a"), plan.add)
        assertEquals(listOf("b"), plan.didntFit)
    }

    @Test
    fun lowerLimitRemovesBooksThatNoLongerFit() {
        val plan = planShelfSync(input(wanted = listOf(want("a", 1.5), want("b", 1.5)), auto = mapOf("a" to (1.5 * gb).toLong(), "b" to (1.5 * gb).toLong()), limit = 2 * gb))
        assertEquals(listOf("b"), plan.remove)
        assertTrue(plan.add.isEmpty())
    }

    // ---- Failed reads ----

    @Test
    fun untrustedReadChangesNothing() {
        val plan = planShelfSync(input(wanted = listOf(want("a", 1.0)), auto = mapOf("old" to gb), dismissed = setOf("x"), trusted = false))
        assertTrue(plan.add.isEmpty() && plan.remove.isEmpty() && plan.undismiss.isEmpty() && plan.didntFit.isEmpty())
    }

    @Test
    fun readTrustRules() {
        assertFalse(shelfReadTrusted(readOk = false, view = ChildView.Open, libraryCount = 5, visibleCount = 5))
        assertFalse(shelfReadTrusted(true, ChildView.Open, libraryCount = 0, visibleCount = 0))
        assertFalse(shelfReadTrusted(true, ChildView.Shelf, libraryCount = 5, visibleCount = 0))
        assertFalse(shelfReadTrusted(true, ChildView.Story("a"), libraryCount = 5, visibleCount = 0))
        // Nothing to continue or queue is a real answer for the usual app.
        assertTrue(shelfReadTrusted(true, ChildView.Open, libraryCount = 5, visibleCount = 0))
        assertTrue(shelfReadTrusted(true, ChildView.Shelf, libraryCount = 5, visibleCount = 2))
    }

    // ---- Removed by hand ----

    @Test
    fun bookRemovedByHandStaysAwayWhileWanted() {
        val plan = planShelfSync(input(wanted = listOf(want("a", 1.0), want("b", 1.0)), dismissed = setOf("a")))
        assertEquals(listOf("b"), plan.add)
        assertTrue(plan.undismiss.isEmpty())
    }

    @Test
    fun bookRemovedByHandComesBackOnlyAfterItLeavesTheShelf() {
        val plan = planShelfSync(input(wanted = listOf(want("b", 1.0)), dismissed = setOf("a")))
        assertEquals(setOf("a"), plan.undismiss)
    }

    // ---- Switching off ----

    @Test
    fun turnOffAndRemoveKeepsWhatMustStay() {
        val plan = planTurnOff(setOf("a", "now", "owed", "shared", "b"), handSavedByAnyone = setOf("shared"), playing = "now", unsynced = setOf("owed"), removeThem = true)
        assertEquals(listOf("a", "b"), plan.remove)
        assertEquals(listOf("now", "owed", "shared"), plan.makeHandSaved)
    }

    @Test
    fun turnOffAndKeepRemovesNothing() {
        val plan = planTurnOff(setOf("a", "b"), emptySet(), null, emptySet(), removeThem = false)
        assertTrue(plan.remove.isEmpty())
        assertEquals(listOf("a", "b"), plan.makeHandSaved)
    }

    // ---- Who and when ----

    @Test
    fun runStopsWhenThePersonChanges() {
        assertTrue(sameShelfPerson("u1", "u1", "u1"))
        assertFalse(sameShelfPerson("u1", "u2", "u1"))
        assertFalse(sameShelfPerson("u1", "u1", "u2"))
        assertFalse(sameShelfPerson("u1", "u1", null))
        assertFalse(sameShelfPerson(null, null, null))
    }

    @Test
    fun childNeedsTheServerToAllowDownloads() {
        assertTrue(shelfSyncActive(true, adult = true, mode = "all"))
        assertTrue(shelfSyncActive(true, adult = false, mode = "shelf"))
        assertFalse(shelfSyncActive(true, adult = false, mode = "off"))
        assertFalse(shelfSyncActive(false, adult = true, mode = "all"))
    }

    @Test
    fun stateIsHiddenOnTheSharedDevicePickerUntilSomebodyIsChosen() {
        assertFalse(shelfStatusMayShow(homeDevice = true, personChosen = false))
        assertTrue(shelfStatusMayShow(homeDevice = true, personChosen = true))
        assertTrue(shelfStatusMayShow(homeDevice = false, personChosen = false))
    }

    @Test
    fun limitChoices() {
        assertEquals(listOf(2, 5, 10, 20), SHELF_LIMIT_CHOICES_GB)
        assertEquals(5, shelfLimitOrDefault(7))
        assertEquals(10, shelfLimitOrDefault(10))
        assertEquals("10 GB", shelfLimitLabel(10))
        assertEquals(2 * gb, shelfLimitBytes(2))
    }

    // ---- The state line ----

    @Test
    fun stateLines() {
        assertEquals("12 books, 3.1 GB", shelfStatusLine(12, (3.1 * gb).toLong(), 0, waiting = false, wifiOnly = true, unfinished = 0))
        assertEquals("1 book, 500 MB", shelfStatusLine(1, 500L * 1024 * 1024, 0, false, true, 0))
        assertEquals("Waiting for Wi-Fi", shelfStatusLine(3, gb, 0, waiting = true, wifiOnly = true, unfinished = 2))
        assertEquals("Waiting for a connection", shelfStatusLine(3, gb, 0, waiting = true, wifiOnly = false, unfinished = 2))
        assertEquals("Full: 3 books didn't fit", shelfStatusLine(3, gb, 3, false, true, 0))
        assertEquals("Full: 1 book didn't fit", shelfStatusLine(3, gb, 1, false, true, 0))
        assertEquals("Nothing to keep yet", shelfStatusLine(0, 0, 0, false, true, 0))
        // Everything done: waiting does not apply.
        assertEquals("2 books, 1.0 GB", shelfStatusLine(2, gb, 0, waiting = true, wifiOnly = true, unfinished = 0))
    }

    // ---- A child whose books are filtered by age ----

    @Test
    fun ageFilteredChildWithAnEmptyLibraryReadRemovesNothing() {
        val trusted = shelfReadTrusted(true, ChildView.Open, libraryCount = 0, visibleCount = 0)
        assertFalse(trusted)
        val plan = planShelfSync(input(auto = mapOf("outgrown" to 1L), trusted = trusted))
        assertTrue(plan.remove.isEmpty())
    }

    @Test
    fun outgrownBookStaysWhileStartedOrQueued() {
        // The server still lists an outgrown book that is under way or saved here, so it stays wanted like any other.
        val cards = listOf(card("started", progress = started(1.0)), card("queued", upNext = true))
        val wanted = shelfCandidates(ChildView.Open, cards).map { ShelfWant(it.slug, 1L) }
        val plan = planShelfSync(input(wanted = wanted, auto = mapOf("started" to 1L, "queued" to 1L)))
        assertTrue(plan.remove.isEmpty())
    }
}
