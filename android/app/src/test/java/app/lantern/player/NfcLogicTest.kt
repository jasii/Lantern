package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NfcLogicTest {
    private fun card(slug: String, cardId: String) = LanternCard(
        slug = slug, archiveName = "$slug.7z", archiveSize = 1, title = slug, author = "", cardId = cardId,
        category = "stories", languages = "en", description = "", coverUrl = null, tracks = emptyList(),
    )

    /** A one-record message holding a well-known URI record with the given prefix code and text. */
    private fun uriMessage(code: Int, text: String): ByteArray {
        val payload = byteArrayOf(code.toByte()) + text.toByteArray()
        return byteArrayOf(0xD1.toByte(), 1, payload.size.toByte(), 'U'.code.toByte()) + payload
    }

    private fun absoluteUriMessage(uri: String): ByteArray {
        val t = uri.toByteArray()
        return byteArrayOf(0xD3.toByte(), t.size.toByte(), 0) + t
    }

    // Links

    @Test fun shareLinkGivesTheId() {
        assertEquals("aB3_-", idFromCardLink("https://share.yoto.co/p/aB3_-"))
        assertEquals("Ab123", idFromCardLink("https://www.share.yoto.co/p/Ab123?sig=abc&x=1#frag"))
    }

    @Test fun shortLinkGivesTheId() {
        assertEquals("Ab123", idFromCardLink("https://yoto.io/Ab123"))
        assertEquals("Ab123", idFromCardLink("https://www.yoto.io/Ab123?s=1"))
        assertEquals("Ab123", idFromCardLink("HTTPS://YOTO.IO/Ab123"))
    }

    @Test fun idIsCaseSensitive() {
        assertEquals("aBcDe", idFromCardLink("https://yoto.io/aBcDe"))
    }

    @Test fun otherLinksGiveNothing() {
        val bad = listOf(
            "http://yoto.io/Ab123", "https://evil.com/Ab123", "https://yoto.io.evil.com/Ab123",
            "https://user@yoto.io/Ab123", "https://yoto.io:8443/Ab123", "https://yoto.io/Ab12", "https://yoto.io/Ab1234",
            "https://yoto.io/Ab123/", "https://yoto.io/Ab123/more", "https://yoto.io/Ab 12", "https://yoto.io/Ab%31 2",
            "https://yoto.io/p/Ab123", "https://share.yoto.co/Ab123", "https://share.yoto.co/p/Ab12", "https://share.yoto.co/p/Ab123/x",
            "https://yoto.io", "https://yoto.io?x=Ab123", "https://yoto.io/", "", "https://", "ftp://yoto.io/Ab123",
            "https://other.share.yoto.co/p/Ab123", "https://yoto.io/Ab12\u00e9",
        )
        bad.forEach { assertNull(it, idFromCardLink(it)) }
    }

    @Test fun veryLongLinkIsRefused() {
        assertNull(idFromCardLink("https://yoto.io/Ab123?" + "a".repeat(5000)))
    }

    @Test fun uriRecordPrefixCodes() {
        assertEquals("https://yoto.io/Ab123", uriFromUriPayload(byteArrayOf(4) + "yoto.io/Ab123".toByteArray()))
        assertEquals("https://www.x", uriFromUriPayload(byteArrayOf(2) + "x".toByteArray()))
        assertNull(uriFromUriPayload(byteArrayOf(0x23) + "x".toByteArray()))
        assertNull(uriFromUriPayload(byteArrayOf()))
        assertNull(uriFromUriPayload(byteArrayOf(4, 0xC3.toByte(), 0x28)))
    }

    // Reading tags

    @Test fun originalCardWithPrefixCode() {
        assertEquals(TagReading.Card("Ab123", true, "https://yoto.io/Ab123?sig=zzz"), readTag(uriMessage(4, "yoto.io/Ab123?sig=zzz")))
        assertEquals(TagReading.Card("Ab123", true, "https://share.yoto.co/p/Ab123?s=1"), readTag(uriMessage(0, "https://share.yoto.co/p/Ab123?s=1")))
    }

    @Test fun originalCardAsAbsoluteUri() {
        assertEquals(TagReading.Card("Ab123", true, "https://yoto.io/Ab123"), readTag(absoluteUriMessage("https://yoto.io/Ab123")))
    }

    @Test fun lanternTagRoundTrips() {
        val message = lanternTagMessage("abcDE", "app.lantern.player")!!
        assertEquals(TagReading.Card("abcDE", false), readTag(message))
        assertEquals(TagReading.Card("absK3f9Q", false), readTag(lanternTagMessage("absK3f9Q", "app.lantern.player")))
    }

    @Test fun lanternTagFitsAnNtag213() {
        val longest = lanternTagMessage("a".repeat(NFC_ID_MAX), "app.lantern.player.debug")!!
        assertTrue(longest.size <= NFC_TAG_CAPACITY)
        assertTrue(lanternTagMessage("abcde", "app.lantern.player")!!.size < 100)
    }

    @Test fun lanternTagRejectsBadIds() {
        assertNull(lanternTagMessage("", "p"))
        assertNull(lanternTagMessage("a".repeat(NFC_ID_MAX + 1), "p"))
        assertNull(lanternTagMessage("a b", "p"))
        assertNull(lanternTagMessage("a/b", "p"))
        assertNull(lanternTagMessage("caf\u00e9", "p"))
        assertNull(lanternTagMessage("a".repeat(NFC_ID_MAX), "p".repeat(100)))
    }

    @Test fun lanternPayloadChecks() {
        assertEquals("abcde", decodeLanternPayload(byteArrayOf(1) + "abcde".toByteArray()))
        assertNull(decodeLanternPayload(byteArrayOf(2) + "abcde".toByteArray()))
        assertNull(decodeLanternPayload(byteArrayOf(0) + "abcde".toByteArray()))
        assertNull(decodeLanternPayload(byteArrayOf(1)))
        assertNull(decodeLanternPayload(byteArrayOf()))
        assertNull(decodeLanternPayload(byteArrayOf(1) + "ab cd".toByteArray()))
        assertNull(decodeLanternPayload(byteArrayOf(1, 0xC3.toByte(), 0xA9.toByte())))
        assertNull(decodeLanternPayload(byteArrayOf(1) + ByteArray(NFC_ID_MAX + 1) { 'a'.code.toByte() }))
    }

    @Test fun emptyAndOtherMessagesAreNotCards() {
        assertEquals(TagReading.NotCard, readTag(null))
        assertEquals(TagReading.NotCard, readTag(byteArrayOf()))
        // A text record.
        val text = byteArrayOf(0xD1.toByte(), 1, 3, 'T'.code.toByte(), 2, 'e'.code.toByte(), 'n'.code.toByte())
        assertEquals(TagReading.NotCard, readTag(text))
        assertEquals(TagReading.NotCard, readTag(uriMessage(4, "example.com/Ab123")))
        assertEquals(TagReading.NotCard, readTag(uriMessage(4, "yoto.io/toolong")))
    }

    @Test fun junkNeverCrashes() {
        val junk = listOf(
            byteArrayOf(0), byteArrayOf(0xD1.toByte()), byteArrayOf(0xD1.toByte(), 1), byteArrayOf(0xD1.toByte(), 1, 50, 'U'.code.toByte(), 4),
            byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
            // Long record claiming a huge payload.
            byteArrayOf(0xC1.toByte(), 1, 0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 'U'.code.toByte()),
            // Chunked record.
            byteArrayOf(0xB1.toByte(), 1, 1, 'U'.code.toByte(), 4),
            // Missing the last record flag.
            byteArrayOf(0x91.toByte(), 1, 1, 'U'.code.toByte(), 4),
            ByteArray(MAX_JUNK) { 0x55 },
        )
        junk.forEach { assertEquals(TagReading.Unreadable, readTag(it)) }
        // Random bytes must give an answer, whatever it is.
        val rnd = java.util.Random(7)
        repeat(2000) { readTag(ByteArray(rnd.nextInt(200)).also(rnd::nextBytes)); classifyTag(ByteArray(rnd.nextInt(200)).also(rnd::nextBytes)) }
    }

    @Test fun invalidUtf8InAUriIsNotACard() {
        val payload = byteArrayOf(4) + "yoto.io/Ab12".toByteArray() + byteArrayOf(0xC3.toByte(), 0x28)
        val message = byteArrayOf(0xD1.toByte(), 1, payload.size.toByte(), 'U'.code.toByte()) + payload
        assertEquals(TagReading.NotCard, readTag(message))
    }

    @Test fun twoRecordsFirstCardWins() {
        val lantern = lanternTagMessage("abcde", "app.lantern.player")!!
        assertEquals("abcde", (readTag(lantern) as TagReading.Card).id)
    }

    // Writing

    @Test fun classifyWhatIsOnATag() {
        assertEquals(TagContent.EMPTY, classifyTag(null))
        assertEquals(TagContent.EMPTY, classifyTag(byteArrayOf()))
        assertEquals(TagContent.EMPTY, classifyTag(byteArrayOf(0xD0.toByte(), 0, 0)))
        assertEquals(TagContent.ORIGINAL_CARD, classifyTag(uriMessage(4, "yoto.io/Ab123?x=1")))
        assertEquals(TagContent.ORIGINAL_CARD, classifyTag(uriMessage(4, "share.yoto.co/anything")))
        assertEquals(TagContent.ORIGINAL_CARD, classifyTag(absoluteUriMessage("https://www.yoto.io/Ab123")))
        assertEquals(TagContent.LANTERN_CARD, classifyTag(lanternTagMessage("abcde", "app.lantern.player")))
        assertEquals(TagContent.OTHER, classifyTag(uriMessage(4, "example.com")))
        assertEquals(TagContent.OTHER, classifyTag(byteArrayOf(1, 2, 3)))
    }

    // Lookup

    @Test fun lookupMatchesTheCardIdExactlyFirst() {
        val cards = listOf(card("one", "AbCde"), card("abcde", ""), card("two", "abcde"))
        assertEquals("one", findCardForTag("AbCde", true, cards)?.slug)
        assertEquals("two", findCardForTag("abcde", true, cards)?.slug)
    }

    @Test fun lookupFallsBackToTheSlugOnlyForLanternTags() {
        val cards = listOf(card("a-story", ""))
        assertEquals("a-story", findCardForTag("a-story", false, cards)?.slug)
        assertNull(findCardForTag("a-story", true, cards))
        assertNull(findCardForTag("nope", false, cards))
    }

    @Test fun tagIdPrefersTheCardId() {
        assertEquals("absK3f9Q", tagIdFor(card("my-story", "absK3f9Q")))
        assertEquals("my-story", tagIdFor(card("my-story", "")))
        assertEquals("my-story", tagIdFor(card("my-story", "bad id")))
        assertNull(tagIdFor(card("a slug with spaces", "")))
    }

    // Taps

    @Test fun repeatTapsAreIgnoredWithinTwoSeconds() {
        assertTrue(isRepeatTap("k", 1000, "k", 2500))
        assertFalse(isRepeatTap("k", 1000, "k", 3001))
        assertFalse(isRepeatTap("k", 1000, "other", 1500))
        assertFalse(isRepeatTap(null, 0, "k", 10))
    }

    @Test fun pendingTapsExpireAfterTwoMinutes() {
        assertTrue(isFreshTap(0, NFC_PENDING_MS))
        assertFalse(isFreshTap(0, NFC_PENDING_MS + 1))
        assertFalse(isFreshTap(5000, 1000))
    }

    private companion object { const val MAX_JUNK = 9000 }
}
