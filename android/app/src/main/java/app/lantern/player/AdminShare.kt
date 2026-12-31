package app.lantern.player

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Which households one card or collection is shared with, and changing it. */
private class Sharing(
    private val api: LanternApi,
    private val kind: ShareKind,
    private val id: String,
    private val scope: CoroutineScope,
    private val onSessionExpired: () -> Unit,
) {
    /** Null until loaded. */
    var households by mutableStateOf<List<HouseholdShares>?>(null)
        private set
    var error by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set

    val summary: String get() = households?.let { shareSummary(it, kind, id) }.orEmpty()

    fun isOn(h: HouseholdShares) = isSharedWith(h, kind, id)

    suspend fun load() {
        error = ""
        api.fetchSharing().fold(
            onSuccess = { households = it },
            onFailure = { error = failText(it, "Couldn't load sharing", onSessionExpired) },
        )
    }

    fun retry() {
        scope.launch { load() }
    }

    fun set(h: HouseholdShares, on: Boolean) {
        val all = households ?: return
        scope.launch {
            error = ""
            busy = true
            api.setShared(h.id, kind, id, on).fold(
                onSuccess = { households = mergeShares(all, it) },
                onFailure = { error = failText(it, "Couldn't change sharing", onSessionExpired) },
            )
            busy = false
        }
    }
}

@Composable
private fun rememberSharing(api: LanternApi, kind: ShareKind, id: String, onSessionExpired: () -> Unit): Sharing {
    val scope = rememberCoroutineScope()
    val expired by rememberUpdatedState(onSessionExpired)
    val sharing = remember(api, kind, id) { Sharing(api, kind, id, scope) { expired() } }
    LaunchedEffect(sharing) { sharing.load() }
    return sharing
}

@Composable
private fun HouseholdChecks(sharing: Sharing, palette: LanternPalette, rowModifier: Modifier = Modifier) {
    sharing.households.orEmpty().forEach { h ->
        LanternCheckRow(checked = sharing.isOn(h), enabled = !sharing.busy, onChange = { sharing.set(h, it) }, modifier = rowModifier) {
            Text(h.name, color = palette.ink, fontSize = 14.sp)
        }
    }
}

/**
 * The server admin's "Share with" control for one card or collection, as one row of an [ActionGroup]: it says who has it,
 * and opens to a checkbox per household. A household also sees a card through any collection that is shared with it.
 * Mirrors the web `ShareWith`.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ShareWithRow(api: LanternApi, palette: LanternPalette, kind: ShareKind, id: String, onSessionExpired: () -> Unit) {
    val sharing = rememberSharing(api, kind, id, onSessionExpired)
    var open by rememberSaveable(kind, id) { mutableStateOf(false) }
    val loaded = sharing.households != null
    val canOpen = !sharing.households.isNullOrEmpty()
    val failed = sharing.error.isNotEmpty()
    ActionRow(
        title = "Share with",
        icon = Icons.Outlined.Groups,
        palette = palette,
        hint = when {
            failed -> sharing.error
            loaded -> sharing.summary
            else -> "Loading…"
        },
        hintIsError = failed,
        enabled = canOpen || (failed && !loaded),
        modifier = if (canOpen) Modifier.semantics { stateDescription = if (open) "Expanded" else "Collapsed" } else Modifier,
        trailing = {
            if (canOpen) Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null, tint = palette.muted)
            else if (failed && !loaded) Icon(Icons.Default.Refresh, contentDescription = "Try again", tint = palette.muted)
        },
        onClick = { if (canOpen) open = !open else sharing.retry() },
    )
    if (open && canOpen) {
        // The row sits at the end of the sheet: bring what it opens onto the screen.
        val view = remember { BringIntoViewRequester() }
        LaunchedEffect(Unit) {
            withFrameNanos { }
            view.bringIntoView()
        }
        Column(modifier = Modifier.fillMaxWidth().bringIntoViewRequester(view).padding(bottom = 8.dp)) {
            HouseholdChecks(sharing, palette, Modifier.fillMaxWidth().padding(start = ACTION_ROW_TEXT_START, end = 16.dp))
        }
    }
}
