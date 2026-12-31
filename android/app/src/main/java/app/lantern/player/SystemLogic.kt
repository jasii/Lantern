package app.lantern.player

import java.util.Locale
import java.util.TimeZone

/** Plain helpers for the server admin's System tab. Wording matches the web `AiSettings`, `ImageSettings`, `DownloadSettings` and `Devices`. */

/** Providers for the AI assistant, as value to label, in the web's order. */
val AI_PROVIDERS: List<Pair<String, String>> = listOf(
    "anthropic" to "Anthropic (Claude)",
    "openai" to "OpenAI",
    "gemini" to "Google Gemini",
    "openrouter" to "OpenRouter",
    "custom" to "Custom (OpenAI compatible)",
)

/** Providers for making pictures. The empty value turns it off. */
val IMAGE_PROVIDERS: List<Pair<String, String>> = listOf(
    "" to "Off",
    "openai" to "OpenAI",
    "gemini" to "Google Gemini",
)

fun providerLabel(providers: List<Pair<String, String>>, value: String): String = providers.firstOrNull { it.first == value }?.second ?: value

/** Words under the AI key box: a saved key only counts for the provider it was entered for. */
fun aiKeyHint(saved: AiSettings?, provider: String): String = when {
    saved != null && saved.hasKey && saved.provider == provider -> "Saved, ends in ${saved.keyLast4}"
    provider == "custom" -> "Optional"
    else -> "Paste API key"
}

/** Words under the picture key box: a saved key, or the AI assistant's key when it is shared. */
fun imageKeyHint(saved: ImageSettings?, provider: String): String = when {
    saved != null && saved.hasKey && saved.provider == provider -> "Saved, ends in ${saved.keyLast4}"
    saved != null && saved.usesTextKey && saved.provider == provider -> "Using the same key as the AI assistant"
    else -> "Paste API key"
}

/** What to send for the AI assistant. [apiKey] is null to keep the saved key; [clearKey] removes it. */
data class AiSaveRequest(
    val provider: String,
    val model: String,
    val baseUrl: String,
    val enabled: Boolean,
    val styleRules: String,
    val apiKey: String?,
    val clearKey: Boolean,
) {
    /** Never prints the key, so a stray log line or crash report cannot leak it. */
    override fun toString() = "AiSaveRequest(provider=$provider, model=$model, keyTyped=${apiKey != null}, clearKey=$clearKey)"
}

/** The request for the AI form. The base URL only applies to a custom provider; a blank key keeps the saved one. */
fun aiSaveRequest(provider: String, model: String, baseUrl: String, enabled: Boolean, styleRules: String, typedKey: String, clearKey: Boolean) =
    AiSaveRequest(
        provider = provider,
        model = model.trim(),
        baseUrl = if (provider == "custom") baseUrl.trim() else "",
        enabled = enabled,
        styleRules = styleRules,
        apiKey = typedKey.trim().ifEmpty { null },
        clearKey = clearKey,
    )

/** What to send for the picture settings. An empty [provider] turns it off. */
data class ImageSaveRequest(
    val provider: String,
    val model: String,
    val style: String,
    val apiKey: String?,
    val clearKey: Boolean,
) {
    override fun toString() = "ImageSaveRequest(provider=$provider, model=$model, keyTyped=${apiKey != null}, clearKey=$clearKey)"
}

fun imageSaveRequest(provider: String, model: String, style: String, typedKey: String, clearKey: Boolean) =
    ImageSaveRequest(provider, model.trim(), style, typedKey.trim().ifEmpty { null }, clearKey)

/** The line under the picture form while nothing was just saved: a provider with no key yet is not ready. */
fun imageReadyHint(saved: ImageSettings?, providerOn: Boolean, status: String): String =
    status.ifEmpty { if (saved != null && providerOn && !saved.ready && saved.problem.isEmpty()) "Not ready yet: add a key." else "" }

/** The Library card's result line after a refresh: what changed, and how many books there are now. */
fun libraryRefreshText(total: Int, added: Int, removed: Int): String {
    val changes = listOfNotNull(
        if (added > 0) "${countText(added, "book")} added" else null,
        if (removed > 0) "${countText(removed, "book")} removed" else null,
    )
    return "${changes.joinToString(", ").ifEmpty { "No new books" }}. ${countText(total, "book")} in the library."
}

/** How many of [after] are new and how many of [before] are gone, by slug. */
fun libraryDiff(before: List<String>, after: List<String>): Pair<Int, Int> {
    val old = before.toSet()
    val now = after.toSet()
    return now.count { it !in old } to old.count { it !in now }
}

/** "Living Room Tablet (this device)". */
fun deviceTitle(d: FamilyDevice): String = if (d.current) "${d.name} (this device)" else d.name

