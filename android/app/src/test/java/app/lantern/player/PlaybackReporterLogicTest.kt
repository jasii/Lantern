package app.lantern.player

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackReporterLogicTest {
    private fun input(
        now: Long,
        user: String? = "u1",
        media: String? = "moana:1",
        playing: Boolean = true,
        offline: Boolean = false,
        beatBusy: Boolean = false,
        restBusy: Boolean = false,
    ) = ReporterInput(now, user, media, playing, offline, beatBusy, restBusy)

    private fun card(slug: String) = LanternCard(
        slug = slug, archiveName = "$slug.7z", archiveSize = 1, title = slug, author = "", cardId = "",
        category = "stories", languages = "en", description = "", coverUrl = null,
        tracks = listOf(LanternTrack(1, "t", 120.0, null, "u")),
    )

    @Test fun mediaIdsGiveBookAndTrack() {
        assertEquals(MediaRef("moana", 3), parseMediaRef("moana:3"))
        assertEquals(MediaRef("a:b", 2), parseMediaRef("a:b:2"))
        assertNull(parseMediaRef(null))
        assertNull(parseMediaRef("moana"))
        assertNull(parseMediaRef("moana:x"))
        assertNull(parseMediaRef(":3"))
    }

    @Test fun firstPlayingTickSendsAHeartbeatThenWaitsEightSeconds() {
        val m = ReporterMachine()
        assertEquals(MediaRef("moana", 1), m.step(input(0)).heartbeat)
        for (t in 500L..7_500L step 500L) assertNull("at $t", m.step(input(t)).heartbeat)
        assertNotNull(m.step(input(8_000)).heartbeat)
    }

    @Test fun neverTwoHeartbeatsInOneEightSecondWindow() {
        val m = ReporterMachine()
        val beats = (0L..60_000L step 500L).filter { m.step(input(it)).heartbeat != null }
        assertEquals(listOf(0L, 8_000L, 16_000L, 24_000L, 32_000L, 40_000L, 48_000L, 56_000L), beats)
        assertTrue(beats.zipWithNext().all { (a, b) -> b - a >= HEARTBEAT_EVERY_MS })
    }

    @Test fun noHeartbeatWhilePausedOrOffline() {
        val m = ReporterMachine()
        assertNull(m.step(input(0, playing = false)).heartbeat)
        assertNull(m.step(input(9_000, playing = true, offline = true)).heartbeat)
        // Back online and playing: the next tick reports.
        assertNotNull(m.step(input(9_500)).heartbeat)
    }

    @Test fun aHeartbeatStillOnTheWireIsNotRepeated() {
        val m = ReporterMachine()
        assertNotNull(m.step(input(0)).heartbeat)
        assertNull(m.step(input(8_000, beatBusy = true)).heartbeat)
        assertNotNull(m.step(input(8_500)).heartbeat)
    }

    @Test fun pausedTicksStillRecordSoTheListeningCanClose() {
        val m = ReporterMachine()
        val d = m.step(input(0, playing = false))
        assertEquals(MediaRef("moana", 1), d.record)
        assertFalse(d.stop)
    }

    @Test fun nothingLoadedRecordsTheNothingPlayingCall() {
        val m = ReporterMachine()
        val d = m.step(input(0, media = null, playing = false))
        assertNull(d.record)
        assertNull(d.heartbeat)
        assertFalse(d.stop)
    }

    @Test fun trackChangeFollowsTheNewTrackWithoutAnExtraHeartbeat() {
        val m = ReporterMachine()
        assertEquals(1, m.step(input(0)).heartbeat?.track)
        val next = m.step(input(500, media = "moana:2"))
        assertEquals(MediaRef("moana", 2), next.record)
        assertNull(next.heartbeat)
        assertEquals(2, m.step(input(8_000, media = "moana:2")).heartbeat?.track)
    }

    @Test fun signOutStopsAndSendsNothing() {
        val m = ReporterMachine()
        m.step(input(0))
        val d = m.step(input(8_000, user = null))
        assertTrue(d.stop)
        assertTrue(d.userChanged)
        assertNull(d.heartbeat)
        assertNull(d.record)
    }

    @Test fun anotherProfileNeverGetsTheFirstPersonsPlayback() {
        val m = ReporterMachine()
        assertEquals("u1", m.step(input(0)).let { m.ownerId })
        val d = m.step(input(16_000, user = "u2"))
        assertTrue(d.stop)
        assertTrue(d.userChanged)
        assertNull(d.heartbeat)
        assertNull(d.record)
        assertFalse(d.checkRest)
        // Once the queue is gone, the new person's own playback starts a new ownership.
        assertNull(m.step(input(16_500, user = "u2", media = null, playing = false)).record)
        val fresh = m.step(input(17_000, user = "u2", media = "moana:1"))
        assertFalse(fresh.stop)
        assertEquals("u2", m.ownerId)
    }

    @Test fun userChangeIsReportedOnceEachTime() {
        val m = ReporterMachine()
        assertFalse(m.step(input(0, user = null, media = null, playing = false)).userChanged)
        assertTrue(m.step(input(500, user = "u1", media = null, playing = false)).userChanged)
        assertFalse(m.step(input(1_000, user = "u1", media = null, playing = false)).userChanged)
        assertTrue(m.step(input(1_500, user = "u2", media = null, playing = false)).userChanged)
    }

    @Test fun restIsCheckedEveryMinuteWhilePlayingOnly() {
        val m = ReporterMachine()
        assertFalse(m.step(input(0)).checkRest)
        assertFalse(m.step(input(59_500)).checkRest)
        assertTrue(m.step(input(60_000)).checkRest)
        assertFalse(m.step(input(60_500)).checkRest)
        assertTrue(m.step(input(120_000)).checkRest)
        // Pausing starts the minute over.
        assertFalse(m.step(input(130_000, playing = false)).checkRest)
        assertFalse(m.step(input(131_000)).checkRest)
        assertFalse(m.step(input(190_000)).checkRest)
        assertTrue(m.step(input(191_000)).checkRest)
    }

    @Test fun restCheckWaitsForTheOneStillRunning() {
        val m = ReporterMachine()
        m.step(input(0))
        assertFalse(m.step(input(60_000, restBusy = true)).checkRest)
        assertTrue(m.step(input(60_500)).checkRest)
    }

    @Test fun volumeCapIsTheAccountMaximumButNeverAbove85() {
        assertEquals(0.5f, volumeCap(50), 0.001f)
        assertEquals(0.85f, volumeCap(100), 0.001f)
        assertEquals(0f, volumeCap(-5), 0.001f)
    }

    @Test fun aLoweredVolumeIsNeverRaised() {
        assertEquals(0.3f, volumeOnStart(0.3f, 0.85f, userChanged = false), 0.001f)
        assertEquals(0.5f, volumeOnStart(1f, 0.5f, userChanged = false), 0.001f)
        // A different person starts from their own cap.
        assertEquals(0.85f, volumeOnStart(0.3f, 0.85f, userChanged = true), 0.001f)
    }

    @Test fun cardLookupTakesTheFirstSourceThatHasIt() = runBlocking {
        val calls = mutableListOf<String>()
        val found = lookupCard(
            "moana",
            listOf(
                { _: String -> calls += "registry"; null },
                { s: String -> calls += "offline"; card(s) },
                { s: String -> calls += "library"; card(s) },
            ),
        )
        assertEquals("moana", found?.slug)
        assertEquals(listOf("registry", "offline"), calls)
    }

    @Test fun cardLookupSkipsASourceThatFailsAndGivesUpWhenNoneHaveIt() = runBlocking {
        val found = lookupCard("moana", listOf({ _: String -> error("disk") }, { s: String -> card(s) }))
        assertEquals("moana", found?.slug)
        assertNull(lookupCard("moana", listOf({ _: String -> null }, { _: String -> error("net") })))
    }

    @Test fun registryOnlyAnswersTheSamePersonAndKeepsAHandful() {
        PlaybackRegistry.clear()
        PlaybackRegistry.note("u1", card("a"))
        assertEquals("a", PlaybackRegistry.find("u1", "a")?.slug)
        assertNull(PlaybackRegistry.find("u2", "a"))
        assertNull(PlaybackRegistry.find(null, "a"))
        for (i in 1..10) PlaybackRegistry.note("u1", card("b$i"))
        assertNull(PlaybackRegistry.find("u1", "a"))
        assertNotNull(PlaybackRegistry.find("u1", "b10"))
        // A different person starts the list over.
        PlaybackRegistry.note("u2", card("c"))
        assertNull(PlaybackRegistry.find("u1", "b10"))
        PlaybackRegistry.clear()
        assertNull(PlaybackRegistry.find("u2", "c"))
    }

    @Test fun sessionPrefixAndTickFollowTheDevice() {
        assertEquals("tv-", sessionPrefix(true))
        assertEquals("android-", sessionPrefix(false))
        assertEquals(1_000L, reporterTickMs(true))
        assertEquals(500L, reporterTickMs(false))
    }
}
