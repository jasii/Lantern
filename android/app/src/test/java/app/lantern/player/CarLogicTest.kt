package app.lantern.player

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarLogicTest {
    private fun card(
        slug: String,
        title: String = slug,
        author: String = "",
        progress: LanternProgress? = null,
        upNext: Boolean = false,
        collections: List<String> = emptyList(),
        tracks: Int = 2,
        onShelf: Boolean = true,
    ) = LanternCard(
        slug = slug, archiveName = "$slug.7z", archiveSize = 1, title = title, author = author, cardId = "",
        category = "stories", languages = "en", description = "", coverUrl = "http://server/cache/$slug/cover.jpg",
        tracks = List(tracks) { LanternTrack(it + 1, "t${it + 1}", 100.0, null, "http://server/api/audio/$slug/${it + 1}") },
        progress = progress, inUpNext = upNext, collections = collections, onShelf = onShelf,
    )

    private val started = LanternProgress(trackNum = 2, positionSec = 40.0, totalSec = 200.0, isFinished = false, updatedAt = 50.0)
    private val finished = LanternProgress(trackNum = 2, positionSec = 100.0, totalSec = 200.0, isFinished = true, updatedAt = 10.0)

    private val moana = card("moana", "Moana", "Disney", progress = started, collections = listOf("Disney"))
    private val bluey = card("bluey", "Bluey", "BBC", upNext = true, collections = listOf("TV"))
    private val gruffalo = card("gruffalo", "The Gruffalo", "Julia Donaldson", progress = finished, collections = listOf("TV", "Disney"))
    private val empty = card("empty", "Empty", tracks = 0)
    private val library = listOf(moana, bluey, gruffalo, empty)

    private fun ready(view: ChildView = ChildView.Open, cards: List<LanternCard> = library) = CarState.Ready(view, cards)

    private fun ids(r: CarOutcome<List<CarNode>>) = (r as CarOutcome.Ok).value.map { it.id }

    // ---- who may connect ----

    private val own = "app.lantern.player"

    @Test fun ownAppAndTrustedControllersConnect() {
        assertTrue(carCallerAllowed(CarCaller(own, trusted = false, uidHasPackage = true), own, androidAutoIsSystemApp = false))
        assertTrue(carCallerAllowed(CarCaller("com.android.systemui", trusted = true, uidHasPackage = true), own, false))
    }

    @Test fun androidAutoConnectsOnlyAsASystemApp() {
        val auto = CarCaller(ANDROID_AUTO_PACKAGE, trusted = false, uidHasPackage = true)
        assertTrue(carCallerAllowed(auto, own, androidAutoIsSystemApp = true))
        assertFalse(carCallerAllowed(auto, own, androidAutoIsSystemApp = false))
    }

    @Test fun androidAutoNameWithoutTheRightUidIsRefused() {
        assertFalse(carCallerAllowed(CarCaller(ANDROID_AUTO_PACKAGE, trusted = false, uidHasPackage = false), own, true))
    }

    @Test fun anyOtherAppIsRefused() {
        assertFalse(carCallerAllowed(CarCaller("com.evil.app", trusted = false, uidHasPackage = true), own, true))
        // A name that only looks like Android Auto.
        assertFalse(carCallerAllowed(CarCaller("com.google.android.projection.gearhead.fake", trusted = false, uidHasPackage = true), own, true))
    }

    @Test fun selfIsOnlyThisPackage() {
        assertTrue(carCallerIsSelf(own, own))
        assertFalse(carCallerIsSelf(ANDROID_AUTO_PACKAGE, own))
    }

    // ---- picker state ----

    @Test fun sharedPhoneAtThePickerHasNoAccess() {
        assertFalse(carAccessOpen(signedIn = true, homeDevice = true, personChosen = false))
        assertTrue(carAccessOpen(signedIn = true, homeDevice = true, personChosen = true))
    }

    @Test fun anOrdinaryPhoneNeedsNoChoice() {
        assertTrue(carAccessOpen(signedIn = true, homeDevice = false, personChosen = false))
        assertFalse(carAccessOpen(signedIn = false, homeDevice = false, personChosen = true))
    }

    // ---- ids ----

    @Test fun idsRoundTrip() {
        assertEquals(CarId.Root, parseCarId(CAR_ROOT_ID))
        assertEquals(CarId.Recent, parseCarId(CAR_RECENT_ID))
        CarTab.entries.forEach { assertEquals(CarId.Tab(it), parseCarId(it.id)) }
        assertEquals(CarId.Book("moana-1a2b"), parseCarId(carBookId("moana-1a2b")))
        assertEquals(CarId.Collection("Disney & Co"), parseCarId(carCollectionId("Disney & Co")))
        assertEquals(CarId.Track("moana", 3), parseCarId("moana:3"))
    }

    @Test fun junkIdsParseToNull() {
        val junk = listOf(
            null, "", " ", "book:", "book:../etc/passwd", "book:a/b", "book:a b", "book:a.b", "book:%2e%2e", "col:", "col:   ",
            "tab:nope", "moana:0", "moana:-1", "moana:abc", "moana:12345", ":3", "a:b:c", "book:" + "x".repeat(101),
            "x".repeat(CAR_ID_MAX + 1), "col:" + "n".repeat(COLLECTION_NAME_MAX + 1), "book:ab\u0000c", "col:a\nb", "http://evil/x",
            "content://x/cover/y", "file:///data/data/app", "lantern_root ", "LANTERN_ROOT",
        )
        junk.forEach { assertNull("'$it'", parseCarId(it)) }
    }

    @Test fun slugRules() {
        assertTrue(isCarSlug("abs-0123456789ab"))
        assertTrue(isCarSlug("the_card-1a2b3c4d5e6f"))
        assertFalse(isCarSlug(""))
        assertFalse(isCarSlug("a/b"))
        assertFalse(isCarSlug(".."))
        assertFalse(isCarSlug("a".repeat(101)))
        assertFalse(isCarSlug("é"))
    }

    // ---- tree ----

    @Test fun adultTreeHasFourTabs() {
        val r = carAllChildren(CarId.Root, ready())
        assertEquals(listOf("tab:continue", "tab:up_next", "tab:collections", "tab:all"), ids(r))
        assertTrue(carTabs(ChildView.Open).size <= 4)
    }

    @Test fun curatedChildTreeUsesTheShelfTab() {
        val r = carAllChildren(CarId.Root, ready(ChildView.Shelf))
        assertEquals(listOf("tab:continue", "tab:shelf", "tab:collections"), ids(r))
        assertTrue(carTabs(ChildView.Shelf).size <= 4)
    }

    @Test fun shelfKeepsTheParentsOrderAndLeavesOutUnplayableBooks() {
        val shelf = listOf(gruffalo, bluey, empty, moana)
        val r = carAllChildren(CarId.Tab(CarTab.SHELF), ready(ChildView.Shelf, shelf))
        assertEquals(listOf("book:gruffalo", "book:bluey", "book:moana"), ids(r))
    }

    @Test fun booksNotOnTheShelfNeverAppear() {
        val hidden = card("secret", "Secret", onShelf = false)
        val all = carAllChildren(CarId.Tab(CarTab.ALL), ready(cards = library + hidden))
        assertFalse(ids(all).contains("book:secret"))
        val search = carSearch(carVisibleCards(ChildView.Open, library + hidden), "secret")
        assertTrue(search.isEmpty())
    }

    @Test fun storyLockShowsJustThatBook() {
        val state = ready(ChildView.Story("bluey"))
        assertEquals(listOf("book:bluey"), ids(carAllChildren(CarId.Root, state)))
        // No tabs, no collections, no other book anywhere.
        assertTrue(carTabs(ChildView.Story("bluey")).isEmpty())
        assertTrue(carAllChildren(CarId.Tab(CarTab.ALL), state) is CarOutcome.Fail)
        assertTrue(carAllChildren(CarId.Collection("TV"), state) is CarOutcome.Fail)
        assertTrue(carSearch(carVisibleCards(state.view, state.cards), "moana").isEmpty())
        assertTrue(carItem(CarId.Book("moana"), state) is CarOutcome.Fail)
        assertEquals(listOf("bluey"), carVisibleCards(state.view, state.cards).map { it.slug })
    }

    @Test fun storyLockOnABookNotInTheLibraryShowsNothing() {
        assertEquals(emptyList<String>(), ids(carAllChildren(CarId.Root, ready(ChildView.Story("gone")))))
        assertEquals(emptyList<String>(), ids(carAllChildren(CarId.Root, ready(ChildView.Story(null)))))
    }

    @Test fun signedOutAndPickerStateHoldNothingPlayable() {
        val r = carAllChildren(CarId.Root, CarState.NeedsChoice) as CarOutcome.Fail
        assertEquals(CarFailure.SETUP_REQUIRED, r.kind)
        assertEquals("Open Lantern on your phone and choose who's listening", r.message)
        listOf(CarId.Recent, CarId.Tab(CarTab.ALL), CarId.Book("moana"), CarId.Collection("TV")).forEach {
            assertTrue(carAllChildren(it, CarState.NeedsChoice) is CarOutcome.Fail)
        }
        assertTrue(carItem(CarId.Root, CarState.NeedsChoice) is CarOutcome.Fail)
        assertEquals(listOf(CAR_ROOT_ID), carFolderIds(CarState.NeedsChoice))
    }

    @Test fun aFailedLoadIsAnErrorWithItsSentence() {
        val r = carAllChildren(CarId.Root, CarState.Failed("Can't reach the server")) as CarOutcome.Fail
        assertEquals(CarFailure.UNAVAILABLE, r.kind)
        assertEquals("Can't reach the server", r.message)
    }

    @Test fun continueListeningListsStartedBooksLastListenedFirst() {
        val other = card("other", progress = started.copy(updatedAt = 99.0))
        val r = carAllChildren(CarId.Tab(CarTab.CONTINUE), ready(cards = library + other))
        assertEquals(listOf("book:other", "book:moana"), ids(r))
    }

    @Test fun upNextAndAllBooksAreAToZ() {
        assertEquals(listOf("book:bluey"), ids(carAllChildren(CarId.Tab(CarTab.UP_NEXT), ready())))
        assertEquals(listOf("book:bluey", "book:moana", "book:gruffalo"), ids(carAllChildren(CarId.Tab(CarTab.ALL), ready())))
    }

    @Test fun collectionsAreFoldersWithTheirBooks() {
        val folders = (carAllChildren(CarId.Tab(CarTab.COLLECTIONS), ready()) as CarOutcome.Ok).value
        assertEquals(listOf("col:Disney", "col:TV"), folders.map { it.id })
        assertTrue(folders.all { it.folder })
        assertEquals("2 books", folders[0].subtitle)
        assertEquals(listOf("book:moana", "book:gruffalo").sorted(), ids(carAllChildren(CarId.Collection("Disney"), ready())).sorted())
        assertTrue(carAllChildren(CarId.Collection("Nope"), ready()) is CarOutcome.Fail)
    }

    @Test fun booksPlayAndFoldersBrowse() {
        val book = (carItem(CarId.Book("moana"), ready()) as CarOutcome.Ok).value
        assertFalse(book.folder)
        assertEquals("moana", book.slug)
        assertTrue(carAllChildren(CarId.Book("moana"), ready()) is CarOutcome.Fail)
        assertTrue(carAllChildren(CarId.Track("moana", 1), ready()) is CarOutcome.Fail)
        assertTrue(carAllChildren(null, ready()) is CarOutcome.Fail)
    }

    @Test fun unknownBookIsAnErrorNotACrash() {
        val r = carItem(CarId.Book("nothing-here"), ready()) as CarOutcome.Fail
        assertEquals(CarFailure.BAD_VALUE, r.kind)
        assertTrue(carItem(null, ready()) is CarOutcome.Fail)
    }

    @Test fun recentRootHoldsTheLastBook() {
        // Finished or not, the book listened to last: moana (50) is later than gruffalo (10).
        assertEquals(listOf("book:moana"), ids(carAllChildren(CarId.Recent, ready())))
        assertEquals(emptyList<String>(), ids(carAllChildren(CarId.Recent, ready(cards = listOf(bluey)))))
        assertEquals("gruffalo", carLastBook(listOf(gruffalo, bluey))?.slug)
        assertNull(carLastBook(listOf(bluey)))
    }

    @Test fun completionMarks() {
        assertEquals(CarProgress.NOT_PLAYED, carCompletion(bluey).status)
        assertEquals(CarProgress.FULL, carCompletion(gruffalo).status)
        val partial = carCompletion(moana)
        assertEquals(CarProgress.PARTIAL, partial.status)
        // Track 1 of 2 (100 s) plus 40 s of 200 s total: 70 percent.
        assertEquals(70.0, partial.percent, 0.5)
    }

    @Test fun folderIdsCoverTheTree() {
        val ids = carFolderIds(ready())
        assertTrue(ids.containsAll(listOf(CAR_ROOT_ID, CAR_RECENT_ID, "tab:all", "col:Disney", "col:TV")))
        // Each one is something the tree answers for.
        ids.forEach { assertTrue(it, carAllChildren(parseCarId(it), ready()) is CarOutcome.Ok) }
    }

    @Test fun fingerprintChangesWithWhatTheCarShows() {
        val a = carFingerprint(ready())
        assertEquals(a, carFingerprint(ready()))
        assertTrue(a != carFingerprint(ready(cards = library + card("new"))))
        assertTrue(a != carFingerprint(ready(cards = library.map { if (it.slug == "bluey") it.copy(inUpNext = false) else it })))
        // Listening position alone is not news.
        val moved = moana.copy(progress = started.copy(positionSec = 41.0, updatedAt = 99.0))
        assertEquals(a, carFingerprint(ready(cards = library.map { if (it.slug == "moana") moved else it })))
    }

    // ---- paging ----

    private val ten = (1..10).toList()

    @Test fun pagesCountFromZero() {
        assertEquals(listOf(1, 2, 3), carPageOf(ten, 0, 3))
        assertEquals(listOf(4, 5, 6), carPageOf(ten, 1, 3))
        assertEquals(listOf(10), carPageOf(ten, 3, 3))
    }

    @Test fun pageBeyondTheEndIsEmpty() {
        assertEquals(emptyList<Int>(), carPageOf(ten, 4, 3))
        assertEquals(emptyList<Int>(), carPageOf(ten, Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(emptyList<Int>(), carPageOf(emptyList<Int>(), 0, 5))
    }

    @Test fun badPagingIsRefused() {
        assertNull(carPageOf(ten, -1, 3))
        assertNull(carPageOf(ten, 0, 0))
        assertNull(carPageOf(ten, 0, -5))
        assertTrue(carChildren(CarId.Root, ready(), -1, 5) is CarOutcome.Fail)
    }

    @Test fun pageSizeIsCapped() {
        val many = (1..1000).toList()
        assertEquals(CAR_MAX_PAGE_SIZE, carPageOf(many, 0, Int.MAX_VALUE)?.size)
        assertEquals(CAR_MAX_PAGE_SIZE, carPageOf(many, 0, 100000)?.size)
        assertEquals(CAR_MAX_PAGE_SIZE + 1, carPageOf(many, 1, Int.MAX_VALUE)?.first())
    }

    @Test fun childrenAreServedPaged() {
        val books = (1..7).map { card("b$it", "Book $it") }
        val state = ready(cards = books)
        assertEquals(listOf("book:b1", "book:b2", "book:b3"), ids(carChildren(CarId.Tab(CarTab.ALL), state, 0, 3)))
        assertEquals(listOf("book:b7"), ids(carChildren(CarId.Tab(CarTab.ALL), state, 2, 3)))
    }

    // ---- search ----

    @Test fun searchRanksTitleBeforeAuthor() {
        val a = card("a", "Space Cats", "Anna")
        val b = card("b", "Cats in Space", "Bo")
        val c = card("c", "Bedtime", "Cats Author")
        val d = card("d", "Cats", "Dee")
        val e = card("e", "Tomcats", "Eve")
        val result = carSearch(listOf(a, b, c, d, e), "cats").map { it.slug }
        // Exact title, then starts with, then a word starts with, then contains, then author.
        assertEquals(listOf("d", "b", "a", "e", "c"), result)
    }

    @Test fun searchIsCaseAndSpaceInsensitive() {
        assertEquals("the gruffalo", cleanCarQuery("  The   GRUFFALO "))
        assertEquals(listOf("gruffalo"), carSearch(library, cleanCarQuery("  gRuFfalo ")!!).map { it.slug })
    }

    @Test fun searchFindsAnAuthorAndMultipleWords() {
        assertEquals(listOf("gruffalo"), carSearch(library, "julia donaldson").map { it.slug })
        assertEquals(listOf("gruffalo"), carSearch(library, "gruffalo julia").map { it.slug })
        assertEquals(emptyList<String>(), carSearch(library, "zzz").map { it.slug })
        assertEquals(emptyList<String>(), carSearch(library, ""))
    }

    @Test fun junkSearchTextIsRefused() {
        assertNull(cleanCarQuery("x".repeat(CAR_QUERY_MAX + 1)))
        assertNull(cleanCarQuery("a\u0000b"))
        assertEquals("", cleanCarQuery(null))
        assertEquals("", cleanCarQuery("   "))
    }

    // ---- play requests ----

    private val visible = carVisibleCards(ChildView.Open, library)

    @Test fun anIdOfOursPlaysThatBook() {
        assertEquals(CarPlayTarget.Book("moana"), carPlayTarget("book:moana", null, visible))
        assertEquals(CarPlayTarget.Book("moana"), carPlayTarget("moana:2", null, visible))
    }

    @Test fun anIdWinsOverSearchText() {
        assertEquals(CarPlayTarget.Book("moana"), carPlayTarget("book:moana", "bluey", visible))
    }

    @Test fun foreignIdsPlayNothing() {
        listOf("http://evil/a.mp3", "file:///sdcard/x.mp3", "content://x/y", "tab:all", CAR_ROOT_ID, "col:TV", "book:../x", "x".repeat(500))
            .forEach { assertEquals(it, CarPlayTarget.NotFound, carPlayTarget(it, "moana", visible)) }
    }

    @Test fun voicePlaysTheBestTitleMatch() {
        assertEquals(CarPlayTarget.Book("bluey"), carPlayTarget(null, "play bluey".removePrefix("play "), visible))
        assertEquals(CarPlayTarget.Book("gruffalo"), carPlayTarget("", "gruffalo", visible))
        assertEquals(CarPlayTarget.NotFound, carPlayTarget(null, "nothing like it", visible))
    }

    @Test fun emptyVoiceRequestResumesTheLastBook() {
        assertEquals(CarPlayTarget.ResumeLast, carPlayTarget(null, null, visible))
        assertEquals(CarPlayTarget.ResumeLast, carPlayTarget("", "  ", visible))
    }

    @Test fun tooLongVoiceTextIsRefused() {
        assertEquals(CarPlayTarget.NotFound, carPlayTarget(null, "a".repeat(CAR_QUERY_MAX + 1), visible))
    }

    @Test fun voiceSearchNeverReachesBooksOutsideTheChildsView() {
        val story = carVisibleCards(ChildView.Story("bluey"), library)
        assertEquals(CarPlayTarget.NotFound, carPlayTarget(null, "moana", story))
        assertEquals(CarPlayTarget.Book("bluey"), carPlayTarget(null, "bluey", story))
    }

    @Test fun refusalsHaveOurSentences() {
        val rest = Rest(RestReason.QUIET_HOURS, Instant.parse("2026-12-20T06:00:00Z"))
        assertNull(carLaunchFailure(LaunchResult.Started))
        assertEquals(CarFailure.SETUP_REQUIRED to CAR_CHOOSE_TEXT, carLaunchFailure(LaunchResult.SignedOut))
        val resting = carLaunchFailure(LaunchResult.Resting(rest))!!
        assertEquals(CarFailure.NOT_ALLOWED, resting.first)
        assertTrue(resting.second.startsWith("Stories are sleeping now."))
        assertEquals(CarFailure.NOT_ALLOWED to "no", carLaunchFailure(LaunchResult.NotAllowed("no")))
        assertEquals(CarFailure.BAD_VALUE to CAR_NOT_FOUND_TEXT, carLaunchFailure(LaunchResult.NotFound))
        assertEquals(CarFailure.UNAVAILABLE to CAR_NOT_DOWNLOADED_TEXT, carLaunchFailure(LaunchResult.NotDownloaded))
        assertEquals(CarFailure.UNAVAILABLE to "boom", carLaunchFailure(LaunchResult.Failed("boom")))
    }

    // ---- covers ----

    private val auth = "app.lantern.player.covers"

    @Test fun coverUrisRoundTrip() {
        val uri = carCoverUri(auth, "moana-1a2b")!!
        assertEquals("content://app.lantern.player.covers/cover/moana-1a2b", uri)
        assertEquals("moana-1a2b", parseCarCoverUri(uri, auth))
    }

    @Test fun badCoverUrisAreRefused() {
        listOf(
            null, "", "http://server/cache/x/cover.jpg", "https://server/api/x?token=abc",
            "file:///data/data/app.lantern.player/shared_prefs/lantern_prefs.xml",
            "content://other.authority/cover/moana", "content://$auth/cover/", "content://$auth/cover/..", "content://$auth/cover/../x",
            "content://$auth/cover/a/b", "content://$auth/cover/a%2Fb", "content://$auth/cover/a.jpg", "content://$auth/cover/moana?x=1",
            "content://$auth/cover/moana#f", "content://$auth/other/moana", "content://$auth/cover/" + "a".repeat(101),
            "content://$auth@evil/cover/moana", "content://evil@$auth/cover/moana",
        ).forEach { assertNull("'$it'", parseCarCoverUri(it, auth)) }
        assertNull(carCoverUri(auth, "../x"))
        assertNull(carCoverUri(auth, ""))
    }

    @Test fun onlyOurCoversMayLeaveWithAnItem() {
        assertTrue(isCarSafeArtwork(null, auth))
        assertTrue(isCarSafeArtwork("content://$auth/cover/moana", auth))
        assertFalse(isCarSafeArtwork("http://10.0.0.5:3045/cache/moana/cover.jpg", auth))
        assertFalse(isCarSafeArtwork("https://server/api/art?token=secret", auth))
        assertFalse(isCarSafeArtwork("file:///data/user/0/app.lantern.player/files/x.jpg", auth))
    }

    @Test fun nodesNeverCarryAnAddress() {
        // What the tree hands the car is ids, titles and slugs only.
        val nodes = (carAllChildren(CarId.Tab(CarTab.ALL), ready()) as CarOutcome.Ok).value
        nodes.forEach { n ->
            assertTrue(n.id.startsWith("book:"))
            assertFalse(n.title.contains("http"))
            assertNotNull(n.slug)
        }
    }
}
