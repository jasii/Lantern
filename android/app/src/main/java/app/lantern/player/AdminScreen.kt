package app.lantern.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.launch

/**
 * Parent-only screen. The caller never shows it while the app is locked or signed in as a kid.
 * Every adult of a household gets the household view (family, approvals, listening, account).
 * The server admin's own pages live in [AdminDashboardScreen].
 */
@Composable
fun FamilyDashboardScreen(
    api: LanternApi,
    palette: LanternPalette,
    cards: List<LanternCard>,
    me: MeInfo?,
    /** The signed-in adult's name, for the Account tab. */
    accountName: String,
    /** Called after a change that alters who this person is here (name, ownership, household name). */
    onAccountChanged: () -> Unit,
    /** Called when the server no longer accepts the sign-in, so the app asks again. */
    onSessionExpired: () -> Unit,
) {
    val role = me?.householdRole
    val tabs = householdTabs(familyTabs(role, false))
    var selectedName by rememberSaveable { mutableStateOf(FamilyTab.FAMILY.name) }
    // A tab that is gone (ownership handed over, household switched) falls back to the first one.
    val selected = tabs.firstOrNull { it.name == selectedName } ?: tabs.firstOrNull()

    Column(modifier = Modifier.fillMaxSize()) {
        if (selected == null) {
            Text(
                if (me == null) "Loading…" else "Nothing to manage here.",
                color = palette.muted, fontSize = 14.sp, modifier = Modifier.padding(16.dp),
            )
            return@Column
        }
        LanternTabs(tabs, selected, label = { it.label }) { selectedName = it.name }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (selected) {
                FamilyTab.FAMILY -> FamilySection(api, palette, cards, isOwner = role == "owner", onEditSelf = { selectedName = FamilyTab.ACCOUNT.name }, onAccountChanged = onAccountChanged, onSessionExpired = onSessionExpired)
                FamilyTab.APPROVALS -> ApprovalsSection(api, palette, onSessionExpired)
                FamilyTab.LISTENING -> FamilyListeningSection(api, palette, api.savedUser?.id.orEmpty(), cards, onSessionExpired)
                FamilyTab.ACCOUNT -> AccountSection(api, palette, accountName, me, onAccountChanged, onSessionExpired)
                else -> Unit
            }
        }
    }
}

/**
 * The server admin's pages: statistics, accounts, library, collections, system and live server tabs.
 * They show every household, so only the server admin gets them (the caller checks).
 */
@Composable
fun AdminDashboardScreen(
    api: LanternApi,
    palette: LanternPalette,
    cards: List<LanternCard>,
    onAccountChanged: () -> Unit,
    onSessionExpired: () -> Unit,
    /** Called with the library after the System tab rescanned it or changed downloads, so the shelf shows the change. */
    onCardsChanged: (List<LanternCard>) -> Unit = {},
    /** Called after the Lantern Recap was turned on or off for the server. */
    onRecapChanged: () -> Unit = {},
) {
    val tabs = adminTabs(familyTabs(null, true))
    var selectedName by rememberSaveable { mutableStateOf(FamilyTab.ADMIN_OVERVIEW.name) }
    val selected = tabs.firstOrNull { it.name == selectedName } ?: tabs.first()
    // "Set up AI" anywhere in the app: the System tab opens the page itself.
    val aiTools = LocalAiTools.current
    LaunchedEffect(aiTools.wanted) { if (aiTools.wanted != null) selectedName = FamilyTab.ADMIN_SYSTEM.name }
    // The date range, chart metric and open person stay put while moving between the tabs.
    var days by rememberSaveable { mutableIntStateOf(30) }
    var metricName by rememberSaveable { mutableStateOf(Metric.PLAYS.name) }
    var personId by rememberSaveable { mutableStateOf("") }
    // The family whose name was tapped, until the Accounts tab has scrolled to it.
    var family by remember { mutableStateOf<FamilyTarget?>(null) }
    // Owner links made in this session, by invite id. The server keeps only hashes, so a link can be shared only from here.
    var ownerTokens by rememberSaveable(stateSaver = TokenMapSaver) { mutableStateOf<Map<String, String>>(emptyMap()) }
    // AI collection suggestions waiting, for the Collections tab's badge.
    var pendingSuggestions by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { api.fetchSuggestions().onSuccess { pendingSuggestions = it.size } }

    Column(modifier = Modifier.fillMaxSize()) {
        LanternTabs(tabs, selected, label = { adminTabLabel(it, pendingSuggestions) }) { selectedName = it.name }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (selected) {
                FamilyTab.ADMIN_COLLECTIONS -> AdminCollectionsSection(api, palette, onPending = { pendingSuggestions = it }, onSessionExpired = onSessionExpired)
                FamilyTab.ADMIN_SYSTEM -> AdminSystemSection(api, palette, cards, onCardsChanged, onRecapChanged, onSessionExpired)
                FamilyTab.SERVER -> ServerActivitySection(api, palette, onSessionExpired)
                FamilyTab.ADMIN_OVERVIEW, FamilyTab.ADMIN_PEOPLE, FamilyTab.ADMIN_HISTORY, FamilyTab.ADMIN_ACCOUNTS, FamilyTab.ADMIN_LIBRARY ->
                    AdminStatsTabs(
                        tab = selected, api = api, palette = palette, cards = cards, selfId = api.savedUser?.id.orEmpty(),
                        days = days, onDays = { days = it },
                        metric = Metric.valueOf(metricName), onMetric = { metricName = it.name },
                        // A person opens on the People tab, from any list that names them.
                        personId = personId,
                        onPerson = { id ->
                            personId = id
                            if (id.isNotEmpty()) selectedName = FamilyTab.ADMIN_PEOPLE.name
                        },
                        family = family,
                        onFamily = {
                            family = it
                            selectedName = FamilyTab.ADMIN_ACCOUNTS.name
                        },
                        onFamilyShown = { family = null },
                        ownerTokens = ownerTokens,
                        onOwnerToken = { id, token -> ownerTokens = if (token == null) ownerTokens - id else ownerTokens + (id to token) },
                        onAccountChanged = onAccountChanged,
                        onSessionExpired = onSessionExpired,
                    )
                else -> Unit
            }
        }
    }
}

