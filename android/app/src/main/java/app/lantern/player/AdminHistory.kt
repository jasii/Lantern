package app.lantern.player

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** One play: the card, when, who, which app, how long and how far it got. Mirrors the web `PlaysTable`. */
@Composable
internal fun PlayRow(
    play: Play,
    palette: LanternPalette,
    showPerson: Boolean,
    onOpenCard: (String) -> Unit,
    onOpenPerson: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(palette.surface).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            CoverThumb(play.coverUrl, palette)
            Column(modifier = Modifier.weight(1f).then(if (play.inLibrary) Modifier.clickable { onOpenCard(play.slug) } else Modifier)) {
                Text(play.title, color = if (play.inLibrary) palette.accentInk else palette.ink, fontWeight = FontWeight.Bold, maxLines = 2)
                Text(whenText(play.startedAt), color = palette.muted, fontSize = 12.sp)
            }
            Text(listenedText(play), color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (showPerson) {
                Text(
                    play.username, color = palette.accentInk, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable(role = Role.Button) { onOpenPerson(play.userId) },
                )
            }
            Text(playSource(play, withFamily = showPerson), color = palette.muted, fontSize = 12.sp, modifier = Modifier.weight(1f), maxLines = 1)
            Text(progressText(play), color = palette.muted, fontSize = 12.sp)
        }
        progressPercent(play)?.let { pct ->
            Box(modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(palette.meterTrack)) {
                Box(modifier = Modifier.fillMaxWidth(pct / 100f).fillMaxHeight().background(palette.accent))
            }
        }
    }
}

@Composable
internal fun PagerRow(page: Int, pages: Int, onChange: (Int) -> Unit) {
    if (pages <= 1) return
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = page > 1, onClick = { onChange(page - 1) }) { Text("Previous") }
        Text("Page $page of $pages", fontSize = 13.sp)
        TextButton(enabled = page < pages, onClick = { onChange(page + 1) }) { Text("Next") }
    }
}

/** Every play on the server, newest first, with a search box. */
@Composable
internal fun AdminHistorySection(
    api: LanternApi,
    palette: LanternPalette,
    days: Int,
    onOpenCard: (String) -> Unit,
    onOpenPerson: (String) -> Unit,
    onSessionExpired: () -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    // Search once the typing pauses.
    LaunchedEffect(text) {
        delay(250)
        query = text
    }
    var page by remember(days, query) { mutableIntStateOf(1) }
    val load = rememberAdminLoad(Triple(days, query, page), "Couldn't load the history", onSessionExpired) { api.fetchHistory(days, query, page = page) }
    val data = load.data

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "hist-search") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LanternSearchField(text, { text = it }, "Search card, person, app or IP", Modifier.weight(1f))
                if (data != null) Text(countText(data.total, "play"), color = palette.muted, fontSize = 12.sp)
            }
        }
        if (load.error.isNotEmpty()) item(key = "hist-error") { LoadError(load.error, palette, load.reload) }
        if (data == null) {
            if (load.error.isEmpty()) item(key = "hist-loading") { Text("Loading…", color = palette.muted, fontSize = 13.sp) }
        } else if (data.plays.isEmpty()) {
            item(key = "hist-empty") {
                EmptyNote(if (query.isNotBlank()) "No plays match that search." else "Nothing played ${rangeText(days)}.", palette)
            }
        } else {
            items(data.plays.size, key = { "play-${data.page}-$it" }) { i ->
                PlayRow(data.plays[i], palette, showPerson = true, onOpenCard = onOpenCard, onOpenPerson = onOpenPerson)
            }
            item(key = "hist-pager") { PagerRow(data.page, data.pages) { page = it } }
        }
    }
}
