package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class ChildLogicTest {
    private fun card(slug: String, tracks: Int = 1, onShelf: Boolean = true) = LanternCard(
        slug = slug, archiveName = "$slug.7z", archiveSize = 1, title = slug, author = "", cardId = "",
        category = "stories", languages = "en", description = "", coverUrl = null,
        tracks = List(tracks) { LanternTrack(it + 1, "t", 120.0, null, "u") }, onShelf = onShelf,
    )

    @Test fun adultsAndFreeChildrenGetTheUsualApp() {
        assertEquals(ChildView.Open, childView("owner", ChildLimits(storyLock = true, storyLockSlug = "a")))
        assertEquals(ChildView.Open, childView("parent", ChildLimits(curated = true)))
        assertEquals(ChildView.Open, childView("kid", null))
        assertEquals(ChildView.Open, childView("kid", ChildLimits()))
    }

    @Test fun storyLockWinsOverCuratedShelf() {
        assertEquals(ChildView.Story("a"), childView("kid", ChildLimits(storyLock = true, storyLockSlug = "a", curated = true)))
        assertEquals(ChildView.Story(null), childView("kid", ChildLimits(storyLock = true, storyLockSlug = "")))
        assertEquals(ChildView.Shelf, childView("kid", ChildLimits(curated = true)))
    }

    @Test fun storyCardNeedsTracksAndTheSlug() {
        val cards = listOf(card("a"), card("b", tracks = 0))
        assertEquals("a", storyCard(cards, "a")?.slug)
        assertNull(storyCard(cards, "b"))
        assertNull(storyCard(cards, "zzz"))
        assertNull(storyCard(cards, null))
    }

    @Test fun curatedShelfKeepsTheParentsOrder() {
        val cards = listOf(card("z"), card("a"), card("empty", tracks = 0))
        assertEquals(listOf("z", "a"), shelfList(cards, curated = true).map { it.slug })
        assertEquals(listOf("a", "z"), shelfList(cards, curated = false).map { it.slug })
    }

    @Test fun refusalMessagesAreFriendly() {
        assertTrue(refusalMessage("Locked to one audiobook")!!.contains("one story"))
        assertTrue(refusalMessage("Not on your shelf")!!.contains("shelf"))
        assertNull(refusalMessage("rest"))
        assertNull(refusalMessage(null))
    }

    @Test fun refusalDetailReadsTheBody() {
        assertEquals("Not on your shelf", refusalDetail("""{"detail":"Not on your shelf"}"""))
        assertNull(refusalDetail("not json"))
        assertNull(refusalDetail(null))
    }

    @Test fun failureIsExplainedByTheRules() {
        val locked = ChildLimits(storyLock = true, storyLockSlug = "a")
        assertEquals(REFUSAL_MESSAGES[LOCKED_DETAIL], refusalAfterFailure("b", locked, emptySet()))
        assertNull(refusalAfterFailure("a", locked, emptySet()))
        val curated = ChildLimits(curated = true)
        assertEquals(REFUSAL_MESSAGES[NOT_ON_SHELF_DETAIL], refusalAfterFailure("x", curated, setOf("a")))
        assertNull(refusalAfterFailure("a", curated, setOf("a")))
        assertNull(refusalAfterFailure("a", null, emptySet()))
        assertNull(refusalAfterFailure(null, locked, emptySet()))
    }

    @Test fun addToShelfOnlyForBooksOffTheShelf() {
        val cards = listOf(card("a", onShelf = false), card("b"))
        assertTrue(canAddToShelf(cards[0]))
        assertFalse(canAddToShelf(cards[1]))
        assertTrue(markOnShelf(cards, "a").all { it.onShelf })
        assertEquals(listOf("a"), moreBooksList(listOf(card("a"), card("b", tracks = 0))).map { it.slug })
    }

    @Test fun idleCountsDownAndStopsAtZero() {
        assertEquals(MORE_BOOKS_IDLE_MS, idleLeftMs(1000, 1000))
        assertEquals(MORE_BOOKS_IDLE_MS - 60_000, idleLeftMs(0, 60_000))
        assertEquals(0L, idleLeftMs(0, MORE_BOOKS_IDLE_MS + 1))
        assertEquals(5 * 60_000L, MORE_BOOKS_IDLE_MS)
    }

    @Test fun staleUnlockEndsOnlyForLimitedChildren() {
        assertTrue(shouldEndStaleUnlock(true, false, ChildView.Shelf))
        assertFalse(shouldEndStaleUnlock(true, true, ChildView.Shelf))
        assertFalse(shouldEndStaleUnlock(false, false, ChildView.Shelf))
        assertFalse(shouldEndStaleUnlock(true, false, ChildView.Open))
    }

    @Test fun navigationDependsOnTheView() {
        assertTrue(showBrowsing(ChildView.Open))
        assertFalse(showBrowsing(ChildView.Shelf))
        assertFalse(showBrowsing(ChildView.Story("a")))
        assertTrue(showMoreBooks(ChildView.Shelf))
        assertFalse(showMoreBooks(ChildView.Story("a")))
        assertFalse(showMoreBooks(ChildView.Open))
    }

    // The same inputs as the web's cards.test.ts, so both read a range alike.
    @Test fun ageRangesReadLikeTheWeb() {
        for (raw in listOf("3-8", "3 – 8", "3—8", "3 to 8", "Ages 3-8", "3-8 years", "3-8 yrs", "3-8yrs.", "3-8 years old", "3 years to 8 years")) {
            assertEquals(raw, AgeRange(3.0, 8.0), parseAge(raw))
        }
        assertEquals(AgeRange(8.0, Double.POSITIVE_INFINITY), parseAge("8+"))
        for (raw in listOf("8 and up", "8 years and up", "8 years+", "8 and older")) {
            assertEquals(raw, AgeRange(8.0, Double.POSITIVE_INFINITY), parseAge(raw))
        }
        assertEquals(AgeRange(5.0, 5.0), parseAge("5"))
        for (raw in listOf(null, "", "all ages", "8-3", "3-8-9", "toddlers", "years", "5\n6")) assertNull(raw, parseAge(raw))
    }

    @Test fun ageChangesOnTheBirthday() {
        val born = LocalDate.of(2019, 5, 31)
        assertEquals(5, ageOn(born, LocalDate.of(2025, 5, 30)))
        assertEquals(6, ageOn(born, LocalDate.of(2025, 5, 31)))
        assertEquals(6, ageOn(born, LocalDate.of(2025, 6, 1)))
        assertEquals(0, ageOn(born, LocalDate.of(2020, 5, 30)))
    }

    @Test fun leapDayBirthdayCountsFromTheFirstOfMarch() {
        val born = LocalDate.of(2020, 2, 29)
        assertEquals(0, ageOn(born, LocalDate.of(2021, 2, 28)))
        assertEquals(1, ageOn(born, LocalDate.of(2021, 3, 1)))
        assertEquals(4, ageOn(born, LocalDate.of(2024, 2, 29)))
    }

    @Test fun pickerDaysNeverShift() {
        val zone = java.util.TimeZone.getDefault()
        try {
            for (id in listOf("Pacific/Kiritimati", "Pacific/Pago_Pago", "UTC")) {
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(id))
                val day = LocalDate.of(2019, 5, 31)
                assertEquals(1559260800000L, pickerMillis(day))
                assertEquals(day, pickedDate(pickerMillis(day)))
            }
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
        assertEquals(LocalDate.of(2019, 5, 31), parseBirthday("2019-05-31"))
        assertNull(parseBirthday("2019-02-30"))
        assertNull(parseBirthday(null))
    }

    @Test fun countsLine() {
        fun aged(vararg ages: String) = ages.mapIndexed { i, a -> card("c$i").copy(age = a) }
        assertEquals("Age 6: 2 books fit. 1 has no age and is hidden.", ageCountsLine(6, aged("3-8", "6+", "1-2", ""), true))
        assertEquals("Age 6: 1 book fits.", ageCountsLine(6, aged("6"), true))
        assertEquals("Age 6: 0 books fit. 2 have no age and are hidden.", ageCountsLine(6, aged("", "all ages"), true))
        assertEquals("Age 6: 0 books fit. 1 has no age and would be hidden.", ageCountsLine(6, aged(""), false))
    }
}
