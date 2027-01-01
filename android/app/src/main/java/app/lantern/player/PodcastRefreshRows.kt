package app.lantern.player

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Autorenew
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SyncDisabled
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The card details rows of a podcast card that can be refreshed: "Get newest episodes" (followed in the row),
 * "Add new episodes automatically" and "Stop refreshing". Empty for every other card, and unless [ask]: only the server admin may ask.
 */
@Composable
internal fun podcastRefreshRows(
    api: LanternApi?,
    ask: Boolean,
    slug: String,
    palette: LanternPalette,
    onRefreshed: () -> Unit,
    onSessionExpired: () -> Unit,
): List<@Composable ColumnScope.() -> Unit> {
    val scope = rememberCoroutineScope()
    var follow by remember(slug) { mutableStateOf<PodcastFollow?>(null) }
    var jobId by rememberSaveable(slug) { mutableStateOf("") }
    var line by rememberSaveable(slug) { mutableStateOf("") }
    var isError by rememberSaveable(slug) { mutableStateOf(false) }
    var busy by remember(slug) { mutableStateOf(false) }
    var savingAuto by remember(slug) { mutableStateOf(false) }
    var asking by rememberSaveable(slug) { mutableStateOf(false) }
    val refreshed by rememberUpdatedState(onRefreshed)

    fun say(e: Throwable, fallback: String) {
        if (e is SessionExpired) onSessionExpired()
        line = podcastProblem(statusOf(e), detailOf(e), fallback)
        isError = true
    }

    LaunchedEffect(api, ask, slug) {
        if (api != null && ask) api.podcastFollow(slug).onSuccess { follow = it }.onFailure { if (it is SessionExpired) onSessionExpired() }
    }
    LaunchedEffect(api, jobId) {
        if (api == null || jobId.isEmpty()) return@LaunchedEffect
        while (true) {
            val r = api.fetchAbsJob(jobId)
            r.onFailure { say(it, "Couldn't check on the download") }
            val j = r.getOrNull()
            if (j != null && !isRunning(j)) {
                val result = j.results.firstOrNull()
                isError = false
                when (result?.status) {
                    "refreshed" -> { line = newEpisodesText(result.added); refreshed() }
                    "same" -> line = result.message ?: "No new episodes yet."
                    else -> { isError = j.status != "cancelled"; line = if (j.status == "cancelled") "Stopped. The card was not changed." else result?.message ?: "The card was not changed." }
                }
                jobId = ""
                break
            }
            if (j != null) { line = jobStatusText(j); isError = false }
            delay(1000)
        }
    }

    val f = follow
    if (api == null || !ask || f == null || !f.follows) return emptyList()

    if (asking) ConfirmDialog(
        "Stop refreshing?", "The card stays as it is. It can't be refreshed again.", "Stop refreshing", palette, danger = true,
        onConfirm = {
            asking = false
            scope.launch {
                api.stopFollowingPodcast(slug).fold(
                    onSuccess = { follow = f.copy(follows = false) },
                    onFailure = { say(it, "Couldn't stop refreshing. Try again.") },
                )
            }
        },
        onCancel = { asking = false },
    )

    val running = jobId.isNotEmpty() || busy
    return listOf(
        {
            ActionRow(
                "Get newest episodes", Icons.Outlined.Refresh, palette,
                hint = line.ifEmpty { if (running) "Getting ready" else "Swaps in the newest ${countText(f.keep, "episode")}" },
                hintIsError = isError, enabled = !running,
            ) {
                busy = true
                line = ""
                isError = false
                scope.launch {
                    api.refreshPodcastCard(slug).fold(onSuccess = { jobId = it }, onFailure = { say(it, "Couldn't get new episodes. Try again.") })
                    busy = false
                }
            }
        },
        {
            ActionRow(
                AUTO_UPDATE_TITLE, Icons.Outlined.Autorenew, palette, hint = AUTO_UPDATE_HINT, enabled = !savingAuto,
                modifier = Modifier.semantics { role = Role.Switch; toggleableState = ToggleableState(f.autoUpdate) },
                trailing = { LanternSwitch(checked = f.autoUpdate, onCheckedChange = null) },
            ) {
                val on = !f.autoUpdate
                savingAuto = true
                follow = f.copy(autoUpdate = on)
                scope.launch {
                    api.setPodcastAutoUpdate(slug, on).onFailure {
                        follow = f
                        say(it, "Couldn't change that. Try again.")
                    }
                    savingAuto = false
                }
            }
        },
        { ActionRow("Stop refreshing", Icons.Outlined.SyncDisabled, palette, enabled = !running) { asking = true } },
    )
}
