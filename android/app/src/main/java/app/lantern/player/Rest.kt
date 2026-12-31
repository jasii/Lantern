package app.lantern.player

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Why listening is closed for a kid right now, and when it opens again.
 * Mirrors `frontend/src/lib/rest.ts`; the server sends the same shape in `/api/auth/me` (`rest`)
 * and in the body of a 403 `{"detail":"rest", "reason", "until"}`.
 */
data class Rest(val reason: RestReason, val until: Instant)

/** [OFFLINE_EXPIRED] is local only: a child's offline rules are too old to trust until the device reconnects. */
enum class RestReason { QUIET_HOURS, DAILY_LIMIT, OFFLINE_EXPIRED }

/** Reads `reason` and `until` (ISO time with offset). Anything else is not a rest. */
fun parseRest(reason: String?, until: String?): Rest? {
    val why = when (reason) {
        "quiet_hours" -> RestReason.QUIET_HOURS
        "daily_limit" -> RestReason.DAILY_LIMIT
        else -> return null
    }
    val at = parseInstant(until) ?: return null
    return Rest(why, at)
}

private fun parseInstant(value: String?): Instant? {
    if (value.isNullOrBlank()) return null
    return runCatching { java.time.OffsetDateTime.parse(value).toInstant() }.getOrNull()
        ?: runCatching { Instant.parse(value) }.getOrNull()
}

private val JSON_STRING_FIELD = Regex("\"(\\w+)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

/**
 * The 403 body of a refused stream: `{"detail":"rest","reason":"quiet_hours","until":"..."}`.
 * Null for any other body, so other 403s stay ordinary load errors.
 */
fun parseRestBody(body: String?): Rest? {
    if (body.isNullOrBlank()) return null
    val fields = JSON_STRING_FIELD.findAll(body).associate { it.groupValues[1] to it.groupValues[2].replace("\\/", "/") }
    if (fields["detail"] != "rest") return null
    return parseRest(fields["reason"], fields["until"])
}

/** "7:00 AM", "tomorrow at 7:00 AM", or a weekday when it is further away (web `whenOpens`). */
fun whenOpens(
    until: Instant,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    val at = until.atZone(zone)
    val clock = DateTimeFormatter.ofPattern("h:mm a", locale).format(at)
    val days = ChronoUnit.DAYS.between(now.atZone(zone).toLocalDate(), at.toLocalDate())
    return when {
        days <= 0 -> clock
        days == 1L -> "tomorrow at $clock"
        else -> "${at.dayOfWeek.getDisplayName(TextStyle.FULL, locale)} at $clock"
    }
}

data class RestCopy(val title: String, val message: String)

/** The wording of the web `restCopy`. */
fun restCopy(
    rest: Rest,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): RestCopy {
    val whenText = whenOpens(rest.until, now, zone, locale)
    return when (rest.reason) {
        RestReason.QUIET_HOURS -> RestCopy("Time to rest", "Stories are sleeping now. They wake up at $whenText.")
        RestReason.DAILY_LIMIT -> RestCopy("That's enough for today", "You've listened a lot today. Stories are back $whenText.")
        RestReason.OFFLINE_EXPIRED -> RestCopy("Time to reconnect", "Connect to the internet for a moment, then stories are back.")
    }
}

/** Milliseconds until listening opens again, never negative. */
fun msUntilOpen(rest: Rest, now: Instant = Instant.now()): Long =
    maxOf(0L, rest.until.toEpochMilli() - now.toEpochMilli())

/**
 * How long the rest screen waits before asking the server again: until the closing time plus a second,
 * never under 5 s (so a clock that runs ahead does not hammer the server) and never over an hour.
 */
fun nextRestCheckMs(rest: Rest, now: Instant = Instant.now()): Long =
    (msUntilOpen(rest, now) + 1_000L).coerceIn(5_000L, 60 * 60_000L)

/** Wording shown when a story fails to load (web `PlayerView`). */
const val STORY_LOAD_ERROR = "This story didn't load. Try again?"
