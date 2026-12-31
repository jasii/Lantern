package app.lantern.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** Live streams and recent activity across the whole server. Only the server admin sees this tab. */
@Composable
internal fun ServerActivitySection(api: LanternApi, palette: LanternPalette, onSessionExpired: () -> Unit) {
    var streams by remember { mutableStateOf<List<LiveStreamInfo>?>(null) }
    var logs by remember { mutableStateOf<List<ActivityLogInfo>?>(null) }
    // Accounts by id, for the profile pictures. Without them the rows still show initials.
    var people by remember { mutableStateOf<Map<String, ServerAccount>>(emptyMap()) }
    var error by remember { mutableStateOf("") }

    LaunchedEffect(Unit) { api.fetchServerAccounts().onSuccess { list -> people = list.associateBy { it.id } } }
    LaunchedEffect(Unit) {
        while (true) {
            var failed = ""
            api.fetchAdminStreams().fold(onSuccess = { streams = it }, onFailure = { failed = failText(it, "Couldn't load what's playing", onSessionExpired) })
            api.fetchAdminLogs().fold(onSuccess = { logs = it }, onFailure = { failed = failText(it, "Couldn't load the activity", onSessionExpired) })
            error = failed
            delay(5000)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (error.isNotEmpty()) item(key = "server-error") { ErrorText(error, palette) }
        item(key = "server-streams") {
            val list = streams
            StatPanel("Listening now", palette) {
                when {
                    list == null -> if (error.isEmpty()) EmptyNote("Loading…", palette)
                    list.isEmpty() -> EmptyNote("Nobody is listening right now.", palette)
                    else -> DividedRows(list, palette) { StreamRow(it, people[it.userId], palette) }
                }
            }
        }
        item(key = "server-logs") {
            val list = logs
            StatPanel("Recent activity", palette) {
                when {
                    list == null -> if (error.isEmpty()) EmptyNote("Loading…", palette)
                    list.isEmpty() -> EmptyNote("No activity yet.", palette)
                    else -> DividedRows(list, palette) { ActivityRow(it, people[it.userId], palette) }
                }
            }
        }
    }
}

@Composable
internal fun <T> DividedRows(rows: List<T>, palette: LanternPalette, row: @Composable (T) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        rows.forEachIndexed { i, r ->
            if (i > 0) HorizontalDivider(color = palette.alt)
            row(r)
        }
    }
}

@Composable
private fun StreamRow(s: LiveStreamInfo, person: ServerAccount?, palette: LanternPalette) {
    Row(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AvatarView(s.username, person?.avatar, person?.color, person?.avatarUrl, 36.dp, description = null)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(s.username, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text(s.cardTitle, color = palette.ink, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                listOf(streamTrackText(s), streamSource(s)).filter { it.isNotEmpty() }.joinToString(" · "),
                color = palette.muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            streamFraction(s)?.let { part ->
                Box(modifier = Modifier.padding(top = 4.dp).fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(palette.meterTrack)) {
                    Box(modifier = Modifier.fillMaxWidth(part).fillMaxHeight().background(palette.accent))
                }
            }
        }
    }
}

@Composable
private fun ActivityRow(l: ActivityLogInfo, person: ServerAccount?, palette: LanternPalette) {
    // Some background jobs log no name: use the account's, or say it was the server itself.
    val name = l.username.ifBlank { person?.username ?: "Server" }
    Row(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AvatarView(name, person?.avatar, person?.color, person?.avatarUrl, 36.dp, description = null)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(name, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(agoText(l.timestamp), color = palette.muted, fontSize = 12.sp)
            }
            Text(
                activityText(l), fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = if (l.eventType == "login_failed") palette.dangerInk else palette.ink,
            )
            val source = activitySource(l)
            if (source.isNotEmpty()) Text(source, color = palette.muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
