package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NfcRelayTest {
    private fun uriMessage(text: String): ByteArray {
        val payload = byteArrayOf(0) + text.toByteArray()
        return byteArrayOf(0xD1.toByte(), 1, payload.size.toByte(), 'U'.code.toByte()) + payload
    }

    // A card link arriving as a VIEW intent goes through idFromCardLink, the same as a tag's link.

    @Test fun cardLinksAsViewDataGiveTheId() {
        assertEquals("Ab123", idFromCardLink("https://yoto.io/Ab123"))
        assertEquals("Ab123", idFromCardLink("https://www.yoto.io/Ab123?x=1"))
        assertEquals("Ab123", idFromCardLink("https://share.yoto.co/p/Ab123"))
        assertEquals("Ab123", idFromCardLink("https://www.share.yoto.co/p/Ab123#f"))
    }

    @Test fun otherViewDataGivesNothing() {
        listOf(
            "https://evil.example/Ab123", "https://yoto.io/", "https://yoto.io/p/Ab123", "https://share.yoto.co/Ab123",
            "https://yoto.io/Ab123/x", "https://login.yoto.io/Ab123", "http://yoto.io/Ab123", "file:///sdcard/Ab123",
            "javascript:alert(1)", "intent://yoto.io/Ab123#Intent;scheme=https;end", "content://yoto.io/Ab123",
            "https://yoto.io@evil.example/Ab123", "https://yoto.io.evil.example/Ab123", "", "Ab123",
        ).forEach { assertNull(it, idFromCardLink(it)) }
    }

    // The link is kept in memory for the relay, and only when it is a card link.

    @Test fun tagReadingKeepsTheFullLink() {
        val r = readTag(uriMessage("https://share.yoto.co/p/Ab123?sig=secret")) as TagReading.Card
        assertEquals("Ab123", r.id)
        assertTrue(r.original)
        assertEquals("https://share.yoto.co/p/Ab123?sig=secret", r.link)
    }

    @Test fun lanternTagHasNoLink() {
        val r = readTag(lanternTagMessage("abcde", "app.lantern.player")) as TagReading.Card
        assertNull(r.link)
    }

    @Test fun aLinkThatIsNotACardIsNotKept() {
        assertEquals(TagReading.NotCard, readTag(uriMessage("https://yoto.io/Ab123/more")))
        assertEquals(TagReading.NotCard, readTag(uriMessage("https://example.com/Ab123")))
    }

    @Test fun toStringLeavesTheLinkOut() {
        val link = "https://share.yoto.co/p/Ab123?sig=secret"
        val reading = TagReading.Card("Ab123", true, link)
        val tap = NfcTap.Card("Ab123", true, "k", 1L, link)
        listOf(reading.toString(), tap.toString(), NfcFlowState("Ab123", false, link, true, "App").toString()).forEach {
            assertFalse(it, it.contains("secret"))
            assertFalse(it, it.contains("yoto.co"))
            assertTrue(it, it.contains("Ab123"))
        }
    }

    // The unknown-card dialog

    @Test fun parentWithLinkAndAppGetsBothButtons() {
        val c = nfcUnknownChoices(canLink = true, mayRelay = true, hasLink = true, originalLabel = "Other")
        assertTrue(c.show && c.canLink)
        assertEquals("Other", c.openIn)
    }

    @Test fun offlineParentGetsOnlyOpenIn() {
        val c = nfcUnknownChoices(canLink = false, mayRelay = true, hasLink = true, originalLabel = "Other")
        assertTrue(c.show)
        assertFalse(c.canLink)
        assertEquals("Other", c.openIn)
    }

    @Test fun childNeverGetsAWayOut() {
        val c = nfcUnknownChoices(canLink = false, mayRelay = false, hasLink = true, originalLabel = "Other")
        assertNull(c.openIn)
        assertFalse(c.show)
    }

    @Test fun noLinkOrNoAppMeansNoOpenIn() {
        assertNull(nfcUnknownChoices(true, true, hasLink = false, originalLabel = "Other").openIn)
        assertNull(nfcUnknownChoices(true, true, hasLink = true, originalLabel = null).openIn)
        assertNull(nfcUnknownChoices(true, true, hasLink = true, originalLabel = " ").openIn)
        assertFalse(nfcUnknownChoices(false, true, hasLink = true, originalLabel = null).show)
    }

    private fun add(
        original: Boolean = true, mayRelay: Boolean = true, hasLink: Boolean = true, live: Boolean = true, mayAdd: Boolean = true, canLink: Boolean = false,
    ) = nfcUnknownChoices(canLink, mayRelay, hasLink, null, original, live, mayAdd)

    @Test fun someoneWhoMayAddCanEvenWhenLinkingIsNotPossible() {
        val c = add()
        assertTrue(c.canAdd && c.show)
        assertFalse(c.canLink)
    }

    @Test fun addNeedsEveryCondition() {
        listOf(add(original = false), add(mayRelay = false), add(hasLink = false), add(live = false), add(mayAdd = false))
            .forEach { assertFalse(it.canAdd) }
        assertFalse(nfcUnknownChoices(true, true, true, "Other").canAdd)
    }

    @Test fun buttonAndNoticeWords() {
        assertEquals("Open in Other", nfcOpenInLabel("Other"))
        assertEquals("Couldn't open Other", nfcRelayFailedNotice("Other"))
    }

    // The Settings card

    @Test fun settingShowsForParentsOnNfcPhonesFromAndroid12() {
        assertTrue(showCardOpeningSetting(true, true, 31))
        assertFalse(showCardOpeningSetting(true, true, 30))
        assertFalse(showCardOpeningSetting(true, false, 34))
        assertFalse(showCardOpeningSetting(false, true, 34))
    }

    @Test fun lanternMustBeSelectedForBothMainHosts() {
        val selected = DOMAIN_STATE_SELECTED_VALUE
        assertEquals(android.content.pm.verify.domain.DomainVerificationUserState.DOMAIN_STATE_SELECTED, selected)
        assertTrue(lanternHandlesCardLinks(true, mapOf("yoto.io" to selected, "share.yoto.co" to selected, "other.example" to 0)))
        assertFalse(lanternHandlesCardLinks(false, mapOf("yoto.io" to selected, "share.yoto.co" to selected)))
        assertFalse(lanternHandlesCardLinks(true, mapOf("yoto.io" to selected, "share.yoto.co" to 0)))
        assertFalse(lanternHandlesCardLinks(true, mapOf("yoto.io" to selected)))
        assertFalse(lanternHandlesCardLinks(true, emptyMap()))
    }

    @Test fun notSetUpWithTheOtherAppInstalled() {
        val ui = cardOpeningUi(false, "Other", 34)
        assertEquals("Use your cards while Lantern is closed", ui.title)
        assertEquals(
            listOf(
                "Android decides which app opens when you tap a card. To choose Lantern:",
                "1. In Other, turn off Open supported links.",
                "2. In Lantern, turn on Open supported links, then tap Add link and choose them all.",
                "Cards Lantern doesn't have can still be opened in Other from Lantern.",
                "Turning this off in Other also stops its other web links opening there.",
            ),
            ui.lines,
        )
        assertEquals(listOf("Settings for Other", "Settings for Lantern"), ui.buttons.map { it.text })
        assertEquals(listOf(CardOpeningTarget.ORIGINAL, CardOpeningTarget.LANTERN), ui.buttons.map { it.target })
    }

    @Test fun notSetUpWithoutTheOtherApp() {
        val ui = cardOpeningUi(false, null, 34)
        assertEquals(2, ui.lines.size)
        assertTrue(ui.lines[1].startsWith("1. In Lantern"))
        assertEquals(listOf(CardOpeningTarget.LANTERN), ui.buttons.map { it.target })
    }

    @Test fun setUpShowsOnAndOnlyTheLanternButton() {
        val ui = cardOpeningUi(true, "Other", 34)
        assertEquals(listOf("On. Tapping a card opens Lantern."), ui.lines)
        assertEquals(listOf("Settings for Lantern"), ui.buttons.map { it.text })
    }

    @Test fun androidSeventeenAsksFirst() {
        assertTrue(cardOpeningUi(true, "Other", 37).lines.contains("Android asks before opening a card."))
        assertTrue(cardOpeningUi(false, "Other", 37).lines.contains("Android asks before opening a card."))
        assertFalse(cardOpeningUi(true, "Other", 36).lines.contains("Android asks before opening a card."))
    }

    @Test fun nothingUserVisibleNamesTheOriginalBrand() {
        val all = cardOpeningUi(false, "Other", 37).lines + cardOpeningUi(true, null, 37).lines +
            listOf(CARD_OPENING_TITLE, nfcOpenInLabel("Other"), nfcRelayFailedNotice("Other"))
        all.forEach { assertFalse(it, it.contains("yoto", ignoreCase = true)) }
    }
}
