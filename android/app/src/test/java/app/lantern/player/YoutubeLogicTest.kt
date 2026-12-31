package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class YoutubeLogicTest {
    private fun video(id: String, duration: Double? = 60.0, available: Boolean = true) = YoutubeVideo(id, "Video $id", duration, available)

    @Test fun findsTheFirstYoutubeLinkInSharedText() {
        assertEquals("https://youtu.be/aqz-KE-bpKQ?si=x", youtubeLinkIn("Look at this https://youtu.be/aqz-KE-bpKQ?si=x"))
        assertEquals("https://www.youtube.com/watch?v=aqz-KE-bpKQ", youtubeLinkIn("https://example.com/a (https://www.youtube.com/watch?v=aqz-KE-bpKQ)."))
        assertEquals("HTTPS://Music.YouTube.com/playlist?list=OLAK5uy_a", youtubeLinkIn("HTTPS://Music.YouTube.com/playlist?list=OLAK5uy_a"))
        assertEquals("http://m.youtube.com/shorts/aqz-KE-bpKQ", youtubeLinkIn("http://m.youtube.com/shorts/aqz-KE-bpKQ\nhttps://youtube.com/watch?v=other"))
    }

    @Test fun ignoresOtherHosts() {
        listOf(
            null, "", "no link here", "youtu.be/aqz-KE-bpKQ", "ftp://youtube.com/watch?v=a",
            "https://youtube.com.evil.com/watch?v=a", "https://evilyoutube.com/", "https://youtube.com@evil.com/",
            "https://evil.com@youtube.com/", "https://youtube.com:8080/", "https://evil.com\\@youtube.com/",
            "https://evil.com/?u=https://youtu.be/a", "https://gaming.youtube.com/watch?v=a",
        ).forEach { assertNull(it, youtubeLinkIn(it)) }
    }

    @Test fun aShortListStartsTicked() {
        assertEquals(listOf("a", "c"), initialVideoPicks(listOf(video("a"), video("b", available = false), video("c"))))
        assertEquals(50, initialVideoPicks(List(50) { video("v$it") }).size)
        assertEquals(emptyList<String>(), initialVideoPicks(List(51) { video("v$it") }))
        assertEquals(51, allVideoPicks(List(51) { video("v$it") }).size)
    }

    @Test fun summaryCountsAndLeavesOutUnknownLengths() {
        val videos = listOf(video("a", 1440.0), video("b", 1440.0), video("c", null))
        assertEquals("No videos picked", videosSummary(videos, emptyList()))
        assertEquals("2 videos, 48 min", videosSummary(videos, listOf("a", "b")))
        assertEquals("2 videos", videosSummary(videos, listOf("a", "c")))
        assertEquals(listOf("b"), toggleVideo(listOf("a", "b"), "a"))
        assertEquals(listOf("a"), filterVideos(videos, "o a").map { it.id })
    }

    @Test fun onlyAServerAdminWithTheHelperOpensASharedLink() {
        assertEquals("Only the server admin can add from YouTube.", shareRefusal(serverAdmin = false, configured = true))
        assertEquals("YouTube isn't set up on this server.", shareRefusal(serverAdmin = true, configured = false))
        assertNull(shareRefusal(serverAdmin = true, configured = true))
    }

    @Test fun youtubeRowFollowsPodcastsWhenSetUp() {
        assertEquals(listOf("Files", "Free stories", "Podcasts", "YouTube", "Audiobookshelf"), newCardRows(serverAdmin = true, youtube = true).map { it.title })
        assertEquals(listOf("Files"), newCardRows(serverAdmin = false, youtube = true).map { it.title })
        assertEquals(CardsPage.START, allowedCardsPage(CardsPage.YOUTUBE, serverAdmin = false))
    }

    @Test fun jobsAreLabelledAndTheRowHintSaysTheVersion() {
        val job = ImportJob("j", "youtube", "running", 2, 0, JobCounts(0, 0, 0), emptyList(), emptyList(), null, emptyList(), kind = "source")
        assertEquals("YouTube", jobTitle(job))
        assertEquals("YouTube", jobKindLabel(job))
        assertEquals("YouTube audio, version 2026.12.12", youtubeHint(YoutubeStatus(configured = true, available = true, version = "2026.12.12")))
        assertEquals("YouTube audio", youtubeHint(YoutubeStatus(configured = true, available = true)))
        assertEquals("Not running", youtubeHint(YoutubeStatus(configured = true, available = false, version = "2026.12.12")))
    }
}
