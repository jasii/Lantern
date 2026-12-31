package app.lantern.player

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/*
 * NFC cards, without any Android types so it can be tested: reading a card ID out of a tag's NDEF bytes (an
 * original card's web link, or Lantern's own tag), building Lantern's tag, and the small rules around taps.
 * Everything here treats the tag as untrusted: junk gives null or a "not a card" answer, never an exception.
 */

/** The NDEF external type of Lantern's own tag ("domain:type"). */
const val NFC_LANTERN_TYPE = "lantern.app:card"

/** The Android Application Record type; it opens Lantern from a tag when the app is closed. */
private const val NFC_AAR_TYPE = "android.com:pkg"
private const val NFC_PAYLOAD_VERSION = 1

/** The card ID on a Lantern tag: letters, digits, "_", "-" and "." up to this many. */
const val NFC_ID_MAX = 64

/** What an NTAG213 holds in a message (144 bytes of user memory, less the tag's own framing). */
const val NFC_TAG_CAPACITY = 137

/** Anything longer than this is not read at all. */
private const val MAX_MESSAGE_BYTES = 8192
private const val MAX_RECORDS = 16
private const val MAX_URI_CHARS = 2048

/** A tap kept while the picker is up is played within this long, or dropped. */
const val NFC_PENDING_MS = 2 * 60_000L

/** A card tapped by a child while their rules are still loading waits this long for them, then plays anyway. */
const val NFC_RULES_WAIT_MS = 3_000L

/** The same tag held on the phone is one tap: a repeat within this long is ignored. */
const val NFC_REPEAT_MS = 2_000L

private const val TNF_WELL_KNOWN = 1
private const val TNF_ABSOLUTE_URI = 3
private const val TNF_EXTERNAL = 4

class NdefRec(val tnf: Int, val type: ByteArray, val payload: ByteArray)

/** What a tag turned out to be. */
sealed interface TagReading {
    /**
     * A card, by the ID it carries (not yet looked up in the library). [original] is true for a web-link card.
     * [link] is an original card's full link, only ever one that [idFromCardLink] accepts, kept in memory only so the
     * tap can be handed on to the original app and, for a parent linking the card, opened once to read the card's name.
     * It is never saved or logged, and [toString] leaves it out. It is sent to the Lantern server only when an admin
     * presses "Add to library".
     */
    data class Card(val id: String, val original: Boolean, val link: String? = null) : TagReading {
        override fun toString() = "Card(id=$id, original=$original)"
    }
    /** Readable, but not a card: empty, or something else. */
    data object NotCard : TagReading
    /** The bytes could not be read as a message. */
    data object Unreadable : TagReading
}

/** What is on a tag that is about to be written to. */
enum class TagContent { EMPTY, ORIGINAL_CARD, LANTERN_CARD, OTHER }

private val SHARE_HOSTS = setOf("share.yoto.co", "www.share.yoto.co")
private val SHORT_HOSTS = setOf("yoto.io", "www.yoto.io")

private fun isIdChar(c: Char) = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '-'

private fun isTagIdChar(c: Char) = isIdChar(c) || c == '.'

/** True when the text is a valid ID for a Lantern tag. */
fun isLanternTagId(id: String): Boolean = id.length in 1..NFC_ID_MAX && id.all(::isTagIdChar)

/**
 * The 5-character card ID in an original card's link, or null. Only the two known hosts, https, no user or port,
 * and exactly `/p/<id>` (share host) or `/<id>` (short host). The query and signature are not part of the ID. The
 * caller may keep the whole link in memory only, for the uses listed at [NfcTap.Card.link].
 */
fun idFromCardLink(link: String): String? {
    if (link.length > MAX_URI_CHARS) return null
    val schemeEnd = "://"
    if (!link.startsWith("https$schemeEnd", ignoreCase = true)) return null
    val rest = link.substring(5 + schemeEnd.length)
    val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
    if (authorityEnd < 0) return null
    val host = rest.substring(0, authorityEnd).lowercase()
    if (host.any { it == '@' || it == ':' }) return null
    val tail = rest.substring(authorityEnd)
    if (tail[0] != '/') return null
    val path = tail.takeWhile { it != '?' && it != '#' }
    val id = when (host) {
        in SHARE_HOSTS -> if (path.startsWith("/p/")) path.substring(3) else return null
        in SHORT_HOSTS -> path.substring(1)
        else -> return null
    }
    return id.takeIf { it.length == 5 && it.all(::isIdChar) }
}