/** The day of [ts] in a line of text: "today", "yesterday", "Dec 5", or "Dec 5, 2025" when it was another year. */
fun dayAgoText(ts: Double, nowMs: Long = System.currentTimeMillis(), zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault()): String {
    val now = java.util.Calendar.getInstance(zone).apply { timeInMillis = nowMs }
    val day = java.util.Calendar.getInstance(zone).apply { timeInMillis = (ts * 1000).toLong() }
    fun same(a: java.util.Calendar, b: java.util.Calendar) =
        a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR) && a.get(java.util.Calendar.DAY_OF_YEAR) == b.get(java.util.Calendar.DAY_OF_YEAR)
    if (same(day, now)) return "today"
    val yesterday = (now.clone() as java.util.Calendar).apply { add(java.util.Calendar.DAY_OF_YEAR, -1) }
    if (same(day, yesterday)) return "yesterday"
    if (day.get(java.util.Calendar.YEAR) != now.get(java.util.Calendar.YEAR)) return dayText(ts, zone, locale)
    return java.text.SimpleDateFormat("MMM d", locale).apply { timeZone = zone }.format(java.util.Date((ts * 1000).toLong()))
}

private fun deviceUsedText(lastUsedAt: Double?, nowMs: Long, zone: TimeZone, locale: Locale): String =
    lastUsedAt?.takeIf { it > 0 }?.let { "Used ${dayAgoText(it, nowMs, zone, locale)}" } ?: "Not used yet"

/** "Used yesterday, added Dec 5". */
fun deviceDetail(d: FamilyDevice, nowMs: Long = System.currentTimeMillis(), zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault()): String =
    "${deviceUsedText(d.lastUsedAt, nowMs, zone, locale)}, added ${dayAgoText(d.createdAt, nowMs, zone, locale)}"

/** The family devices one person added, the last used first. */
data class DeviceGroup(val who: String, val devices: List<FamilyDevice>)

/** The devices by who added them. The group with this device comes first, then the ones used last. */
fun deviceGroups(devices: List<FamilyDevice>): List<DeviceGroup> {
    fun activity(d: FamilyDevice) = maxOf(d.lastUsedAt ?: 0.0, d.createdAt)
    val order = compareByDescending<FamilyDevice> { it.current }.thenByDescending { activity(it) }
    return devices.groupBy { it.createdBy?.trim().orEmpty() }
        .map { (who, list) -> DeviceGroup(who.ifEmpty { "Unknown" }, list.sortedWith(order)) }
        .sortedWith(compareByDescending<DeviceGroup> { g -> g.devices.any { it.current } }.thenByDescending { g -> g.devices.maxOf { activity(it) } })
}

/** The first items of a long list. One over the limit is shown too, as "Show 1 more" would take the same room. */
fun <T> shortList(all: List<T>, limit: Int = 5): List<T> = if (all.size <= limit + 1) all else all.take(limit)

/** "3 devices, last used today", with a word when the one in hand is among them. */
fun deviceGroupDetail(g: DeviceGroup, nowMs: Long = System.currentTimeMillis(), zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault()): String {
    val used = g.devices.mapNotNull { it.lastUsedAt?.takeIf { t -> t > 0 } }.maxOrNull()
    return countText(g.devices.size, "device") +
        (used?.let { ", last used ${dayAgoText(it, nowMs, zone, locale)}" } ?: ", not used yet") +
        if (g.devices.any { it.current }) ". Includes this one." else ""
}

/** The text AI's line on the System page: which provider is set up, and how it stands. */
fun aiSummary(saved: AiSettings?): String = when {
    saved == null -> ""
    !saved.hasKey && saved.provider != "custom" -> "Not set up"
    else -> "${providerLabel(AI_PROVIDERS, saved.provider)} · " + when {
        saved.problem.isNotEmpty() -> "Needs attention"
        saved.enabled -> "Suggests automatically"
        else -> "Suggests when asked"
    }
}

/** The picture maker's line on the System page. */
fun imageSummary(saved: ImageSettings?): String = when {
    saved == null -> ""
    saved.provider.isEmpty() || saved.ready -> providerLabel(IMAGE_PROVIDERS, saved.provider)
    else -> "${providerLabel(IMAGE_PROVIDERS, saved.provider)} · ${if (saved.problem.isNotEmpty()) "Needs attention" else "Needs a key"}"
}

/** The line after saving the picture settings. */
fun imageSavedText(saved: ImageSettings): String =
    if (saved.provider.isNotEmpty() && !saved.ready && saved.problem.isEmpty()) "Saved. Add a key to make pictures." else aiSavedText(saved.problem, saved.note)
