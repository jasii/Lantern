package app.lantern.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** What a tab's data is while it loads: the value (null until it arrives), a failure message, and a way to ask again. */
internal class AdminLoad<T>(val data: T?, val error: String, val reload: () -> Unit)

/** Loads with [fetch] whenever [key] changes. The old value stays while [AdminLoad.reload] runs. */
@Composable
internal fun <T> rememberAdminLoad(key: Any?, fallback: String, onSessionExpired: () -> Unit, fetch: suspend () -> Result<T>): AdminLoad<T> {
    var data by remember(key) { mutableStateOf<T?>(null) }
    var error by remember(key) { mutableStateOf("") }
    var tick by remember(key) { mutableIntStateOf(0) }
    LaunchedEffect(key, tick) {
        fetch().fold(
            onSuccess = { data = it; error = "" },
            onFailure = { error = failText(it, fallback, onSessionExpired) },
        )
    }
    return AdminLoad(data, error) { tick++ }
}

/** Server-wide statistics: the weekly digest per child, the summary tiles and the charts. */
@Composable
internal fun AdminOverviewSection(
    api: LanternApi,
    palette: LanternPalette,
    days: Int,
    metric: Metric,
    onOpenCard: (String) -> Unit,
    onSessionExpired: () -> Unit,
) {
    val analytics = rememberAdminLoad(days, "Couldn't load the statistics", onSessionExpired) { api.fetchAnalytics(days) }
    val digest = rememberAdminLoad(Unit, "Couldn't load the weekly digest", onSessionExpired) { api.fetchDigest(allKids = true) }
    val data = analytics.data

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (analytics.error.isNotEmpty()) item(key = "ov-error") { LoadError(analytics.error, palette, analytics.reload) }
        digest.data?.takeIf { it.isNotEmpty() }?.let { kids ->
            item(key = "ov-digest") {
                StatPanel("This week, per kid", palette) {
                    kids.forEach { KidDigestRow(it, palette) }
                }
            }
        }
        when {
            data == null -> if (analytics.error.isEmpty()) item(key = "ov-loading") { Text("Loading…", color = palette.muted, fontSize = 13.sp) }
            data.summary.plays == 0 -> item(key = "ov-quiet") {
                StatPanel("Overview", palette) { EmptyNote("Nothing played ${rangeText(days)}.", palette) }
            }
            else -> analyticsBlocks(data, metric, days, palette, onOpenCard)
        }
    }
}

@Composable
private fun KidDigestRow(kid: KidDigest, palette: LanternPalette) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AvatarView(kid.username, kid.avatar, kid.color, kid.avatarUrl, 40.dp, description = null)
            Column {
                Text(kid.username, color = palette.ink, fontWeight = FontWeight.Bold)
                familiesText(kid.families).takeIf { it.isNotEmpty() }?.let { Text(it, color = palette.muted, fontSize = 12.sp) }
            }
        }
        if (kid.empty) {
            EmptyNote("No listening this week yet. Plays will show up here once ${kid.username} presses play.", palette)
        } else {
            kidDigestFacts(kid).forEach { (label, text) ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(label, color = palette.muted, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(96.dp))
                    Text(text, color = palette.ink, fontSize = 13.sp, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

/** The summary tiles and the charts, shared by the Overview and one person's page. */
internal fun LazyListScope.analyticsBlocks(
    data: Analytics,
    metric: Metric,
    days: Int,
    palette: LanternPalette,
    onOpenCard: (String) -> Unit,
) {
    val empty = "Nothing played ${rangeText(days)}."
    item(key = "an-tiles") { StatTiles(summaryTiles(data), palette) }
    item(key = "an-series") {
        StatPanel("Listening over time", palette) { ColumnChart(seriesColumns(data.series, data.bucketDays), metric, palette, empty) }
    }
    item(key = "an-weekday") {
        StatPanel("By day of the week", palette) { ColumnChart(weekdayColumns(data.byWeekday), metric, palette, empty) }
    }
    item(key = "an-hour") {
        StatPanel("By hour of the day", palette) { ColumnChart(hourColumns(data.byHour), metric, palette, empty) }
    }
    item(key = "an-top") {
        StatPanel("Most played cards", palette) {
            if (data.topCards.isEmpty()) EmptyNote(empty, palette)
            data.topCards.forEach { c ->
                Row(
                    modifier = Modifier.fillMaxWidth().then(if (c.inLibrary) Modifier.clickable { onOpenCard(c.key) } else Modifier),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CoverThumb(c.coverUrl, palette)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(c.title, color = if (c.inLibrary) palette.accentInk else palette.ink, fontWeight = FontWeight.Bold, maxLines = 2)
                        Text("${countText(c.plays, "play")} · ${durationText(c.listenSec)}", color = palette.muted, fontSize = 12.sp)
                    }
                }
            }
        }
    }
    item(key = "an-status") {
        StatPanel("How far plays get", palette) {
            val rows = statusRows(data.status)
            if (rows.isEmpty()) EmptyNote(empty, palette) else MeterList(rows, palette)
        }
    }
    item(key = "an-clients") {
        StatPanel("Listening apps", palette) {
            if (data.clients.isEmpty()) EmptyNote(empty, palette) else MeterList(groupRows(data.clients, metric), palette)
        }
    }
    if (data.user != null) item(key = "an-categories") {
        StatPanel("Categories", palette) {
            if (data.categories.isEmpty()) EmptyNote(empty, palette) else MeterList(groupRows(data.categories, metric, ::capital), palette)
        }
    }
}
