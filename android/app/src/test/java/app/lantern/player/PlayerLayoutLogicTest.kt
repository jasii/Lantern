package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerLayoutLogicTest {
    @Test fun missingOrUnknownPresetIsStandard() {
        assertEquals(STANDARD_PLAYER_LAYOUT, resolvePlayerLayout(null, emptyMap()))
        assertEquals(STANDARD_PLAYER_LAYOUT, resolvePlayerLayout("bogus", emptyMap()))
    }

    @Test fun presetsMatchTheServerValues() {
        val driving = resolvePlayerLayout("driving", emptyMap())
        assertFalse(driving.showScrubber || driving.canSeek || driving.showVolume || driving.showSpeed || driving.showRepeat || driving.showSleep || driving.showTrackList || driving.showTrackIcon)
        assertTrue(driving.showPrevNext && driving.large)
        val simple = resolvePlayerLayout("simple", emptyMap())
        assertTrue(simple.showScrubber && simple.showPrevNext && simple.showTrackIcon)
        assertFalse(simple.canSeek || simple.showVolume || simple.showSpeed || simple.showRepeat || simple.showSleep || simple.showTrackList)
        val bedtime = resolvePlayerLayout("bedtime", emptyMap())
        assertTrue(bedtime.showSleep && bedtime.showScrubber && bedtime.showTrackIcon)
        assertFalse(bedtime.canSeek || bedtime.showPrevNext || bedtime.showSpeed || bedtime.showRepeat || bedtime.showTrackList || bedtime.showVolume)
    }

    @Test fun flagsOverridePresetAndCustomStartsStandard() {
        val l = resolvePlayerLayout("custom", mapOf("showSpeed" to false))
        assertEquals("custom", l.preset)
        assertFalse(l.showSpeed)
        assertTrue(l.showVolume)
        assertTrue(resolvePlayerLayout("simple", mapOf("showVolume" to true)).showVolume)
    }

    @Test fun togglingAFlagGoesCustomAndBackToAPresetOnExactMatch() {
        val simple = applyPlayerPreset("simple")
        val custom = togglePlayerFlag(simple, PlayerFlag.SPEED, true)
        assertEquals("custom", custom.preset)
        assertTrue(custom.showSpeed)
        assertEquals("simple", togglePlayerFlag(custom, PlayerFlag.SPEED, false).preset)
    }

    @Test fun bodyHasPresetAndAllFlags() {
        val body = playerLayoutBody(applyPlayerPreset("driving"))
        assertEquals("driving", body["preset"])
        assertEquals(10, body.size)
        assertEquals(false, body["showScrubber"])
        assertEquals(true, body["showPrevNext"])
    }

    @Test fun repeatIsOnForStandardAndCustomAndListedAfterSpeed() {
        assertTrue(STANDARD_PLAYER_LAYOUT.showRepeat)
        assertTrue(resolvePlayerLayout("custom", emptyMap()).showRepeat)
        assertEquals(PlayerFlag.SPEED.ordinal + 1, PlayerFlag.REPEAT.ordinal)
    }

    @Test fun seekOptionNeedsTheBar() {
        assertFalse(flagApplies(applyPlayerPreset("driving"), PlayerFlag.CAN_SEEK))
        assertTrue(flagApplies(STANDARD_PLAYER_LAYOUT, PlayerFlag.CAN_SEEK))
    }
}
