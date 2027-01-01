package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryLogicTest {
    private fun card(inUpNext: Boolean = false) = LanternCard(
        slug = "a", archiveName = "a.7z", archiveSize = 1, title = "A", author = "Ann", cardId = "ID1",
        category = "stories", languages = "en", description = "", coverUrl = null,
        tracks = listOf(LanternTrack(1, "t", 120.0, null, "u")), inUpNext = inUpNext, version = "3",
    )

    @Test fun recentlyAddedNeedsMoreThanEightCards() {
        assertFalse(showRecentlyAdded(0))
        assertFalse(showRecentlyAdded(8))
        assertTrue(showRecentlyAdded(9))
    }

    @Test fun ringDashSplitsTheCircle() {
        val circumference = 2 * Math.PI * 15
        val half = ringDash(0.5f, 15.0)
        assertEquals(circumference / 2, half.filled, 1e-9)
        assertEquals(circumference / 2, half.gap, 1e-9)
        assertEquals(0.0, ringDash(-1f, 15.0).filled, 0.0)
        assertEquals(circumference, ringDash(2f, 15.0).filled, 1e-9)
        assertEquals(0.0, ringDash(Float.NaN, 15.0).filled, 0.0)
    }

    @Test fun ringPercentRounds() {
        assertEquals(0, ringPercent(0f))
        assertEquals(34, ringPercent(0.336f))
        assertEquals(100, ringPercent(3f))
        assertEquals(0, ringPercent(Float.NaN))
    }

    @Test fun emptyMessageRepeatsTheQuery() {
        assertEquals("No cards match \"owl\".", emptyMessage("  owl "))
        assertEquals("No matching cards found.", emptyMessage(""))
        assertEquals("No matching cards found.", emptyMessage("   "))
    }

    @Test fun infoRowsHideParentOnlyRowsFromKids() {
        val kid = infoRows(card(), parent = false).map { it.label }
        assertFalse("Card ID" in kid)
        assertFalse("Version" in kid)
        val parent = infoRows(card(), parent = true).map { it.label }
        assertTrue("Card ID" in parent)
        assertTrue("Version" in parent)
    }

    @Test fun infoRowsShowTheAgeAfterTheCategory() {
        val rows = infoRows(card().copy(category = "stories", age = "0-5"), parent = false)
        val at = rows.indexOfFirst { it.label == "Age" }
        assertEquals("0-5", rows[at].value)
        assertEquals("Category", rows[at - 1].label)
        assertFalse("Age" in infoRows(card().copy(age = ""), parent = true).map { it.label })
    }

    @Test fun labels() {
        assertEquals("Stories", categoryLabel("stories"))
        assertEquals("Story", categoryLabel(" "))
        assertEquals("Add to Up Next", upNextLabel(card()))
        assertEquals("Remove from Up Next", upNextLabel(card(inUpNext = true)))
    }

    private fun named(slug: String, title: String, category: String = "stories", language: String = "en", listened: Double = 0.0) =
        card().copy(slug = slug, title = title, category = category, languages = language, totalListenSec = listened)

    @Test fun pageOfSlicesTwentyFourAndClamps() {
        val list = (1..50).toList()
        val second = pageOf(list, 2)
        assertEquals(24, second.items.size)
        assertEquals(25, second.items.first())
        assertEquals(3, second.pages)
        assertEquals(2, pageOf(list, 3).items.size)
        assertEquals(3, pageOf(list, 9).page)
        assertEquals(1, pageOf(list, 0).page)
        assertEquals(PageSlice(emptyList<Int>(), 1, 1), pageOf(emptyList<Int>(), 5))
    }

    @Test fun filterLibraryCardsSearchesFiltersAndSorts() {
        val cards = listOf(
            named("b", "Bear", listened = 5.0),
            named("a", "Apple", category = "songs", language = "es", listened = 50.0),
            named("c", "Cat"),
        )
        assertEquals(listOf("a", "b", "c"), filterLibraryCards(cards, "all", null, "all", "", "title").map { it.slug })
        assertEquals(listOf("a", "b", "c"), filterLibraryCards(cards, "all", null, "all", "", "most_played").map { it.slug })
        assertEquals(listOf("a"), filterLibraryCards(cards, "songs", null, "all", "", "title").map { it.slug })
        assertEquals(listOf("a"), filterLibraryCards(cards, "all", null, "es", "", "title").map { it.slug })
        assertEquals(listOf("b"), filterLibraryCards(cards, "all", null, "all", "  BEAR ", "title").map { it.slug })
        assertEquals(emptyList<String>(), filterLibraryCards(cards, "up_next", null, "all", "", "title").map { it.slug })
    }

    @Test fun ageGroupsAreTheOnesTheRangeOverlaps() {
        fun groups(age: String) = ageGroupsOf(card().copy(age = age))
        assertEquals(listOf("0-2"), groups("0-2"))
        assertEquals(listOf("3-5", "6-8"), groups("3-8"))
        assertEquals(listOf("3-5", "6-8"), groups("Ages 5 to 6"))
        assertEquals(listOf("6-8", "9+"), groups("8+"))
        assertEquals(listOf("9+"), groups("12"))
        assertEquals(emptyList<String>(), groups(""))
        assertEquals(emptyList<String>(), groups("kids"))
    }

    @Test fun agesOfferedAreTheOnesInUseYoungestFirst() {
        val cards = listOf("9+", "", "1-2", "10").map { card().copy(age = it) }
        assertEquals(listOf("0-2", "9+"), availableAges(cards))
        assertEquals(emptyList<String>(), availableAges(listOf(card().copy(age = ""))))
        assertEquals("9+", activeAge(cards, "9+"))
        assertEquals("all", activeAge(cards, "3-5"))
        assertEquals("all", activeAge(cards, "all"))
        assertEquals("All Ages", ageGroupLabel("all"))
        assertEquals("Ages 3-5", ageGroupLabel("3-5"))
    }

    @Test fun filterLibraryCardsByAge() {
        val cards = listOf(
            named("a", "Apple", language = "es").copy(age = "3-8"),
            named("b", "Bear").copy(age = "6+"),
            named("c", "Cat").copy(age = ""),
        )
        fun slugs(age: String, language: String = "all") = filterLibraryCards(cards, "all", null, language, "", "title", age).map { it.slug }
        assertEquals(listOf("a", "b", "c"), slugs("all"))
        assertEquals(listOf("a"), slugs("3-5"))
        assertEquals(listOf("a", "b"), slugs("6-8"))
        assertEquals(listOf("b"), slugs("9+"))
        assertEquals(listOf("a"), slugs("6-8", language = "es"))
    }

    private fun books(vararg slugs: String) = slugs.map { card().copy(slug = it) }

    @Test fun shuffleIsStableWhenACardComesOrGoes() {
        val cards = books(*Array(40) { "book-$it" })
        val order = shuffled(cards, "seed").map { it.slug }
        assertEquals(order, shuffled(cards.reversed(), "seed").map { it.slug })
        assertEquals(order - "book-7", shuffled(cards.filter { it.slug != "book-7" }, "seed").map { it.slug })
        assertEquals(order, shuffled(cards + books("new"), "seed").map { it.slug } - "new")
        assertFalse(order == shuffled(cards, "other").map { it.slug })
    }

    @Test fun shuffleSeedChangesWithTheDayAndTheStart() {
        val day = java.time.LocalDate.of(2026, 1, 1)
        assertEquals(shuffleSeed(day, 1L), shuffleSeed(day, 1L))
        assertFalse(shuffleSeed(day, 1L) == shuffleSeed(day.plusDays(1), 1L))
        assertFalse(shuffleSeed(day, 1L) == shuffleSeed(day, 2L))
    }

    @Test fun shelvesBelongToWhoeverLoadedThem() {
        val loaded = AgeShelves("u1", listOf(AgeShelf("k", "Emma", listOf("a"))))
        assertEquals(1, shelvesFor(loaded, "u1").size)
        assertTrue(shelvesFor(loaded, "u2").isEmpty())
        assertTrue(shelvesFor(loaded, null).isEmpty())
        assertTrue(shelvesFor(null, "u1").isEmpty())
        assertTrue(shelvesFor(AgeShelves("u1", null), "u1").isEmpty())
    }

    @Test fun ageRowsHoldEveryBookAtHand() {
        val cards = books(*Array(30) { "b$it" })
        val shelves = listOf(AgeShelf("1", "Sam", cards.map { it.slug } + "gone"), AgeShelf("2", "Sam", emptyList()))
        val rows = ageRows(shelves, cards, "s")
        assertEquals(listOf("1"), rows.map { it.childId })
        assertEquals(30, rows[0].cards.size)
    }

    @Test fun pickedForYouNeedsTwoBooksAndNoCuratedShelf() {
        val cards = books("a", "b")
        val shelves = listOf(AgeShelf("k", "Emma", listOf("a", "b")))
        assertEquals(2, pickedForYou(shelves, "k", cards, false, "s").size)
        assertTrue(pickedForYou(shelves, "k", cards, true, "s").isEmpty())
        assertTrue(pickedForYou(shelves, "k", books("a"), false, "s").isEmpty())
        assertTrue(pickedForYou(shelves, "parent", cards, false, "s").isEmpty())
    }
}
