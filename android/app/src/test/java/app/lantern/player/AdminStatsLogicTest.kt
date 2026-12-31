package app.lantern.player

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

class AdminStatsLogicTest {
    private fun col(plays: Int, sec: Double = 0.0, label: String = "", tip: String = "t") = ChartColumn(label, tip, plays, sec)

    @Test fun rangeWording() {
        assertEquals("in the last 7 days", rangeText(7))
        assertEquals("in the last year", rangeText(365))
        assertEquals("yet", rangeText(0))
        assertEquals(listOf(7, 30, 365, 0), STAT_RANGES.map { it.first })
    }

    @Test fun niceMaxRoundsUp() {
        assertEquals(4.0, niceMax(0.5), 0.0)
        assertEquals(4.0, niceMax(4.0), 0.0)
        assertEquals(6.0, niceMax(5.0), 1e-9)
        assertEquals(14.0, niceMax(11.0), 1e-9)
        assertEquals(100.0, niceMax(81.0), 1e-9)
    }

    @Test fun columnScaleByPlays() {
        val s = columnScale(listOf(col(1), col(5), col(2)), Metric.PLAYS)!!
        assertEquals("", s.unit)
        assertEquals(1, s.peak)
        assertEquals(6.0, s.max, 1e-9)
    }

    @Test fun columnScaleByTimeSwitchesToHours() {
        val minutes = columnScale(listOf(col(1, 600.0), col(1, 1800.0)), Metric.TIME)!!
        assertEquals("m", minutes.unit)
        assertEquals(30.0, minutes.values[1], 1e-9)
        val hours = columnScale(listOf(col(1, 3600.0 * 3), col(1, 60.0)), Metric.TIME)!!
        assertEquals("h", hours.unit)
        assertEquals(3.0, hours.values[0], 1e-9)
    }

    @Test fun columnScaleEmptyWhenNothingPlayed() {
        assertNull(columnScale(listOf(col(0), col(0)), Metric.PLAYS))
        assertNull(columnScale(emptyList(), Metric.TIME))
    }

    @Test fun tickLabels() {
        assertEquals("0", tickText(0.0, "h"))
        assertEquals("4", tickText(4.0, ""))
        assertEquals("1.4h", tickText(1.4, "h"))
        assertEquals("30m", tickText(30.0, "m"))
    }

    @Test fun hoursAndDays() {
        assertEquals("12 AM", hourName(0))
        assertEquals("12 PM", hourName(12))
        assertEquals("7 PM", hourName(19))
        assertEquals("Dec 5", shortDay("2026-12-05", Locale.ENGLISH))
        val hours = hourColumns(List(24) { UsagePoint(it, 0.0) })
        assertEquals("12 AM", hours[0].label)
        assertEquals("", hours[1].label)
        assertEquals("6 AM", hours[6].label)
        assertEquals("11 PM to 12 AM", hours[23].tip)
        val days = weekdayColumns(List(7) { UsagePoint() })
        assertEquals("Sun", days[0].label)
        assertEquals("Saturday", days[6].tip)
    }

    @Test fun seriesLabelsAboutEverySixth() {
        val series = (1..12).map { SeriesPoint("2026-12-%02d".format(it), 1, 60.0) }
        val cols = seriesColumns(series, 1, Locale.ENGLISH)
        // 12 points: every 2nd gets a label.
        assertEquals("Dec 1", cols[0].label)
        assertEquals("", cols[1].label)
        assertEquals("Dec 3", cols[2].label)
        assertEquals("Tue, Dec 1", cols[0].tip)
        assertEquals("Week from Dec 1", seriesColumns(series, 7, Locale.ENGLISH)[0].tip)
        assertEquals("30 days from Dec 1", seriesColumns(series, 30, Locale.ENGLISH)[0].tip)
    }

    private fun analytics(user: AnalyticsUser? = null, prior: PriorSummary? = null, plays: Int = 10, sec: Double = 3600.0) = Analytics(
        summary = AnalyticsSummary(plays, sec, 4, 3, 5, 80),
        prior = prior, user = user, rangeDays = 30, totalPeople = 7, bucketDays = 1,
        series = emptyList(), byWeekday = emptyList(), byHour = emptyList(), topCards = emptyList(),
        status = StatusCounts(2, 1, 1), clients = emptyList(), categories = emptyList(), people = emptyList(),
    )

