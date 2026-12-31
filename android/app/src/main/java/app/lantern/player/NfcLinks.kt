package app.lantern.player

import java.io.File

/*
 * Cards a family linked to a book (see the server's /api/nfc/links), without any Android types so it can be
 * tested: reading the answer, the copy kept on the device, and what a tap does given the library and the links.
 * Only a card's ID (and the original card's name, when known) is ever sent or stored here, never the rest of its web
 * address, and nothing here is logged. An original card's full link lives in memory only: it is handed to the original
 * app and, for a parent linking the card, used once to read the card's name from its own page (see NfcCardName.kt).
 * It is sent to the Lantern server only when an admin presses "Add to library" (see OriginalCardLogic.kt).
 */

/** How a linked card starts its book: where it left off, or from the first track. */
enum class NfcStart(val wire: String) {
    RESUME("resume"),
    BEGINNING("beginning");

    companion object {
        /** The server's word for it; anything missing or unknown (an older server) is [RESUME]. */
        fun of(wire: String?): NfcStart = entries.firstOrNull { it.wire == wire } ?: RESUME
    }
}

/**
 * One linked card. A parent's list can hold a link whose book is gone: [slug] and [title] are then null.
 * [start] and [loop] are how the card plays: from where the book left off or from the beginning, and whether the
 * whole book repeats. [originalTitle] is the name of the original card, such as "Moana", when a parent's phone found
 * it, a parent typed it or the card's own book is in the library; it is only ever told to parents.
 */
data class NfcLink(
    val cardId: String,
    val slug: String?,
    val title: String?,
    val start: NfcStart = NfcStart.RESUME,
    val loop: Boolean = false,
    val originalTitle: String? = null,
)

/**
 * What the server says about a family's links. A parent gets every link and the switch [allowRelink]. A child gets
 * only the links they may open, plus the bare IDs in [blocked] of cards linked to a book they may not: the child
 * already holds those cards and learns nothing about the book.
 */
data class NfcLinks(
    val adult: Boolean,
    val allowRelink: Boolean,
    val links: List<NfcLink>,
    val blocked: Set<String> = emptySet(),
    val max: Int = 200,
)

/** Reads `GET /api/nfc/links`. Entries without a usable card ID are dropped. */
fun parseNfcLinks(root: Map<String, Any?>): NfcLinks {
    val links = (root["links"] as? List<*>).orEmpty().mapNotNull { raw ->
        val m = raw as? Map<*, *> ?: return@mapNotNull null
        val id = (m["cardId"] as? String)?.takeIf(::isLanternTagId) ?: return@mapNotNull null
        NfcLink(
            id, (m["slug"] as? String)?.takeIf { it.isNotBlank() }, (m["title"] as? String)?.takeIf { it.isNotBlank() },
            NfcStart.of(m["start"] as? String), m["loop"] == true, cleanCardName(m["originalTitle"] as? String),
        )
    }
    val blocked = (root["blocked"] as? List<*>).orEmpty().mapNotNull { (it as? String)?.takeIf(::isLanternTagId) }.toSet()
    return NfcLinks(
        adult = root["adult"] == true,
        allowRelink = root["allowRelink"] == true,
        links = links,
        blocked = blocked,
        max = (root["maxLinks"] as? Number)?.toInt() ?: 200,
    )
}

// ---- The copy kept on the device ----

private const val COPY_HEADER = "nfc-links-1"

private fun clean(text: String) = text.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

/** The links as plain lines to keep on the device. */
fun encodeNfcLinks(l: NfcLinks): String = buildString {
    appendLine(COPY_HEADER)
    appendLine("adult\t${if (l.adult) 1 else 0}")
    appendLine("relink\t${if (l.allowRelink) 1 else 0}")
    appendLine("max\t${l.max}")
    l.links.forEach {
        appendLine("L\t${clean(it.cardId)}\t${clean(it.slug.orEmpty())}\t${clean(it.title.orEmpty())}\t${it.start.wire}\t${if (it.loop) 1 else 0}\t${clean(it.originalTitle.orEmpty())}")
    }
    l.blocked.forEach { appendLine("B\t${clean(it)}") }
}

