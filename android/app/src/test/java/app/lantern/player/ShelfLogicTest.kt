package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Test

class ShelfLogicTest {
    private fun card(title: String, tracks: Int = 1, progress: LanternProgress? = null) = LanternCard(
        slug = title, archiveName = "$title.7z", archiveSize = 1, title = title, author = "", cardId = "",
        category = "stories", languages = "en", description = "", coverUrl = null,
        tracks = List(tracks) { LanternTrack(it + 1, "t", 120.0, null, "u") }, progress = progress,
    )

    private fun started(finished: Boolean = false) = LanternProgress(
        trackNum = 2, positionSec = 5.0, totalSec = 240.0, isFinished = finished, updatedAt = 0.0,
    )

    @Test fun cardsWithoutTracksAreLeftOut() {
        assertEquals(listOf("A"), shelfCards(listOf(card("A"), card("B", tracks = 0))).map { it.title })
    }

    @Test fun unfinishedStoriesFirstThenAToZ() {
        val list = shelfCards(
            listOf(card("zebra"), card("Apple"), card("mango", progress = started()), card("Done", progress = started(true))),
        )
        assertEquals(listOf("mango", "Apple", "Done", "zebra"), list.map { it.title })
    }

    @Test fun holdTimeIsOneAndAHalfSeconds() = assertEquals(1500L, LONG_PRESS_MS)
}

class SleepMenuTest {
    @Test fun menuOffersTheSettingsChoices() {
        assertEquals(
            listOf("15 min", "30 min", "45 min", "60 min", "90 min", "End of chapter", "End of book"),
            SLEEP_MENU_CHOICES.map { sleepMenuLabel(it) },
        )
    }

    @Test fun timeLeftWording() {
        assertEquals("30 min left", sleepMenuLeft(30, 30))
        assertEquals("Until end of book", sleepMenuLeft(SleepTimer.END_OF_BOOK, 0))
        assertEquals("", sleepMenuLeft(SleepTimer.OFF, 0))
    }
}
