package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InviteLogicTest {
    private fun info(kind: String = "new_household", name: String? = null, valid: Boolean = true, status: String = "valid") =
        InviteLookup(kind, name, valid, status)

    @Test fun parsesAFullLink() {
        assertEquals(InviteRef("abc_DEF-123", "https://home.example"), parseInviteInput("https://home.example/invite/abc_DEF-123"))
        assertEquals(InviteRef("tok", "http://10.0.0.5:8080"), parseInviteInput("  http://10.0.0.5:8080/invite/tok/?x=1#y \n"))
        assertEquals(InviteRef("tok", "https://home.example"), parseInviteInput("https://home.example/lantern/invite/tok"))
    }

    @Test fun parsesAPathOrBareToken() {
        assertEquals(InviteRef("tok", null), parseInviteInput("/invite/tok"))
        assertEquals(InviteRef("tok", null), parseInviteInput("invite/tok"))
        assertEquals(InviteRef("abc-123_x", null), parseInviteInput("abc-123_x"))
    }

    @Test fun decodesEscapedTokens() {
        assertEquals("a-b", parseInviteInput("https://h.example/invite/a%2Db")?.token)
        assertNull(parseInviteInput("https://h.example/invite/a%20b"))
    }

    @Test fun refusesWhatIsNotAnInvite() {
        assertNull(parseInviteInput(""))
        assertNull(parseInviteInput("   "))
        assertNull(parseInviteInput("https://home.example/"))
        assertNull(parseInviteInput("https://home.example/invite/"))
        assertNull(parseInviteInput("https://home.example/library/tok"))
        assertNull(parseInviteInput("two words"))
        assertNull(parseInviteInput("a/b"))
    }

    @Test fun lookupFailures() {
        assertEquals("This link is not valid. Ask for a new one.", inviteLookupFailure(404, null))
        assertEquals("Too many tries. Try again in 2 min", inviteLookupFailure(429, "90"))
        assertEquals("Too many tries. Try again in a little while", inviteLookupFailure(429, null))
        assertEquals("Couldn't open this link. Try again in a moment.", inviteLookupFailure(500, null))
    }

    @Test fun acceptFailures() {
        assertEquals("Too many tries. Try again in 1 min", inviteAcceptFailure(429, "Nope", "5"))
        assertEquals("This link has already been used", inviteAcceptFailure(410, "This link has already been used", null))
        assertEquals("This link can't be used any more.", inviteAcceptFailure(410, null, null))
        assertEquals("Username already exists. Sign in first, then open the link.", inviteAcceptFailure(409, "Username already exists. Sign in first, then open the link.", null))
        assertEquals("Couldn't use this link. Try again.", inviteAcceptFailure(500, "", null))
    }

    @Test fun problemsForLinksThatCannotBeUsed() {
        assertNull(inviteProblem(info()))
        assertEquals("This link has already been used. Ask for a new one.", inviteProblem(info(valid = false, status = "used")))
        assertEquals("This link has expired. Ask for a new one.", inviteProblem(info(valid = false, status = "expired")))
    }

    @Test fun wordingFollowsTheKind() {
        val join = info("join_parent", "The Smiths")
        assertEquals("Join The Smiths", inviteHeading(join))
        assertEquals("Join a family", inviteHeading(info("join_parent")))
        assertEquals("Create account and join", inviteSubmitLabel(join))
        assertFalse(inviteAsksName(join))

        val preset = info(name = "Oak House")
        assertEquals("You're invited to run Oak House", inviteHeading(preset))
        assertFalse(inviteAsksName(preset))

        val open = info()
        assertEquals("Set up your family", inviteHeading(open))
        assertTrue(inviteAsksName(open))
        assertEquals("Create account", inviteSubmitLabel(open))
    }

    @Test fun formChecks() {
        val open = info()
        assertEquals("Enter a family name.", inviteFormProblem(open, "sam", "Quiet-harbour", "1234", " "))
        assertEquals("Your name needs at least 2 characters.", inviteFormProblem(open, " s ", "Quiet-harbour", "1234", "Home"))
        assertTrue(inviteFormProblem(open, "sam", "", "1234", "Home")!!.startsWith("The password needs at least 8 characters"))
        assertEquals("The PIN is 4 to 8 numbers.", inviteFormProblem(open, "sam", "Quiet-harbour", "123", "Home"))
        assertEquals("The PIN is 4 to 8 numbers.", inviteFormProblem(open, "sam", "Quiet-harbour", "12a4", "Home"))
        assertNull(inviteFormProblem(open, "sam", "Quiet-harbour", "1234", "Home"))
        // A joining link never asks for a household name.
        assertNull(inviteFormProblem(info("join_parent", "X"), "sam", "Quiet-harbour", "12345678", ""))
    }
}