    @Test fun summaryTilesNoComparisonWithoutPriorPlays() {
        val tiles = summaryTiles(analytics(prior = PriorSummary(0, 0.0, 0)))
        assertEquals(listOf("Plays", "Time listened", "Different cards", "People listening", "Finished"), tiles.map { it.label })
        assertEquals("", tiles[0].note)
        assertEquals("Out of 7 accounts", tiles[3].note)
        assertEquals("80%", tiles[4].value)
        assertEquals("1h 0m", tiles[1].value)
    }

    @Test fun summaryTilesCompareToThePeriodBefore() {
        val tiles = summaryTiles(analytics(prior = PriorSummary(6, 7200.0, 4)))
        assertEquals("Up 4 on the period before", tiles[0].note)
        assertEquals("Down 1h 0m on the period before", tiles[1].note)
        assertEquals("Same as the period before", tiles[2].note)
    }

    @Test fun summaryTilesForOnePerson() {
        val tiles = summaryTiles(analytics(user = AnalyticsUser("Mia", "kid", true, 0.0)))
        assertEquals("Days active", tiles[3].label)
        assertEquals("Out of 30", tiles[3].note)
    }

    @Test fun finishedDashWhenNoRatedPlay() {
        val d = analytics().let { it.copy(summary = it.summary.copy(finishedPct = null)) }
        assertEquals("–", summaryTiles(d)[4].value)
    }

    @Test fun statusRowsAndMeters() {
        assertTrue(statusRows(StatusCounts()).isEmpty())
        val rows = statusRows(StatusCounts(2, 1, 1))
        assertEquals("Finished", rows[0].label)
        assertEquals("2 (50%)", rows[0].text)
        assertEquals("Under 20%", rows[2].hint)
        assertEquals(1f, meterFraction(rows[0], rows), 0f)
        assertEquals(0.5f, meterFraction(rows[1], rows), 0f)
        assertEquals(0f, meterFraction(MeterRow("x", 0.0, ""), listOf(MeterRow("x", 0.0, ""))), 0f)
    }

    @Test fun groupRowsFollowTheMetric() {
        val g = listOf(UsageGroup("Android app", 3, 600.0))
        assertEquals("3 plays", groupRows(g, Metric.PLAYS)[0].text)
        assertEquals("10m", groupRows(g, Metric.TIME)[0].text)
        assertEquals("Story", groupRows(listOf(UsageGroup("story", 1, 0.0)), Metric.PLAYS, ::capital)[0].label)
    }

    @Test fun agoWording() {
        val now = 10_000_000.0
        assertEquals("Never", agoText(null, now))
        assertEquals("Never", agoText(0.0, now))
        assertEquals("Just now", agoText(now - 30, now))
        assertEquals("5m ago", agoText(now - 300, now))
        assertEquals("3h ago", agoText(now - 3 * 3600, now))
        assertEquals("2d ago", agoText(now - 2 * 86400, now))
        assertTrue(agoText(now - 40 * 86400, now, Locale.ENGLISH).contains("1970"))
    }

    @Test fun dateText() {
        val utc = TimeZone.getTimeZone("UTC")
        assertEquals("Dec 5, 2026", dayText(1796428800.0, utc, Locale.ENGLISH))
        assertEquals("Dec 5, 7:30 PM", whenText(1796428800.0 + 19 * 3600 + 30 * 60, utc, Locale.ENGLISH))
    }

    @Test fun sizesAndLengths() {
        assertEquals("0 MB", bytesText(0.0))
        assertEquals("1.5 GB", bytesText(1.5 * 1024 * 1024 * 1024))
        assertEquals("340.0 MB", bytesText(340.0 * 1024 * 1024))
        assertEquals("0.1 MB", bytesText(100.0))
        assertEquals("42 m", longDuration(42 * 60.0))
        assertEquals("1,234 h 5 m", longDuration((1234 * 60 + 5) * 60.0))
        assertEquals("Spanish", langName("es"))
        assertEquals("PL", langName("pl"))
        assertEquals("Unknown", langName("unknown"))
    }

    @Test fun roles() {
        assertEquals("Child", roleName("kid"))
        assertEquals("Admin", roleName("admin"))
        assertEquals("Parent", roleName("parent"))
        assertEquals("M", avatarInitial("mia"))
        assertEquals("?", avatarInitial(" "))
    }

