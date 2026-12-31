package app.lantern.player

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RestTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val en = Locale.US
    private val now = Instant.parse("2026-12-19T20:00:00Z") // 21:00 in Berlin

    @Test
    fun parsesRestFromMe() {
        val r = parseRest("quiet_hours", "2026-12-20T07:00:00+01:00")!!
        assertEquals(RestReason.QUIET_HOURS, r.reason)
        assertEquals(Instant.parse("2026-12-20T06:00:00Z"), r.until)
        assertEquals(RestReason.DAILY_LIMIT, parseRest("daily_limit", "2026-12-20T00:00:00Z")!!.reason)
    }

    @Test
    fun rejectsUnknownOrBroken() {
        assertNull(parseRest("bedtime", "2026-12-20T07:00:00+01:00"))
        assertNull(parseRest("quiet_hours", "not a time"))
        assertNull(parseRest("quiet_hours", null))
        assertNull(parseRest(null, null))
    }

    @Test
    fun parsesTheForbiddenBody() {
        val body = """{"detail":"rest","reason":"daily_limit","until":"2026-12-20T00:00:00+01:00"}"""
        val r = parseRestBody(body)!!
        assertEquals(RestReason.DAILY_LIMIT, r.reason)
        assertEquals(Instant.parse("2026-12-19T23:00:00Z"), r.until)
    }

    @Test
    fun otherForbiddenBodiesAreNotRest() {
        assertNull(parseRestBody("""{"detail":"Forbidden"}"""))
        assertNull(parseRestBody("""{"detail":"rest"}"""))
        assertNull(parseRestBody("""{"detail":"rest","reason":"quiet_hours"}"""))
        assertNull(parseRestBody(""))
        assertNull(parseRestBody(null))
        assertNull(parseRestBody("<html>403</html>"))
    }

    @Test
    fun labelSameDayTomorrowAndLater() {
        val today = Instant.parse("2026-12-19T21:30:00Z") // 22:30 Berlin, same day
        val tomorrow = Instant.parse("2026-12-20T06:00:00Z") // 07:00 next day
        val later = Instant.parse("2026-12-22T06:00:00Z") // Tuesday
        assertEquals("10:30 PM", whenOpens(today, now, zone, en))
        assertEquals("tomorrow at 7:00 AM", whenOpens(tomorrow, now, zone, en))
        assertEquals("Tuesday at 7:00 AM", whenOpens(later, now, zone, en))
    }

    @Test
    fun copyMatchesTheWeb() {
        val quiet = restCopy(Rest(RestReason.QUIET_HOURS, Instant.parse("2026-12-20T06:00:00Z")), now, zone, en)
        assertEquals("Time to rest", quiet.title)
        assertEquals("Stories are sleeping now. They wake up at tomorrow at 7:00 AM.", quiet.message)
        val limit = restCopy(Rest(RestReason.DAILY_LIMIT, Instant.parse("2026-12-19T23:00:00Z")), now, zone, en)
        assertEquals("That's enough for today", limit.title)
        assertEquals("You've listened a lot today. Stories are back tomorrow at 12:00 AM.", limit.message)
    }

    @Test
    fun waitNeverNegativeAndBounded() {
        val past = Rest(RestReason.QUIET_HOURS, now.minusSeconds(60))
        assertEquals(0L, msUntilOpen(past, now))
        assertEquals(5_000L, nextRestCheckMs(past, now))
        val soon = Rest(RestReason.QUIET_HOURS, now.plusSeconds(60))
        assertEquals(61_000L, nextRestCheckMs(soon, now))
        val far = Rest(RestReason.DAILY_LIMIT, now.plusSeconds(10 * 3600))
        assertEquals(3_600_000L, nextRestCheckMs(far, now))
    }
}
