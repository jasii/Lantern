package app.lantern.player

import android.content.Intent
import android.nfc.Tag
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Where the flow is. */
private sealed interface LinkStep {
    data object Waiting : LinkStep
    /** An original card was read (and is never written to); the library and the family's links are being asked. */
    data object Checking : LinkStep
    /**
     * Ready to ask the parent. [link] is the card's full link: in memory only, never saved, logged or shown, and left
     * out of [toString].
     */
    class Confirm(val cardId: String, val link: String?, val cards: List<LanternCard>, val plan: NfcCardLinkPlan.Confirm) : LinkStep {
        override fun toString() = "Confirm(cardId=$cardId)"
    }
    /** The tag has something on it; asks before replacing. */
    data class AskReplace(val uid: String) : LinkStep
    /** Replace was chosen; the same tag must be tapped again. */
    data class TapAgain(val uid: String) : LinkStep
    data class Done(val message: String) : LinkStep
    data class Stopped(val message: String) : LinkStep
}

/**
 * "Link to an NFC card": a parent holds a card to the phone for [card]. An original card is linked to the book on the
 * server (it is only ever read, never written to); a blank or other writable NFC tag is written as a Lantern tag for
 * the book. The app works out which from what the tag holds. While it is open the tags go here and reading for
 * playback is off, from the first tap until the confirm step ends. [api] is null when there is no way to ask the
 * server: original cards then cannot be linked, but writing still works.
 */