    @Test fun sparklineNeedsTwoPointsAndSomeListening() {
        assertNull(sparkline(emptyList()))
        assertNull(sparkline(listOf(5.0)))
        assertNull(sparkline(listOf(0.0, 0.0)))
        val s = sparkline(listOf(0.0, 10.0, 5.0))!!
        assertEquals(0f to 0f, s[0])
        assertEquals(0.5f to 1f, s[1])
        assertEquals(1f to 0.5f, s[2])
    }

    private fun person(name: String, plays: Int, sec: Double, last: Double? = null, role: String = "kid", active: Boolean = true) =
        PersonRow("id-$name", name, role, active, plays, sec, emptyList(), last)

    @Test fun peopleFilterAndSort() {
        val all = listOf(person("Zed", 5, 100.0, 10.0), person("amy", 9, 50.0, 30.0), person("Bob", 1, 900.0, 20.0))
        assertEquals(listOf("Bob", "Zed", "amy"), filterPeople(all, "", PeopleSort.LISTEN).map { it.username })
        assertEquals(listOf("amy", "Zed", "Bob"), filterPeople(all, "", PeopleSort.PLAYS).map { it.username })
        assertEquals(listOf("amy", "Bob", "Zed"), filterPeople(all, "", PeopleSort.LAST).map { it.username })
        assertEquals(listOf("amy", "Bob", "Zed"), filterPeople(all, "", PeopleSort.NAME).map { it.username })
        assertEquals(listOf("Bob"), filterPeople(all, "  BO ", PeopleSort.NAME).map { it.username })
        assertTrue(filterPeople(all, "nobody", PeopleSort.NAME).isEmpty())
        assertEquals("Child", personSub(person("a", 0, 0.0)))
        assertEquals("Admin · Disabled", personSub(person("a", 0, 0.0, role = "admin", active = false)))
    }

    private fun play(progress: Double?, status: String = "finished", estimated: Boolean = false, device: String? = "Pixel", sec: Double = 600.0) = Play(
        "s", "T", null, true, 0.0, "u", "Mia", "Android app", device, "10.0.0.2", sec, estimated, progress, status,
    )

    @Test fun playTexts() {
        assertEquals(100, progressPercent(play(1.0)))
        assertEquals(34, progressPercent(play(0.335)))
        assertNull(progressPercent(play(null)))
        assertEquals("Finished · 100%", progressText(play(1.0)))
        assertEquals("Partly played · 50%", progressText(play(0.5, "partial")))
        assertEquals("Card removed", progressText(play(null)))
        assertEquals("~10m", listenedText(play(1.0, estimated = true)))
        assertEquals("10m", listenedText(play(1.0)))
        assertEquals("Android app · Pixel", playSource(play(1.0)))
        assertEquals("Android app · 10.0.0.2", playSource(play(1.0, device = null)))
    }

    @Test fun digestFacts() {
        val kid = KidDigest("k", "Mia", false, 3, 5400.0, listOf(DigestCard("A", 2), DigestCard("B", 1)), emptyList(), 19)
        assertEquals("This week: 1h 30m across 3 plays · Top: A, B · Usually 7 pm to 8 pm", weekLine(kid))
        assertEquals("No listening this week yet.", weekLine(kid.copy(empty = true)))
        val facts = kidDigestFacts(kid).toMap()
        assertEquals("1h 30m across 3 plays", facts["Listened"])
        assertEquals("A, B", facts["Top cards"])
        assertEquals("None this week", facts["New favorites"])
        assertEquals("7 pm to 8 pm", facts["Usual time"])
        assertFalse(kidDigestFacts(kid.copy(usualHour = null)).any { it.first == "Usual time" })
        assertEquals("A (2x)", kidDigestFacts(kid.copy(newFavourites = listOf(DigestCard("A", 2)))).toMap()["New favorites"])
    }

    private fun account(
        id: String = "a", name: String = "Mia", role: String = "kid", seen: Double? = null, listen: Double? = 0.0, plays: Int? = 0,
        created: Double = 0.0, quiet: Pair<String?, String?> = null to null, limit: Int? = null, approval: Boolean = false,
    ) = ServerAccount(
        id, name, role, true, false, 85, quiet.first, quiet.second, limit, approval, null, null, created, seen, null, null, 0, listen, plays, emptyList(),
    )