/** A kept copy back, or null when it is not one this app wrote. */
fun decodeNfcLinks(text: String): NfcLinks? {
    val lines = text.lines()
    if (lines.firstOrNull() != COPY_HEADER) return null
    var adult = false
    var relink = false
    var max = 200
    val links = mutableListOf<NfcLink>()
    val blocked = mutableSetOf<String>()
    for (line in lines.drop(1)) {
        val p = line.split('\t')
        when (p.firstOrNull()) {
            "adult" -> adult = p.getOrNull(1) == "1"
            "relink" -> relink = p.getOrNull(1) == "1"
            "max" -> max = p.getOrNull(1)?.toIntOrNull() ?: 200
            "L" -> p.getOrNull(1)?.takeIf(::isLanternTagId)?.let { id ->
                // A copy written before the play options existed has four fields: the defaults apply. One written
                // before the original card's name was kept has six.
                links += NfcLink(
                    id, p.getOrNull(2)?.takeIf { it.isNotBlank() }, p.getOrNull(3)?.takeIf { it.isNotBlank() },
                    NfcStart.of(p.getOrNull(4)), p.getOrNull(5) == "1", cleanCardName(p.getOrNull(6)),
                )
            }
            "B" -> p.getOrNull(1)?.takeIf(::isLanternTagId)?.let { blocked += it }
        }
    }
    return NfcLinks(adult, relink, links, blocked, max)
}

/** The name of one person's copy on one server. Letters, digits, "-" and "_" only. */
fun nfcLinksKey(serverUrl: String, userId: String): String {
    val person = userId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifEmpty { "x" }
    return "${serverUrl.trim().trimEnd('/').lowercase().hashCode().toUInt().toString(16)}_$person"
}

/** The last good copy of the links, one file per person and server in [dir]. */
class NfcLinksStore(private val dir: File) {
    private fun file(key: String) = File(dir, "$key.txt")

    fun save(key: String, links: NfcLinks) {
        runCatching {
            dir.mkdirs()
            val target = file(key)
            val tmp = File(dir, "$key.tmp")
            tmp.writeText(encodeNfcLinks(links))
            if (!tmp.renameTo(target)) { target.writeText(encodeNfcLinks(links)); tmp.delete() }
        }
    }

    fun load(key: String): NfcLinks? = runCatching { decodeNfcLinks(file(key).readText()) }.getOrNull()

    fun forget(key: String) { runCatching { file(key).delete() } }
}

// ---- What a tap does ----

/** Where the book to play came from. */
enum class PlaySource { OWN, LINKED }

sealed interface NfcResolution {
    /** Play [card]. [link] is the link it came through, set for [PlaySource.LINKED]: its options apply. */
    data class Play(val card: LanternCard, val source: PlaySource, val link: NfcLink? = null) : NfcResolution

    /** No book for this card. [canLink] shows the parent's "Link to a book". */
    data class Unknown(val canLink: Boolean) : NfcResolution

    /** The card is linked to a book this child may not open: say what a hidden book would say, nothing more. */
    data object NotForYou : NfcResolution
}

/**
 * What a tapped card does. With the switch off a card whose own book is in this person's library plays that book,
 * and otherwise its link; with it on the link wins, then the own book. The server already applied this to a child's
 * links against the family library, so for a child a link always wins, and a card in [NfcLinks.blocked] is never
 * played or looked up by its own book. A link whose book is gone shows the unknown-card dialog to a parent (or plays
 * the own book when there is one), and to a child counts as not for them.
 *
 * [links] is null for a server without the feature: the card is looked up as before. [mayLink] is true for a parent
 * who is unlocked and online.
 */
fun resolveNfcTap(id: String, original: Boolean, cards: List<LanternCard>, links: NfcLinks?, mayLink: Boolean): NfcResolution {
    val own = findCardForTag(id, original, cards)
    if (links == null) return if (own != null) NfcResolution.Play(own, PlaySource.OWN) else NfcResolution.Unknown(false)
    val canLink = mayLink && links.adult
    val linkWins = !links.adult || links.allowRelink
    if (id in links.blocked) return NfcResolution.NotForYou
    if (own != null && !linkWins) return NfcResolution.Play(own, PlaySource.OWN)
    val link = links.links.firstOrNull { it.cardId == id }
    if (link != null) {
        val book = link.slug?.let { s -> cards.firstOrNull { it.slug == s } }
        if (book != null) return NfcResolution.Play(book, PlaySource.LINKED, link)
        if (!links.adult) return NfcResolution.NotForYou
    }
    if (own != null) return NfcResolution.Play(own, PlaySource.OWN)
    return NfcResolution.Unknown(canLink)
}

