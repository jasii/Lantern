package app.lantern.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Everyone on the server with their listening, or (when [personId] is set) one person's page.
 * [onPerson] opens a person; an empty id goes back to the list.
 */
@Composable
internal fun AdminPeopleSection(
    api: LanternApi,
    palette: LanternPalette,
    days: Int,
    metric: Metric,
    personId: String,
    selfId: String,
    onPerson: (String) -> Unit,
    onFamily: (FamilyTarget) -> Unit,
    onOpenCard: (String) -> Unit,
    onAccountChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    if (personId.isEmpty()) {
        PeopleList(api, palette, days, onPerson, onFamily, onSessionExpired)
    } else {
        BackHandler { onPerson("") }
        PersonDetail(api, palette, days, metric, personId, selfId, onPerson, onFamily, onOpenCard, onAccountChanged, onSessionExpired)
    }
}

@Composable
private fun PeopleList(api: LanternApi, palette: LanternPalette, days: Int, onPerson: (String) -> Unit, onFamily: (FamilyTarget) -> Unit, onSessionExpired: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var sortName by rememberSaveable { mutableStateOf(PeopleSort.LISTEN.name) }
    val sort = PeopleSort.valueOf(sortName)
    val load = rememberAdminLoad(days, "Couldn't load the people", onSessionExpired) { api.fetchAnalytics(days) }
    val rows = load.data?.let { filterPeople(it.people, query, sort) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "people-tools") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LanternSearchField(query, { query = it }, "Search people")
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PeopleSort.values().forEach { s ->
                        LanternChip(s.label, selected = s == sort) { sortName = s.name }
                    }
                }
            }
        }
        if (load.error.isNotEmpty()) item(key = "people-error") { LoadError(load.error, palette, load.reload) }
        when {
            rows == null -> if (load.error.isEmpty()) item(key = "people-loading") { Text("Loading…", color = palette.muted, fontSize = 13.sp) }
            rows.isEmpty() -> item(key = "people-none") { EmptyNote("No one matches that search.", palette) }
            else -> items(rows, key = { "person-${it.id}" }) { p ->
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(palette.surface)
                        .clickable { onPerson(p.id) }.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AvatarView(p.username, p.avatar, p.color, p.avatarUrl, 40.dp, description = null)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(p.username, color = palette.ink, fontWeight = FontWeight.Bold)
                        Text(withFamilyLinks(personSub(p.copy(families = emptyList())), p.families, "", p.id, palette, onFamily), color = palette.muted, fontSize = 12.sp)
                        Text("${countText(p.plays, "play")} · ${durationText(p.listenSec)} · ${agoText(p.lastAt)}", color = palette.muted, fontSize = 12.sp)
                    }
                    Sparkline(p.trend, palette)
                }
            }
        }
    }
}

@Composable
private fun PersonDetail(
    api: LanternApi,
    palette: LanternPalette,
    days: Int,
    metric: Metric,
    personId: String,
    selfId: String,
    onPerson: (String) -> Unit,
    onFamily: (FamilyTarget) -> Unit,
    onOpenCard: (String) -> Unit,
    onAccountChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    // Bumped after an edit so the numbers and name are read again.
    var revision by remember { mutableIntStateOf(0) }
    var page by remember(days, personId) { mutableIntStateOf(1) }
    val stats = rememberAdminLoad(Triple(days, personId, revision), "Couldn't load this person", onSessionExpired) { api.fetchAnalytics(days, personId) }
    val history = rememberAdminLoad(listOf(days, personId, page, revision), "Couldn't load the recent plays", onSessionExpired) {
        api.fetchHistory(days, userId = personId, page = page, pageSize = 10)
    }
    var editing by remember { mutableStateOf<ServerAccount?>(null) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val data = stats.data
    val user = data?.user

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "pd-head") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { onPerson("") }) { Text("‹ All people") }
                if (user != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        AvatarView(user.username, user.avatar, user.color, user.avatarUrl, 56.dp, description = null)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(user.username, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, fontFamily = HeadingFont)
                            Text(
                                withFamilyLinks(
                                    roleName(user.role) + if (user.isActive) "" else " · Disabled", user.families,
                                    " · Joined " + dayText(user.createdAt), personId, palette, onFamily,
                                ),
                                color = palette.muted, fontSize = 12.sp,
                            )
                        }
                    }
                }
                LanternButton(onClick = {
                    scope.launch {
                        error = ""
                        api.fetchServerAccounts().fold(
                            onSuccess = { list -> editing = list.firstOrNull { it.id == personId } },
                            onFailure = { error = failText(it, "Couldn't load the account", onSessionExpired) },
                        )
                    }
                }) { Text("Edit account") }
                ErrorText(error, palette)
            }
        }
        if (stats.error.isNotEmpty()) item(key = "pd-error") { LoadError(stats.error, palette, stats.reload) }
        if (data == null) {
            if (stats.error.isEmpty()) item(key = "pd-loading") { Text("Loading…", color = palette.muted, fontSize = 13.sp) }
        } else {
            analyticsBlocks(data, metric, days, palette, onOpenCard)
        }
        item(key = "pd-recent-title") { SectionTitle("Recent plays", palette) }
        val h = history.data
        when {
            h == null -> if (history.error.isEmpty()) item(key = "pd-recent-loading") { Text("Loading…", color = palette.muted, fontSize = 13.sp) }
            h.plays.isEmpty() -> item(key = "pd-recent-none") { EmptyNote("Nothing played ${rangeText(days)}.", palette) }
            else -> {
                items(h.plays.size, key = { "pd-play-${h.page}-$it" }) { i ->
                    PlayRow(h.plays[i], palette, showPerson = false, onOpenCard = onOpenCard, onOpenPerson = {})
                }
                item(key = "pd-pager") { PagerRow(h.page, h.pages) { page = it } }
            }
        }
    }

    editing?.let { account ->
        AccountEditor(
            api = api, palette = palette, account = account, self = account.id == selfId,
            onClose = { editing = null },
            onSaved = {
                if (account.id == selfId) onAccountChanged()
                revision++
            },
            onDeleted = { onPerson("") },
            onSessionExpired = onSessionExpired,
        )
    }
}

/** "Child · Smith, Jones · Joined …" where each family name opens that family on the Accounts tab. */
private fun withFamilyLinks(
    before: String,
    families: List<String>,
    after: String,
    personId: String,
    palette: LanternPalette,
    onFamily: (FamilyTarget) -> Unit,
): AnnotatedString = buildAnnotatedString {
    append(before)
    families.filter { it.isNotBlank() }.forEachIndexed { i, name ->
        append(if (i == 0) " · " else ", ")
        val style = TextLinkStyles(SpanStyle(color = palette.ink, fontWeight = FontWeight.Bold, textDecoration = TextDecoration.Underline))
        withLink(LinkAnnotation.Clickable("family-$i", style) { onFamily(FamilyTarget(name, personId)) }) { append(name) }
    }
    append(after)
}
