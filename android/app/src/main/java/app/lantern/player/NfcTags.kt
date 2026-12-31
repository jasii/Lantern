package app.lantern.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.os.SystemClock
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * The phone side of NFC: taps come in from reader mode (while Lantern is open) and from Lantern's own tag
 * intent, and go to the screen one at a time through [taps]. A tap is consumed once, so a rotation does not
 * play it again. Everything from a tag is untrusted and goes through [readTag].
 */
object NfcTaps {
    private val channel = Channel<NfcTap>(8, BufferOverflow.DROP_OLDEST)
    val taps: Flow<NfcTap> = channel.receiveAsFlow()

    private var lastKey: String? = null
    private var lastAt = 0L

    /** Set while the write sheet is open: tags go there, and reading for playback is off. */
    @Volatile var writer: ((Tag) -> Unit)? = null

    /** Set while a parent is choosing a book for a card: a tap then does nothing. */
    @Volatile var linking = false

    private fun offer(tap: NfcTap) {
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            if (isRepeatTap(lastKey, lastAt, tap.key, now)) return
            lastKey = tap.key
            lastAt = now
        }
        channel.trySend(tap)
    }

    /** Called on the reader thread for a tag held to the phone. */
    fun onTag(tag: Tag) {
        writer?.let { it(tag); return }
        val key = tag.id?.joinToString("") { "%02x".format(it) } ?: "tag"
        val now = SystemClock.elapsedRealtime()
        val tap = runCatching { readTag(readMessageBytes(tag)) }.getOrDefault(TagReading.Unreadable).let {
            when (it) {
                is TagReading.Card -> NfcTap.Card(it.id, it.original, key, now, it.link)
                TagReading.NotCard -> NfcTap.NotCard(key, now)
                TagReading.Unreadable -> NfcTap.Unreadable(key, now)
            }
        }
        offer(tap)
    }

    /**
     * A tag intent: Lantern's own tag or an original card, either as the tag's message (NDEF_DISCOVERED) or, on newer
     * Android, as the card's web link (ACTION_VIEW). The intent is untrusted, and any web page can send a VIEW. Only
     * the tag's own message, or for a VIEW only its address and only when that is a card link [idFromCardLink] accepts,
     * is used, as an original card tap through the same repeat check and the same checks as any tap; it can only ever
     * do what holding that card to the phone does. Anything else in the intent is ignored. Returns true when it was
     * one of ours: a VIEW that is not a card link returns false.
     */
    fun onIntent(intent: Intent?): Boolean {
        if (intent?.action == Intent.ACTION_VIEW) {
            val link = runCatching { intent.data?.toString() }.getOrNull() ?: return false
            val id = idFromCardLink(link) ?: return false
            offer(NfcTap.Card(id, true, "intent:$id", SystemClock.elapsedRealtime(), link))
            return true
        }
        if (intent?.action != NfcAdapter.ACTION_NDEF_DISCOVERED) return false
        val messages = runCatching {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)
        }.getOrNull()
        val bytes = (messages?.firstOrNull() as? NdefMessage)?.let { runCatching { it.toByteArray() }.getOrNull() }
        val now = SystemClock.elapsedRealtime()
        val tap = when (val r = readTag(bytes)) {
            is TagReading.Card -> NfcTap.Card(r.id, r.original, "intent:${r.id}", now, r.link)
            TagReading.NotCard -> NfcTap.NotCard("intent", now)
            TagReading.Unreadable -> NfcTap.Unreadable("intent", now)
        }
        offer(tap)
        return true
    }
}

/** The message on a tag as bytes, or null when it has none (blank, or a type with no message). */
internal fun readMessageBytes(tag: Tag): ByteArray? {
    val ndef = Ndef.get(tag) ?: return null
    ndef.connect()
    try {
        return ndef.ndefMessage?.toByteArray()
    } finally {
        runCatching { ndef.close() }
    }
}

