package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HouseholdLogicTest {
    @Test fun onlyADifferentNameNeedsNewSignIns() {
        assertTrue(isNewName("Rowan", "Robin"))
        assertFalse(isNewName("Rowan", " rowan "))
        assertFalse(isNewName("Rowan", " "))
    }

    @Test fun limitSplitAndJoin() {
        assertEquals("" to "", splitLimit(null))
        assertEquals("1" to "30", splitLimit(90))
        assertEquals("0" to "45", splitLimit(45))
        assertNull(joinLimit("", ""))
        assertNull(joinLimit("abc", "-5"))
        assertEquals(90, joinLimit("1", "30"))
        assertEquals(45, joinLimit("", "45"))
        assertEquals(120, joinLimit("2", ""))
    }

    @Test fun limitWording() {
        assertEquals("No daily limit", limitText(null))
        assertEquals("45 min a day", limitText(45))
        assertEquals("1 h a day", limitText(60))
        assertEquals("2 h 30 min a day", limitText(150))
    }

    @Test fun chips() {
        assertEquals(listOf("No PIN", "No daily limit"), ruleChips(ChildRules(), null))
        val rules = ChildRules(
            pin = true, dailyLimitMinutes = 60, quietStart = "19:30", quietEnd = "07:00",
            storyLock = true, curated = true, requireApproval = true,
        )
        assertEquals(
            listOf("PIN on", "1 h a day", "Quiet 19:30 to 07:00", "Locked to Bear Tales", "Curated shelf", "New books need approval"),
            ruleChips(rules, "Bear Tales"),
        )
        assertTrue("Locked to one book" in ruleChips(rules, null))
        // Half a quiet range shows nothing.
        assertFalse(ruleChips(ChildRules(quietStart = "19:30"), null).any { it.startsWith("Quiet") })
    }

    @Test fun shelfReorder() {
        val shelf = listOf("a", "b", "c")
        assertEquals(listOf("b", "a", "c"), moveItem(shelf, 1, 0))
        assertEquals(listOf("a", "c", "b"), moveItem(shelf, 1, 2))
        assertEquals(shelf, moveItem(shelf, 0, -1))
        assertEquals(shelf, moveItem(shelf, 2, 5))
        assertEquals(shelf, moveItem(shelf, 9, 0))
        assertEquals(listOf("a", "b", "c", "d"), addToList(shelf, "d"))
        assertEquals(shelf, addToList(shelf, "b"))
        assertEquals(listOf("a", "c"), removeFromList(shelf, "b"))
    }

    @Test fun invites() {
        assertEquals("http://10.0.0.2:8080/invite/abc", inviteUrl("http://10.0.0.2:8080/", "abc"))
        assertEquals("https://x.test/invite/a%20b%2Fc", inviteUrl("https://x.test", "a b/c"))
        val now = 1_000_000_000_000L
        assertEquals("Expires today", expiresText(now / 1000.0 - 5, now))
        assertEquals("Expires in 1 day", expiresText(now / 1000.0 + 3600, now))
        assertEquals("Expires in 7 days", expiresText(now / 1000.0 + 7 * 86400, now))
    }

    @Test fun pinChanges() {
        assertEquals(PinChange.Keep, pinChange(false, false, ""))
        assertEquals(PinChange.Remove, pinChange(false, true, "1234"))
        assertEquals(PinChange.Keep, pinChange(true, true, ""))
        assertEquals(PinChange.Set("1234"), pinChange(true, true, " 1234 "))
        assertEquals(PinChange.Set("5678"), pinChange(true, false, "5678"))
        assertNull(pinChange(true, false, "  "))
        assertTrue(pinValid("1234"))
        assertFalse(pinValid("123"))
        assertFalse(pinValid("12a4"))
        assertFalse(pinValid("123456789"))
    }

    @Test fun tabsPerRole() {
        assertEquals(
            listOf(FamilyTab.FAMILY, FamilyTab.APPROVALS, FamilyTab.LISTENING, FamilyTab.ACCOUNT),
            familyTabs("owner", false),
        )
        assertEquals(listOf(FamilyTab.FAMILY, FamilyTab.APPROVALS, FamilyTab.LISTENING, FamilyTab.ACCOUNT), familyTabs("parent", false))
        val admin = listOf(
            FamilyTab.ADMIN_OVERVIEW, FamilyTab.ADMIN_PEOPLE, FamilyTab.ADMIN_HISTORY, FamilyTab.ADMIN_ACCOUNTS, FamilyTab.ADMIN_LIBRARY, FamilyTab.ADMIN_COLLECTIONS, FamilyTab.ADMIN_SYSTEM, FamilyTab.SERVER,
        )
        assertEquals(admin, familyTabs(null, true))
        assertEquals(FamilyTab.SERVER, familyTabs("parent", true).last())
        // Only the server admin gets the admin group; household adults keep their tabs.
        assertTrue(adminTabs(familyTabs("owner", false)).isEmpty())
        assertEquals(admin, adminTabs(familyTabs("owner", true)))
        assertEquals(familyTabs("owner", false), householdTabs(familyTabs("owner", true)))
        assertTrue(familyTabs("kid", false).isEmpty())
        // The Family screen shows household tabs only; a server admin with no household role has none.
        assertTrue(householdTabs(familyTabs(null, true)).isEmpty())
        assertTrue(householdTabs(familyTabs("parent", true)).none { it.isAdminTab })
    }

    @Test fun formChecks() {
        assertNull(childFormError("Mia", "1", "30", "19:30", "07:00", false))
        assertNull(childFormError("Mia", "", "", "", "", false))
        assertNotNull(childFormError("M", "", "", "", "", false))
        assertNotNull(childFormError("Mia", "25", "", "", "", false))
        assertNotNull(childFormError("Mia", "", "", "19:30", "", false))
        assertNotNull(childFormError("Mia", "", "", "25:00", "07:00", false))
        assertNotNull(childFormError("Mia", "", "", "", "", true))
    }

    @Test fun offlineChoiceFollowsTheShelf() {
        assertEquals(listOf("off", "shelf", "picked", "all"), offlineChoices(true).map { it.first })
        assertEquals(listOf("off", "picked", "all"), offlineChoices(false).map { it.first })
        assertEquals("all", offlineShown("shelf", false))
        assertEquals("shelf", offlineShown("shelf", true))
        assertEquals("off", offlineShown("off", false))
    }

    @Test fun appSignInNames() {
        assertEquals("River@The Smiths", appSignInName("River", "The Smiths"))
        assertEquals("River", appSignInName("River", "Us @ home"))
        assertEquals("River", appSignInName("River", ""))
    }

    @Test fun listeningForTicks() {
        val start = ListeningFor()
        val both = start.toggled("kid1", "me", true).toggled("kid2", "me", true)
        assertEquals(ListeningFor(true, listOf("kid1", "kid2")), both)
        assertEquals(ListeningFor(false, listOf("kid2")), both.toggled("me", "me", false).toggled("kid1", "me", false))
        assertTrue(both.sameAs(ListeningFor(true, listOf("kid2", "kid1"))))
        assertFalse(both.sameAs(both.copy(usesDailyTime = true)))
    }

    @Test fun ownAccountChecks() {
        assertNull(ownAccountError("Robin", true, "", "", null))
        assertNull(ownAccountError("Robin", true, "1234", "5678", ListeningFor(false, listOf("kid"))))
        assertNull(ownAccountError("Robin", false, "", "5678", ListeningFor()))
        assertEquals("Enter the new PIN too, or clear the current one.", ownAccountError("Robin", true, "1234", "", null))
        assertEquals("Enter your current PIN too.", ownAccountError("Robin", true, "", "5678", null))
        assertEquals("A PIN is 4 to 8 numbers.", ownAccountError("Robin", true, "1234", "56", null))
        assertEquals("Pick at least one person to count your listening for.", ownAccountError("Robin", true, "", "", ListeningFor(false)))
    }

    @Test fun ageFilterChip() {
        assertTrue("Books for their age" in ruleChips(ChildRules(birthday = "2019-05-31", ageFilter = true), null))
        assertFalse("Books for their age" in ruleChips(ChildRules(birthday = "2019-05-31"), null))
    }
}
