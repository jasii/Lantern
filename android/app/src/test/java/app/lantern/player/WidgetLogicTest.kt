package app.lantern.player

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetLogicTest {
    private val book = WidgetBook("the-owl", "The Owl", "Chapter 2", 0.4f, playing = false, cover = "c.jpg")
    private val stored = WidgetStored("kid-1", book)

    private fun card(slug: String, progress: LanternProgress?, tracks: Int = 2) = LanternCard(
        slug = slug, archiveName = "$slug.7z", archiveSize = 1, title = slug, author = "A", cardId = "", category = "stories",
        languages = "en", description = "", coverUrl = null,
        tracks = List(tracks) { LanternTrack(it + 1, "t", 100.0, null, "u") }, progress = progress,
    )

    @Test fun signedOutOrPickerShowsNothingOfAnyone() {
        assertEquals(WidgetView.Choose, widgetView(false, "kid-1", stored, 0))
        assertEquals(WidgetView.Choose, widgetView(true, null, stored, 0))
        assertEquals(WidgetView.Choose, widgetView(false, null, null, 0))
    }

    @Test fun anotherPersonsBookIsNeverShown() {
        assertEquals(WidgetView.Pick(null), widgetView(true, "kid-2", stored, 0))
    }

    @Test fun storedBookShowsForItsPerson() {
        assertEquals(WidgetView.Book(book, null), widgetView(true, "kid-1", stored, 0))
    }

    @Test fun nothingStoredAsksForABook() {
        assertEquals(WidgetView.Pick(null), widgetView(true, "kid-1", null, 0))
        assertEquals(WidgetView.Pick(null), widgetView(true, "kid-1", WidgetStored("kid-1", null), 0))
    }

    @Test fun anOddSlugInStoreIsNotShown() {
        val bad = stored.copy(book = book.copy(slug = "../x"))
        assertEquals(WidgetView.Pick(null), widgetView(true, "kid-1", bad, 0))
    }

    @Test fun messageExpires() {
        val withMessage = stored.copy(message = WIDGET_REST_TEXT, messageAt = 1_000)
        assertEquals(WidgetView.Book(book, WIDGET_REST_TEXT), widgetView(true, "kid-1", withMessage, 1_000 + WIDGET_MESSAGE_MS))
        assertEquals(WidgetView.Book(book, null), widgetView(true, "kid-1", withMessage, 1_001 + WIDGET_MESSAGE_MS))
        // A clock that went back does not keep it either.
        assertEquals(WidgetView.Book(book, null), widgetView(true, "kid-1", withMessage, 500))
    }

    @Test fun buttonFollowsTheView() {
        assertEquals(WidgetButton.OpenApp, widgetButton(WidgetView.Choose))
        assertEquals(WidgetButton.OpenApp, widgetButton(WidgetView.Pick(null)))
        assertEquals(WidgetButton.Play("the-owl"), widgetButton(WidgetView.Book(book, null)))
        assertEquals(WidgetButton.Pause, widgetButton(WidgetView.Book(book.copy(playing = true), null)))
    }

    @Test fun slugFromAnIntentIsValidated() {
        assertEquals("the-owl_2", widgetSlugFrom("the-owl_2"))
        assertNull(widgetSlugFrom(null))
        assertNull(widgetSlugFrom(""))
        assertNull(widgetSlugFrom("../etc"))
        assertNull(widgetSlugFrom("a b"))
        assertNull(widgetSlugFrom("x".repeat(101)))
    }

    @Test fun fractionCountsEarlierTracks() {
        val d = listOf(100.0, 100.0, 200.0)
        assertEquals(0f, widgetFraction(d, 0, 0.0), 0.0001f)
        assertEquals(0.25f, widgetFraction(d, 1, 0.0), 0.0001f)
        assertEquals(0.5f, widgetFraction(d, 2, 0.0), 0.0001f)
        assertEquals(0.5f, widgetFraction(d, 1, 100.0), 0.0001f)
        // A position past the track or below zero is held inside it.
        assertEquals(0.5f, widgetFraction(d, 1, 900.0), 0.0001f)
        assertEquals(0.25f, widgetFraction(d, 1, -5.0), 0.0001f)
        assertEquals(0f, widgetFraction(d, 7, 5.0), 0f)
        assertEquals(0f, widgetFraction(emptyList(), 0, 5.0), 0f)
    }

    @Test fun fractionOfACardAtRest() {
        assertEquals(0f, widgetFractionOf(card("b", null)), 0f)
        assertEquals(0.75f, widgetFractionOf(card("b", LanternProgress(2, 50.0, 200.0, false))), 0.0001f)
        assertEquals(1f, widgetFractionOf(card("b", LanternProgress(2, 50.0, 200.0, true))), 0f)
        assertEquals(0f, widgetFractionOf(card("b", LanternProgress(9, 50.0, 200.0, false))), 0f)
    }

    @Test fun subtitleIsTheChapterOnlyForSeveralTracks() {
        assertEquals("Chapter 2", widgetSubtitle("Ann", "Chapter 2", 5))
        assertEquals("Ann", widgetSubtitle("Ann", "Chapter 1", 1))
        assertEquals("Ann", widgetSubtitle("Ann", " ", 5))
        assertEquals("Ann", widgetSubtitle("Ann", null, 5))
    }

    @Test fun nowPlayingBeatsTheLastBook() {
        val last = book.copy(slug = "other")
        assertEquals(book, widgetPickBook(book, last))
        assertEquals(last, widgetPickBook(null, last))
        assertNull(widgetPickBook(null, null))
    }

    @Test fun lastBookIsTheNewestInProgress() {
        val older = card("older", LanternProgress(1, 40.0, 100.0, false, updatedAt = 5.0))
        val newer = card("newer", LanternProgress(1, 40.0, 100.0, false, updatedAt = 9.0))
        val done = card("done", LanternProgress(1, 100.0, 100.0, true, updatedAt = 20.0))
        assertEquals("newer", widgetLastCard(listOf(older, newer, done, card("fresh", null)))?.slug)
        assertNull(widgetLastCard(listOf(done, card("fresh", null))))
    }

    @Test fun redrawsAtOnceWhenSomethingOtherThanProgressChanges() {
        val key = widgetKey("kid-1", book)
        assertTrue(widgetShouldPush(null, key, 0, playing = false))
        assertTrue(widgetShouldPush(WidgetPush(key, 0), widgetKey("kid-1", book.copy(playing = true)), 10, playing = true))
        assertTrue(widgetShouldPush(WidgetPush(key, 0), widgetKey("kid-1", book.copy(subtitle = "Chapter 3")), 10, playing = true))
        assertTrue(widgetShouldPush(WidgetPush(key, 0), widgetKey("kid-2", book), 10, playing = false))
        assertTrue(widgetShouldPush(WidgetPush(key, 0), widgetKey("kid-1", null), 10, playing = false))
    }

    @Test fun progressIsThrottledAndOnlyWhilePlaying() {
        val key = widgetKey("kid-1", book.copy(playing = true))
        val last = WidgetPush(key, 1_000)
        // The bar's value is not part of the key.
        assertEquals(key, widgetKey("kid-1", book.copy(playing = true, fraction = 0.9f)))
        assertFalse(widgetShouldPush(last, key, 1_000 + WIDGET_PROGRESS_GAP_MS - 1, playing = true))
        assertTrue(widgetShouldPush(last, key, 1_000 + WIDGET_PROGRESS_GAP_MS, playing = true))
        assertFalse(widgetShouldPush(last, key, 1_000 + 10 * WIDGET_PROGRESS_GAP_MS, playing = false))
    }

    @Test fun refusalsHaveShortText() {
        val now = Instant.parse("2026-01-01T12:00:00Z")
        assertNull(widgetRefusalText(LaunchResult.Started))
        assertEquals(WIDGET_CHOOSE_TEXT, widgetRefusalText(LaunchResult.SignedOut))
        assertEquals(WIDGET_REST_TEXT, widgetRefusalText(LaunchResult.Resting(Rest(RestReason.QUIET_HOURS, now)), now))
        assertEquals("That's enough for today", widgetRefusalText(LaunchResult.Resting(Rest(RestReason.DAILY_LIMIT, now)), now))
        assertEquals(CAR_NOT_FOUND_TEXT, widgetRefusalText(LaunchResult.NotFound))
        assertEquals("Not on the shelf", widgetRefusalText(LaunchResult.NotAllowed("Not on the shelf")))
        assertEquals(CAR_NOT_DOWNLOADED_TEXT, widgetRefusalText(LaunchResult.NotDownloaded))
        assertEquals("x".repeat(120), widgetRefusalText(LaunchResult.Failed("x".repeat(500))))
    }
}