@Composable
fun NfcLinkCardDialog(
    card: LanternCard,
    api: LanternApi?,
    palette: LanternPalette,
    onDismiss: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val id = remember(card) { tagIdFor(card) }
    val message = remember(card, context) { id?.let { lanternTagMessage(it, context.packageName) } }
    var step by remember { mutableStateOf<LinkStep>(LinkStep.Waiting) }
    var nfcOn by remember { mutableStateOf(nfcAdapter(context)?.isEnabled == true) }
    // Read by the reader thread, so it is kept in a holder it can see.
    val current = remember { arrayOf<LinkStep>(LinkStep.Waiting) }
    fun go(next: LinkStep) { current[0] = next; step = next }

    LaunchedEffect(Unit) {
        while (true) {
            nfcOn = nfcAdapter(context)?.isEnabled == true
            delay(1000)
        }
    }

    // Asks the server what linking this original card would do; runs on the main thread, and ends with the dialog.
    fun check(cardId: String, link: String?, server: LanternApi) {
        scope.launch(Dispatchers.Main) {
            val library = server.fetchLibrary()
            if (library.exceptionOrNull() is SessionExpired) { onSessionExpired(); onDismiss(); return@launch }
            val got = server.nfcLinks()
            if ((got as? LanternApi.NfcLinksResult.Failed)?.error is SessionExpired) { onSessionExpired(); onDismiss(); return@launch }
            val answer = when (got) {
                is LanternApi.NfcLinksResult.Got -> NfcLinksAnswer.Got(got.links, got.stale)
                LanternApi.NfcLinksResult.Unsupported -> NfcLinksAnswer.Unsupported
                is LanternApi.NfcLinksResult.Failed -> NfcLinksAnswer.Unavailable
            }
            val cards = library.getOrNull()
            go(
                when (val plan = planNfcCardLink(cardId, card, cards, answer, ConnectionState.offline)) {
                    is NfcCardLinkPlan.Stopped -> LinkStep.Stopped(plan.message)
                    is NfcCardLinkPlan.AlreadyPlays -> LinkStep.Done(nfcAlreadyPlaysText(plan.title))
                    is NfcCardLinkPlan.Confirm -> LinkStep.Confirm(cardId, link, cards.orEmpty(), plan)
                },
            )
        }
    }

    DisposableEffect(message, api) {
        // Runs on the reader thread: tag I/O stays here, and a second tap while one is dealt with is ignored.
        val handler: (Tag) -> Unit = handler@{ tag ->
            when (val s = current[0]) {
                is LinkStep.Done, is LinkStep.Stopped, is LinkStep.AskReplace, LinkStep.Checking, is LinkStep.Confirm -> Unit
                LinkStep.Waiting -> {
                    val reading = try {
                        readTag(readMessageBytes(tag))
                    } catch (e: Exception) {
                        go(LinkStep.Stopped(NFC_UNREADABLE))
                        return@handler
                    }
                    if (reading is TagReading.Card && reading.original) {
                        // An original card is only ever linked, never written to.
                        if (api == null) go(LinkStep.Stopped(NFC_CARD_LINK_OFFLINE))
                        else { go(LinkStep.Checking); check(reading.id, reading.link, api) }
                        return@handler
                    }
                    if (reading is TagReading.Card && id != null && reading.id == id) {
                        go(LinkStep.Done(nfcAlreadyPlaysText(card.title)))
                        return@handler
                    }
                    val msg = message ?: run { go(LinkStep.Stopped("This book can't be put on a card.")); return@handler }
                    when (val r = NfcWriter.write(tag, msg, replace = false)) {
                        NfcWriteOutcome.Written -> go(LinkStep.Done(writtenText(card)))
                        is NfcWriteOutcome.Failed -> go(LinkStep.Stopped(r.message))
                        is NfcWriteOutcome.Occupied ->
                            if (r.content == TagContent.ORIGINAL_CARD) go(LinkStep.Stopped(NFC_ORIGINAL_PROTECTED))
                            else go(LinkStep.AskReplace(NfcWriter.uid(tag)))
                    }
                }
                is LinkStep.TapAgain -> {
                    val msg = message ?: return@handler
                    if (NfcWriter.uid(tag) != s.uid) {
                        go(LinkStep.Stopped("That's a different card. Nothing was changed."))
                    } else when (val r = NfcWriter.write(tag, msg, replace = true)) {
                        NfcWriteOutcome.Written -> go(LinkStep.Done(writtenText(card)))
                        is NfcWriteOutcome.Failed -> go(LinkStep.Stopped(r.message))
                        is NfcWriteOutcome.Occupied -> go(LinkStep.Stopped(NFC_ORIGINAL_PROTECTED))
                    }
                }
            }
        }
        NfcTaps.writer = handler
        onDispose { if (NfcTaps.writer === handler) NfcTaps.writer = null }
    }

    val s = step
    if (s is LinkStep.Confirm && api != null) {
        NfcLinkFlow(
            cardId = s.cardId, startAtPicker = false, cards = s.cards, palette = palette, api = api,
            onSaved = { _, book ->
                Toast.makeText(context, nfcLinkSavedText(book.title), Toast.LENGTH_LONG).show()
                onDismiss()
            },
            onClose = onDismiss,
            onSessionExpired = { onSessionExpired(); onDismiss() },
            cardLink = s.link,
            lookupScope = NfcLookupScope.scope,
            presetBook = card,
            presetLink = s.plan.existing,
            replaces = s.plan.replaces,
        )
        return
    }
    Dialog(onDismissRequest = onDismiss) {
        Surface(color = palette.surface, contentColor = palette.ink, shape = RoundedCornerShape(22.dp), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(NFC_LINK_BUTTON_LABEL, color = palette.ink, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold, fontSize = 18.sp)
                when {
                    s is LinkStep.Done -> Text(s.message, color = palette.ink, fontSize = 14.sp)
                    s is LinkStep.Stopped -> Text(s.message, color = palette.ink, fontSize = 14.sp)
                    s == LinkStep.Checking || s is LinkStep.Confirm -> Text("Checking the card...", color = palette.muted, fontSize = 14.sp)
                    !nfcOn -> {
                        Text("NFC is off. Turn it on, then come back here.", color = palette.ink, fontSize = 14.sp)
                        FilledTonalButton(
                            onClick = { runCatching { context.startActivity(Intent(Settings.ACTION_NFC_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text("Open NFC settings", fontWeight = FontWeight.Bold) }
                    }
                    s is LinkStep.AskReplace -> {
                        Text("This card already has something on it. Replace it?", color = palette.ink, fontSize = 14.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = { go(LinkStep.TapAgain(s.uid)) },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("Replace", fontWeight = FontWeight.Bold) }
                            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                        }
                    }
                    s is LinkStep.TapAgain -> Text("Hold the same card to the back of your phone again.", color = palette.ink, fontSize = 14.sp)
                    else -> Text(NFC_CARD_LINK_WAITING, color = palette.ink, fontSize = 14.sp)
                }
                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                    if (s is LinkStep.Stopped) {
                        TextButton(onClick = { go(LinkStep.Waiting) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Try again") }
                    }
                    TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (s is LinkStep.Done || s is LinkStep.Stopped) "Close" else "Cancel")
                    }
                }
            }
        }
    }
}

private fun writtenText(card: LanternCard) = "Done. Tapping that card now plays ${card.title}."
