package app.lantern.player

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineLogicTest {
    // 2026-12-20 00:00 at UTC+1 is 2026-12-19T23:00:00Z.
    private val midnight = Instant.parse("2026-12-19T23:00:00Z").epochSecond.toDouble()
    private val hour = 3600.0

    private fun rules(
        limit: Int? = null,
        remaining: Double? = null,
        quietStart: String? = null,
        quietEnd: String? = null,
        serverTime: Double = midnight + 10 * hour,
        restricted: Boolean = true,
    ) = OfflineRules(
        restricted = restricted,
        dailyLimitMinutes = limit,
        quietStart = quietStart,
        quietEnd = quietEnd,
        remainingTodaySeconds = remaining,
        serverTime = serverTime,
        utcOffsetMinutes = 60,
        todayStartsAt = midnight,
    )

    @Test
    fun adultsAlwaysPlay() {
        val r = rules(limit = 10, remaining = 0.0, quietStart = "00:00", quietEnd = "23:59")
        assertEquals(OfflineVerdict.Allowed, offlineVerdict(r, validUntil = 0.0, adult = true, nowSec = midnight + hour, spans = emptyList()))
    }

    @Test
    fun childStopsOnceTheManifestExpired() {
        val r = rules()
        val v = offlineVerdict(r, validUntil = midnight + 100, adult = false, nowSec = midnight + 200, spans = emptyList())
        assertEquals(OfflineVerdict.ManifestExpired, v)
        val rest = restFor(v, 1_000L)!!
        assertEquals(RestReason.OFFLINE_EXPIRED, rest.reason)
    }

    @Test
    fun quietHoursCrossingMidnight() {
        val r = rules(quietStart = "20:00", quietEnd = "07:00")
        val valid = midnight + 7 * 86400
        // 21:30 local
        val at2130 = midnight + 21.5 * hour
        val v = offlineVerdict(r, valid, false, at2130, emptyList()) as OfflineVerdict.Resting
        assertEquals(RestReason.QUIET_HOURS, v.rest.reason)
        // Opens at 07:00 local the next morning: 06:00Z on 2026-12-21... the next day after 21:30 on the 20th.
        assertEquals(Instant.parse("2026-12-21T06:00:00Z"), v.rest.until)
        // 03:00 local: opens the same morning.
        val at0300 = midnight + 3 * hour
        val v2 = offlineVerdict(r, valid, false, at0300, emptyList()) as OfflineVerdict.Resting
        assertEquals(Instant.parse("2026-12-20T06:00:00Z"), v2.rest.until)
        // 12:00 local: fine.
        assertEquals(OfflineVerdict.Allowed, offlineVerdict(r, valid, false, midnight + 12 * hour, emptyList()))
    }

    @Test
    fun dailyLimitUsesRemainingMinusListeningSinceServerTime() {
        val r = rules(limit = 60, remaining = 600.0) // 10 minutes left at 10:00
        val valid = midnight + 7 * 86400
        val now = midnight + 11 * hour
        assertEquals(OfflineVerdict.Allowed, offlineVerdict(r, valid, false, now, listOf(ListenSpan(midnight + 10.5 * hour, 300.0))))
        assertEquals(300.0, remainingNow(r, now, listOf(ListenSpan(midnight + 10.5 * hour, 300.0)))!!, 0.001)
        // Listening before the manifest was made is already in remainingTodaySeconds.
        assertEquals(600.0, remainingNow(r, now, listOf(ListenSpan(midnight + 9 * hour, 900.0)))!!, 0.001)
        val v = offlineVerdict(r, valid, false, now, listOf(ListenSpan(midnight + 10.2 * hour, 600.0))) as OfflineVerdict.Resting
        assertEquals(RestReason.DAILY_LIMIT, v.rest.reason)
        assertEquals(Instant.parse("2026-12-20T23:00:00Z"), v.rest.until)
    }

    @Test
    fun dayRolloverStartsTheLimitOver() {
        val r = rules(limit = 30, remaining = 0.0)
        val valid = midnight + 7 * 86400
        val nextDay = midnight + 86400 + 2 * hour
        // The next local day: only listening since that midnight counts.
        assertEquals(1800.0, remainingNow(r, nextDay, listOf(ListenSpan(midnight + 20 * hour, 1000.0)))!!, 0.001)
        assertEquals(OfflineVerdict.Allowed, offlineVerdict(r, valid, false, nextDay, emptyList()))
        val spent = listOf(ListenSpan(midnight + 86400 + hour, 1800.0))
        assertTrue(offlineVerdict(r, valid, false, nextDay, spent) is OfflineVerdict.Resting)
    }

    @Test
    fun noLimitMeansNoRemaining() {
        assertNull(remainingNow(rules(), midnight + hour, emptyList()))
    }

    @Test
    fun dayStartFallsBackToServerTimeAndOffset() {
        val r = rules().copy(todayStartsAt = null, serverTime = midnight + 5 * hour)
        assertEquals(midnight, dayStartAt(r, midnight + 5 * hour), 0.001)
        assertEquals(midnight + 86400, dayStartAt(r, midnight + 30 * hour), 0.001)
    }

    @Test
    fun storyLockOffline() {
        val locked = rules().copy(storyLock = true, storyLockSlug = "a")
        assertTrue(offlineCardAllowed(locked, "a", adult = false))
        assertFalse(offlineCardAllowed(locked, "b", adult = false))
        assertTrue(offlineCardAllowed(locked, "b", adult = true))
        assertEquals(listOf("a"), offlineShelf(listOf("a", "b"), { it }, locked, adult = false))
        assertEquals(listOf("a", "b"), offlineShelf(listOf("a", "b"), { it }, rules(), adult = false))
    }

    @Test
    fun downloadOfferedOnlyWhereTheManifestAllows() {
        assertFalse(canDownload(false, "off", setOf("a"), "a"))
        assertTrue(canDownload(false, "all", setOf("a"), "a"))
        assertFalse(canDownload(false, "all", setOf("a"), "b"))
        assertFalse(canDownload(false, null, null, "a"))
        assertTrue(canDownload(true, null, null, "a"))
        val locked = rules().copy(storyLock = true, storyLockSlug = "a")
        assertTrue(canDownload(false, "all", setOf("a", "b"), "a", locked))
        assertFalse(canDownload(false, "all", setOf("a", "b"), "b", locked))
        assertTrue(canDownload(true, "all", setOf("a", "b"), "b", locked))
    }

    @Test
    fun reconcileDeletesMissingAndChanged() {
        val plan = reconcile(
            local = mapOf("keep" to "1", "gone" to "1", "newer" to "1"),
            remote = mapOf("keep" to "1", "newer" to "2", "extra" to "1"),
        )
        assertEquals(setOf("gone", "newer"), plan.remove.toSet())
        assertEquals(listOf("newer"), plan.redownload)
    }

    @Test
    fun chapterClipsMapToMilliseconds() {
        assertNull(chapterClip(null, null))
        assertEquals(ClipMs(12_500, 60_000), chapterClip(12.5, 60.0))
        assertEquals(ClipMs(0, null), chapterClip(0.0, null))
        // An end before the start is ignored rather than producing an empty clip.
        assertEquals(ClipMs(5_000, null), chapterClip(5.0, 5.0))
    }

    @Test
    fun cacheSizeChoices() {
        assertEquals(listOf("0.5 GB", "1 GB", "2 GB", "5 GB", "10 GB"), CACHE_SIZE_CHOICES_MB.map { cacheChoiceLabel(it) })
        assertEquals(2048, cacheChoiceOrDefault(0))
        assertEquals(5120, cacheChoiceOrDefault(5120))
        assertEquals(2L * 1024 * 1024 * 1024, cacheLimitBytes(2048))
        assertEquals("0 KB", formatBytes(0))
        assertEquals("1.5 GB", formatBytes(1_610_612_736L))
        assertEquals("12 MB", formatBytes(12L * 1024 * 1024))
    }

    @Test
    fun cacheKeyIgnoresTokenQuery() {
        assertEquals("http://h/api/audio/a/1", stableCacheKey("http://h/api/audio/a/1?token=abc#x"))
        assertEquals("http://h/api/audio/a/1", stableCacheKey("http://h/api/audio/a/1"))
    }

    @Test
    fun chapterHeaderOnlyForTheRightCalls() {
        assertTrue(wantsChapterTracks("/api/library"))
        assertTrue(wantsChapterTracks("/api/library/abc"))
        assertTrue(wantsChapterTracks("/api/offline/manifest"))
        assertTrue(wantsChapterTracks("/api/offline/sync"))
        assertTrue(wantsChapterTracks("/api/streams/heartbeat"))
        assertFalse(wantsChapterTracks("/api/audio/a/1"))
        assertFalse(wantsChapterTracks("/api/auth/me"))
    }

    @Test
    fun cardStateFromFiles() {
        assertEquals(DownloadStatus.NONE, aggregateParts(emptyList()).status)
        val done = aggregateParts(listOf(FilePart(PartState.DONE, 10, 10), FilePart(PartState.DONE, 5, 5)))
        assertEquals(DownloadStatus.DOWNLOADED, done.status)
        assertEquals(1f, done.fraction, 0f)
        val mid = aggregateParts(listOf(FilePart(PartState.DONE, 10, 10), FilePart(PartState.RUNNING, 5, 20)))
        assertEquals(DownloadStatus.DOWNLOADING, mid.status)
        assertEquals(0.5f, mid.fraction, 0.01f)
        assertEquals(DownloadStatus.QUEUED, aggregateParts(listOf(FilePart(PartState.QUEUED, 0, 0))).status)
        assertEquals(DownloadStatus.FAILED, aggregateParts(listOf(FilePart(PartState.DONE, 1, 1), FilePart(PartState.FAILED, 0, 0))).status)
    }

    @Test
    fun recorderCutsChunksAtAMinuteAndAtPause() {
        var n = 0
        val rec = ListenRecorder({ "id${n++}" }, chunkSec = 60.0)
        var t = 1000.0
        var events = emptyList<ListenEvent>()
        // 70 seconds of playing, a tick every half second
        repeat(141) {
            events = events + rec.tick("a", 2, 5.0 + (t - 1000.0), true, t)
            t += 0.5
        }
        assertEquals(1, events.size)
        assertEquals("a", events[0].slug)
        assertEquals(2, events[0].track)
        assertEquals(60.0, events[0].seconds, 0.6)
        assertTrue(events[0].seconds <= events[0].endedAt - events[0].startedAt + 0.001)
        // Pause closes the rest.
        val last = rec.tick("a", 2, 80.0, false, t)
        assertEquals(1, last.size)
        assertEquals(10.0, last[0].seconds, 1.0)
        assertEquals(listOf("id0", "id1"), (events + last).map { it.id })
        assertNull(rec.flush())
    }

    @Test
    fun recorderSplitsAtATrackChangeAndDropsTinyChunks() {
        val rec = ListenRecorder({ "x" })
        rec.tick("a", 1, 0.0, true, 0.0)
        rec.tick("a", 1, 3.0, true, 3.0)
        val changed = rec.tick("a", 2, 0.0, true, 3.5)
        assertEquals(1, changed.size)
        assertEquals(1, changed[0].track)
        assertEquals(3.0, changed[0].seconds, 0.001)
        // Half a second then stop: nothing worth sending.
        rec.tick("a", 2, 0.5, true, 4.0)
        assertTrue(rec.tick("a", 2, 0.5, false, 4.1).isEmpty())
    }

    @Test
    fun syncBatchLimit() {
        assertEquals(500, SYNC_BATCH)
        assertEquals(listOf(500, 500, 1), (1..1001).toList().chunked(SYNC_BATCH).map { it.size })
    }

    @Test
    fun hhmm() {
        assertEquals(7 * 60 + 5, parseHhmm("07:05"))
        assertNull(parseHhmm("25:00"))
        assertNull(parseHhmm(null))
        assertFalse(inQuietWindow(100, 60, 60))
    }
}
