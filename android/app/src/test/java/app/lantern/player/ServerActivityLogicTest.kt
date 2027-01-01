package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerActivityLogicTest {
    private fun log(type: String, card: String = "", client: String = "", ip: String = "") =
        ActivityLogInfo(1, 0.0, "Ann", type, card, client, ip)

    private fun stream(state: String = "playing", track: String = "The Storm", pos: Double = 30.0, dur: Double = 60.0) =
        LiveStreamInfo("s", "Ann", "Card", 3, track, "Lantern Android/1.15.3", "", pos, dur, state)

    @Test fun eventsReadAsWords() {
        assertEquals("Switched profile", eventLabel("family_switch"))
        assertEquals("Brand new thing", eventLabel("brand_new_thing"))
        assertEquals("Activity", eventLabel(""))
        assertEquals("Started playing: Goodnight Moon", activityText(log("stream_start", "Goodnight Moon")))
        assertEquals("Signed in", activityText(log("login_success")))
    }

    @Test fun sourceLeavesOutWhatIsMissing() {
        assertEquals("Lantern Android · 10.0.0.5", activitySource(log("stream_start", client = "Lantern Android/1.15.3", ip = "10.0.0.5")))
        assertEquals("10.0.0.5", activitySource(log("stream_start", client = "Web", ip = "10.0.0.5")))
        assertEquals("Web browser", activitySource(log("card_edit", client = "Web")))
        assertEquals("", activitySource(log("abs_import_done")))
    }

    @Test fun streams() {
        assertEquals("Track 3: The Storm", streamTrackText(stream()))
        assertEquals("Track 3", streamTrackText(stream(track = "")))
        assertEquals("Lantern Android", streamSource(stream()))
        assertEquals("Lantern Android · Paused", streamSource(stream(state = "paused")))
        assertEquals(0.5f, streamFraction(stream())!!, 0.001f)
        assertEquals(1f, streamFraction(stream(pos = 90.0))!!, 0.001f)
        assertNull(streamFraction(stream(dur = 0.0)))
    }
}
