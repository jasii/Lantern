package app.lantern.player

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Whether [tab] reads its numbers for the chosen date range. */
fun usesDateRange(tab: FamilyTab, personOpen: Boolean): Boolean =
    tab == FamilyTab.ADMIN_OVERVIEW || tab == FamilyTab.ADMIN_HISTORY || tab == FamilyTab.ADMIN_PEOPLE

/** Whether [tab] draws charts that can count plays or time. */
fun usesMetric(tab: FamilyTab, personOpen: Boolean): Boolean =
    tab == FamilyTab.ADMIN_OVERVIEW || (tab == FamilyTab.ADMIN_PEOPLE && personOpen)

/**
 * The server admin's Overview, People, History, Accounts and Library tabs. [days] and [metric] are kept by the caller
 * so they stay the same while moving between tabs. [onPerson] opens one person on the People tab (an empty id shows the list).
 */
@Composable
internal fun AdminStatsTabs(
    tab: FamilyTab,
    api: LanternApi,
    palette: LanternPalette,
    cards: List<LanternCard>,
    selfId: String,
    days: Int,
    onDays: (Int) -> Unit,
    metric: Metric,
    onMetric: (Metric) -> Unit,
    personId: String,
    onPerson: (String) -> Unit,
    /** The family whose name was tapped, for the Accounts tab to show first. */
    family: FamilyTarget?,
    onFamily: (FamilyTarget) -> Unit,
    onFamilyShown: () -> Unit,
    ownerTokens: Map<String, String>,
    onOwnerToken: (id: String, token: String?) -> Unit,
    onAccountChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    // A card tapped in a list opens its details; a slug that is not in the library list is ignored.
    var openSlug by remember { mutableStateOf<String?>(null) }
    val openCard: (String) -> Unit = { slug -> if (cards.any { it.slug == slug }) openSlug = slug }
    val personOpen = personId.isNotEmpty()

    Column(modifier = Modifier.fillMaxSize()) {
        val showRange = usesDateRange(tab, personOpen)
        val showMetric = usesMetric(tab, personOpen)
        if (showRange || showMetric) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showRange) STAT_RANGES.forEach { (value, label) ->
                    LanternChip(label, selected = value == days) { onDays(value) }
                }
                if (showRange && showMetric) Spacer(Modifier.width(4.dp))
                if (showMetric) Metric.values().forEach { m ->
                    LanternChip(m.label, selected = m == metric) { onMetric(m) }
                }
            }
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                FamilyTab.ADMIN_OVERVIEW -> AdminOverviewSection(api, palette, days, metric, openCard, onSessionExpired)
                FamilyTab.ADMIN_PEOPLE -> AdminPeopleSection(api, palette, days, metric, personId, selfId, onPerson, onFamily, openCard, onAccountChanged, onSessionExpired)
                FamilyTab.ADMIN_HISTORY -> AdminHistorySection(api, palette, days, openCard, onPerson, onSessionExpired)
                FamilyTab.ADMIN_ACCOUNTS -> AdminAccountsSection(api, palette, selfId, ownerTokens, onOwnerToken, onPerson, family, onFamilyShown, onAccountChanged, onSessionExpired)
                FamilyTab.ADMIN_LIBRARY -> AdminLibrarySection(api, palette, openCard, onSessionExpired)
                else -> Unit
            }
        }
    }

    openSlug?.let { slug ->
        cards.firstOrNull { it.slug == slug }?.let { card ->
            CardDetailsSheet(
                listed = card,
                palette = palette,
                parent = true,
                onPlay = {},
                onToggleUpNext = {},
                onDismiss = { openSlug = null },
                api = api,
                canEdit = true,
                onSessionExpired = onSessionExpired,
                canPlay = false,
            )
        }
    }
}
