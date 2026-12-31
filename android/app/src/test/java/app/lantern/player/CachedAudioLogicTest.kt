package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CachedAudioLogicTest {
    private fun card(vararg tracks: LanternTrack) = LanternCard(
        slug = "s", archiveName = "", archiveSize = 0, title = "Book", author = "", cardId = "", category = "stories",
        languages = "en", description = "", coverUrl = null, tracks = tracks.toList(),
    )

    private fun track(n: Int, url: String, start: Double? = null, end: Double? = null) =
        LanternTrack(n, "Track $n", 100.0, null, url, start, end)

    @Test fun nothingCachedIsNotListed() {
        assertNull(cachedBook(card(track(1, "http://x/1.mp3"))) { null })
    }

    @Test fun aFileHeaderAloneIsNotListed() {
        assertNull(cachedBook(card(track(1, "http://x/1.mp3"))) { CachedFile(1000, listOf(ByteSpan(0, 10))) })
    }

    @Test fun separateFilesAreCountedPerTrack() {
        val files = mapOf(
            "http://x/1.mp3" to CachedFile(1000, listOf(ByteSpan(0, 600), ByteSpan(600, 400))),
            "http://x/2.mp3" to CachedFile(1000, listOf(ByteSpan(0, 400))),
        )
        val book = cachedBook(card(track(1, "http://x/1.mp3?t=a"), track(2, "http://x/2.mp3"), track(3, "http://x/3.mp3")), files::get)!!
        assertEquals(listOf(1, 2), book.tracks.map { it.num })
        assertTrue(book.tracks[0].whole)
        assertEquals("40% cached", cachedTrackLabel(book.tracks[1]))
        assertEquals(1400L, book.bytes)
        assertFalse(book.whole)
        assertTrue(cachedBookDetail(book).startsWith("2 of 3 tracks"))
    }

    @Test fun chaptersOfOneFileAreMappedByTimeAndTheFileIsCountedOnce() {
        val url = "http://x/book.m4b"
        val chapters = card(track(1, url, 0.0, 100.0), track(2, url, 100.0, 200.0), track(3, url, 200.0, 400.0))
        val book = cachedBook(chapters) { CachedFile(4000, listOf(ByteSpan(1000, 1000), ByteSpan(2000, 500))) }!!
        assertEquals(listOf(2, 3), book.tracks.map { it.num })
        assertTrue(book.tracks[0].whole)
        assertEquals(0.25f, book.tracks[1].fraction, 0.001f)
        assertEquals(1500L, book.bytes)
    }

    @Test fun aWholeBookSaysSo() {
        val book = cachedBook(card(track(1, "http://x/1.mp3"))) { CachedFile(1000, listOf(ByteSpan(0, 1000))) }!!
        assertTrue(book.whole)
        assertTrue(cachedBookDetail(book).startsWith("Whole book"))
    }

    @Test fun aFileOfUnknownSizeIsNotGuessed() {
        assertNull(cachedBook(card(track(1, "http://x/1.mp3"))) { CachedFile(0, listOf(ByteSpan(0, 1000))) })
    }

    @Test fun aDownloadWinsTheBadge() {
        val whole = CachedBook("s", "Book", listOf(CachedTrack(1, "T", 1f)), 1, 10)
        val part = CachedBook("s", "Book", listOf(CachedTrack(1, "T", 1f)), 2, 10)
        assertEquals(SavedBadge.DOWNLOADED, savedBadge(DownloadStatus.DOWNLOADED, whole))
        assertEquals(SavedBadge.CACHED, savedBadge(DownloadStatus.DOWNLOADING, whole))
        assertEquals(SavedBadge.PARTLY_CACHED, savedBadge(DownloadStatus.NONE, part))
        assertNull(savedBadge(DownloadStatus.QUEUED, null))
    }
}
