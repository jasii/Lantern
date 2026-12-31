package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardSubmissionsLogicTest {
    private val modes = listOf(null, "off", "ask", "auto")

    /** May this person add cards, for each mode in [modes]. Locked and child are never a "parent". */
    private fun may(role: String?, serverAdmin: Boolean = false, locked: Boolean = false) =
        modes.map { mayAddCards(serverAdmin, canManageFamily(role) && !locked, it) }

    @Test fun whoMayAddInEveryRoleAndMode() {
        val never = listOf(false, false, false, false)
        val byMode = listOf(false, false, true, true)
        val always = listOf(true, true, true, true)
        for (role in listOf("owner", "parent")) {
            assertEquals(byMode, may(role))
            assertEquals(never, may(role, locked = true))
        }
        assertEquals(always, may("admin", serverAdmin = true))
        assertEquals(always, may("owner", serverAdmin = true))
        assertEquals(never, may("admin", serverAdmin = true, locked = true))
        assertEquals(never, may("kid"))
        assertEquals(never, may(null))
    }

    @Test fun menuAndRestoreFollowTheSameRule() {
        for (mode in modes) {
            val expected = mode == "ask" || mode == "auto"
            val menu = accountMenuLayout(false, serverAdmin = false, parent = true, addCards = mode)
            assertEquals(expected, menu.cards)
            assertFalse(menu.admin)
            assertFalse(accountMenuLayout(true, serverAdmin = false, parent = false, addCards = mode).cards)
            val open = OpenScreens(cards = true)
            assertEquals(expected, restoredScreens(open, "u", "u", "parent", false, false, mode).cards)
            assertFalse(restoredScreens(open, "u", "u", "parent", true, false, mode).cards)
            assertFalse(restoredScreens(open, "u", "u", "kid", false, false, mode).cards)
        }
    }

    @Test fun settingFromTheServer() {
        assertNull(parseAddCards(null))
        assertEquals("ask", parseAddCards("ask"))
        assertEquals("auto", parseAddCards("auto"))
        assertEquals("off", parseAddCards("off"))
        assertEquals("off", parseAddCards("something new"))
    }

    @Test fun approvalOnlyForParentsInAskMode() {
        assertTrue(needsApproval(false, "ask"))
        assertFalse(needsApproval(true, "ask"))
        assertFalse(needsApproval(false, "auto"))
    }

    @Test fun parentsGetOnlyTheirOwnPages() {
        assertEquals(listOf(CardsPage.CREATE), newCardRows(serverAdmin = false).map { it.page })
        assertEquals(4, newCardRows(serverAdmin = true).size)
        for (page in CardsPage.values()) {
            assertEquals(page, allowedCardsPage(page, serverAdmin = true))
            assertEquals(if (page == CardsPage.CREATE) page else CardsPage.START, allowedCardsPage(page, serverAdmin = false))
        }
    }

    private fun sent(title: String = "", status: String = "waiting", reason: String = "") =
        CardSubmission("s1", "share", title, "", 2, 90.0, status, reason)

    @Test fun sentCardWords() {
        assertEquals("Original card", submissionTitle(sent()))
        assertEquals("Frog", submissionTitle(sent("Frog")))
        assertEquals("Waiting for approval", submissionStatusText("waiting"))
        assertEquals("Added", submissionStatusText("approved"))
        assertEquals("Not added", submissionStatusText("declined"))
        assertEquals("Reason: Too loud", declineReasonLine(sent(status = "declined", reason = " Too loud ")))
        assertEquals("", declineReasonLine(sent(status = "declined")))
        assertEquals("2 tracks · 1 min 30 s", cardLengthLine(2, 90.0))
        assertEquals("", cardLengthLine(0, 0.0))
        assertEquals("Sent by Ann · Smiths", senderLine(sent().copy(sender = "Ann", household = "Smiths")))
        assertEquals("", senderLine(sent()))
    }

    @Test fun reviewWords() {
        assertEquals(300, declineReason("a".repeat(400)).length)
        assertEquals("0:05", playerClock(5_000))
        assertEquals("12:30", playerClock(750_000))
        assertEquals("1:02:03", playerClock(3_723_000))
        assertEquals("Cards waiting for you (2)", waitingTitle(2))
        assertNull(waitingBadge(0))
        assertEquals("3", waitingBadge(3))
        assertEquals("99+", waitingBadge(100))
    }

    @Test fun waitingJobIsASuccess() {
        for (kind in listOf("create", "original")) {
            val job = ImportJob(
                id = "j", sourceId = "", status = "done", kind = kind, total = 1, done = 1,
                counts = JobCounts(0, 0, 0), items = emptyList(), batchCollection = null, households = emptyList(),
                results = listOf(JobResult("i", "", "waiting", null, "c", null)),
            )
            assertTrue(jobWaiting(job))
            assertEquals(SENT_FOR_APPROVAL, jobStatusText(job))
            assertFalse(jobFailed(job))
            assertEquals("", openableSlug(job))
            assertNull(originalCardSlug(job))
        }
    }
}
