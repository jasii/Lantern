package app.lantern.player

import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Plain helpers for the server admin's Overview, People, History, Accounts and Library tabs.
 * Wording and rules match the web admin (`frontend/src/admin/charts.tsx`, `format.ts`, `PeopleTab`, `AccountsTab`, `LibraryTab`).
 */

/** What the charts count: plays, or time listened. */
enum class Metric(val label: String) { PLAYS("Plays"), TIME("Time") }

/** The date ranges the web offers: days and label. 0 is all time. */
val STAT_RANGES: List<Pair<Int, String>> = listOf(7 to "7d", 30 to "30d", 365 to "1y", 0 to "All")

/** "in the last 30 days", "in the last year", or "yet" for all time. */
fun rangeText(days: Int): String = if (days == 0) "yet" else "in the last ${if (days == 365) "year" else "$days days"}"

fun metricValue(plays: Int, listenSec: Double, metric: Metric): Double = if (metric == Metric.PLAYS) plays.toDouble() else listenSec / 60.0

fun metricText(plays: Int, listenSec: Double, metric: Metric): String =
    if (metric == Metric.PLAYS) countText(plays, "play") else durationText(listenSec)

/** A round top for a chart axis that fits [v]. */
fun niceMax(v: Double): Double {
    if (v <= 4) return 4.0
    val mag = Math.pow(10.0, Math.floor(Math.log10(v)))
    return listOf(1.0, 1.4, 1.6, 2.0, 3.0, 4.0, 6.0, 8.0, 10.0).map { it * mag }.first { it >= v }
}

/** One column of a chart. A blank [label] keeps the axis uncluttered. */
data class ChartColumn(val label: String, val tip: String, val plays: Int, val listenSec: Double)

/** The values to draw: scaled to hours once minutes pass 120, the axis top and which column is highest. */
data class ColumnScale(val values: List<Double>, val unit: String, val max: Double, val peak: Int)

/** Null when nothing was played, so the chart shows its empty message. */
fun columnScale(columns: List<ChartColumn>, metric: Metric): ColumnScale? {
    var values = columns.map { metricValue(it.plays, it.listenSec, metric) }
    var unit = if (metric == Metric.PLAYS) "" else "m"
    if (unit.isNotEmpty() && (values.maxOrNull() ?: 0.0) > 120) {
        values = values.map { it / 60.0 }
        unit = "h"
    }
    val peak = values.maxOrNull() ?: 0.0
    if (peak <= 0) return null
    return ColumnScale(values, unit, niceMax(peak), values.indexOf(peak))
}

/** "4", "1.4h", "0": an axis label. Zero never carries the unit. */
fun tickText(v: Double, unit: String): String {
    if (v <= 0) return "0"
    val n = if (v == Math.floor(v)) v.toLong().toString() else "%.1f".format(Locale.US, v)
    return n + unit
}

val WEEKDAYS = listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")

/** "7 PM" for the hour [h]. */
fun hourName(h: Int): String = "${if (h % 12 == 0) 12 else h % 12} ${if (h < 12) "AM" else "PM"}"

/** "Dec 5" from an ISO date. */
fun shortDay(iso: String, locale: Locale = Locale.getDefault()): String {
    val d = LocalDate.parse(iso)
    return "${d.month.getDisplayName(TextStyle.SHORT, locale)} ${d.dayOfMonth}"
}

/** Columns for "Listening over time": a label about every sixth column, and a tip naming the day or span. */
fun seriesColumns(series: List<SeriesPoint>, bucketDays: Int, locale: Locale = Locale.getDefault()): List<ChartColumn> {
    val every = maxOf(1, Math.ceil(series.size / 6.0).toInt())
    return series.mapIndexed { i, p ->
        val tip = if (bucketDays == 1) {
            val d = LocalDate.parse(p.date)
            "${d.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)}, ${shortDay(p.date, locale)}"
        } else {
            "${if (bucketDays == 7) "Week" else "30 days"} from ${shortDay(p.date, locale)}"
        }
        ChartColumn(if (i % every == 0) shortDay(p.date, locale) else "", tip, p.plays, p.listenSec)
    }
}

