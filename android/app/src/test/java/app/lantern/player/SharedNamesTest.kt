package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedNamesTest {
    @Test fun readsTextDetail() {
        val d = parseErrorDetail("""{"detail":"Someone in this family already uses that name"}""")
        assertNull(d.code)
        assertEquals("Someone in this family already uses that name", d.message)
    }

    @Test fun readsObjectDetail() {
        val d = parseErrorDetail("""{"detail":{"code":"family_required","message":"Enter your family name too."}}""")
        assertEquals("family_required", d.code)
        assertEquals("Enter your family name too.", d.message)
    }

    @Test fun readsEscapesAndBadBodies() {
        assertEquals("It's \"fine\"\nok é", parseErrorDetail("""{"detail":"It's \"fine\"\nok \u00e9"}""").message)
        assertNull(parseErrorDetail(null).message)
        assertNull(parseErrorDetail("").message)
        assertNull(parseErrorDetail("<html>502</html>").message)
        assertNull(parseErrorDetail("""{"detail":[{"msg":"x"}]}""").message)
    }

    @Test fun familyRequiredAsksForTheFamily() {
        val body = """{"detail":{"code":"family_required","message":"Enter your family name too."}}"""
        val e = loginFailure(409, body, null)
        assertTrue(e is FamilyNameNeeded)
        assertEquals("Enter your family name too.", friendlyError(e))
    }

    @Test fun ambiguousShowsItsMessageAsTheError() {
        val body = """{"detail":{"code":"family_ambiguous","message":"Ask your server admin for help signing in."}}"""
        val e = loginFailure(409, body, null)
        assertTrue(e !is FamilyNameNeeded)
        assertEquals("Ask your server admin for help signing in.", friendlyError(e))
    }

    @Test fun otherFailuresStayPlain() {
        assertEquals("Wrong name or password", friendlyError(loginFailure(401, """{"detail":"Wrong name or password"}""", null)))
        assertEquals("Login failed (401)", loginFailure(401, "", null).message)
        assertEquals("Too many sign-in tries. Try again in 2 min", friendlyError(loginFailure(429, null, "100")))
        // Never raw JSON on screen, even if the object has no message.
        assertEquals("Login failed (409)", loginFailure(409, """{"detail":{"code":"x"}}""", null).message)
    }

    @Test fun familiesShownBesideAPerson() {
        assertEquals("", familiesText(emptyList()))
        assertEquals("Smith, Jones", familiesText(listOf("Smith", " ", "Jones")))
        val p = PersonRow("1", "Emma", "kid", true, 0, 0.0, emptyList(), null, families = listOf("Smith"))
        assertEquals("Child · Smith", personSub(p))
        assertEquals("Child", personSub(p.copy(families = emptyList())))
    }

    @Test fun peopleSearchAlsoFindsTheFamily() {
        val a = PersonRow("1", "Emma", "kid", true, 1, 1.0, emptyList(), null, families = listOf("Smith"))
        val b = PersonRow("2", "Emma", "kid", true, 1, 1.0, emptyList(), null, families = listOf("Jones"))
        assertEquals(listOf("1", "2"), filterPeople(listOf(a, b), "emma", PeopleSort.NAME).map { it.id })
        assertEquals(listOf("2"), filterPeople(listOf(a, b), "jon", PeopleSort.NAME).map { it.id })
    }
}
