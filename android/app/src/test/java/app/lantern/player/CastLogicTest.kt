package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastLogicTest {
    private val token = "A".repeat(43)
    private val server = "https://lantern.example"
    private val kitchen = CastDeviceInfo("dev-kitchen", "Kitchen speaker")
    private val tv = CastDeviceInfo("dev-tv", "Living room TV")

    private fun sessionMap(url: String = "/public/cast/$token/1", cover: Any? = mapOf("url" to "/public/cast/$token/cover", "contentType" to "image/jpeg")) = mapOf<String, Any?>(
        "id" to "s1", "token" to token, "expiresAt" to 2_000_000L, "title" to "Book", "author" to "Writer",
        "tracks" to listOf(
            mapOf("num" to 1, "title" to "One", "duration" to 61.5, "url" to url, "contentType" to "audio/mpeg"),
            mapOf("num" to 2, "title" to "Two", "duration" to 30, "url" to "/public/cast/$token/2", "contentType" to "audio/mpeg"),
        ),
        "cover" to cover,
    )

    // --- who may cast -------------------------------------------------------------------------------------------

    @Test fun adultMayCastToAnyDevice() {
        assertTrue(castAllowed(ADULT_CAST_RIGHTS, "anything"))
        assertTrue(castAllowed(ADULT_CAST_RIGHTS, null))
    }

    @Test fun offAllowsNoDevice() {
        assertFalse(castAllowed(CastRights(false, CAST_OFF, setOf("dev-tv")), "dev-tv"))
    }

    @Test fun chosenAllowsOnlyListedIdsNeverNames() {
        val rights = CastRights(false, CAST_CHOSEN, setOf("dev-tv"))
        assertTrue(castAllowed(rights, "dev-tv"))
        assertFalse(castAllowed(rights, "dev-kitchen"))
        // A device renamed on the receiver keeps its ID, so it is still allowed; a new device is not.
        assertFalse(castAllowed(rights, "Living room TV"))
    }

    @Test fun anyAllowsEveryDeviceWithAnId() {
        val rights = CastRights(false, CAST_ANY)
        assertTrue(castAllowed(rights, "dev-new"))
        assertFalse(castAllowed(rights, ""))
    }

    @Test fun unknownOrNotLoadedIsNotAllowedForAChild() {
        assertFalse(castAllowed(CastRights(false, null, null), "dev-tv"))
        assertFalse(castAllowed(CastRights(false, CAST_CHOSEN, null), "dev-tv"))
        assertFalse(castAllowed(castRightsOf(false, "surprise", listOf(tv)), "dev-tv"))
        assertFalse(castAllowed(castRightsOf(false, CAST_CHOSEN, null), "dev-tv"))
        assertTrue(castAllowed(castRightsOf(false, CAST_CHOSEN, listOf(tv)), "dev-tv"))
    }

    @Test fun buttonKindFollowsRights() {
        assertEquals(CastButtonKind.NONE, castButtonKind(false, ADULT_CAST_RIGHTS))
        assertEquals(CastButtonKind.STANDARD, castButtonKind(true, ADULT_CAST_RIGHTS))
        assertEquals(CastButtonKind.STANDARD, castButtonKind(true, CastRights(false, CAST_ANY)))
        assertEquals(CastButtonKind.OWN_PICKER, castButtonKind(true, CastRights(false, CAST_CHOSEN, emptySet())))
        assertEquals(CastButtonKind.NONE, castButtonKind(true, CastRights(false, CAST_OFF)))
        assertEquals(CastButtonKind.NONE, castButtonKind(true, CastRights(false, null)))
    }

    @Test fun allowedNearbyUsesIdsAndTheFamilyName() {
        val nearby = listOf(CastDeviceInfo("dev-tv", "Chromecast-1234"), CastDeviceInfo("dev-other", "Stranger"))
        assertEquals(listOf(CastDeviceInfo("dev-tv", "Living room TV")), allowedNearby(nearby, listOf(tv)))
        assertEquals(emptyList<CastDeviceInfo>(), allowedNearby(emptyList(), listOf(tv)))
    }

    @Test fun addableLeavesOutKnownDevices() {
        assertEquals(listOf(kitchen), addableDevices(listOf(tv, kitchen, kitchen), listOf(tv)))
    }

    @Test fun chosenListHelpers() {
        assertEquals(listOf("dev-tv"), toggleChosen(emptyList(), "dev-tv", true))
        assertEquals(listOf("dev-tv"), toggleChosen(listOf("dev-tv"), "dev-tv", true))
        assertEquals(emptyList<String>(), toggleChosen(listOf("dev-tv"), "dev-tv", false))
        assertEquals(listOf("dev-tv"), knownChosen(listOf("gone", "dev-tv"), listOf(kitchen, tv)))
    }

    @Test fun introShowsOnce() {
        assertEquals(kitchen, introTarget(listOf(tv, kitchen), shown = false))
        assertNull(introTarget(listOf(tv, kitchen), shown = true))
        assertNull(introTarget(emptyList(), shown = false))
    }

    @Test fun serverRefusalCodesBecomeSentences() {
        assertEquals("It's rest time, so nothing can play right now.", castRefusalText("rest"))
        assertEquals(REFUSAL_MESSAGES[NOT_ON_SHELF_DETAIL], castRefusalText(NOT_ON_SHELF_DETAIL))
        assertNull(castRefusalText("This profile can't cast to that device"))
    }

    @Test fun modeWordsMatchTheWebOrder() {
        assertEquals(listOf("Off", "Only chosen devices", "Any device"), CAST_MODES.map { it.second })
        assertEquals(CAST_OFF, castModeOf("nonsense"))
        assertEquals(CAST_CHOSEN, castModeOf("chosen"))
    }

    // --- the server's answers -----------------------------------------------------------------------------------

    @Test fun parsesASession() {
        val s = parseCastSession(sessionMap())!!
        assertEquals("s1", s.id)
        assertEquals(2_000_000L, s.expiresAtSec)
        assertEquals(listOf(1, 2), s.tracks.map { it.num })
        assertEquals(61.5, s.tracks[0].duration, 0.0)
        assertEquals("/public/cast/$token/cover", s.coverPath)
    }

    @Test fun aSessionWithAnOddLinkIsRefusedWhole() {
        assertNull(parseCastSession(sessionMap(url = "/api/stream/book/1")))
        assertNull(parseCastSession(sessionMap(url = "https://evil.example/public/cast/$token/1")))
        assertNull(parseCastSession(sessionMap(cover = mapOf("url" to "/api/cover/book"))))
        assertNull(parseCastSession(sessionMap() + ("tracks" to emptyList<Any>())))
        assertNull(parseCastSession(sessionMap() + ("id" to "")))
    }

    @Test fun aSessionWithoutACoverIsFine() {
        assertNull(parseCastSession(sessionMap(cover = null))!!.coverPath)
    }

    @Test fun parsesDevices() {
        val d = parseCastDevices(mapOf("adult" to false, "castMode" to "chosen", "devices" to listOf(mapOf("deviceId" to "dev-tv", "name" to "TV"), mapOf("name" to "no id")), "maxDevices" to 12))
        assertEquals(CAST_CHOSEN, d.castMode)
        assertEquals(listOf(CastDeviceInfo("dev-tv", "TV")), d.devices)
        assertEquals(12, d.maxDevices)
        assertEquals(CAST_OFF, parseCastDevices(mapOf("castMode" to 7)).castMode)
    }

    // --- items for a device -------------------------------------------------------------------------------------

    @Test fun itemsUseCastLinksOnTheServerAddressAndKeepTheMediaId() {
        val specs = castItemSpecs("book", parseCastSession(sessionMap())!!, "$server/")!!
        assertEquals(listOf("book:1", "book:2"), specs.map { it.mediaId })
        assertEquals("$server/public/cast/$token/1", specs[0].url)
        assertEquals("$server/public/cast/$token/cover", specs[0].coverUrl)
        assertEquals(61_500L, specs[0].durationMs)
        assertEquals("Writer", specs[1].artist)
        assertEquals("Book", specs[1].album)
        assertTrue(specs.all { isCastLink(it.url) })
    }

    @Test fun noItemsWhenTheServerAddressIsNotHttp() {
        assertNull(castItemSpecs("book", parseCastSession(sessionMap())!!, "file:///sdcard"))
        assertNull(castItemSpecs("book", parseCastSession(sessionMap())!!, "lantern.example"))
    }

    @Test fun converterRefusalRule() {
        assertTrue(isCastLink("$server/public/cast/$token/3"))
        assertTrue(isCastLink("http://192.168.1.5:8080/public/cast/$token/cover"))
        assertFalse(isCastLink("$server/api/stream/book/1"))
        assertFalse(isCastLink("$server/public/cast/short/1"))
        assertFalse(isCastLink("$server/public/cast/$token/1?token=abc"))
        assertFalse(isCastLink("$server/public/cast/$token/1#x"))
        assertFalse(isCastLink("https://user:pw@lantern.example/public/cast/$token/1"))
        assertFalse(isCastLink("file:///sdcard/book.mp3"))
        assertFalse(isCastLink("/public/cast/$token/1"))
        assertFalse(isCastLink("$server/public/cast/$token/0"))
        assertFalse(isCastLink(null))
        assertFalse(isCastLink(""))
    }

    @Test fun startIndexLandsOnTheRequestedTrack() {
        val s = parseCastSession(sessionMap())!!
        assertEquals(1, castStartIndex("book", listOf("book:1", "book:2"), 1, s))
        assertEquals(0, castStartIndex("book", listOf("book:1", "book:2"), 0, s))
        assertNull(castStartIndex("other", listOf("book:1"), 0, s))
        assertNull(castStartIndex("book", listOf("book:1", "other:2"), 0, s))
        assertNull(castStartIndex("book", listOf("book:9"), 0, s))
        assertNull(castStartIndex("book", emptyList(), 0, s))
    }

    // --- stale requests and links that run out ------------------------------------------------------------------

    @Test fun onlyTheNewestRequestIsCurrent() {
        val gate = RequestGate()
        val first = gate.next()
        val second = gate.next()
        assertFalse(gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))
        gate.invalidate()
        assertFalse(gate.isCurrent(second))
    }

    @Test fun aLinkIsRenewedOnceAndOnlyWhenRunOut() {
        assertTrue(shouldRenewLink(retried = false, nowSec = 1_000, expiresAtSec = 1_000))
        assertTrue(shouldRenewLink(retried = false, nowSec = 1_000, expiresAtSec = 1_000 + CAST_LINK_SLACK_SEC))
        assertFalse(shouldRenewLink(retried = false, nowSec = 1_000, expiresAtSec = 1_000 + CAST_LINK_SLACK_SEC + 1))
        assertFalse(shouldRenewLink(retried = true, nowSec = 5_000, expiresAtSec = 1_000))
        assertFalse(shouldRenewLink(retried = false, nowSec = 1_000, expiresAtSec = 0))
    }

    // --- volume and speed ---------------------------------------------------------------------------------------

    @Test fun receiverVolumeIsCappedLikeThePhone() {
        assertEquals(20 * 85 / 100, castStepsCap(100))
        assertEquals(10, castStepsCap(50))
        assertEquals(0, castStepsCap(0))
        assertEquals(17, castStepsCap(95))
    }

    @Test fun receiverAboveTheCapIsBroughtDown() {
        assertEquals(10, castVolumeCorrection(14, 50))
        assertNull(castVolumeCorrection(10, 50))
        assertNull(castVolumeCorrection(3, 50))
    }

    @Test fun volumeButtonsMoveTwoStepsWithinTheCap() {
        assertEquals(8, castVolumeAfterPress(6, true, 100))
        assertEquals(4, castVolumeAfterPress(6, false, 100))
        assertEquals(10, castVolumeAfterPress(10, true, 50))
        assertEquals(0, castVolumeAfterPress(1, false, 100))
        assertEquals(50, castStepsToPct(10))
        assertEquals(100, castStepsToPct(40))
    }

    @Test fun speedIsKeptWithinTheReceiversRange() {
        assertEquals(2.0f, castSpeed(3.0f, 0.5f, 2.0f), 0f)
        assertEquals(0.5f, castSpeed(0.25f, 0.5f, 2.0f), 0f)
        assertEquals(1.25f, castSpeed(1.25f, 0.5f, 2.0f), 0f)
    }

    // --- sleep timer --------------------------------------------------------------------------------------------

    @Test fun endOfChapterPausesOnlyOnAnAutomaticChangeWhileCasting() {
        assertTrue(pauseAtChapterEnd(SleepTimer.END_OF_CHAPTER, true, androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_AUTO))
        assertFalse(pauseAtChapterEnd(SleepTimer.END_OF_CHAPTER, true, androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_SEEK))
        assertFalse(pauseAtChapterEnd(SleepTimer.END_OF_CHAPTER, false, androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_AUTO))
        assertFalse(pauseAtChapterEnd(15, true, androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_AUTO))
    }

    // --- moving between phone and device ------------------------------------------------------------------------

    @Test fun handoffKeepsRepeat() {
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_OFF, castHandoffOf("book:3", 0, 1f, true)!!.repeatMode)
        val h = castHandoffOf("book:3", 0, 1f, true, repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL)!!
        assertEquals(androidx.media3.common.Player.REPEAT_MODE_ALL, h.repeatMode)
    }

    @Test fun handoffKeepsTrackPlaceAndSpeed() {
        val h = castHandoffOf("book:3", 12_345, 1.25f, true)!!
        assertEquals(CastHandoff("book", 3, 12_345, 1.25f, true), h)
        assertEquals(0L, castHandoffOf("book:3", -5, 1f, false)!!.positionMs)
        assertNull(castHandoffOf(null, 0, 1f, false))
        assertNull(castHandoffOf("garbage", 0, 1f, false))
        assertEquals(2, handoffTrackIndex(h, listOf(1, 2, 3)))
        assertEquals(0, handoffTrackIndex(h, listOf(1, 2)))
    }
}