fun weekdayColumns(by: List<UsagePoint>): List<ChartColumn> =
    by.mapIndexed { i, p -> ChartColumn(WEEKDAYS.getOrElse(i) { "" }.take(3), WEEKDAYS.getOrElse(i) { "" }, p.plays, p.listenSec) }

fun hourColumns(by: List<UsagePoint>): List<ChartColumn> =
    by.mapIndexed { i, p -> ChartColumn(if (i % 6 == 0) hourName(i) else "", "${hourName(i)} to ${hourName((i + 1) % 24)}", p.plays, p.listenSec) }

/** A summary tile: label, big value and a small note. */
data class StatTile(val label: String, val value: String, val note: String)

private fun diffNote(prior: PriorSummary?, now: Double, before: Double, fmt: (Double) -> String): String {
    if (prior == null || prior.plays == 0) return "" // nothing to compare against before the first play
    val delta = now - before
    if (delta == 0.0) return "Same as the period before"
    return "${if (delta > 0) "Up" else "Down"} ${fmt(Math.abs(delta))} on the period before"
}

private fun whole(n: Double): String = "%,d".format(Locale.US, n.toLong())

/** The five tiles above the charts. */
fun summaryTiles(d: Analytics): List<StatTile> {
    val s = d.summary
    val p = d.prior
    return listOf(
        StatTile("Plays", whole(s.plays.toDouble()), diffNote(p, s.plays.toDouble(), (p?.plays ?: 0).toDouble(), ::whole)),
        StatTile("Time listened", durationText(s.listenSec), diffNote(p, s.listenSec, p?.listenSec ?: 0.0, ::durationText)),
        StatTile("Different cards", whole(s.cards.toDouble()), diffNote(p, s.cards.toDouble(), (p?.cards ?: 0).toDouble(), ::whole)),
        if (d.user != null) StatTile("Days active", whole(s.daysActive.toDouble()), "Out of ${d.rangeDays}")
        else StatTile("People listening", whole(s.people.toDouble()), "Out of ${countText(d.totalPeople, "account")}"),
        StatTile("Finished", s.finishedPct?.let { "$it%" } ?: "–", "Plays that reached 85% of the card"),
    )
}

/** A bar row: a label, how long its bar is (relative to the longest) and the text at the right. */
data class MeterRow(val label: String, val value: Double, val text: String, val hint: String = "")

fun groupRows(groups: List<UsageGroup>, metric: Metric, label: (String) -> String = { it }): List<MeterRow> =
    groups.map { MeterRow(label(it.key), metricValue(it.plays, it.listenSec, metric), metricText(it.plays, it.listenSec, metric)) }

val STATUS_ORDER = listOf("finished", "partial", "sampled")

fun statusLabel(status: String): String = when (status) {
    "finished" -> "Finished"
    "partial" -> "Partly played"
    else -> "Barely started"
}

fun statusHint(status: String): String = when (status) {
    "finished" -> "85% or more"
    "partial" -> "20 to 84%"
    else -> "Under 20%"
}

/** Rows for "How far plays get"; empty when nothing was played. */
fun statusRows(c: StatusCounts): List<MeterRow> {
    if (c.total == 0) return emptyList()
    return STATUS_ORDER.map { MeterRow(statusLabel(it), c.of(it).toDouble(), "${c.of(it)} (${Math.round(100.0 * c.of(it) / c.total)}%)", statusHint(it)) }
}

/** Bar length 0..1 for [row] among [rows]. */
fun meterFraction(row: MeterRow, rows: List<MeterRow>): Float {
    val max = rows.maxOfOrNull { it.value } ?: 0.0
    return if (max > 0) (row.value / max).toFloat().coerceIn(0f, 1f) else 0f
}

fun capital(s: String): String = s.replaceFirstChar { it.uppercase() }

/** "Child", "Admin" or "Parent". */
fun roleName(role: String): String = when (role) {
    "kid" -> "Child"
    "admin" -> "Admin"
    else -> "Parent"
}

fun avatarInitial(name: String): String = name.trim().take(1).uppercase().ifEmpty { "?" }

