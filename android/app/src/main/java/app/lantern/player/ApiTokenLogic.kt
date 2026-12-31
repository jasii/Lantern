package app.lantern.player

import java.util.Locale
import java.util.TimeZone

/** Plain helpers for API tokens and "Connect an AI assistant" (web `Devices`, `aiConnect.ts`). */

const val TOKEN_PLACEHOLDER = "<your token>"

/** What a token may reach. The server enforces it; "full" is what every token had before scopes existed. */
enum class TokenScope(val wire: String, val label: String) {
    FULL("full", "Everything"),
    MCP("mcp", "AI assistant only"),
}

/** The scope the server named; a missing or unknown value (an older server) is full access. */
fun tokenScopeOf(raw: String?): TokenScope = TokenScope.values().firstOrNull { it.wire == raw } ?: TokenScope.FULL

/** One choice of how long a new token lives; [days] null means it never expires. */
data class TokenExpiry(val days: Int?, val label: String)

val TOKEN_EXPIRY_CHOICES = listOf(
    TokenExpiry(30, "30 days"),
    TokenExpiry(90, "90 days"),
    TokenExpiry(365, "1 year"),
    TokenExpiry(null, "Never"),
)

const val DEFAULT_TOKEN_EXPIRY_DAYS = 90

/**
 * A device token from `GET /api/auth/tokens`. Times are epoch seconds. [expiresAt] null means it never expires,
 * which is also what an older server (without the field) means.
 */
data class ApiToken(
    val id: String,
    val name: String,
    val createdAt: Double,
    val lastUsedAt: Double?,
    val expiresAt: Double? = null,
    val scope: TokenScope = TokenScope.FULL,
)

data class AiSnippets(val claudeCode: String, val antigravity: String, val other: String)

fun mcpUrl(origin: String): String = origin.trim().trimEnd('/') + "/mcp"

private fun jsonString(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

/** The three copy-paste setups, the same text as the web. A blank [token] leaves the placeholder to replace. */
fun buildAiSnippets(origin: String, token: String? = null): AiSnippets {
    val url = mcpUrl(origin)
    val auth = "Bearer ${token?.takeIf { it.isNotBlank() } ?: TOKEN_PLACEHOLDER}"
    fun config(urlKey: String, extra: String = "") =
        "{\n  \"mcpServers\": {\n    \"lantern\": {\n$extra      \"$urlKey\": ${jsonString(url)},\n" +
            "      \"headers\": {\n        \"Authorization\": ${jsonString(auth)}\n      }\n    }\n  }\n}"
    return AiSnippets(
        claudeCode = "claude mcp add --transport http lantern $url --header ${jsonString("Authorization: $auth")}",
        antigravity = config("serverUrl"),
        other = config("url", "      \"type\": \"http\",\n"),
    )
}

/** The name to send for a new token; blank gets the web's default. */
fun tokenNameOrDefault(name: String): String = name.trim().ifEmpty { "Device Token" }

/** "Created Dec 5, 2026, last used Dec 9, 2026". */
fun tokenDetail(t: ApiToken, zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault()): String =
    "Created ${dayText(t.createdAt, zone, locale)}" +
        (t.lastUsedAt?.takeIf { it > 0 }?.let { ", last used ${dayText(it, zone, locale)}" } ?: "")

/** "Never expires", "Expires Mar 3, 2027" or "Expired Mar 3, 2027". */
fun tokenExpiryText(
    expiresAt: Double?,
    nowSec: Double = System.currentTimeMillis() / 1000.0,
    zone: TimeZone = TimeZone.getDefault(),
    locale: Locale = Locale.getDefault(),
): String = when {
    expiresAt == null -> "Never expires"
    expiresAt <= nowSec -> "Expired ${dayText(expiresAt, zone, locale)}"
    else -> "Expires ${dayText(expiresAt, zone, locale)}"
}

/** The second line of a token row: what it can reach and when it stops working. */
fun tokenAccessLine(
    t: ApiToken,
    nowSec: Double = System.currentTimeMillis() / 1000.0,
    zone: TimeZone = TimeZone.getDefault(),
    locale: Locale = Locale.getDefault(),
): String = "${t.scope.label} · ${tokenExpiryText(t.expiresAt, nowSec, zone, locale)}"

const val PASSWORD_CHANGED_TEXT = "Password changed. Your other devices were signed out."
