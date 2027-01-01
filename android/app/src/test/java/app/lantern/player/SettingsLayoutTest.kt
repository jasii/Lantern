package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsLayoutTest {
    @Test
    fun childSeesThemeAndSwitchProfileOnly() {
        val l = settingsLayout(locked = false, kid = true, homeDevice = true, playingStories = true, manyHouseholds = true)
        assertTrue(l.theme && l.switchProfile)
        assertFalse(l.speed || l.autoplay || l.evenVolume || l.recap || l.downloads || l.autoOpen || l.household || l.refresh || l.updates || l.signOut || l.version || l.car)
        assertFalse(l.hasDevice)
    }

    @Test
    fun onlyAnUnlockedParentChangesTheGreenButton() {
        fun layout(locked: Boolean, kid: Boolean) = settingsLayout(locked, kid, homeDevice = true, playingStories = false, manyHouseholds = false)
        assertTrue(layout(locked = false, kid = false).screenFreeGreen)
        assertFalse(layout(locked = false, kid = true).screenFreeGreen || layout(locked = true, kid = false).screenFreeGreen)
        assertTrue(layout(locked = false, kid = true).screenFree)
        assertFalse(layout(locked = true, kid = true).screenFree)
    }

    @Test
    fun childSeesSavedBooksOnlyWhereAllowed() {
        fun child(mode: String?, locked: Boolean = false) =
            settingsLayout(locked, kid = true, homeDevice = true, playingStories = false, manyHouseholds = false, childDownloads = childMayKeepBooks(mode))
        assertTrue(child("shelf").downloads && child("picked").downloads && child("all").downloads)
        assertFalse(child("off").downloads || child(null).downloads || child("shelf", locked = true).downloads)
        assertFalse(child("shelf").speed || child("shelf").autoplay || child("shelf").recap)
    }

    @Test
    fun childWithoutHomeDeviceHasNoSwitchProfile() {
        assertFalse(settingsLayout(false, true, false, false, false).hasAccount)
    }

    @Test
    fun carHelpIsForUnlockedAdultsOnly() {
        assertTrue(settingsLayout(locked = false, kid = false, homeDevice = false, playingStories = false, manyHouseholds = false).car)
        assertFalse(settingsLayout(locked = false, kid = true, homeDevice = true, playingStories = false, manyHouseholds = false).car)
        assertFalse(settingsLayout(locked = true, kid = false, homeDevice = true, playingStories = false, manyHouseholds = false).car)
        assertTrue(CAR_HELP_TEXT.startsWith("Lantern isn't from the Play Store"))
    }

    @Test
    fun licensesAreForUnlockedAdultsOnly() {
        fun licenses(locked: Boolean, kid: Boolean) = settingsLayout(locked, kid, homeDevice = true, playingStories = false, manyHouseholds = false).licenses
        assertTrue(licenses(locked = false, kid = false))
        assertFalse(licenses(locked = false, kid = true) || licenses(locked = true, kid = false))
    }

    @Test
    fun tipLinkIsForUnlockedAdultsOnly() {
        fun tip(locked: Boolean, kid: Boolean) = settingsLayout(locked, kid, homeDevice = true, playingStories = false, manyHouseholds = false).tip
        assertTrue(tip(locked = false, kid = false))
        assertFalse(tip(locked = false, kid = true) || tip(locked = true, kid = false))
    }

    @Test
    fun adultSeesEverything() {
        val l = settingsLayout(locked = false, kid = false, homeDevice = true, playingStories = true, manyHouseholds = true)
        assertTrue(l.theme && l.speed && l.autoplay && l.evenVolume && l.recap && l.downloads)
        assertTrue(l.autoOpen && l.household && l.refresh && l.updates && l.switchProfile && l.signOut && l.car)
    }

    @Test
    fun lockedScreenShowsNothing() {
        val l = settingsLayout(locked = true, kid = false, homeDevice = true, playingStories = true, manyHouseholds = true)
        assertFalse(l.theme || l.switchProfile || l.signOut || l.hasDevice || l.hasListening || l.downloads || l.car)
    }

    @Test
    fun avatarMenuGating() {
        assertEquals(AccountMenuLayout(settings = true, admin = false, family = true, switchProfile = true), accountMenuLayout(false, serverAdmin = false, parent = true))
        assertEquals(AccountMenuLayout(settings = true, admin = true, cards = true, family = true, switchProfile = true), accountMenuLayout(false, serverAdmin = true, parent = true))
        assertFalse(accountMenuLayout(false, serverAdmin = false, parent = true).cards)
        assertFalse(accountMenuLayout(true, serverAdmin = true, parent = false).cards)
        assertEquals(AccountMenuLayout(settings = false, admin = false), accountMenuLayout(true, serverAdmin = true, parent = false))
        // Family follows the old tab: adults with a household only, never for a child or under the lock.
        assertFalse(accountMenuLayout(false, serverAdmin = false, parent = false).family)
        assertFalse(accountMenuLayout(true, serverAdmin = false, parent = true).family)
        assertFalse(accountMenuLayout(false, serverAdmin = true, parent = true, hasHousehold = false).family)
        assertTrue(accountMenuLayout(false, serverAdmin = false, parent = false, homeDevice = true).switchProfile)
        assertFalse(accountMenuLayout(false, serverAdmin = false, parent = false, homeDevice = false).switchProfile)
        assertFalse(accountMenuLayout(true, serverAdmin = false, parent = false, homeDevice = true).switchProfile)
    }

    @Test
    fun supportLineIsForParentsUntilClosed() {
        assertTrue(showsSupport(locked = false, parent = true, hidden = false))
        assertFalse(showsSupport(locked = false, parent = true, hidden = true))
        assertFalse(showsSupport(locked = false, parent = true, hidden = null))
        assertFalse(showsSupport(locked = true, parent = true, hidden = false))
        assertFalse(showsSupport(locked = false, parent = false, hidden = false))
    }

    @Test
    fun switchProfileForUnlockedHouseholdAdultWithoutHomeDevice() {
        assertTrue(accountMenuLayout(false, serverAdmin = false, parent = true, hasHousehold = true, homeDevice = false).switchProfile)
        assertFalse(accountMenuLayout(false, serverAdmin = true, parent = true, hasHousehold = false, homeDevice = false).switchProfile)
        assertFalse(accountMenuLayout(true, serverAdmin = false, parent = true, hasHousehold = true, homeDevice = false).switchProfile)
        assertFalse(accountMenuLayout(false, serverAdmin = false, parent = false, hasHousehold = true, homeDevice = false).switchProfile)
        assertTrue(settingsLayout(false, kid = false, homeDevice = false, playingStories = false, manyHouseholds = false).switchProfile)
        assertFalse(settingsLayout(false, kid = false, homeDevice = false, playingStories = false, manyHouseholds = false, hasHousehold = false).switchProfile)
        assertFalse(settingsLayout(true, kid = false, homeDevice = false, playingStories = false, manyHouseholds = false).switchProfile)
        assertFalse(settingsLayout(false, kid = true, homeDevice = false, playingStories = false, manyHouseholds = false).switchProfile)
        // The auto-open row stays tied to the home device alone.
        assertFalse(settingsLayout(false, kid = false, homeDevice = false, playingStories = false, manyHouseholds = false).autoOpen)
    }
}
