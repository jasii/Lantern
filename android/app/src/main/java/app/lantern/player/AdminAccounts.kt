package app.lantern.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp


/**
 * Every account on the server, listed under its family: add, edit and remove accounts, and create, rename or delete families.
 * Server admin only. [tokens] holds the owner links made in this session, by invite id.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AdminAccountsSection(
    api: LanternApi,
    palette: LanternPalette,
    selfId: String,
    tokens: Map<String, String>,
    onToken: (id: String, token: String?) -> Unit,
    onPerson: (String) -> Unit,
    /** The family to show first, when its name was tapped somewhere. */
    target: FamilyTarget?,
    onTargetShown: () -> Unit,
    onAccountChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val load = rememberAdminLoad(Unit, "Couldn't load the accounts", onSessionExpired) { api.fetchServerAccounts() }
    val familyLoad = rememberAdminLoad(Unit, "Couldn't load the families", onSessionExpired) { api.fetchAdminHouseholds() }
    val waitingLoad = rememberAdminLoad(Unit, "Couldn't load the waiting families", onSessionExpired) { api.fetchWaitingHouseholds() }
    var sortName by rememberSaveable { mutableStateOf(AccountSort.SEEN.name) }
    val sort = AccountSort.valueOf(sortName)
    // null: closed; the pair holds the account being edited, or null inside it for a new one.
    var dialog by remember { mutableStateOf<Pair<ServerAccount?, Boolean>?>(null) }
    var familyDialog by remember { mutableStateOf<HouseholdDialog?>(null) }
    // The family whose sharing page is open.
    var sharing by remember { mutableStateOf<AdminHousehold?>(null) }
    val context = LocalContext.current

    fun reload() {
        load.reload()
        familyLoad.reload()
        waitingLoad.reload()
    }

    val accounts = load.data
    val families = familyLoad.data
    val waiting = waitingLoad.data.orEmpty()
    val errors = listOf(load.error, familyLoad.error, waitingLoad.error).filter { it.isNotEmpty() }.distinct()
    // Without the families (still loading, or failed) nobody can be called "not in a family".
    val groups = if (accounts == null || (families == null && familyLoad.error.isEmpty())) null else groupByFamily(families.orEmpty(), sortAccounts(accounts, sort))
    val listState = rememberLazyListState()
    // A family name tapped on another page: its heading comes to the top, once everything above it is there.
    val waitingKnown = waitingLoad.data != null || waitingLoad.error.isNotEmpty()
    LaunchedEffect(target, groups != null, waitingKnown) {
        if (target == null || groups == null || !waitingKnown) return@LaunchedEffect
        familyRow(groups, target, before = 1 + (if (errors.isEmpty()) 0 else 1) + waiting.size)?.let { listState.scrollToItem(it) }
        onTargetShown()
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "acc-head") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle("Accounts", palette)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LanternButton(onClick = { dialog = null to true }) { Text("Add account") }
                    LanternTonalButton(onClick = { familyDialog = HouseholdDialog.Create }) { Text("Create a family") }
                }
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AccountSort.values().forEach { s ->
                        LanternChip(s.label, selected = s == sort) { sortName = s.name }
                    }
                }
            }
        }
        if (errors.isNotEmpty()) item(key = "acc-error") {
            LoadError(errors.joinToString("\n"), palette) { reload() }
        }
        items(waiting, key = { "fam-waiting-${it.id}" }) { w ->
            val token = tokens[w.id]
            WaitingFamilyCard(
                w, palette, token,
                onShare = { token?.let { shareText(context, ownerInviteMessage(w.householdName, inviteUrl(api.serverUrl, it))) } },
                onRevoke = { familyDialog = HouseholdDialog.Revoke(w) },
            )
        }
        if (groups == null) {
            if (errors.isEmpty()) item(key = "acc-loading") { Text("Loading…", color = palette.muted, fontSize = 13.sp) }
        } else {
            groups.forEach { (family, members) ->
                val groupId = family?.id ?: "none"
                if (family != null) {
                    item(key = "fam-${family.id}") {
                        FamilyHeading(family, palette, onSharing = { sharing = family }, onDialog = { familyDialog = it })
                    }
                } else if (!families.isNullOrEmpty()) {
                    item(key = "fam-none") {
                        Box(modifier = Modifier.padding(top = 14.dp).semantics { heading() }) { SectionTitle("Not in a family", palette) }
                    }
                }
                items(members, key = { "acc-$groupId-${it.id}" }) { u ->
                    AccountRow(
                        u, palette, role = roleInFamily(u, family?.id), isMe = u.id == selfId,
                        onOpen = { onPerson(u.id) }, onEdit = { dialog = u to true },
                    )
                }
            }
        }
    }

    FamilyDialogs(
        dialog = familyDialog, api = api, palette = palette, onDialog = { familyDialog = it },
        onToken = onToken, onChanged = { reload() }, onSessionExpired = onSessionExpired,
    )

    sharing?.let { family ->
        SharingPage(api, palette, family, onClose = { sharing = null }, onSaved = { reload() }, onSessionExpired = onSessionExpired)
    }

    dialog?.let { (account, _) ->
        AccountEditor(
            api = api, palette = palette, account = account, self = account?.id == selfId,
            onClose = { dialog = null },
            onSaved = {
                if (account?.id == selfId) onAccountChanged()
                reload()
            },
            onDeleted = { reload() },
            onSessionExpired = onSessionExpired,
        )
    }
}

@Composable
private fun AccountRow(u: ServerAccount, palette: LanternPalette, role: String, isMe: Boolean, onOpen: () -> Unit, onEdit: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = palette.surface),
        border = BorderStroke(1.dp, palette.alt),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AvatarView(u.username, u.avatar, u.color, u.avatarUrl, 36.dp)
                Column(modifier = Modifier.weight(1f)) {
                    Text(u.username + if (isMe) " (you)" else "", color = palette.ink, fontWeight = FontWeight.Bold)
                    val flags = listOfNotNull(
                        role,
                        if (!u.isActive) "Can't sign in" else null,
                        (u.failedLogins7d ?: 0).takeIf { it > 0 }?.let { countText(it, "failed sign-in") },
                    )
                    Text(flags.joinToString(" · "), color = if (u.isActive) palette.muted else palette.dangerInk, fontSize = 12.sp)
                }
                LanternTonalButton(onClick = onEdit) { Text("Edit") }
            }
            AccountFact("Last seen", lastSeenText(u).let { s -> lastSeenWhere(u).let { w -> if (w.isEmpty()) s else "$s · $w" } }, palette)
            AccountFact("Listening", listeningText(u), palette)
            AccountFact("Apps used", u.apps?.let { if (it.isEmpty()) "None" else it.joinToString(", ") } ?: "Private", palette)
            AccountFact("Added", dayText(u.createdAt), palette)
            AccountFact(
                "PIN and rules",
                listOf(if (u.hasPin) "PIN set" else "No PIN", "Max ${u.maxVolume}%").plus(if (u.role == "kid") accountRules(u) else emptyList()).joinToString(" · "),
                palette,
            )
        }
    }
}

@Composable
private fun AccountFact(label: String, text: String, palette: LanternPalette) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, color = palette.muted, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(84.dp))
        Text(text, color = palette.ink, fontSize = 12.sp, modifier = Modifier.weight(1f))
    }
}