/** What a tap does with the book: carry on with the one already loaded, or load it. */
sealed interface NfcStartPlan {
    /** Leave the loaded book going. [repeat] is the repeat to set on it. */
    data class CarryOn(val repeat: Boolean) : NfcStartPlan

    /** Load the book through the usual checks; [trackIdx] and [posMs] are null to start where it left off. */
    data class Load(val trackIdx: Int?, val posMs: Long?, val repeat: Boolean) : NfcStartPlan
}

/**
 * How a resolved tap starts. Only a card played through a link uses the link's options; an own-book card plays as it
 * always did (carry on when loaded, else load from where it left off) and never repeats. A link that starts from the
 * beginning loads the book again even when it is loaded; one that continues carries on, and only sets the repeat.
 */
fun planNfcStart(res: NfcResolution.Play, loaded: Boolean): NfcStartPlan {
    val link = res.link.takeIf { res.source == PlaySource.LINKED }
    return when {
        link == null -> if (loaded) NfcStartPlan.CarryOn(false) else NfcStartPlan.Load(null, null, false)
        link.start == NfcStart.BEGINNING -> NfcStartPlan.Load(0, 0L, link.loop)
        loaded -> NfcStartPlan.CarryOn(link.loop)
        else -> NfcStartPlan.Load(null, null, link.loop)
    }
}

/** The words about how a link plays, such as "Starts from the beginning · Repeats"; empty for the defaults. */
fun nfcLinkSummary(link: NfcLink): String = listOfNotNull(
    "Starts from the beginning".takeIf { link.start == NfcStart.BEGINNING },
    "Repeats".takeIf { link.loop },
).joinToString(" · ")

/**
 * The links to list, sorted by book title (a link whose book is gone sorts by its saved title, then by the "gone"
 * wording) and then card ID. A [query] keeps those whose book title, author, original card name or card ID contains
 * it, ignoring case.
 */
fun nfcLinksShown(links: List<NfcLink>, cards: List<LanternCard>, query: String): List<NfcLink> {
    val bySlug = cards.associateBy { it.slug }
    fun title(l: NfcLink) = l.slug?.let { bySlug[it] }?.title ?: l.title ?: NFC_LINK_GONE_TITLE
    val q = query.trim()
    return links
        .filter { l ->
            q.isEmpty() || l.cardId.contains(q, ignoreCase = true) || title(l).contains(q, ignoreCase = true) ||
                l.slug?.let { bySlug[it] }?.author?.contains(q, ignoreCase = true) == true ||
                l.originalTitle?.contains(q, ignoreCase = true) == true
        }
        .sortedWith(compareBy<NfcLink, String>(String.CASE_INSENSITIVE_ORDER) { title(it) }.thenBy { it.cardId })
}

/** Whether the list gets a search field. */
fun nfcLinksSearchable(count: Int) = count > NFC_LINKS_SEARCH_OVER

/**
 * Whether a parent is offered a way to change the link after the card started: a linked card always, and an own-book
 * card only while the switch lets parents relink it.
 */
fun offerNfcChange(res: NfcResolution.Play, links: NfcLinks?, mayLink: Boolean): Boolean =
    mayLink && links != null && links.adult && (res.source == PlaySource.LINKED || links.allowRelink)

/** Whether a saved link does nothing for now: the card's own book is in the library and relinking is off. */
fun nfcLinkUnused(link: NfcLink, allowRelink: Boolean, cards: List<LanternCard>): Boolean =
    !allowRelink && findCardForTag(link.cardId, false, cards) != null

/** The words under the snackbar's "Change" action. */
fun nfcChangeText(res: NfcResolution.Play): String =
    if (res.source == PlaySource.LINKED) "Linked card: ${res.card.title}" else "This card plays ${res.card.title}"

fun nfcChangeLabel(res: NfcResolution.Play): String = if (res.source == PlaySource.LINKED) "Change" else "Link to another book"

