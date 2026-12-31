package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FamilyLogicTest {
    private fun p(id: String, name: String, role: String = "kid") = Profile(id, name, role)

    @Test fun parentColourWins() {
        assertEquals("#123abc", profileColorHex(Profile("1", "Mia", color = "#123abc")))
    }

    @Test fun badColourFallsBackSteadily() {
        val a = profileColorHex(Profile("1", "Mia", color = "red"))
        assertEquals(a, profileColorHex(Profile("2", "MIA")))
        assertTrue(a.matches(Regex("^#[0-9a-f]{6}$")))
    }

    @Test fun fallbackMatchesWeb() {
        // "a": h = 7*31 + 97 = 314; 314 % 8 = 2 -> #2f9e44
        assertEquals("#2f9e44", profileColorHex(Profile("1", "a")))
    }

    @Test fun aPictureIsAtMostThreeSymbols() {
        val family = "👨\u200D👩\u200D👧\u200D👦"
        assertEquals("$family👍🏽🇫🇷", cleanGlyphs("$family 👍🏽 🇫🇷 🚀"))
        assertEquals("🇫🇷🇩🇪🇮🇹", cleanGlyphs("🇫🇷🇩🇪🇮🇹🇪🇸"))
        assertEquals("❤️🦊", cleanGlyphs("❤️🦊"))
        assertEquals("Ava", profileGlyph(Profile("1", "Mia", avatar = "Avatar")))
        assertTrue(glyphShare("🦊🐻🐼") < glyphShare(family))
    }

    @Test fun glyph() {
        assertEquals("🦊", profileGlyph(Profile("1", "Mia", avatar = " 🦊 ")))
        assertEquals("M", profileGlyph(Profile("1", "mia")))
        assertEquals("?", profileGlyph(Profile("1", "  ")))
    }

    @Test fun adultsFirstThenByName() {
        val sorted = orderProfiles(listOf(p("1", "Zed"), p("2", "bo", "parent"), p("3", "Amy"), p("4", "Ann", "owner")))
        assertEquals(listOf("Ann", "bo", "Amy", "Zed"), sorted.map { it.username })
    }

    @Test fun roleLabels() {
        assertEquals("Owner", roleLabel("owner"))
        assertEquals("Parent", roleLabel("parent"))
        assertEquals("Child", roleLabel("kid"))
    }

    @Test fun retryAfterRoundsUp() {
        assertEquals("Try again in 1 min", retryAfterText("30"))
        assertEquals("Try again in 1 min", retryAfterText("60"))
        assertEquals("Try again in 2 min", retryAfterText("61"))
        assertEquals("Try again in 15 min", retryAfterText("900"))
        assertEquals("Try again in a little while", retryAfterText(null))
        assertEquals("Try again in a little while", retryAfterText("soon"))
        assertEquals("Try again in a little while", retryAfterText("0"))
    }

    @Test fun failureText() {
        assertEquals("Too many tries. Try again in 3 min", pinFailureText(429, "x", "170"))
        assertEquals("Incorrect PIN", pinFailureText(403, "Incorrect PIN", null))
        assertEquals("PIN required", pinFailureText(403, "PIN required", null))
        assertEquals("Incorrect PIN", pinFailureText(403, null, null))
        assertEquals("Couldn't do that. Try again.", pinFailureText(500, "", null))
    }

    @Test fun autoProfileDecision() {
        val list = listOf(p("1", "Mia"), p("2", "Dad", "owner"))
        assertEquals("2", autoProfileFor("2", list, suppressed = false)?.id)
        assertNull(autoProfileFor("2", list, suppressed = true))
        assertNull(autoProfileFor(null, list, suppressed = false))
        assertNull(autoProfileFor("9", list, suppressed = false))
        assertTrue(autoProfileGone("9", list))
        assertFalse(autoProfileGone("2", list))
        assertFalse(autoProfileGone(null, list))
    }

    @Test fun pinKeys() {
        assertEquals("1", pinAfterKey("", '1'))
        assertEquals("12345678", pinAfterKey("12345678", '9'))
        assertEquals("12", pinAfterKey("12", 'x'))
    }

    @Test fun adultsManage() {
        assertTrue(canManageFamily("admin"))
        assertTrue(canManageFamily("parent"))
        assertFalse(canManageFamily("kid"))
        assertFalse(canManageFamily(""))
        assertFalse(canManageFamily(null))
    }

    @Test fun householdLineShowsRole() {
        assertEquals("Ann's family · Owner", householdLine(HouseholdInfo("h", "Ann's family", "owner")))
    }

    @Test fun accountLine() {
        assertEquals("Owner", accountLabel("admin", "owner", true))
        assertEquals("Admin", accountLabel("admin", null, true))
        assertEquals("Child", accountLabel("kid", null, false))
        assertEquals("Parent", accountLabel("parent", null, false))
    }

    @Test fun amoledIsPureBlack() {
        assertEquals(androidx.compose.ui.graphics.Color(0xFF000000), lanternPaletteFor(AppThemeMode.AMOLED).bg)
        assertTrue(AppThemeMode.entries.containsAll(listOf(AppThemeMode.LIGHT, AppThemeMode.DARK, AppThemeMode.NIGHT, AppThemeMode.AMOLED)))
    }

    // ---- Opening a child with no connection ----

    private fun kid(id: String = "k1", name: String = "Mia", pin: Boolean = false) = Profile(id, name, "kid", hasPin = pin)
    private fun kidUser(id: String = "k1", vol: Int = 70) = LanternUser(id, "Mia", "kid", vol)

    @Test fun signedInRule() {
        assertEquals("u1", signedInId(true, "u1", null))
        assertEquals("u1", signedInId(false, "u1", "u1"))
        assertNull(signedInId(false, "u1", null))
        // A child chosen offline is not the person the saved account belongs to.
        assertNull(signedInId(false, "u1", "u2"))
        assertNull(signedInId(true, null, null))
        assertNull(signedInId(false, null, "u1"))
    }

    @Test fun eligibleChildWithoutPinAndSavedBooks() {
        assertTrue(offlineEligible(kid(), kidUser(), hasUsableBooks = true))
    }

    @Test fun pinStaysLockedOffline() {
        assertFalse(offlineEligible(kid(pin = true), kidUser(), hasUsableBooks = true))
    }

    @Test fun adultsStayLockedOffline() {
        assertFalse(offlineEligible(Profile("p1", "Dad", "parent"), kidUser("p1"), hasUsableBooks = true))
        assertFalse(offlineEligible(Profile("p1", "Mum", "owner"), kidUser("p1"), hasUsableBooks = true))
    }

    @Test fun noBooksNoEntry() {
        assertFalse(offlineEligible(kid(), kidUser(), hasUsableBooks = false))
    }

    @Test fun noCachedAccountNoEntry() {
        assertFalse(offlineEligible(kid(), null, hasUsableBooks = true))
        assertFalse(offlineEligible(kid(), kidUser("other"), hasUsableBooks = true))
        assertFalse(offlineEligible(null, kidUser(), hasUsableBooks = true))
    }

    @Test fun booksNeedTheirStoredRules() {
        assertTrue(savedBooksUsable(2, manifestParsable = true))
        // Without the manifest a child's limits are unknown, and unknown is not "no limits".
        assertFalse(savedBooksUsable(2, manifestParsable = false))
        assertFalse(savedBooksUsable(0, manifestParsable = true))
    }

    @Test fun cacheKeepsOnlyChildrenOfTheNewList() {
        val a = kidUser("a")
        val b = kidUser("b")
        val cache = FamilyCache(emptyList(), mapOf("a" to a, "b" to b))
        val next = cache.withProfiles(listOf(kid("a"), Profile("p", "Dad", "parent")))
        assertEquals(mapOf("a" to a), next.users)
        assertEquals(2, next.profiles.size)
    }

    @Test fun cacheRemembersChildrenOnly() {
        val adult = LanternUser("p", "Dad", "parent", 100)
        assertEquals(FamilyCache(), FamilyCache().withUser(adult))
        val k = kidUser()
        assertEquals(k, FamilyCache().withUser(k).users["k1"])
        // The newest account of a child wins, so the volume cap stays current.
        assertEquals(40, FamilyCache().withUser(k).withUser(k.copy(maxVolume = 40)).users["k1"]?.maxVolume)
    }

    @Test fun pickerLines() {
        assertEquals("No connection. Children without a PIN can open their saved books.", offlinePickerLine(true))
        assertEquals("No connection. Try again when you're back online.", offlinePickerLine(false))
    }

    @Test fun tapMessages() {
        assertNull(offlineTapMessage(kid(), true))
        assertEquals("Mia needs a connection to sign in.", offlineTapMessage(kid(pin = true), false))
        assertEquals("Dad needs a connection to sign in.", offlineTapMessage(Profile("p", "Dad", "parent"), false))
        assertEquals("Mia has no saved books on this device.", offlineTapMessage(kid(), false))
    }

    @Test fun dimmedTileSaysWhy() {
        assertNull(offlineTileState(true))
        assertEquals("Needs a connection", offlineTileState(false))
    }

    @Test fun cachedProfilesOnlyForNetworkFailures() {
        val list = listOf(kid())
        assertTrue(showsCachedProfiles(java.io.IOException("down"), list))
        assertFalse(showsCachedProfiles(java.io.IOException("down"), emptyList()))
        assertFalse(showsCachedProfiles(FamilyException(500, "x"), list))
        assertFalse(showsCachedProfiles(null, list))
    }
}
