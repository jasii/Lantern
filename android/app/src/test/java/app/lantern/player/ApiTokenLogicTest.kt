package app.lantern.player

import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiTokenLogicTest {
    @Test fun mcpUrlDropsTrailingSlashes() {
        assertEquals("https://home.example/mcp", mcpUrl("https://home.example/"))
        assertEquals("http://10.0.0.5:8080/mcp", mcpUrl(" http://10.0.0.5:8080 "))
    }

    @Test fun snippetsMatchTheWeb() {
        val s = buildAiSnippets("https://home.example", "yt_abc")
        assertEquals("claude mcp add --transport http lantern https://home.example/mcp --header \"Authorization: Bearer yt_abc\"", s.claudeCode)
        assertEquals(
            "{\n  \"mcpServers\": {\n    \"lantern\": {\n      \"serverUrl\": \"https://home.example/mcp\",\n" +
                "      \"headers\": {\n        \"Authorization\": \"Bearer yt_abc\"\n      }\n    }\n  }\n}",
            s.antigravity,
        )
        assertEquals(
            "{\n  \"mcpServers\": {\n    \"lantern\": {\n      \"type\": \"http\",\n      \"url\": \"https://home.example/mcp\",\n" +
                "      \"headers\": {\n        \"Authorization\": \"Bearer yt_abc\"\n      }\n    }\n  }\n}",
            s.other,
        )
    }

    @Test fun blankTokenLeavesThePlaceholder() {
        assertTrue(buildAiSnippets("https://h.example", "").claudeCode.contains("Bearer $TOKEN_PLACEHOLDER"))
        assertTrue(buildAiSnippets("https://h.example", null).other.contains("Bearer $TOKEN_PLACEHOLDER"))
    }

    @Test fun tokenNames() {
        assertEquals("Living Room", tokenNameOrDefault("  Living Room "))
        assertEquals("Device Token", tokenNameOrDefault("   "))
    }

    @Test fun tokenDetailShowsLastUseOnlyWhenUsed() {
        val utc = TimeZone.getTimeZone("UTC")
        val made = 1_765_000_000.0 // Dec 6, 2025
        assertEquals("Created Dec 6, 2025", tokenDetail(ApiToken("1", "a", made, null), utc, Locale.US))
        assertEquals("Created Dec 6, 2025", tokenDetail(ApiToken("1", "a", made, 0.0), utc, Locale.US))
        assertEquals("Created Dec 6, 2025, last used Dec 7, 2025", tokenDetail(ApiToken("1", "a", made, made + 86_400), utc, Locale.US))
    }

    @Test fun oldServersMeanFullAccessAndNoExpiry() {
        assertEquals(TokenScope.FULL, tokenScopeOf(null))
        assertEquals(TokenScope.FULL, tokenScopeOf("something new"))
        assertEquals(TokenScope.MCP, tokenScopeOf("mcp"))
        val old = ApiToken("1", "a", 0.0, null)
        assertEquals("Everything · Never expires", tokenAccessLine(old, 100.0, utc(), Locale.US))
    }

    @Test fun expiryTextShowsFutureAndPast() {
        val day = 86_400.0
        val t = 1_770_000_000.0
        assertEquals("Never expires", tokenExpiryText(null, t, utc(), Locale.US))
        assertTrue(tokenExpiryText(t + day, t, utc(), Locale.US).startsWith("Expires "))
        assertTrue(tokenExpiryText(t - day, t, utc(), Locale.US).startsWith("Expired "))
        assertEquals("AI assistant only · Expires Feb 3, 2026", tokenAccessLine(ApiToken("1", "a", 0.0, null, 1_770_100_000.0, TokenScope.MCP), t, utc(), Locale.US))
    }

    @Test fun expiryChoicesDefaultToNinetyDays() {
        assertEquals(listOf(30, 90, 365, null), TOKEN_EXPIRY_CHOICES.map { it.days })
        assertEquals(listOf("30 days", "90 days", "1 year", "Never"), TOKEN_EXPIRY_CHOICES.map { it.label })
        assertEquals(90, DEFAULT_TOKEN_EXPIRY_DAYS)
        assertEquals(listOf("Everything", "AI assistant only"), TokenScope.values().map { it.label })
    }

    private fun utc() = TimeZone.getTimeZone("UTC")
}
