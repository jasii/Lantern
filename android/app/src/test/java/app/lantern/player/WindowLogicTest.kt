package app.lantern.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowLogicTest {
    @Test fun landscapePhoneIsShortAndSplit() {
        assertTrue(isShortWindow(915, 411))
        assertTrue(useSplitPlayer(915, 411))
    }

    @Test fun portraitPhoneIsNeither() {
        assertFalse(isShortWindow(411, 915))
        assertFalse(useSplitPlayer(411, 915))
        assertFalse(useSplitPlayer(360, 640))
    }

    @Test fun squareOrTallWindowIsNotShort() {
        assertFalse(isShortWindow(400, 400))
        assertFalse(isShortWindow(900, 480))
    }

    @Test fun tabletSplitsEvenWhenTall() {
        assertTrue(useSplitPlayer(840, 1000))
        assertTrue(useSplitPlayer(1280, 800))
        assertFalse(useSplitPlayer(839, 1000))
    }
}

class MarqueeLogicTest {
    @Test fun removeAnimationsStopsTheMarquee() {
        assertFalse(marqueeAllowed(0f))
        assertTrue(marqueeAllowed(1f))
        assertTrue(marqueeAllowed(0.5f))
    }
}

class NoFamilyLogicTest {
    private fun me(admin: Boolean = false, households: List<HouseholdInfo> = emptyList(), active: String? = null, role: String? = null) =
        MeInfo(serverAdmin = admin, households = households, activeHouseholdId = active, householdRole = role)

    @Test fun adultWithNoHouseholdIsNotInAFamily() {
        assertTrue(hasNoFamily(me(), "admin", false))
    }

    @Test fun loadingKidAndAdminAreNot() {
        assertFalse(hasNoFamily(null, "admin", false))
        assertFalse(hasNoFamily(me(), "kid", false))
        assertFalse(hasNoFamily(me(admin = true), "admin", false))
        assertFalse(hasNoFamily(me(), "admin", true))
        assertFalse(hasNoFamily(me(active = "h1", role = "parent"), "admin", false))
    }
}

class LoginFailureTextTest {
    @Test fun serverMessageWins() {
        org.junit.Assert.assertEquals("Slow down.", loginFailureText(429, "Slow down.", "60"))
        org.junit.Assert.assertEquals("Wrong password", loginFailureText(401, "Wrong password", null))
    }

    @Test fun rateLimitWithoutWordsSaysWhenToRetry() {
        org.junit.Assert.assertEquals("Too many sign-in tries. Try again in 2 min", loginFailureText(429, null, "100"))
        org.junit.Assert.assertEquals("Login failed (500)", loginFailureText(500, " ", null))
    }
}