/** The notice for a card with no book for this person: a child on a story lock or a shelf hears the usual wording. */
fun nfcNotInLibraryNotice(storyLock: Boolean, curated: Boolean): String = when {
    storyLock -> REFUSAL_MESSAGES.getValue(LOCKED_DETAIL)
    curated -> REFUSAL_MESSAGES.getValue(NOT_ON_SHELF_DETAIL)
    else -> NFC_NOT_IN_LIBRARY
}

/** What the app does about the original card's name when a parent links or relinks a card. */
sealed interface NfcNamePlan {
    /** The name is already known (the card's own book in the library): use it, look nothing up. */
    data class Known(val title: String) : NfcNamePlan

    /** Read it once from the card's own page. */
    data object Lookup : NfcNamePlan

    data object None : NfcNamePlan
}

/** What the server said about the family's links, for [planNfcCardLink]. */
sealed interface NfcLinksAnswer {
    /** [stale] is true when it is only the copy kept on the phone. */
    data class Got(val links: NfcLinks, val stale: Boolean = false) : NfcLinksAnswer
    /** An older server without the route. */
    data object Unsupported : NfcLinksAnswer
    /** No answer at all. */
    data object Unavailable : NfcLinksAnswer
}

/** What happens when an original card is held to the phone to link it to [NfcCardLinkPlan]'s book. */
sealed interface NfcCardLinkPlan {
    /** Nothing can be done; [message] says why. */
    data class Stopped(val message: String) : NfcCardLinkPlan

    /** The card already plays the book: nothing to do. */
    data class AlreadyPlays(val title: String) : NfcCardLinkPlan

    /**
     * Ask the parent to confirm. [existing] is the card's link, whose play options and name are offered again;
     * [replaces] is the title of the book it plays now when that is another book.
     */
    data class Confirm(val existing: NfcLink?, val replaces: String?) : NfcCardLinkPlan
}

/**
 * What to do with an original card ([cardId]) held to the phone to link it to [target]. [cards] is the library (null
 * when it could not be fetched), [answer] the family's links, [offline] true with no connection. A link is only changed
 * online, by a parent, and a card whose own book is in the library keeps it unless the family allows relinking.
 */
fun planNfcCardLink(
    cardId: String, target: LanternCard, cards: List<LanternCard>?, answer: NfcLinksAnswer, offline: Boolean = false,
): NfcCardLinkPlan {
    if (cards == null || offline || answer is NfcLinksAnswer.Unavailable || (answer is NfcLinksAnswer.Got && answer.stale)) {
        return NfcCardLinkPlan.Stopped(NFC_CARD_LINK_OFFLINE)
    }
    val links = (answer as? NfcLinksAnswer.Got)?.links ?: return NfcCardLinkPlan.Stopped(NFC_CARD_LINK_OLD_SERVER)
    if (!links.adult) return NfcCardLinkPlan.Stopped(NFC_CARD_LINK_PARENTS_ONLY)
    val own = findCardForTag(cardId, true, cards)
    val link = links.links.firstOrNull { it.cardId == cardId }
    if (own != null && own.slug == target.slug && (!links.allowRelink || link == null)) return NfcCardLinkPlan.AlreadyPlays(target.title)
    if (own != null && own.slug != target.slug && !links.allowRelink) return NfcCardLinkPlan.Stopped(nfcCardLinkOwnBookText(own.title))
    if (link == null && links.links.size >= links.max) return NfcCardLinkPlan.Stopped(nfcCardLinkMaxText(links.max))
    val playsNow = when {
        link != null -> link.slug?.let { s -> cards.firstOrNull { it.slug == s }?.title } ?: link.title
        else -> own?.title
    }
    val replaces = playsNow?.takeIf { link?.slug != target.slug && (link != null || own?.slug != target.slug) }
    return NfcCardLinkPlan.Confirm(link, replaces)
}

/** Whether the "Link to an NFC card" button is shown: a parent, on a phone that has NFC. */
fun showNfcLinkButton(parent: Boolean, hasNfc: Boolean): Boolean = parent && hasNfc

