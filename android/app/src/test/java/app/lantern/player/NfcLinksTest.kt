package app.lantern.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NfcLinksTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun card(slug: String, cardId: String = "") = LanternCard(
        slug = slug, archiveName = "$slug.7z", archiveSize = 1, title = slug.uppercase(), author = "", cardId = cardId,
        category = "stories", languages = "en", description = "", coverUrl = null, tracks = emptyList(),
    )

    private val cards = listOf(card("a", "AAAAA"), card("b", "BBBBB"), card("c", "CCCCC"))

    private fun adult(relink: Boolean, vararg links: NfcLink) = NfcLinks(adult = true, allowRelink = relink, links = links.toList())
    private fun child(links: List<NfcLink> = emptyList(), blocked: Set<String> = emptySet()) =
        NfcLinks(adult = false, allowRelink = false, links = links, blocked = blocked)

    private fun resolve(id: String, links: NfcLinks?, library: List<LanternCard> = cards, mayLink: Boolean = true, original: Boolean = true) =
        resolveNfcTap(id, original, library, links, mayLink)

    private fun played(r: NfcResolution) = (r as NfcResolution.Play).card.slug

    // ---- Resolution ----

    @Test fun `with no link information a card works as before`() {
        assertEquals("a", played(resolve("AAAAA", null)))
        assertEquals(NfcResolution.Unknown(false), resolve("ZZZZZ", null))
    }

    @Test fun `an unknown card offers a link to a parent who may link`() {
        assertEquals(NfcResolution.Unknown(true), resolve("ZZZZZ", adult(false)))
        assertEquals(NfcResolution.Unknown(false), resolve("ZZZZZ", adult(false), mayLink = false))
        assertEquals(NfcResolution.Unknown(false), resolve("ZZZZZ", child()))
    }

    @Test fun `a linked card plays its book`() {
        val r = resolve("ZZZZZ", adult(false, NfcLink("ZZZZZ", "b", "B")))
        assertEquals("b", played(r))
        assertEquals(PlaySource.LINKED, (r as NfcResolution.Play).source)
        assertEquals("b", played(resolve("ZZZZZ", child(listOf(NfcLink("ZZZZZ", "b", null))))))
    }

    @Test fun `switch off - the card's own book beats an old link`() {
        val r = resolve("AAAAA", adult(false, NfcLink("AAAAA", "b", "B")))
        assertEquals("a", played(r))
        assertEquals(PlaySource.OWN, (r as NfcResolution.Play).source)
    }

    @Test fun `a link is unused only while the card has its own book and relinking is off`() {
        assertTrue(nfcLinkUnused(NfcLink("AAAAA", "b", "B"), false, cards))
        assertFalse(nfcLinkUnused(NfcLink("AAAAA", "b", "B"), true, cards))
        assertFalse(nfcLinkUnused(NfcLink("ZZZZZ", "b", "B"), false, cards))
    }

    @Test fun `switch on - the link beats the own book, then the own book`() {
        assertEquals("b", played(resolve("AAAAA", adult(true, NfcLink("AAAAA", "b", "B")))))
        assertEquals("a", played(resolve("AAAAA", adult(true))))
    }

    @Test fun `switch on - a link whose book is gone falls back to the own book, else asks to link`() {
        assertEquals("a", played(resolve("AAAAA", adult(true, NfcLink("AAAAA", null, null)))))
        assertEquals(NfcResolution.Unknown(true), resolve("ZZZZZ", adult(false, NfcLink("ZZZZZ", null, null))))
        assertEquals(NfcResolution.Unknown(true), resolve("ZZZZZ", adult(false, NfcLink("ZZZZZ", "gone", "Gone"))))
    }

    @Test fun `a child with a leftover link and the own book off the shelf is not sent to the link`() {
        // The server left the link out (the family has the own book); the child's shelf has only book b.
        val shelf = listOf(card("b", "BBBBB"))
        assertEquals(NfcResolution.Unknown(false), resolve("AAAAA", child(), library = shelf))
    }

    @Test fun `a child's card linked to a book they may not open is not for them, even with an own book`() {
        assertEquals(NfcResolution.NotForYou, resolve("ZZZZZ", child(blocked = setOf("ZZZZZ"))))
        assertEquals(NfcResolution.NotForYou, resolve("AAAAA", child(blocked = setOf("AAAAA"))))
    }

    @Test fun `a child's link to a book missing from their library is not for them`() {
        assertEquals(NfcResolution.NotForYou, resolve("ZZZZZ", child(listOf(NfcLink("ZZZZZ", "zz", null)))))
    }

    @Test fun `a child's link wins over the own book when the server sent it`() {
        assertEquals("c", played(resolve("AAAAA", child(listOf(NfcLink("AAAAA", "c", null))))))
    }

    @Test fun `a Lantern tag carrying a slug still finds its book`() {
        assertEquals("a", played(resolve("a", adult(false), original = false)))
        assertEquals(NfcResolution.Unknown(true), resolve("a", adult(false), original = true))
    }

    @Test fun `the change offer is for a parent on a linked card, or an own card with the switch on`() {
        val linked = NfcResolution.Play(cards[1], PlaySource.LINKED)
        val own = NfcResolution.Play(cards[0], PlaySource.OWN)
        assertTrue(offerNfcChange(linked, adult(false), true))
        assertFalse(offerNfcChange(own, adult(false), true))
        assertTrue(offerNfcChange(own, adult(true), true))
        assertFalse(offerNfcChange(linked, adult(true), false))
        assertFalse(offerNfcChange(linked, child(), true))
        assertFalse(offerNfcChange(linked, null, true))
        assertEquals("Change", nfcChangeLabel(linked))
        assertEquals("Link to another book", nfcChangeLabel(own))
    }

    @Test fun `a child on a lock or shelf hears the usual wording`() {
        assertEquals(REFUSAL_MESSAGES.getValue(LOCKED_DETAIL), nfcNotInLibraryNotice(storyLock = true, curated = true))
        assertEquals(REFUSAL_MESSAGES.getValue(NOT_ON_SHELF_DETAIL), nfcNotInLibraryNotice(storyLock = false, curated = true))
        assertEquals(NFC_NOT_IN_LIBRARY, nfcNotInLibraryNotice(storyLock = false, curated = false))
    }

    // ---- Reading the server's answer ----

    @Test fun `a parent's answer is read with its titles and the switch`() {
        val got = parseNfcLinks(
            mapOf(
                "adult" to true, "allowRelink" to true, "maxLinks" to 200.0,
                "links" to listOf(
                    mapOf("cardId" to "ZZZZZ", "slug" to "a", "title" to "A book", "linkedAt" to 1.0),
                    mapOf("cardId" to "YYYYY", "slug" to null, "title" to null),
                ),
            ),
        )
        assertTrue(got.adult && got.allowRelink)
        assertEquals(listOf(NfcLink("ZZZZZ", "a", "A book"), NfcLink("YYYYY", null, null)), got.links)
        assertEquals(200, got.max)
    }

    @Test fun `a child's answer holds bare blocked IDs and nothing else`() {
        val got = parseNfcLinks(mapOf("adult" to false, "links" to listOf(mapOf("cardId" to "ZZZZZ", "slug" to "a")), "blocked" to listOf("YYYYY")))
        assertFalse(got.adult || got.allowRelink)
        assertEquals(setOf("YYYYY"), got.blocked)
        assertEquals(NfcLink("ZZZZZ", "a", null), got.links.single())
    }

    @Test fun `junk in the answer is dropped, never thrown`() {
        val got = parseNfcLinks(
            mapOf("adult" to "yes", "links" to listOf("x", mapOf("cardId" to "a/b", "slug" to "a"), mapOf("slug" to "a"), mapOf("cardId" to 5)), "blocked" to listOf(1, "bad id")),
        )
        assertEquals(NfcLinks(adult = false, allowRelink = false, links = emptyList(), blocked = emptySet(), max = 200), got)
        assertEquals(NfcLinks(false, false, emptyList()), parseNfcLinks(emptyMap()))
    }

    // ---- The copy kept on the device ----

    @Test fun `a copy round-trips`() {
        val links = NfcLinks(true, true, listOf(NfcLink("ZZZZZ", "a", "Tab\there\nnewline"), NfcLink("YYYYY", null, null)), setOf("XXXXX"), 150)
        val back = decodeNfcLinks(encodeNfcLinks(links))!!
        assertEquals(links.copy(links = listOf(NfcLink("ZZZZZ", "a", "Tab here newline"), NfcLink("YYYYY", null, null))), back)
    }

    @Test fun `a copy that is not ours reads as nothing`() {
        assertNull(decodeNfcLinks(""))
        assertNull(decodeNfcLinks("something else\nL\tZZZZZ\ta\tb"))
        assertEquals(emptyList<NfcLink>(), decodeNfcLinks("nfc-links-1\nL\ta/b\tx\ty\nL\t\tx\ty")!!.links)
    }

    @Test fun `the store keeps one copy per person and server and forgets on request`() {
        val store = NfcLinksStore(tmp.newFolder("nfc"))
        val mine = nfcLinksKey("https://one.example", "u1")
        val theirs = nfcLinksKey("https://one.example", "u2")
        val otherServer = nfcLinksKey("https://two.example", "u1")
        assertEquals(3, setOf(mine, theirs, otherServer).size)
        assertNull(store.load(mine))
        val links = NfcLinks(false, false, listOf(NfcLink("ZZZZZ", "a", null)), setOf("YYYYY"))
        store.save(mine, links)
        assertEquals(links, store.load(mine))
        assertNull(store.load(theirs))
        assertNull(store.load(otherServer))
        store.save(mine, NfcLinks(false, false, emptyList()))
        assertEquals(emptyList<NfcLink>(), store.load(mine)!!.links)
        store.forget(mine)
        assertNull(store.load(mine))
        store.forget(mine)
    }

    @Test fun `the key ignores a trailing slash and any odd characters in the person`() {
        assertEquals(nfcLinksKey("https://one.example/", "u1"), nfcLinksKey("https://ONE.example", "u1"))
        assertTrue(nfcLinksKey("https://one.example", "../x/y").all { it.isLetterOrDigit() || it == '_' || it == '-' })
    }

    // ---- How a linked card plays ----

    private fun linkOf(start: NfcStart = NfcStart.RESUME, loop: Boolean = false) = NfcLink("AAAAA", "a", "A", start, loop)
    private fun playOf(link: NfcLink?, source: PlaySource) = NfcResolution.Play(cards[0], source, link)

    @Test fun `options default to continue and no repeat when missing or unknown`() {
        val got = parseNfcLinks(mapOf("adult" to true, "links" to listOf(
            mapOf("cardId" to "AAAAA", "slug" to "a"),
            mapOf("cardId" to "BBBBB", "slug" to "b", "start" to "sideways", "loop" to "yes"),
            mapOf("cardId" to "CCCCC", "slug" to "c", "start" to "beginning", "loop" to true),
        )))
        assertEquals(NfcStart.RESUME, got.links[0].start)
        assertFalse(got.links[0].loop)
        assertEquals(NfcStart.RESUME, got.links[1].start)
        assertFalse(got.links[1].loop)
        assertEquals(NfcStart.BEGINNING, got.links[2].start)
        assertTrue(got.links[2].loop)
    }

    @Test fun `the kept copy carries the options`() {
        val links = adult(true, linkOf(NfcStart.BEGINNING, true))
        assertEquals(links, decodeNfcLinks(encodeNfcLinks(links)))
    }

    @Test fun `a copy kept before the options existed still decodes with the defaults`() {
        val old = "nfc-links-1\nadult\t1\nrelink\t0\nmax\t200\nL\tAAAAA\ta\tA\nB\tBBBBB\n"
        val got = decodeNfcLinks(old)!!
        assertEquals(listOf(NfcLink("AAAAA", "a", "A", NfcStart.RESUME, false)), got.links)
        assertEquals(setOf("BBBBB"), got.blocked)
    }

    @Test fun `a linked tap carries its link and an own-book tap does not`() {
        val link = linkOf(NfcStart.BEGINNING, true)
        assertEquals(link, (resolve("AAAAA", adult(false, link), library = listOf(card("a")), original = false) as NfcResolution.Play).link)
        assertNull((resolve("AAAAA", adult(false)) as NfcResolution.Play).link)
    }

    @Test fun `an own-book card plays as it always did`() {
        assertEquals(NfcStartPlan.CarryOn(false), planNfcStart(playOf(null, PlaySource.OWN), true))
        assertEquals(NfcStartPlan.Load(null, null, false), planNfcStart(playOf(null, PlaySource.OWN), false))
    }

    @Test fun `a link that continues carries on a loaded book and loads otherwise`() {
        assertEquals(NfcStartPlan.CarryOn(false), planNfcStart(playOf(linkOf(), PlaySource.LINKED), true))
        assertEquals(NfcStartPlan.CarryOn(true), planNfcStart(playOf(linkOf(loop = true), PlaySource.LINKED), true))
        assertEquals(NfcStartPlan.Load(null, null, true), planNfcStart(playOf(linkOf(loop = true), PlaySource.LINKED), false))
    }

    @Test fun `a link that starts from the beginning loads again even when the book is loaded`() {
        val link = linkOf(NfcStart.BEGINNING)
        assertEquals(NfcStartPlan.Load(0, 0L, false), planNfcStart(playOf(link, PlaySource.LINKED), true))
        assertEquals(NfcStartPlan.Load(0, 0L, false), planNfcStart(playOf(link, PlaySource.LINKED), false))
    }

    @Test fun `the summary names only what is not the default`() {
        assertEquals("", nfcLinkSummary(linkOf()))
        assertEquals("Starts from the beginning", nfcLinkSummary(linkOf(NfcStart.BEGINNING)))
        assertEquals("Repeats", nfcLinkSummary(linkOf(loop = true)))
        assertEquals("Starts from the beginning · Repeats", nfcLinkSummary(linkOf(NfcStart.BEGINNING, true)))
    }

    @Test fun `the list sorts by book title and searches title author and card ID`() {
        val lib = listOf(
            card("z", "ZZZZZ").copy(title = "zebra", author = "Ann"),
            card("m", "MMMMM").copy(title = "Moon", author = "Bo"),
            card("a", "AAAAA").copy(title = "apple", author = "Cy"),
        )
        val links = lib.map { NfcLink(it.cardId, it.slug, it.title) }
        assertEquals(listOf("apple", "Moon", "zebra"), nfcLinksShown(links, lib, "").map { it.title })
        assertEquals(listOf("Moon"), nfcLinksShown(links, lib, " moo ").map { it.title })
        assertEquals(listOf("zebra"), nfcLinksShown(links, lib, "ann").map { it.title })
        assertEquals(listOf("apple"), nfcLinksShown(links, lib, "aaaaa").map { it.title })
        assertTrue(nfcLinksShown(links, lib, "nothing").isEmpty())
    }

    @Test fun `search shows only above eight links`() {
        assertFalse(nfcLinksSearchable(8))
        assertTrue(nfcLinksSearchable(9))
    }

    // ---- The original card's name ----

    @Test fun `the name is read from the server and tolerates its absence`() {
        val root = mapOf(
            "adult" to true,
            "links" to listOf(
                mapOf("cardId" to "ZZZZZ", "slug" to "a", "title" to "A", "originalTitle" to " Moana\u0000 "),
                mapOf("cardId" to "YYYYY", "slug" to "b", "title" to "B", "originalTitle" to null),
                mapOf("cardId" to "XXXXX", "slug" to "c", "title" to "C", "originalTitle" to "  "),
                mapOf("cardId" to "WWWWW", "slug" to "c", "title" to "C", "originalTitle" to 5),
                mapOf("cardId" to "VVVVV", "slug" to "c", "title" to "C"),
            ),
        )
        assertEquals(listOf("Moana", null, null, null, null), parseNfcLinks(root).links.map { it.originalTitle })
    }

    @Test fun `the name survives the kept copy and an older copy lacks it`() {
        val links = NfcLinks(
            true, false,
            listOf(NfcLink("ZZZZZ", "a", "A", NfcStart.BEGINNING, true, "Moana\ttwo"), NfcLink("YYYYY", "b", "B", NfcStart.RESUME, false, null)),
        )
        val back = decodeNfcLinks(encodeNfcLinks(links))!!
        assertEquals("Moana two", back.links[0].originalTitle)
        assertNull(back.links[1].originalTitle)
        assertEquals(NfcStart.BEGINNING, back.links[0].start)
        assertTrue(back.links[0].loop)
        // A copy written before the name was kept has six fields.
        val old = decodeNfcLinks("nfc-links-1\nadult\t1\nL\tZZZZZ\ta\tA\tbeginning\t1\nL\tYYYYY\tb\tB\tresume\t0\t")!!
        assertEquals(listOf(null, null), old.links.map { it.originalTitle })
        assertEquals(NfcStart.BEGINNING, old.links[0].start)
        // And a very old one has four.
        assertNull(decodeNfcLinks("nfc-links-1\nL\tZZZZZ\ta\tA")!!.links[0].originalTitle)
    }

    @Test fun `search also matches the original card's name`() {
        val lib = listOf(card("a", "AAAAA"), card("b", "BBBBB"))
        val links = listOf(NfcLink("ZZZZZ", "a", "A", originalTitle = "Moana"), NfcLink("YYYYY", "b", "B"))
        assertEquals(listOf("ZZZZZ"), nfcLinksShown(links, lib, "MOAN").map { it.cardId })
        assertEquals(listOf("ZZZZZ"), nfcLinksShown(links, lib, " moana ").map { it.cardId })
        assertTrue(nfcLinksShown(links, lib, "frozen").isEmpty())
    }

    @Test fun `the removal text uses the name when it is known`() {
        assertEquals(
            "Moana (card ZZZZZ) will no longer play Book A. The card itself isn't changed.",
            nfcRemoveText(NfcLink("ZZZZZ", "a", "A", originalTitle = "Moana"), "Book A"),
        )
        assertEquals(
            "Card ZZZZZ will no longer play Book A. The card itself isn't changed.",
            nfcRemoveText(NfcLink("ZZZZZ", "a", "A"), "Book A"),
        )
        assertEquals("Card ZZZZZ will no longer play a book. The card itself isn't changed.", nfcRemoveText(NfcLink("ZZZZZ", null, null), null))
        assertEquals("Original card: Moana", nfcOriginalCardLine("Moana"))
    }

    @Test fun `the name comes from the own book first, then a lookup, else nothing`() {
        val link = "https://share.yoto.co/p/ZZZZZ?sig=s"
        assertEquals(NfcNamePlan.Known("Moana"), nfcNamePlan("Moana", link, true))
        assertEquals(NfcNamePlan.Known("Moana"), nfcNamePlan("Moana", null, false))
        assertEquals(NfcNamePlan.Lookup, nfcNamePlan(null, link, true))
        assertEquals(NfcNamePlan.Lookup, nfcNamePlan(" ", link, true))
        assertEquals(NfcNamePlan.None, nfcNamePlan(null, link, false))
        assertEquals(NfcNamePlan.None, nfcNamePlan(null, null, true))
    }

    @Test fun `the editor sends the name only when it changed`() {
        assertNull(nfcOriginalTitleChange("Moana", "Moana"))
        assertNull(nfcOriginalTitleChange("Moana", " Moana "))
        assertNull(nfcOriginalTitleChange(null, ""))
        assertNull(nfcOriginalTitleChange(null, "  "))
        assertEquals("", nfcOriginalTitleChange("Moana", ""))
        assertEquals("", nfcOriginalTitleChange("Moana", "   "))
        assertEquals("Frozen", nfcOriginalTitleChange("Moana", " Frozen "))
        assertEquals("Moana", nfcOriginalTitleChange(null, "Moana"))
    }

    @Test fun `a late lookup fills in only for a blank field and the same person`() {
        assertTrue(nfcLateFillAllowed(true, "u1", "u1"))
        assertFalse(nfcLateFillAllowed(false, "u1", "u1"))
        assertFalse(nfcLateFillAllowed(true, "u1", "u2"))
        assertFalse(nfcLateFillAllowed(true, "u1", null))
        assertFalse(nfcLateFillAllowed(true, null, null))
    }

    @Test fun `the flow state and the tap keep links out of their text`() {
        val flow = NfcFlowState("ZZZZZ", false, "https://yoto.io/ZZZZZ?sig=secret", cardLink = "https://yoto.io/ZZZZZ?sig=secret")
        assertFalse(flow.toString().contains("secret"))
        assertFalse(flow.toString().contains("yoto"))
    }

    // ---- Linking an original card from a book ----

    private val target = card("t", "TTTTT")
    private fun got(vararg links: NfcLink, relink: Boolean = false, adult: Boolean = true, max: Int = 200, stale: Boolean = false) =
        NfcLinksAnswer.Got(NfcLinks(adult, relink, links.toList(), max = max), stale)
    private fun plan(cardId: String, answer: NfcLinksAnswer, library: List<LanternCard>? = cards + target, offline: Boolean = false) =
        planNfcCardLink(cardId, target, library, answer, offline)

    @Test fun `no connection stops the link`() {
        val offline = NfcCardLinkPlan.Stopped(NFC_CARD_LINK_OFFLINE)
        assertEquals(offline, plan("ZZZZZ", got(), offline = true))
        assertEquals(offline, plan("ZZZZZ", got(stale = true)))
        assertEquals(offline, plan("ZZZZZ", got(), library = null))
        assertEquals(offline, plan("ZZZZZ", NfcLinksAnswer.Unavailable))
    }

    @Test fun `an older server and a child stop the link`() {
        assertEquals(NfcCardLinkPlan.Stopped(NFC_CARD_LINK_OLD_SERVER), plan("ZZZZZ", NfcLinksAnswer.Unsupported))
        assertEquals(NfcCardLinkPlan.Stopped(NFC_CARD_LINK_PARENTS_ONLY), plan("ZZZZZ", got(adult = false)))
    }

    @Test fun `a card whose own book is this one already plays it`() {
        assertEquals(NfcCardLinkPlan.AlreadyPlays("T"), plan("TTTTT", got()))
        // An old link does not override it while relinking is off.
        assertEquals(NfcCardLinkPlan.AlreadyPlays("T"), plan("TTTTT", got(NfcLink("TTTTT", "a", "A"))))
        assertEquals(NfcCardLinkPlan.AlreadyPlays("T"), plan("TTTTT", got(relink = true)))
    }

    @Test fun `a card with another own book needs the relink switch`() {
        assertEquals(NfcCardLinkPlan.Stopped(nfcCardLinkOwnBookText("A")), plan("AAAAA", got()))
        assertEquals(NfcCardLinkPlan.Stopped(nfcCardLinkOwnBookText("A")), plan("AAAAA", got(NfcLink("AAAAA", "b", "B"))))
        assertTrue(nfcCardLinkOwnBookText("A").contains("\"Let parents relink any card\" in Settings, Linked cards."))
        assertEquals(NfcCardLinkPlan.Confirm(null, "A"), plan("AAAAA", got(relink = true)))
        val existing = NfcLink("AAAAA", "b", "B", NfcStart.BEGINNING, true, "Moana")
        assertEquals(NfcCardLinkPlan.Confirm(existing, "B"), plan("AAAAA", got(existing, relink = true)))
    }

    @Test fun `an existing link is offered again, with the old book when it differs`() {
        val same = NfcLink("ZZZZZ", "t", "T", NfcStart.BEGINNING, false, "Moana")
        assertEquals(NfcCardLinkPlan.Confirm(same, null), plan("ZZZZZ", got(same)))
        val other = NfcLink("ZZZZZ", "b", "B")
        assertEquals(NfcCardLinkPlan.Confirm(other, "B"), plan("ZZZZZ", got(other)))
        // A link whose book is gone says the saved title, or nothing.
        assertEquals(NfcCardLinkPlan.Confirm(NfcLink("ZZZZZ", "gone", "Old"), "Old"), plan("ZZZZZ", got(NfcLink("ZZZZZ", "gone", "Old"))))
        assertEquals(NfcCardLinkPlan.Confirm(NfcLink("ZZZZZ", null, null), null), plan("ZZZZZ", got(NfcLink("ZZZZZ", null, null))))
    }

    @Test fun `the cap stops only a new link`() {
        val full = arrayOf(NfcLink("Y1", "a", "A"), NfcLink("Y2", "a", "A"))
        assertEquals(NfcCardLinkPlan.Stopped(nfcCardLinkMaxText(2)), plan("ZZZZZ", got(*full, max = 2)))
        assertEquals("Your family has linked the most cards it can (2).", nfcCardLinkMaxText(2))
        assertEquals(NfcCardLinkPlan.Confirm(full[0], "A"), plan("Y1", got(*full, max = 2)))
    }

    @Test fun `a new card is confirmed`() {
        assertEquals(NfcCardLinkPlan.Confirm(null, null), plan("ZZZZZ", got()))
    }

    @Test fun `the link button is for a parent on a phone with NFC`() {
        assertTrue(showNfcLinkButton(parent = true, hasNfc = true))
        assertFalse(showNfcLinkButton(parent = true, hasNfc = false))
        assertFalse(showNfcLinkButton(parent = false, hasNfc = true))
        assertFalse(showNfcLinkButton(parent = false, hasNfc = false))
    }

    @Test fun `the new words`() {
        assertEquals("Link to an NFC card", NFC_LINK_BUTTON_LABEL)
        assertEquals("Works with original cards and blank NFC tags.", NFC_LINK_BUTTON_HELP)
        assertEquals("Hold an original card or an NFC tag to the back of your phone.", NFC_CARD_LINK_WAITING)
        assertEquals("This card already plays Moana.", nfcAlreadyPlaysText("Moana"))
        assertEquals("It plays Moana now.", nfcPlaysNowText("Moana"))
        assertEquals("Lantern couldn't read this original card, and won't change it.", NFC_ORIGINAL_PROTECTED)
    }
}
