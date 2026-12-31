package app.lantern.player

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackLaunchLogicTest {
    private fun card(slug: String = "moana", tracks: Int = 3, progress: LanternProgress? = null) = LanternCard(
        slug = slug, archiveName = "$slug.7z", archiveSize = 1, title = slug, author = "", cardId = "",
        category = "stories", languages = "en", description = "", coverUrl = null,
        tracks = List(tracks) { LanternTrack(it + 1, "t", 120.0, null, "u") }, progress = progress,
    )

    private val rest = Rest(RestReason.QUIET_HOURS, Instant.parse("2026-12-20T06:00:00Z"))

    private fun end(plan: LaunchPlan) = (plan as LaunchPlan.End).result

    @Test fun signedOutComesFirst() {
        assertEquals(LaunchResult.SignedOut, end(planLaunch("moana", LaunchFacts(signedIn = false, card = card(), rest = rest))))
    }

    @Test fun restingStopsBeforeTheBookIsLookedAt() {
        assertEquals(LaunchResult.Resting(rest), end(planLaunch("moana", LaunchFacts(signedIn = true, card = null, rest = rest))))
        assertEquals(LaunchResult.Resting(rest), end(planLaunch("moana", LaunchFacts(signedIn = true, card = card(), rest = rest))))
    }

    @Test fun missingBookIsNotFoundOnline() {
        assertEquals(LaunchResult.NotFound, end(planLaunch("moana", LaunchFacts(signedIn = true, card = null))))
    }

    @Test fun missingBookOfflineIsNotDownloaded() {
        assertEquals(LaunchResult.NotDownloaded, end(planLaunch("moana", LaunchFacts(signedIn = true, card = null, offline = true))))
        assertEquals(LaunchResult.NotDownloaded, end(planLaunch("moana", LaunchFacts(signedIn = true, card = card(), offline = true, downloaded = false))))
    }

    @Test fun libraryFailureIsReportedWhenThereIsNoCard() {
        assertEquals(LaunchResult.Failed("boom"), end(planLaunch("moana", LaunchFacts(signedIn = true, card = null, loadFailure = "boom"))))
    }

    @Test fun storyLockKeepsOtherBooksOut() {
        val rules = ChildLimits(storyLock = true, storyLockSlug = "other")
        val result = end(planLaunch("moana", LaunchFacts(signedIn = true, card = card(), childRules = rules)))
        assertTrue(result is LaunchResult.NotAllowed)
        // The locked book itself plays.
        val ok = planLaunch("other", LaunchFacts(signedIn = true, card = card("other"), childRules = rules))
        assertTrue(ok is LaunchPlan.Go)
    }

    @Test fun curatedShelfRefusesABookNotOnIt() {
        val rules = ChildLimits(curated = true)
        val refused = planLaunch("moana", LaunchFacts(signedIn = true, card = null, childRules = rules, shelfSlugs = setOf("other")))
        assertTrue(end(refused) is LaunchResult.NotAllowed)
        val ok = planLaunch("moana", LaunchFacts(signedIn = true, card = card(), childRules = rules, shelfSlugs = setOf("moana")))
        assertTrue(ok is LaunchPlan.Go)
    }

    @Test fun aBookWithNoTracksIsNotFound() {
        assertEquals(LaunchResult.NotFound, end(planLaunch("moana", LaunchFacts(signedIn = true, card = card(tracks = 0)))))
    }

    @Test fun startsWhereThePersonLeftOff() {
        val c = card(progress = LanternProgress(trackNum = 2, positionSec = 95.0, totalSec = 120.0, isFinished = false))
        assertEquals(LaunchPlan.Go(1, 95_000L), planLaunch("moana", LaunchFacts(signedIn = true, card = c)))
    }

    @Test fun anAskedForTrackStartsAtItsBeginningOrAtThePositionGiven() {
        val c = card()
        assertEquals(LaunchPlan.Go(2, 0L), planLaunch("moana", LaunchFacts(signedIn = true, card = c, trackIdx = 2)))
        assertEquals(LaunchPlan.Go(1, 5_000L), planLaunch("moana", LaunchFacts(signedIn = true, card = c, trackIdx = 1, posMs = 5_000L)))
    }

    @Test fun aTrackOutsideTheBookFallsBackToTheSavedPlace() {
        assertEquals(0 to 0L, launchStart(card(), 7, 1_000L))
        assertEquals(0 to 0L, launchStart(card(), -1, null))
    }

    @Test fun offlineDownloadedBookPlays() {
        assertTrue(planLaunch("moana", LaunchFacts(signedIn = true, card = card(), offline = true, downloaded = true)) is LaunchPlan.Go)
    }
}