/** True when the link is on one of the original cards' hosts, whether or not its path fits a card. */
fun isOriginalCardHost(link: String): Boolean {
    if (!link.startsWith("http", ignoreCase = true)) return false
    val after = link.substringAfter("://", "")
    val host = after.takeWhile { it != '/' && it != '?' && it != '#' }.substringAfterLast('@').substringBefore(':').lowercase()
    return host in SHARE_HOSTS || host in SHORT_HOSTS
}

private val URI_PREFIXES = mapOf(
    0 to "", 1 to "http://www.", 2 to "https://www.", 3 to "http://", 4 to "https://",
)

private fun strictUtf8(bytes: ByteArray, from: Int = 0): String? = runCatching {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes, from, bytes.size - from))
        .toString()
}.getOrNull()

/** The text of a well-known "U" (URI) record payload: a prefix code, then the rest. */
fun uriFromUriPayload(payload: ByteArray): String? {
    if (payload.isEmpty() || payload.size > MAX_URI_CHARS) return null
    val prefix = URI_PREFIXES[payload[0].toInt() and 0xFF] ?: return null
    return strictUtf8(payload, 1)?.let { prefix + it }
}

/** Splits a message into records, or null when the bytes are not a well-formed message. */
fun parseNdef(bytes: ByteArray): List<NdefRec>? {
    if (bytes.isEmpty() || bytes.size > MAX_MESSAGE_BYTES) return null
    val records = ArrayList<NdefRec>()
    var pos = 0
    fun need(n: Int) = n >= 0 && pos + n <= bytes.size
    while (true) {
        if (records.size >= MAX_RECORDS || !need(2)) return null
        val head = bytes[pos++].toInt() and 0xFF
        val first = head and 0x80 != 0
        val last = head and 0x40 != 0
        val chunked = head and 0x20 != 0
        val short = head and 0x10 != 0
        val hasId = head and 0x08 != 0
        val tnf = head and 0x07
        if (chunked || first != records.isEmpty()) return null
        val typeLen = bytes[pos++].toInt() and 0xFF
        val payloadLen: Int
        if (short) {
            if (!need(1)) return null
            payloadLen = bytes[pos++].toInt() and 0xFF
        } else {
            if (!need(4)) return null
            val n = ByteBuffer.wrap(bytes, pos, 4).int
            pos += 4
            if (n < 0 || n > MAX_MESSAGE_BYTES) return null
            payloadLen = n
        }
        var idLen = 0
        if (hasId) {
            if (!need(1)) return null
            idLen = bytes[pos++].toInt() and 0xFF
        }
        if (!need(typeLen)) return null
        val type = bytes.copyOfRange(pos, pos + typeLen)
        pos += typeLen
        if (!need(idLen)) return null
        pos += idLen
        if (!need(payloadLen)) return null
        val payload = bytes.copyOfRange(pos, pos + payloadLen)
        pos += payloadLen
        records.add(NdefRec(tnf, type, payload))
        if (last) return records
    }
}

private fun NdefRec.asText(): String? = String(type, Charsets.US_ASCII).takeIf { type.all { b -> b >= 0 } }

private fun NdefRec.link(): String? = when {
    tnf == TNF_WELL_KNOWN && type.size == 1 && type[0] == 'U'.code.toByte() -> uriFromUriPayload(payload)
    tnf == TNF_ABSOLUTE_URI -> strictUtf8(type)
    else -> null
}

/** The ID on a Lantern tag's payload, or null for an unknown version, too long, or bad characters. */
fun decodeLanternPayload(payload: ByteArray): String? {
    if (payload.size !in 2..(NFC_ID_MAX + 1) || payload[0].toInt() != NFC_PAYLOAD_VERSION) return null
    if (payload.any { it < 0 }) return null
    return String(payload, 1, payload.size - 1, Charsets.US_ASCII).takeIf(::isLanternTagId)
}

/** Reads one record as a card, or null when it is not one. */
private fun NdefRec.asCard(): TagReading.Card? {
    if (tnf == TNF_EXTERNAL && asText() == NFC_LANTERN_TYPE) {
        return decodeLanternPayload(payload)?.let { TagReading.Card(it, original = false) }
    }
    val link = link() ?: return null
    val id = idFromCardLink(link) ?: return null
    return TagReading.Card(id, original = true, link = link)
}

/** What a tag's message is: the first record that is a card wins. A null or empty message is "not a card". */
fun readTag(message: ByteArray?): TagReading {
    if (message == null || message.isEmpty()) return TagReading.NotCard
    val records = parseNdef(message) ?: return TagReading.Unreadable
    for (r in records) r.asCard()?.let { return it }
    return TagReading.NotCard
}