/** "Just now", "5m ago", "3h ago", "2d ago", or the date for older ones. "Never" when there is no time. */
fun agoText(ts: Double?, nowSec: Double = System.currentTimeMillis() / 1000.0, locale: Locale = Locale.getDefault()): String {
    if (ts == null || ts <= 0) return "Never"
    val s = nowSec - ts
    return when {
        s < 60 -> "Just now"
        s < 3600 -> "${(s / 60).toInt()}m ago"
        s < 86400 -> "${(s / 3600).toInt()}h ago"
        s < 86400 * 30 -> "${(s / 86400).toInt()}d ago"
        else -> dayText(ts, locale = locale)
    }
}

/** "Dec 5, 2026". */
fun dayText(ts: Double, zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault()): String =
    SimpleDateFormat("MMM d, yyyy", locale).apply { timeZone = zone }.format(Date((ts * 1000).toLong()))

/** "Dec 5, 7:30 PM". */
fun whenText(ts: Double, zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault()): String =
    SimpleDateFormat("MMM d, h:mm a", locale).apply { timeZone = zone }.format(Date((ts * 1000).toLong()))

/** "1.2 GB" or "340.0 MB". */
fun bytesText(n: Double): String {
    if (n <= 0) return "0 MB"
    if (n >= 1024.0 * 1024 * 1024) return "%.1f GB".format(Locale.US, n / (1024.0 * 1024 * 1024))
    return "%.1f MB".format(Locale.US, maxOf(0.1, n / (1024.0 * 1024)))
}

/** "1,234 h 5 m" or "42 m": for library totals. */
fun longDuration(sec: Double): String {
    val mins = Math.round(sec / 60.0)
    val h = mins / 60
    return if (h > 0) "${"%,d".format(Locale.US, h)} h ${mins % 60} m" else "$mins m"
}

private val LANG_NAMES = mapOf(
    "en" to "English", "es" to "Spanish", "fr" to "French", "de" to "German", "it" to "Italian", "pt" to "Portuguese", "unknown" to "Unknown",
)

fun langName(code: String): String = LANG_NAMES[code] ?: code.uppercase()

/** Sparkline points as fractions of the width and height (x left to right, y 0 at the bottom); null when there is nothing to draw. */
fun sparkline(values: List<Double>): List<Pair<Float, Float>>? {
    val max = values.maxOrNull() ?: 0.0
    if (max <= 0 || values.size < 2) return null
    return values.mapIndexed { i, v -> (i.toFloat() / (values.size - 1)) to (v / max).toFloat() }
}

// ---- People ----

enum class PeopleSort(val label: String) {
    LISTEN("Most time"), PLAYS("Most plays"), LAST("Last played"), NAME("Name"),
}

/** The people matching [query] (case-insensitive part of the name), in the chosen order. */
fun filterPeople(people: List<PersonRow>, query: String, sort: PeopleSort): List<PersonRow> {
    val q = query.trim().lowercase()
    val found = people.filter { it.username.lowercase().contains(q) || it.families.any { f -> f.lowercase().contains(q) } }
    return when (sort) {
        PeopleSort.NAME -> found.sortedBy { it.username.lowercase() }
        PeopleSort.PLAYS -> found.sortedByDescending { it.plays }
        PeopleSort.LAST -> found.sortedByDescending { it.lastAt ?: 0.0 }
        PeopleSort.LISTEN -> found.sortedByDescending { it.listenSec }
    }
}

/** The family names to show beside a person, "Smith" or "Smith, Jones"; empty when the server sent none. */
fun familiesText(families: List<String>): String = families.filter { it.isNotBlank() }.joinToString(", ")

/** "Child", "Child · Disabled", with the family after when the server sent it: "Child · Smith". */
fun personSub(p: PersonRow): String =
    listOf(roleName(p.role) + if (p.isActive) "" else " · Disabled", familiesText(p.families)).filter { it.isNotEmpty() }.joinToString(" · ")

// ---- History ----

/** Percent 0..100 for a play's progress; null when the card was removed. */
fun progressPercent(p: Play): Int? = p.progress?.let { Math.round(it * 100).toInt() }