    @Test fun accountSorting() {
        val list = listOf(
            account("1", "Zed", seen = 5.0, listen = 10.0, created = 3.0),
            account("2", "amy", seen = 9.0, listen = 5.0, created = 1.0),
            account("3", "Bob", seen = null, listen = 50.0, created = 2.0),
        )
        assertEquals(listOf("2", "1", "3"), sortAccounts(list, AccountSort.SEEN).map { it.id })
        assertEquals(listOf("2", "3", "1"), sortAccounts(list, AccountSort.NAME).map { it.id })
        assertEquals(listOf("1", "3", "2"), sortAccounts(list, AccountSort.ADDED).map { it.id })
        assertEquals(listOf("3", "1", "2"), sortAccounts(list, AccountSort.LISTEN).map { it.id })
    }

    @Test fun accountTexts() {
        assertEquals(emptyList<String>(), accountRules(account()))
        assertEquals(
            listOf("Quiet 19:30 to 07:00", "30 min a day", "New cards need approval"),
            accountRules(account(quiet = "19:30" to "07:00", limit = 30, approval = true)),
        )
        val private = account(seen = null, listen = null, plays = null)
        assertEquals("Private", lastSeenText(private))
        assertEquals("Private", listeningText(private))
        assertEquals("Never", lastSeenText(account(seen = null, plays = 0)))
        assertEquals("None", listeningText(account(plays = 0)))
        assertEquals("1h 5m · 2 plays", listeningText(account(plays = 2, listen = 3900.0)))
        assertEquals("Just now", lastSeenText(account(seen = 100.0), 110.0))
        assertEquals("Android app · 1.2.3.4", lastSeenWhere(account().copy(lastSeenApp = "Android app", lastSeenIp = "1.2.3.4")))
    }

    @Test fun accountFormChecks() {
        fun err(isNew: Boolean = true, user: String = "Mia", pw: String = "Quiet-harbour", pin: String = "", clear: Boolean = false) =
            accountFormError(isNew, user, pw, pin, clear)
        assertNull(err())
        assertEquals("Enter a username.", err(user = "  "))
        assertTrue(err(pw = "")!!.startsWith("The password needs at least 8 characters"))
        assertNotNull(err(isNew = false, pw = "secret"))
        assertNull(err(isNew = false, pw = ""))
        assertNotNull(err(pin = "12"))
        assertNull(err(pin = "1234"))
        assertNull(err(pin = "12", clear = true, isNew = false))
    }

    @Test fun accountBodyForNewAccount() {
        val b = accountBody(true, " Mia ", "pw", "kid", null, "", false, 85, "🦊", "#e8590c", true)
        assertEquals("Mia", b["username"])
        assertEquals("pw", b["password"])
        assertEquals("kid", b["role"])
        assertEquals(85, b["max_volume"])
        assertTrue(b.containsKey("parent_pin") && b["parent_pin"] == null)
        assertFalse(b.containsKey("is_active"))
        assertEquals("1234", accountBody(true, "a", "pw", "admin", null, "1234", false, 85, "", "", true)["parent_pin"])
    }

    @Test fun accountBodyForEdit() {
        val kid = accountBody(false, "Mia", "", "kid", "kid", "", false, 70, "", "", false)
        assertFalse(kid.containsKey("password"))
        assertFalse(kid.containsKey("parent_pin"))
        assertEquals(false, kid["is_active"])
        // The listening rules are saved on their own, so an edit here must never clear them.
        assertFalse(kid.keys.any { it.startsWith("quiet") || it == "daily_limit_minutes" || it == "require_approval" })
        assertEquals("", accountBody(false, "Mia", "", "kid", "kid", "1234", true, 70, "", "", true)["parent_pin"])
        val parent = accountBody(false, "Dad", "newpw", "admin", "admin", "9999", false, 100, "", "", true)
        assertEquals("newpw", parent["password"])
        assertEquals("9999", parent["parent_pin"])
    }

    @Test fun roleIsSentOnlyWhenChanged() {
        fun sent(role: String, saved: String?) = accountBody(saved == null, "Dad", "", role, saved, "", false, 80, "", "", true)["role"]
        assertNull(sent("parent", "parent"))
        assertNull(sent("admin", "admin"))
        assertNull(sent("kid", "kid"))
        assertEquals("admin", sent("admin", "parent"))
        assertEquals("kid", sent("kid", "admin"))
        assertEquals("admin", sent("admin", null))
    }

    private fun shares(id: String, cards: List<String> = emptyList(), collections: List<String> = emptyList()) =
        HouseholdShares(id, "H$id", false, collections, cards, 0)

