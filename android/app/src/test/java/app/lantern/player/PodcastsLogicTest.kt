package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PodcastsLogicTest {
    private fun episode(id: String, title: String = id, duration: Double? = 1440.0) = PodcastEpisode(id, title, null, duration)

    @Test fun onlyWebAddressesOpenAFeed() {
        assertTrue(isFeedAddress(" https://example.com/feed "))
        assertTrue(isFeedAddress("HTTP://example.com/feed"))
        assertFalse(isFeedAddress("bedtime stories"))
        assertFalse(isFeedAddress("example.com/feed"))
    }

    @Test fun picksStopAtFifty() {
        val full = (1..EPISODES_MAX).map { "$it" }
        assertEquals(full, toggleEpisode(full, "more"))
        assertEquals(EPISODES_MAX - 1, toggleEpisode(full, "1").size)
        assertEquals(listOf("a"), toggleEpisode(emptyList(), "a"))
    }

    @Test fun newestTakesTheTopOfTheList() {
        val all = (1..8).map { episode("$it") }
        assertEquals(listOf("1", "2", "3", "4", "5"), newestEpisodes(all, 5))
        assertEquals(8, newestEpisodes(all, 10).size)
    }

    @Test fun filterLooksAtTitles() {
        val all = listOf(episode("1", "The Fox"), episode("2", "The Owl"))
        assertEquals(listOf("2"), filterEpisodes(all, " owl ").map { it.id })
        assertEquals(2, filterEpisodes(all, "").size)
    }

    @Test fun summaryLeavesOutAnUnknownLength() {
        val all = listOf(episode("1"), episode("2"), episode("3"), episode("4", duration = null))
        assertEquals("3 episodes, ${trackTimeText(4320.0)}", pickedSummary(all, listOf("1", "2", "3")))
        assertEquals("2 episodes", pickedSummary(all, listOf("1", "4")))
        assertEquals("No episodes picked", pickedSummary(all, emptyList()))
    }

    @Test fun failedFilesAreCountedAgainstTheFiles() {
        assertEquals("2 of 8 files didn't download", failedHeading(2, 8))
        assertEquals("1 new episode", newEpisodesText(1))
    }

    @Test fun swappedCardsAreThoseWhoseFileChangedSize() {
        val known = mapOf("a" to 10L, "b" to 20L)
        assertEquals(listOf("b"), swappedCards(known, mapOf("a" to 10L, "b" to 21L, "new" to 5L)))
        assertEquals(emptyList<String>(), swappedCards(known, mapOf("a" to 0L)))
    }

    @Test fun cardAudioKeysAreMatchedBySlugExactly() {
        assertTrue(isCardAudioKey("https://x.test/api/audio/fox/2", "fox"))
        assertFalse(isCardAudioKey("https://x.test/api/audio/fox-two/2", "fox"))
        assertFalse(isCardAudioKey("https://x.test/api/covers/fox", "fox"))
    }

    @Test fun aCopyOfAnotherSizeIsStale() {
        assertTrue(isStaleCopy(10, 11))
        assertFalse(isStaleCopy(10, 10))
        assertFalse(isStaleCopy(-1, 10))
        assertFalse(isStaleCopy(10, 0))
    }

    @Test fun reorderedCardsAreThoseWhoseOrderTimeMoved() {
        val known = mapOf("a" to 0.0, "b" to 5.0)
        assertEquals(listOf("a"), reorderedCards(known, mapOf("a" to 7.0, "b" to 5.0, "new" to 3.0)))
    }
}
