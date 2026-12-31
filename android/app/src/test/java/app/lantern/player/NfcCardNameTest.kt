package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NfcCardNameTest {
    private fun page(data: String, head: String = "<title>Not found</title>") =
        """<html><head>$head</head><body><script id="__NEXT_DATA__" type="application/json">$data</script></body></html>"""

    private fun props(inner: String) = """{"props":{"pageProps":$inner},"page":"/p/[id]"}"""

    // ---- The page ----

    @Test fun `a good card gives its title`() {
        val html = page(props("""{"card":{"title":"Moana"},"isPhysicalCard":true,"contentId":"dssM4"}"""))
        assertEquals("Moana", cardNameFromPage(html, "dssM4"))
    }

    @Test fun `the name is found in the nested forms`() {
        assertEquals("Nested", cardNameFromPage(page(props("""{"card":{"card":{"title":"Nested"}}}""")), "dssM4"))
        assertEquals("Meta", cardNameFromPage(page(props("""{"card":{"metadata":{"title":"Meta"}}}""")), "dssM4"))
        // The outer title wins over the inner ones.
        assertEquals("Top", cardNameFromPage(page(props("""{"card":{"title":"Top","card":{"title":"In"},"metadata":{"title":"M"}}}""")), "dssM4"))
    }

    @Test fun `escapes in the data are read`() {
        val html = page(props("""{"card":{"title":"Caf\u00e9 \"Moana\"\n2"}}"""))
        assertEquals("Café \"Moana\" 2", cardNameFromPage(html, "dssM4"))
    }

    @Test fun `a null card is not found and does not fall back`() {
        val html = page(props("""{"card":null,"isPhysicalCard":false}"""), "<title>Not found</title><meta property=\"og:title\" content=\"Something\">")
        assertNull(cardNameFromPage(html, "dssM4"))
    }

    @Test fun `another card's page gives nothing`() {
        val html = page(props("""{"card":{"title":"Moana"},"contentId":"other"}"""), "<meta property=\"og:title\" content=\"Moana\">")
        assertNull(cardNameFromPage(html, "dssM4"))
        assertEquals("Moana", cardNameFromPage(page(props("""{"card":{"title":"Moana"},"contentId":"dssM4"}""")), "dssM4"))
    }

    @Test fun `junk never throws`() {
        listOf(
            "", "<html>", "not html at all", page("{"), page("[1,2"), page("null"), page("42"), page("\"x\""), page("""{"props":1}"""),
            page("""{"props":{"pageProps":[]}}"""), page("""{"props":{"pageProps":{"card":5}}}"""), page("""{"props":{"pageProps":{"card":{"title":7}}}}"""),
            page("""{"a":tru}"""), page("""{"a":"\u12"}"""), page("[" .repeat(5000)), page("\"\\"), "<script id=\"__NEXT_DATA__\">",
            "<meta property=\"og:title\"", "<meta content=\"", "&#99999999999;",
        ).forEach { assertNull(it.take(40), cardNameFromPage(it, "dssM4")) }
    }

    @Test fun `without usable data the og title is used in either attribute order`() {
        assertEquals("Moana", cardNameFromPage("<meta property=\"og:title\" content=\"Moana\">", "dssM4"))
        assertEquals("Moana", cardNameFromPage("<meta content=\"Moana\" property=\"og:title\"/>", "dssM4"))
        assertEquals("Moana", cardNameFromPage("<META CONTENT='Moana' PROPERTY='og:title'>", "dssM4"))
        // Unreadable data falls back too, and a card without a name in the data does.
        assertEquals("Moana", cardNameFromPage(page("{oops", "<meta property=\"og:title\" content=\"Moana\">"), "dssM4"))
        assertEquals("Moana", cardNameFromPage(page(props("""{"card":{}}"""), "<meta property=\"og:title\" content=\"Moana\">"), "dssM4"))
        assertEquals("Moana", cardNameFromPage(page(props("""{"other":1}"""), "<meta property=\"og:title\" content=\"Moana\">"), "dssM4"))
    }

    @Test fun `the html title is never used`() {
        assertNull(cardNameFromPage("<html><head><title>Moana</title></head></html>", "dssM4"))
        assertNull(cardNameFromPage(page("{oops", "<title>Moana</title><meta property=\"og:description\" content=\"x\">"), "dssM4"))
    }

    @Test fun `entities in the og title are unescaped`() {
        val html = "<meta property=\"og:title\" content=\"Tom &amp; Jerry &quot;Live&quot; &lt;3 &#39;s &#x41;&#66; &unknown; &gt;\">"
        assertEquals("Tom & Jerry \"Live\" <3 's AB &unknown; >", cardNameFromPage(html, "dssM4"))
        // A ">" inside the quoted value does not end the tag.
        assertEquals("a > b", cardNameFromPage("<meta property=\"og:title\" content=\"a > b\">", "dssM4"))
    }

    @Test fun `names are cleaned`() {
        val html = page(props("""{"card":{"title":"  Moa\u0000na\u200b \n\t 2\u2028x  "}}"""))
        assertEquals("Moa na 2 x", cardNameFromPage(html, "dssM4"))
        assertNull(cardNameFromPage(page(props("""{"card":{"title":"  \u0007 "}}""")), "dssM4"))
        val long = "y".repeat(500)
        assertEquals("y".repeat(120), cardNameFromPage(page(props("""{"card":{"title":"$long"}}""")), "dssM4"))
        assertEquals("y".repeat(120), cardNameFromPage("<meta property=\"og:title\" content=\"$long\">", "dssM4"))
    }

    @Test fun `cleaning cuts at 120 without splitting a pair or leaving a trailing space`() {
        assertEquals("Moana", cleanCardName(" Moana "))
        assertNull(cleanCardName(null))
        assertNull(cleanCardName("   "))
        val cut = cleanCardName("a".repeat(119) + "\uD83D\uDE00")!!
        assertEquals("a".repeat(119), cut)
        assertEquals("a".repeat(119), cleanCardName("a".repeat(119) + " b"))
        assertTrue(cleanCardName("x".repeat(1000))!!.length == NFC_CARD_NAME_MAX)
    }

    // ---- Which pages may be requested ----

    @Test fun `only the card's own page on a card host may be requested`() {
        assertTrue(cardPageHostAllowed("https://share.yoto.co/p/dssM4?sig=abc", "dssM4"))
        assertTrue(cardPageHostAllowed("https://yoto.io/dssM4", "dssM4"))
        assertTrue(cardPageHostAllowed("https://www.yoto.io/dssM4", "dssM4"))
        assertFalse(cardPageHostAllowed("https://yoto.io/dssM4", "other"))
        assertFalse(cardPageHostAllowed("http://yoto.io/dssM4", "dssM4"))
        assertFalse(cardPageHostAllowed("https://evil.example/dssM4", "dssM4"))
        assertFalse(cardPageHostAllowed("https://yoto.io.evil.example/dssM4", "dssM4"))
        assertFalse(cardPageHostAllowed("https://yoto.io@evil.example/dssM4", "dssM4"))
        assertFalse(cardPageHostAllowed("https://yoto.io:8443/dssM4", "dssM4"))
        assertFalse(cardPageHostAllowed("https://login.yoto.io/dssM4", "dssM4"))
        assertFalse(cardPageHostAllowed("", "dssM4"))
    }

    @Test fun `each redirect target is checked`() {
        val here = "https://yoto.io/dssM4"
        assertEquals("https://share.yoto.co/p/dssM4?x=1", nextCardPageHop(here, "https://share.yoto.co/p/dssM4?x=1", "dssM4"))
        assertEquals("https://yoto.io/dssM4", nextCardPageHop("https://yoto.io/dssM4?a=b", "/dssM4", "dssM4"))
        assertEquals("https://share.yoto.co/p/dssM4", nextCardPageHop("https://share.yoto.co/p/dssM4?a=b", "dssM4", "dssM4"))
        assertNull(nextCardPageHop(here, "https://evil.example/dssM4", "dssM4"))
        assertNull(nextCardPageHop(here, "//evil.example/dssM4", "dssM4"))
        assertNull(nextCardPageHop(here, "http://yoto.io/dssM4", "dssM4"))
        assertNull(nextCardPageHop(here, "https://yoto.io/other", "dssM4"))
        assertNull(nextCardPageHop(here, "/login", "dssM4"))
        assertNull(nextCardPageHop(here, "https://yoto.io/dssM4 x", "dssM4"))
        assertNull(nextCardPageHop(here, null, "dssM4"))
        assertNull(nextCardPageHop(here, "", "dssM4"))
        assertNull(nextCardPageHop(here, "x".repeat(3000), "dssM4"))
    }

    @Test fun `a card is tried for a name once a run`() {
        val tried = NfcNameAttempts()
        assertTrue(tried.first("dssM4"))
        assertFalse(tried.first("dssM4"))
        assertTrue(tried.first("other"))
    }

    @Test fun `the fetch refuses a link that is not the card's page without any request`() {
        assertNull(fetchCardPage("https://evil.example/dssM4", "dssM4"))
        assertNull(fetchCardPage("https://yoto.io/dssM4", "other"))
        assertNull(fetchCardPage("not a link", "dssM4"))
    }
}