    @Test fun sharingSummary() {
        assertEquals("There are no families yet.", shareSummary(emptyList(), ShareKind.CARD, "c"))
        val a = shares("1", cards = listOf("c"))
        val b = shares("2")
        assertTrue(isSharedWith(a, ShareKind.CARD, "c"))
        assertFalse(isSharedWith(a, ShareKind.COLLECTION, "c"))
        assertEquals("Not shared with any family.", shareSummary(listOf(b), ShareKind.CARD, "c"))
        assertEquals("Shared with the family.", shareSummary(listOf(a), ShareKind.CARD, "c"))
        assertEquals("Shared with every family.", shareSummary(listOf(a, shares("3", cards = listOf("c"))), ShareKind.CARD, "c"))
        assertEquals("Shared with 1 of 2 families.", shareSummary(listOf(a, b), ShareKind.CARD, "c"))
        assertEquals("Shared with 1 of 2 families.", shareSummary(listOf(b, shares("3", collections = listOf("c"))), ShareKind.COLLECTION, "c"))
    }

    @Test fun mergeSharesReplacesOnlyMatchingRows() {
        val a = shares("1")
        val b = shares("2")
        val changed = shares("2", cards = listOf("c"))
        assertEquals(listOf(a, changed), mergeShares(listOf(a, b), listOf(changed)))
        assertEquals(listOf(a, b), mergeShares(listOf(a, b), emptyList()))
    }

    private fun library(last7: Int? = 2, last30: Int? = 5, cards: Int = 10, problems: Boolean = false): LibraryStats {
        val ref = CardRef("s", "Title", 3, 2520.0)
        return LibraryStats(
            cardCount = cards, tracks = 35, duration = 36_000.0, avgDuration = 3600.0, size = 10.0 * 1024 * 1024 * 1024,
            last7 = last7, last30 = last30, collectionCount = 2, cardsIn = 7, cardsOut = 3,
            categories = emptyList(), languages = emptyList(), matrix = emptyMap(), buckets = emptyList(),
            longest = listOf(ref), shortest = listOf(ref),
            missingAudio = if (problems) listOf(ref) else emptyList(), zeroDuration = emptyList(), missingCover = if (problems) listOf(ref) else emptyList(),
        )
    }

    @Test fun libraryTilesWording() {
        val t = libraryTiles(library())
        assertEquals(listOf("Cards", "Total length", "Size on disk", "Tracks", "In collections"), t.map { it.label })
        assertEquals("2 added in 7 days, 5 in 30", t[0].note)
        assertEquals("10 h 0 m", t[1].value)
        assertEquals("Average 1h 0m a card", t[1].note)
        assertEquals("10.0 GB", t[2].value)
        assertEquals("About 1.0 GB a card", t[2].note)
        assertEquals("About 4 a card", t[3].note)
        assertEquals("7", t[4].value)
        assertEquals("2 collections, 3 cards in none", t[4].note)
        assertEquals("", libraryTiles(library(last7 = null, last30 = null))[0].note)
        assertEquals("", libraryTiles(library(cards = 0))[2].note)
    }

    @Test fun libraryLists() {
        assertTrue(libraryProblems(library()).isEmpty())
        assertEquals(listOf("Missing audio", "No cover art"), libraryProblems(library(problems = true)).map { it.first })
        assertEquals("42m · 3 tracks", lengthNote(CardRef("s", "T", 3, 2520.0)))
        val rows = cardMeterRows(listOf(Triple("Story", 1, 3600.0), Triple("Song", 4, 90_000.0)))
        assertEquals("1 card", rows[0].text)
        assertEquals("1 h 0 m", rows[0].hint)
        assertEquals("4 cards", rows[1].text)
        assertEquals("25 h 0 m", rows[1].hint)
    }

    @Test fun tabControls() {
        assertTrue(usesDateRange(FamilyTab.ADMIN_OVERVIEW, false))
        assertTrue(usesDateRange(FamilyTab.ADMIN_HISTORY, false))
        assertFalse(usesDateRange(FamilyTab.ADMIN_ACCOUNTS, false))
        assertFalse(usesDateRange(FamilyTab.ADMIN_LIBRARY, false))
        assertTrue(usesMetric(FamilyTab.ADMIN_OVERVIEW, false))
        assertFalse(usesMetric(FamilyTab.ADMIN_PEOPLE, false))
        assertTrue(usesMetric(FamilyTab.ADMIN_PEOPLE, true))
        assertFalse(usesMetric(FamilyTab.ADMIN_HISTORY, true))
    }
}