const val NFC_LINK_BUTTON_LABEL = "Link to an NFC card"
const val NFC_LINK_BUTTON_HELP = "Works with original cards and blank NFC tags."
const val NFC_CARD_LINK_WAITING = "Hold an original card or an NFC tag to the back of your phone."
const val NFC_CARD_LINK_OFFLINE = "Connect to the internet to link an original card."
const val NFC_CARD_LINK_OLD_SERVER = "Your Lantern server needs an update before it can link original cards."
const val NFC_CARD_LINK_PARENTS_ONLY = "Only a parent can link cards."
fun nfcCardLinkOwnBookText(ownTitle: String) =
    "This is the card for $ownTitle, which is in your library. To make it play something else, turn on \"$NFC_RELINK_TITLE\" in Settings, Linked cards."
fun nfcCardLinkMaxText(max: Int) = "Your family has linked the most cards it can ($max)."
fun nfcAlreadyPlaysText(title: String) = "This card already plays $title."
fun nfcPlaysNowText(title: String) = "It plays $title now."

/**
 * Where the original card's name comes from: the card's own book when it is in the library ([ownTitle]), else a lookup
 * on the tap's full [link] when the person may link ([linkable]: a parent, unlocked, online), else nothing.
 */
fun nfcNamePlan(ownTitle: String?, link: String?, linkable: Boolean): NfcNamePlan = when {
    !ownTitle.isNullOrBlank() -> NfcNamePlan.Known(ownTitle)
    link != null && linkable -> NfcNamePlan.Lookup
    else -> NfcNamePlan.None
}

/**
 * The name to send when a parent saves the editor: null when it is unchanged from what was loaded (so the server keeps
 * it), "" to clear it, else the new text.
 */
fun nfcOriginalTitleChange(loaded: String?, edited: String): String? = edited.trim().takeIf { it != loaded.orEmpty() }

/**
 * Whether a lookup that finished after the dialog was saved may still fill the name in: the parent left the field blank
 * and the same person is still signed in.
 */
fun nfcLateFillAllowed(fieldBlank: Boolean, startedFor: String?, nowSignedIn: String?): Boolean =
    fieldBlank && startedFor != null && startedFor == nowSignedIn

fun nfcOriginalCardLine(name: String) = "Original card: $name"

/** The text of the remove confirmation: the original card's name when it is known, else the card's ID. */
fun nfcRemoveText(link: NfcLink, bookTitle: String?): String {
    val what = link.originalTitle?.let { "$it (card ${link.cardId})" } ?: "Card ${link.cardId}"
    return "$what will no longer play ${bookTitle ?: "a book"}. The card itself isn't changed."
}

const val NFC_LINK_PROMPT_TITLE = NFC_NOT_IN_LIBRARY
const val NFC_LINK_EMPTY = "Tap a card that isn't in your library to link it to a book."
const val NFC_RELINK_TITLE = "Let parents relink any card"
const val NFC_RELINK_DETAIL = "Cards whose book is already in your library can be made to play a different book."
const val NFC_LINK_FAMILY_NOTE = "This applies to everyone in the family. The card itself isn't changed."
const val NFC_LINKS_SEARCH_OVER = 8
const val NFC_LINKS_TITLE = "Linked cards"
const val NFC_LINKS_DETAIL = "Cards your family has linked to books"
const val NFC_LINKS_NO_MATCH = "No linked cards match your search."
const val NFC_LINKS_NEEDS_CONNECTION = "Connect to the internet to change linked cards."
const val NFC_START_RESUME_LABEL = "Continue where it left off"
const val NFC_START_BEGINNING_LABEL = "Start from the beginning"
const val NFC_LOOP_LABEL = "Repeat when it ends"
const val NFC_ORIGINAL_CARD_OPTIONAL = "Original card (optional)"
const val NFC_ORIGINAL_CARD_LABEL = "Original card"
const val NFC_ORIGINAL_CARD_LOOKING = "Looking up the card's name..."
const val NFC_ORIGINAL_CARD_HINT = "Type its name, or close this and tap the card to look it up."
const val NFC_LINK_UNUSED = "Not used: this card's own book is in your library."
const val NFC_LINK_GONE_TITLE = "Book not in your library"

fun nfcLinkConfirmTitle(bookTitle: String) = "Play $bookTitle when this card is tapped?"
fun nfcLinkSavedText(bookTitle: String) = "Linked. This card now plays $bookTitle."
