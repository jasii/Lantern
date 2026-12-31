package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerHouseholdsLogicTest {
    private fun household(owner: String? = "ann", adults: Int = 2, children: Int = 1) =
        AdminHousehold("h1", "Smiths", owner, adults, children, 0.0)

    @Test fun waitingKeepsOnlyNamedLinks() {
        val named = WaitingHousehold("a", "Smiths", 1.0, 2.0)
        val unnamed = WaitingHousehold("b", "  ", 1.0, 2.0)
        assertEquals(listOf(named), waitingOnly(listOf(named, unnamed)))
    }

    @Test fun parentsExcludeOwnerChildrenAndOtherHouseholds() {
        val users = listOf(
            AdminAccount("1", "ann", listOf(HouseholdInfo("h1", "Smiths", "owner"))),
            AdminAccount("2", "bob", listOf(HouseholdInfo("h1", "Smiths", "parent"), HouseholdInfo("h2", "Joneses", "owner"))),
            AdminAccount("3", "cy", listOf(HouseholdInfo("h2", "Joneses", "parent"))),
            AdminAccount("4", "kid", listOf(HouseholdInfo("h1", "Smiths", "kid"))),
        )
        assertEquals(listOf("bob"), parentsOf(users, "h1").map { it.username })
        assertEquals(listOf("cy"), parentsOf(users, "h2").map { it.username })
        assertEquals(emptyList<Profile>(), parentsOf(users, "h3"))
    }

    @Test fun rowWording() {
        assertEquals("ann", ownerLabel(household()))
        assertEquals("None", ownerLabel(household(owner = null)))
        assertEquals("None", ownerLabel(household(owner = " ")))
        assertEquals("2 adults · 1 child", headCounts(2, 1))
        assertEquals("1 adult · 0 children", headCounts(1, 0))
    }

    private fun account(id: String, role: String, vararg families: Pair<String, String>) = ServerAccount(
        id, id, role, true, false, 85, null, null, null, false, null, null, 0.0, null, null, null, 0, 0.0, 0, emptyList(),
        households = families.map { (h, r) -> HouseholdInfo(h, h, r) },
    )

    @Test fun accountsGroupedByFamily() {
        val smiths = household()
        val joneses = AdminHousehold("h2", "Joneses", null, 1, 0, 0.0)
        val ann = account("ann", "admin", "h1" to "owner")
        val bob = account("bob", "parent", "h1" to "parent", "h2" to "owner")
        val kid = account("kid", "kid", "h1" to "kid")
        val loner = account("loner", "parent")
        val stale = account("stale", "parent", "gone" to "parent")

        val groups = groupByFamily(listOf(smiths, joneses), listOf(kid, bob, loner, ann, stale))
        assertEquals(listOf("h1", "h2", null), groups.map { it.family?.id })
        assertEquals(listOf(listOf("kid", "bob", "ann"), listOf("bob"), listOf("loner", "stale")), groups.map { g -> g.accounts.map { it.id } })
        // A family without accounts still shows; the last group goes when everybody has a family.
        assertEquals(listOf("h1", "h2"), groupByFamily(listOf(smiths, joneses), listOf(ann)).map { it.family?.id })
        assertEquals(listOf(null), groupByFamily(emptyList(), listOf(loner)).map { it.family?.id })
    }

    @Test fun rolesInAFamily() {
        val bob = account("bob", "parent", "h1" to "parent", "h2" to "owner")
        assertEquals("Parent", roleInFamily(bob, "h1"))
        assertEquals("Owner", roleInFamily(bob, "h2"))
        assertEquals("Admin · Owner", roleInFamily(account("ann", "admin", "h1" to "owner"), "h1"))
        assertEquals("Child", roleInFamily(account("kid", "kid", "h1" to "kid"), "h1"))
        assertEquals("Admin", roleInFamily(account("x", "admin"), null))
    }

    @Test fun familySummaries() {
        assertEquals("2 adults · 1 child", familySummary(household()))
        assertEquals("2 adults · 1 child · No owner", familySummary(household(owner = null)))
    }

    @Test fun nameRule() {
        assertNotNull(householdNameError("   "))
        assertNull(householdNameError(" Smiths "))
        assertNull(householdNameError("a".repeat(60)))
        assertNotNull(householdNameError("a".repeat(61)))
    }

    @Test fun ownerNowRules() {
        assertNull(ownerNowError("Smiths", "ann", "Quiet-harbour", "1234"))
        assertEquals("Family name must be 1 to 60 characters", ownerNowError("", "ann", "Quiet-harbour", "1234"))
        assertEquals("Username must be 2 to 40 characters", ownerNowError("S", "a", "Quiet-harbour", "1234"))
        assertTrue(ownerNowError("S", "ann", "short", "1234")!!.startsWith("The password needs at least 8 characters"))
        assertEquals("PIN must be 4 to 8 digits", ownerNowError("S", "ann", "Quiet-harbour", "12"))
        assertEquals("PIN must be 4 to 8 digits", ownerNowError("S", "ann", "Quiet-harbour", "12ab"))
    }

    @Test fun messages() {
        assertEquals("You're invited to run Smiths on Lantern: https://x/invite/t", ownerInviteMessage("Smiths", "https://x/invite/t"))
        assertEquals(
            "This deletes Smiths and its 1 child, with their listening history. The adults keep their accounts. It can't be undone.",
            deleteWarning(household()),
        )
    }

    @Test fun deleteNeedsExactName() {
        assertEquals(true, deleteConfirmed("Smiths", household()))
        assertEquals(false, deleteConfirmed("smiths", household()))
        assertEquals(false, deleteConfirmed("", household()))
    }
}