/** "Finished · 100%" style text for a play row; "Card removed" when the card is gone. */
fun progressText(p: Play): String = progressPercent(p)?.let { "${statusLabel(p.status)} · $it%" } ?: "Card removed"

/** The listened text, with a "~" for plays estimated from older logs. */
fun listenedText(p: Play): String = (if (p.estimated) "~" else "") + durationText(p.listenSec)

/** The app and device (or IP) of a play: "Android app · Pixel". */
fun playSource(p: Play, withFamily: Boolean = false): String = listOf(if (withFamily) familiesText(p.families) else "", p.client, p.device?.takeIf { it.isNotBlank() } ?: p.ip).filter { it.isNotBlank() }.joinToString(" · ")

/** "This week, per kid" digest facts for one child: pairs of label and text. */
fun kidDigestFacts(kid: KidDigest): List<Pair<String, String>> = buildList {
    add("Listened" to "${durationText(kid.listenSec)} across ${countText(kid.plays, "play")}")
    add("Top cards" to kid.topCards.joinToString(", ") { it.title })
    add("New favorites" to if (kid.newFavourites.isEmpty()) "None this week" else kid.newFavourites.joinToString(", ") { "${it.title} (${it.plays}x)" })
    kid.usualHour?.let { add("Usual time" to hourText(it)) }
}

/** One child's week in one line, for the Family page. */
fun weekLine(kid: KidDigest): String = if (kid.empty) "No listening this week yet." else buildList {
    add("This week: ${durationText(kid.listenSec)} across ${countText(kid.plays, "play")}")
    if (kid.topCards.isNotEmpty()) add("Top: " + kid.topCards.joinToString(", ") { it.title })
    kid.usualHour?.let { add("Usually " + hourText(it)) }
}.joinToString(" · ")

// ---- Accounts ----

enum class AccountSort(val label: String) {
    SEEN("Last seen"), NAME("Account"), ADDED("Added"), LISTEN("Listening"),
}

fun sortAccounts(accounts: List<ServerAccount>, sort: AccountSort): List<ServerAccount> = when (sort) {
    AccountSort.NAME -> accounts.sortedBy { it.username.lowercase() }
    AccountSort.ADDED -> accounts.sortedByDescending { it.createdAt }
    AccountSort.SEEN -> accounts.sortedByDescending { it.lastSeenAt ?: 0.0 }
    AccountSort.LISTEN -> accounts.sortedByDescending { it.listenSec ?: 0.0 }
}

/** Quiet hours, daily limit and approval as short lines, for a child. */
fun accountRules(a: ServerAccount): List<String> = buildList {
    if (!a.quietStart.isNullOrBlank() && !a.quietEnd.isNullOrBlank()) add("Quiet ${a.quietStart} to ${a.quietEnd}")
    if ((a.dailyLimitMinutes ?: 0) > 0) add("${a.dailyLimitMinutes} min a day")
    if (a.requireApproval) add("New cards need approval")
}

/** "Last seen" text: "Private" when usage is hidden from this viewer. */
fun lastSeenText(a: ServerAccount, nowSec: Double = System.currentTimeMillis() / 1000.0): String = when {
    a.lastSeenAt == null && a.plays == null -> "Private"
    a.lastSeenAt == null -> "Never"
    else -> agoText(a.lastSeenAt, nowSec)
}

/** "Android app · 10.0.0.5" for where the account was last seen; empty when unknown. */
fun lastSeenWhere(a: ServerAccount): String = listOfNotNull(a.lastSeenApp, a.lastSeenIp).filter { it.isNotBlank() }.joinToString(" · ")

/** "Listening" text: "Private", "None" or "2h 5m" (with the plays under it by the caller). */
fun listeningText(a: ServerAccount): String = when {
    a.plays == null -> "Private"
    a.plays == 0 -> "None"
    else -> "${durationText(a.listenSec ?: 0.0)} · ${countText(a.plays, "play")}"
}

/** Message when the account form can't be saved, else null. */
fun accountFormError(isNew: Boolean, username: String, password: String, pin: String, clearPin: Boolean): String? = when {
    username.isBlank() -> "Enter a username."
    !clearPin && pin.isNotEmpty() && !pinValid(pin.trim()) -> "A PIN is 4 to 8 numbers."
    isNew || password.isNotEmpty() -> chosenPasswordProblem(password, username)
    else -> null
}