/** What is on a tag, for the write flow. Original card links are told apart so they are never replaced. */
fun classifyTag(message: ByteArray?): TagContent {
    if (message == null || message.isEmpty()) return TagContent.EMPTY
    val records = parseNdef(message) ?: return TagContent.OTHER
    // An empty record on its own (what a formatted blank tag holds) is blank.
    if (records.size == 1 && records[0].tnf == 0 && records[0].payload.isEmpty()) return TagContent.EMPTY
    if (records.any { r -> r.link()?.let(::isOriginalCardHost) == true }) return TagContent.ORIGINAL_CARD
    if (records.any { r -> r.tnf == TNF_EXTERNAL && r.asText() == NFC_LANTERN_TYPE }) return TagContent.LANTERN_CARD
    return TagContent.OTHER
}

/**
 * The message for a Lantern tag: the card record and an Android Application Record for [packageName], as raw
 * NDEF bytes. Null when the ID is not valid or the message would not fit an NTAG213.
 */
fun lanternTagMessage(id: String, packageName: String): ByteArray? {
    if (!isLanternTagId(id)) return null
    val payload = byteArrayOf(NFC_PAYLOAD_VERSION.toByte()) + id.toByteArray(Charsets.US_ASCII)
    val pkg = packageName.toByteArray(Charsets.US_ASCII)
    val type = NFC_LANTERN_TYPE.toByteArray(Charsets.US_ASCII)
    val aar = NFC_AAR_TYPE.toByteArray(Charsets.US_ASCII)
    // MB + SR + external type, then ME + SR + external type; every length here is under 256.
    val out = byteArrayOf(0x94.toByte(), type.size.toByte(), payload.size.toByte()) + type + payload +
        byteArrayOf(0x54.toByte(), aar.size.toByte(), pkg.size.toByte()) + aar + pkg
    return out.takeIf { it.size <= NFC_TAG_CAPACITY }
}

/** The ID to put on a tag for this card: its card ID, else its slug (Audiobookshelf cards may have no usable ID). */
fun tagIdFor(card: LanternCard): String? =
    card.cardId.takeIf(::isLanternTagId) ?: card.slug.takeIf(::isLanternTagId)

/**
 * The card a tag points to: the card ID matches exactly first. A Lantern tag may carry a slug when the card
 * had no usable ID; an original card's ID is never matched against slugs.
 */
fun findCardForTag(id: String, original: Boolean, cards: List<LanternCard>): LanternCard? =
    cards.firstOrNull { it.cardId.isNotEmpty() && it.cardId == id }
        ?: if (original) null else cards.firstOrNull { it.slug == id }

/** A tap from a tag, a Lantern tag intent or a card link opened as a web link. [key] is the tag's identity, for ignoring repeats. */
sealed interface NfcTap {
    val at: Long
    val key: String
    /**
     * [link] is the original card's full link when there is one that [idFromCardLink] accepts. It lives in memory only,
     * until the tap is dealt with: never saved or logged, and [toString] leaves it out. It is used only to hand the tap
     * to the original app, for a parent linking the card to open the card's own page once for its name, and for the
     * server admin to add the card's book. It is sent to the Lantern server only when an admin presses "Add to library".
     */
    data class Card(val id: String, val original: Boolean, override val key: String, override val at: Long, val link: String? = null) : NfcTap {
        override fun toString() = "Card(id=$id, original=$original)"
    }
    data class NotCard(override val key: String, override val at: Long) : NfcTap
    data class Unreadable(override val key: String, override val at: Long) : NfcTap
}

/** Whether a tap is the same tag held still: same key within [NFC_REPEAT_MS] of the last one. */
fun isRepeatTap(lastKey: String?, lastAt: Long, key: String, now: Long): Boolean =
    lastKey != null && lastKey == key && now - lastAt in 0..NFC_REPEAT_MS

/** Whether a tap kept for later is still fresh. */
fun isFreshTap(at: Long, now: Long): Boolean = now - at in 0..NFC_PENDING_MS

/** The words shown for a tap that could not play. */
const val NFC_NOT_IN_LIBRARY = "This card isn't in your library"
const val NFC_UNREADABLE = "Couldn't read that card. Hold it still and try again."
const val NFC_NOT_A_CARD = "That isn't a Lantern card."
const val NFC_ORIGINAL_PROTECTED = "Lantern couldn't read this original card, and won't change it."
