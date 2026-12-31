package app.lantern.player

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The household adult's Listening tab (web `ListeningTab`): their own listening and their children's, never another adult's.
 * Reads the same statistics as the admin People page, limited to the active household.
 */
@Composable
internal fun FamilyListeningSection(
    api: LanternApi,
    palette: LanternPalette,
    selfId: String,
    cards: List<LanternCard>,
    onSessionExpired: () -> Unit,
) {
    var pickedId by rememberSaveable { mutableStateOf(selfId) }
    var days by rememberSaveable { mutableIntStateOf(30) }
    var metricName by rememberSaveable { mutableStateOf(Metric.PLAYS.name) }
    val metric = Metric.valueOf(metricName)
    val household = rememberAdminLoad(Unit, "Couldn't load the family", onSessionExpired) { api.fetchHousehold() }
    val kids = household.data?.children.orEmpty()
    val personId = listeningPick(pickedId, selfId, kids)
    var page by remember(days, personId) { mutableIntStateOf(1) }
    val stats = rememberAdminLoad(days to personId, "Couldn't load the listening", onSessionExpired) {
        api.fetchAnalytics(days, personId, householdScope = true)
    }
    val history = rememberAdminLoad(listOf(days, personId, page), "Couldn't load the recent plays", onSessionExpired) {
        api.fetchHistory(days, userId = personId, page = page, pageSize = 10, householdScope = true)
    }
    // A card tapped in a list opens its details; a slug that is not in the library list is ignored.
    var openSlug by remember { mutableStateOf<String?>(null) }
    val openCard: (String) -> Unit = { slug -> if (cards.any { it.slug == slug }) openSlug = slug }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                listeningPeople(selfId, kids).forEach { p ->
                    LanternChip(p.name, selected = p.id == personId) { pickedId = p.id }
                }
            }
            Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Metric.values().forEach { m -> LanternChip(m.label, selected = m == metric) { metricName = m.name } }
                Spacer(Modifier.width(8.dp))
                STAT_RANGES.forEach { (value, label) -> LanternChip(label, selected = value == days) { days = value } }
            }
        }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (household.error.isNotEmpty()) item(key = "ls-household-error") { Text(household.error, color = palette.dangerInk, fontSize = 13.sp) }
            if (stats.error.isNotEmpty()) item(key = "ls-error") { Text(stats.error, color = palette.dangerInk, fontSize = 13.sp) }
            val data = stats.data
            if (data == null) {
                if (stats.error.isEmpty()) item(key = "ls-loading") { Text("Loading…", color = palette.muted, fontSize = 13.sp) }
            } else {
                analyticsBlocks(data, metric, days, palette, openCard)
            }
            item(key = "ls-recent-title") { SectionTitle("Recent plays", palette) }
            val h = history.data
            when {
                h == null -> if (history.error.isEmpty()) item(key = "ls-recent-loading") { Text("Loading…", color = palette.muted, fontSize = 13.sp) }
                h.plays.isEmpty() -> item(key = "ls-recent-none") { EmptyNote("Nothing played ${rangeText(days)}.", palette) }
                else -> {
                    items(h.plays.size, key = { "ls-play-${h.page}-$it" }) { i ->
                        PlayRow(h.plays[i], palette, showPerson = false, onOpenCard = openCard, onOpenPerson = {})
                    }
                    item(key = "ls-pager") { PagerRow(h.page, h.pages) { page = it } }
                }
            }
        }
    }

    openSlug?.let { slug ->
        cards.firstOrNull { it.slug == slug }?.let { card ->
            CardDetailsSheet(
                listed = card, palette = palette, parent = true, onPlay = {}, onToggleUpNext = {},
                onDismiss = { openSlug = null }, api = api, canEdit = false, onSessionExpired = onSessionExpired, canPlay = false,
            )
        }
    }
}
