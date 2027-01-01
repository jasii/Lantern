package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordLogicTest {
    private fun problem(password: String, name: String = "Emma") = chosenPasswordProblem(password, name)

    @Test fun acceptsAPasswordThatFollowsTheRule() {
        assertNull(problem("Quiet-harbour"))
        assertNull("very short names are part of ordinary words", problem("Quiet-boats", "Bo"))
    }

    @Test fun namesEverythingThatIsMissing() {
        assertEquals("The password needs at least 8 characters, a capital letter and a special character such as ! or ?.", problem("abc"))
        assertEquals("The password needs a lower-case letter.", problem("QUIET-HARBOUR"))
        assertEquals("The password needs a special character such as ! or ?.", problem("QuietHarbour7"))
        assertEquals("The app password needs at least 8 characters.", chosenPasswordProblem("Quiet7-", "Emma", "The app password"))
    }

    @Test fun spacesAndAccentsAreNotSpecialCharacters() {
        assertTrue(problem("Quiet Harbour")!!.contains("special character"))
        assertTrue(problem("QuietHarbo\u0301ur")!!.contains("special character"))
    }

    @Test fun refusesTheNameHoweverItIsWritten() {
        val expected = "The password can't contain the name used to sign in."
        assertEquals(expected, problem("Hi-eMMa-77"))
        assertEquals(expected, problem("Em-ma-Quiet"))
        assertEquals(expected, problem("Quiet-smith", "Emma Smith"))
    }

    @Test fun changeFormChecks() {
        fun change(current: String, new: String, repeat: String = new) = passwordChangeProblem(current, new, repeat, "Emma")
        assertNull(change("old-password", "Quiet-harbour"))
        assertEquals("Enter your current password.", change("", "Quiet-harbour"))
        assertTrue(change("old-password", "short")!!.startsWith("The new password needs at least 8"))
        assertEquals("The new password must be different from the current one.", change("Quiet-harbour", "Quiet-harbour"))
        assertEquals("The two new passwords don't match.", change("old-password", "Quiet-harbour", "Quiet-harbor"))
    }
}
