package app.lantern.player

/** Plain helpers for the parent admin screen. Wording matches the web admin (OverviewTab, AccountDialog). */

/** "7 pm to 8 pm" for the hour that starts at [h] (0..23). 0 is "12 am to 1 am", 23 is "11 pm to 12 am". */
fun hourText(h: Int): String {
    fun label(n: Int) = "${if (n % 12 == 0) 12 else n % 12} ${if (n < 12) "am" else "pm"}"
    val hour = ((h % 24) + 24) % 24
    return "${label(hour)} to ${label((hour + 1) % 24)}"
}

/** "42m", "1h 5m", "<1m" or "0m" for a number of seconds. */
fun durationText(sec: Double): String {
    val mins = Math.round(sec / 60.0).toInt()
    if (mins < 1) return if (sec > 0) "<1m" else "0m"
    val h = mins / 60
    return if (h > 0) "${h}h ${mins % 60}m" else "${mins}m"
}

/** "1 play", "3 plays". */
fun countText(n: Int, one: String, many: String = "${one}s"): String = "$n ${if (n == 1) one else many}"

/** "7:30" or "07:30" to "07:30"; blank to "" (no rule); anything else null. */
fun normalizeClock(text: String): String? {
    val t = text.trim()
    if (t.isEmpty()) return ""
    val m = Regex("""^(\d{1,2}):(\d{2})$""").matchEntire(t) ?: return null
    val h = m.groupValues[1].toInt()
    val min = m.groupValues[2].toInt()
    if (h > 23 || min > 59) return null
    return "%02d:%02d".format(h, min)
}

/** "19:30" as minutes since midnight; null when blank or not a time. */
fun clockMinutes(text: String): Int? =
    normalizeClock(text)?.takeIf { it.isNotEmpty() }?.let { it.take(2).toInt() * 60 + it.takeLast(2).toInt() }

/** Whether quiet hours are usable: both blank or both set. */
fun quietPairValid(start: String, end: String): Boolean = (start.isEmpty()) == (end.isEmpty())