/** How a write ended. */
sealed interface NfcWriteOutcome {
    data object Written : NfcWriteOutcome
    /** The tag holds something; nothing was written. */
    data class Occupied(val content: TagContent) : NfcWriteOutcome
    data class Failed(val message: String) : NfcWriteOutcome
}

/** What a tag held when it was read for writing. */
class TagProbe(val uid: String, val content: TagContent, val problem: String?)

object NfcWriter {
    fun uid(tag: Tag): String = tag.id?.joinToString("") { "%02x".format(it) } ?: ""

    /** Looks at a tag before writing: what it holds, and whether Lantern can write to it at all. */
    fun probe(tag: Tag, message: ByteArray): TagProbe {
        val uid = uid(tag)
        if (uid.isEmpty()) return TagProbe(uid, TagContent.OTHER, "Couldn't tell this card apart. Try another card.")
        val ndef = Ndef.get(tag)
        if (ndef == null) {
            return if (NdefFormatable.get(tag) != null) TagProbe(uid, TagContent.EMPTY, null)
            else TagProbe(uid, TagContent.OTHER, "Lantern can't write to this kind of card.")
        }
        return try {
            ndef.connect()
            val problem = when {
                !ndef.isWritable -> "This card is read-only."
                ndef.maxSize < message.size -> "This card is too small. Use an NFC card with at least 144 bytes."
                else -> null
            }
            TagProbe(uid, classifyTag(ndef.ndefMessage?.toByteArray()), problem)
        } catch (e: Exception) {
            TagProbe(uid, TagContent.OTHER, "Couldn't read the card. Hold it still and try again.")
        } finally {
            runCatching { ndef.close() }
        }
    }

    /**
     * Writes [message] and reads it back. The tag is looked at again first, so a card link is never replaced,
     * and a card with other content is only written when [replace] is true. Never locks the tag.
     */
    fun write(tag: Tag, message: ByteArray, replace: Boolean): NfcWriteOutcome {
        val probe = probe(tag, message)
        probe.problem?.let { return NfcWriteOutcome.Failed(it) }
        if (probe.content == TagContent.ORIGINAL_CARD) return NfcWriteOutcome.Occupied(TagContent.ORIGINAL_CARD)
        if (probe.content != TagContent.EMPTY && !replace) return NfcWriteOutcome.Occupied(probe.content)
        val failed = NfcWriteOutcome.Failed("Couldn't write to the card. Hold it still and try again.")
        return try {
            val ndef = Ndef.get(tag)
            if (ndef != null) {
                ndef.connect()
                try { ndef.writeNdefMessage(NdefMessage(message)) } finally { runCatching { ndef.close() } }
            } else {
                val fmt = NdefFormatable.get(tag) ?: return failed
                fmt.connect()
                try { fmt.format(NdefMessage(message)) } finally { runCatching { fmt.close() } }
            }
            val back = runCatching { readMessageBytes(tag) }.getOrNull() ?: runCatching { Ndef.get(tag)?.let { n ->
                n.connect(); try { n.ndefMessage?.toByteArray() } finally { runCatching { n.close() } }
            } }.getOrNull()
            if (back != null && back.contentEquals(message)) NfcWriteOutcome.Written
            else NfcWriteOutcome.Failed("The card didn't keep what was written. Try again, or use another card.")
        } catch (e: Exception) {
            failed
        }
    }
}

/** The phone's NFC adapter, or null when it has none. */
fun nfcAdapter(context: Context): NfcAdapter? = runCatching { NfcAdapter.getDefaultAdapter(context.applicationContext) }.getOrNull()

private const val READER_FLAGS = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
    NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V

/** Reads tags while [activity] is in front. All tag I/O runs on the reader callback thread. */
fun enableNfcReading(activity: Activity) {
    val adapter = nfcAdapter(activity) ?: return
    runCatching { adapter.enableReaderMode(activity, { NfcTaps.onTag(it) }, READER_FLAGS, null) }
}

fun disableNfcReading(activity: Activity) {
    val adapter = nfcAdapter(activity) ?: return
    runCatching { adapter.disableReaderMode(activity) }
}