/**
 * The JSON fields to send for the account form (a null value is sent as JSON null), as the web dialog builds them.
 * Call only after [accountFormError] returned null. The role is sent only when it differs from [savedRole] (null for a
 * new account): saving another change to a parent must never make them a server admin.
 */
fun accountBody(
    isNew: Boolean,
    username: String,
    password: String,
    role: String,
    savedRole: String?,
    pin: String,
    clearPin: Boolean,
    volume: Int,
    avatar: String,
    color: String,
    active: Boolean,
): Map<String, Any?> {
    val body = linkedMapOf<String, Any?>(
        "username" to username.trim(), "max_volume" to volume, "avatar" to avatar, "color" to color,
    )
    if (role != savedRole) body["role"] = role
    if (password.isNotEmpty()) body["password"] = password
    if (isNew) {
        body["parent_pin"] = pin.trim().ifEmpty { null }
        return body
    }
    if (clearPin) body["parent_pin"] = "" else if (pin.isNotEmpty()) body["parent_pin"] = pin.trim()
    body["is_active"] = active
    return body
}

// ---- Share with ----

enum class ShareKind(val wire: String) { CARD("card"), COLLECTION("collection") }

fun isSharedWith(h: HouseholdShares, kind: ShareKind, id: String): Boolean =
    (if (kind == ShareKind.CARD) h.cards else h.collections).contains(id)

/** "Shared with 2 of 3 households.", as the web words it. */
fun shareSummary(households: List<HouseholdShares>, kind: ShareKind, id: String): String {
    val n = households.count { isSharedWith(it, kind, id) }
    return when {
        households.isEmpty() -> "There are no families yet."
        n == 0 -> "Not shared with any family."
        n == households.size -> if (households.size == 1) "Shared with the family." else "Shared with every family."
        else -> "Shared with $n of ${households.size} families."
    }
}

/** [updated] rows replace the same-id rows of [all]; others stay. */
fun mergeShares(all: List<HouseholdShares>, updated: List<HouseholdShares>): List<HouseholdShares> =
    all.map { h -> updated.firstOrNull { it.id == h.id } ?: h }

// ---- Library ----

/** The five tiles at the top of the Library tab. */
fun libraryTiles(d: LibraryStats): List<StatTile> = listOf(
    StatTile(
        "Cards", "%,d".format(Locale.US, d.cardCount),
        if (d.last7 != null && d.last30 != null) "${d.last7} added in 7 days, ${d.last30} in 30" else "",
    ),
    StatTile("Total length", longDuration(d.duration), "Average ${durationText(d.avgDuration)} a card"),
    StatTile("Size on disk", bytesText(d.size), if (d.cardCount > 0) "About ${bytesText(d.size / d.cardCount)} a card" else ""),
    StatTile("Tracks", "%,d".format(Locale.US, d.tracks), if (d.cardCount > 0) "About ${Math.round(d.tracks.toDouble() / d.cardCount)} a card" else ""),
    StatTile(
        "In collections", "%,d".format(Locale.US, d.cardsIn),
        "${countText(d.collectionCount, "collection")}, ${"%,d".format(Locale.US, d.cardsOut)} cards in none",
    ),
)

/** Bars of how many cards each row has, with its total length as the hint. */
fun cardMeterRows(rows: List<Triple<String, Int, Double>>): List<MeterRow> =
    rows.map { (label, cards, duration) -> MeterRow(label, cards.toDouble(), countText(cards, "card"), longDuration(duration)) }

/** The lists of cards with something wrong, by title, leaving out the empty ones. */
fun libraryProblems(d: LibraryStats): List<Pair<String, List<CardRef>>> = listOf(
    "Missing audio" to d.missingAudio,
    "No length" to d.zeroDuration,
    "No cover art" to d.missingCover,
).filter { it.second.isNotEmpty() }

/** "42m · 3 tracks" under a longest or shortest card. */
fun lengthNote(c: CardRef): String = "${durationText(c.duration)} · ${countText(c.tracks, "track")}"