@Composable
internal fun SectionTitle(text: String, palette: LanternPalette) {
    Text(text, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 17.sp, fontFamily = HeadingFont)
}

/** New cards waiting for approval in this household. */
@Composable
private fun ApprovalsSection(api: LanternApi, palette: LanternPalette, onSessionExpired: () -> Unit) {
    var approvals by remember { mutableStateOf<Approvals?>(null) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    suspend fun load() {
        api.fetchApprovals().fold(onSuccess = { approvals = it }, onFailure = { error = failText(it, "Couldn't load approvals", onSessionExpired) })
    }
    LaunchedEffect(Unit) { load() }

    fun approve(work: suspend () -> Result<Unit>) {
        scope.launch {
            error = ""
            busy = true
            work().onFailure { error = failText(it, "Couldn't approve", onSessionExpired) }
            load()
            busy = false
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val pending = approvals
        item(key = "approvals-head") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                SectionTitle("New cards waiting" + if (pending != null && pending.cards.isNotEmpty()) " (${pending.cards.size})" else "", palette)
                if (pending != null && pending.cards.size > 1) {
                    TextButton(enabled = !busy, onClick = { approve { api.approveAllCards() } }) { Text("Approve all") }
                }
            }
        }
        if (error.isNotEmpty()) item(key = "approvals-error") { Text(error, color = palette.dangerInk, fontSize = 13.sp) }
        when {
            pending == null -> if (error.isEmpty()) item(key = "approvals-loading") { Text("Loading…", color = palette.muted, fontSize = 13.sp) }
            pending.kids == 0 -> item(key = "approvals-none") {
                Text("No child here needs approval for new cards. Turn it on in a child's rules.", color = palette.muted, fontSize = 13.sp)
            }
            pending.cards.isEmpty() -> item(key = "approvals-empty") {
                Text("Nothing waiting. New uploads for children who need approval show up here.", color = palette.muted, fontSize = 13.sp)
            }
            else -> items(pending.cards, key = { "approval-${it.slug}" }) { c ->
                Card(colors = CardDefaults.cardColors(containerColor = palette.surface), border = BorderStroke(1.dp, palette.alt)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        AsyncImage(
                            model = c.coverUrl,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)).background(palette.alt),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(c.title, color = palette.ink, fontWeight = FontWeight.Bold, maxLines = 2)
                            if (c.author.isNotBlank()) Text(c.author, color = palette.muted, fontSize = 12.sp)
                        }
                        LanternButton(enabled = !busy, onClick = { approve { api.approveCard(c.slug) } }) { Text("Approve") }
                    }
                }
            }
        }
    }
}

/** Keeps the owner links across rotation as a flat id, token list. */
private val TokenMapSaver = androidx.compose.runtime.saveable.listSaver<Map<String, String>, String>(
    save = { m -> m.entries.flatMap { listOf(it.key, it.value) } },
    restore = { l -> l.chunked(2).associate { it[0] to it[1] } },
)
