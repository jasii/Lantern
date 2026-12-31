package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackIconsLogicTest {
    private fun track(id: String = "a") = EditTrack(id, "$id.mp3", 60.0, guess = id, title = id, hasChapters = false, chapterCount = 0)
    private val matches = mapOf("a" to TrackIcon("m", "http://x/m"))

    @Test fun aChosenIconWinsOverTheSwitch() {
        assertEquals("http://x/c", shownPicture(withPicture(track(), TrackIcon("c", "http://x/c")), false, true, matches))
        assertNull(shownPicture(withNumber(track(), 7), false, true, matches))
        assertEquals("http://x/m", shownPicture(track(), false, true, matches))
        assertNull(shownPicture(track(), false, false, matches))
    }

    @Test fun aSplitTrackShowsNoMatchedPicture() {
        assertNull(shownPicture(track().copy(split = true, hasChapters = true), false, true, matches))
    }

    @Test fun hints() {
        val both = listOf(track("a"), track("b"))
        assertEquals("Tracks with no match keep their number", picturesHint(both, false, false, false, matches))
        assertEquals("Pictures for 1 of 2 tracks", picturesHint(both, false, true, true, matches))
        assertEquals("No pictures match these names", picturesHint(both, false, true, true, emptyMap()))
        assertEquals("Follows its place", iconHint(track(), 1, null))
        assertEquals("Number 7", iconHint(withNumber(track(), 7), 1, null))
        assertEquals("From its name", iconHint(track(), 1, "u"))
        assertEquals("Chosen picture", iconHint(withPicture(track(), TrackIcon("c", "u")), 1, "u"))
    }

    @Test fun aNumberAndAPictureAreNeverBothChosen() {
        val t = withPicture(withNumber(track(), 7), TrackIcon("c", "u"))
        assertNull(t.iconNum)
        assertNull(withNumber(t, 3).iconId)
    }

    @Test fun theSwitchIsSentWithTheCard() {
        val r = makeRequest(CardForm(), listOf(track()), false, false, CoverChoice.AUTO)
        assertEquals(false, r.autoIcons)
    }
}
