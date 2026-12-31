package app.lantern.player

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** What to show for a failed call: the server's own sentence, or a friendly one. A 401 also asks the app to sign in again. */
internal fun failText(e: Throwable, fallback: String, onSessionExpired: () -> Unit): String {
    if (e is SessionExpired) onSessionExpired()
    return friendlyError(e, fallback)
}

/** Opens the Android share sheet with [text]. */
internal fun shareText(context: Context, text: String, title: String = "Share invite link") {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(send, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** The profile's circle: photo, else its colour with the avatar emoji or first letter. */
@Composable
internal fun ProfileCircle(profile: Profile, size: Dp = 44.dp) {
    AvatarView(profile, size)
}

@Composable
internal fun ErrorText(error: String, palette: LanternPalette) {
    if (error.isNotEmpty()) Text(error, color = palette.dangerInk, fontSize = 13.sp)
}

@Composable
internal fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    palette: LanternPalette,
    danger: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(confirmLabel, color = if (danger) palette.dangerInk else palette.accentInk) }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}

private enum class PeopleAction { REMOVE, OWNER }

/**
 * The family on one page: its name, its children with their rules and this week's listening, and for the owner the
 * adults and the single-use links that bring new parents in.
 */
@Composable
internal fun FamilySection(
    api: LanternApi,
    palette: LanternPalette,
    cards: List<LanternCard>,
    isOwner: Boolean,
    /** Opens the signed-in adult's own account page. */
    onEditSelf: () -> Unit,
    onAccountChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    var household by remember { mutableStateOf<HouseholdData?>(null) }
    var rules by remember { mutableStateOf<Map<String, ChildRules>>(emptyMap()) }
    var digest by remember { mutableStateOf<Map<String, KidDigest>>(emptyMap()) }
    var invites by remember { mutableStateOf<List<InviteInfo>>(emptyList()) }
    // The server keeps only a hash of each token, so a link can be shared only from the screen that made it.
    var tokens by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var version by remember { mutableIntStateOf(0) }
    // The child being edited is kept by id so the editor stays open after a rotation; it is found again once the family loads.
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<Pair<PeopleAction, Profile>?>(null) }
    var revoking by remember { mutableStateOf<InviteInfo?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // Everything comes from the household's own endpoints, so nothing from another household can show here.
    LaunchedEffect(version, isOwner) {
        error = ""
        val h = api.fetchHousehold().getOrElse { error = failText(it, "Couldn't load the family", onSessionExpired); return@LaunchedEffect }
        household = h
        if (isOwner) launch {
            api.fetchInvites().fold(onSuccess = { invites = it }, onFailure = { error = failText(it, "Couldn't load the invites", onSessionExpired) })
        }
        launch {
            api.fetchDigest().fold(
                onSuccess = { list -> digest = list.associateBy { it.id } },
                onFailure = { error = failText(it, "Couldn't load the weekly summary", onSessionExpired) },
            )
        }
        val loaded = mutableMapOf<String, ChildRules>()
        for (c in h.children) {
            api.fetchChildRules(c.id).fold(
                onSuccess = { loaded[c.id] = it },
                onFailure = { error = "Couldn't load ${c.username}'s rules. ${friendlyError(it)}" },
            )
        }
        rules = loaded
    }

    fun share(token: String) = shareText(context, "Join our family on Lantern: ${inviteUrl(api.serverUrl, token)}")

    fun run(done: () -> Unit = {}, work: suspend () -> Result<Unit>) {
        scope.launch {
            error = ""
            busy = true
            work().fold(onSuccess = { done(); version++ }, onFailure = { error = failText(it, "That didn't work", onSessionExpired) })
            busy = false
        }
    }

    fun invite() {
        scope.launch {
            error = ""
            busy = true
            api.createInvite().fold(
                onSuccess = { (id, token) ->
                    tokens = tokens + (id to token)
                    version++
                    share(token)
                },
                onFailure = { error = failText(it, "Couldn't make a link", onSessionExpired) },
            )
            busy = false
        }
    }

    val data = household
    val editing = data?.children?.firstOrNull { it.id == editingId }
    LaunchedEffect(data, editingId) { if (data != null && editingId != null && editing == null) editingId = null }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (error.isNotEmpty()) item(key = "family-error") { ErrorText(error, palette) }
        if (data == null) {
            if (error.isEmpty()) item(key = "family-loading") { EmptyNote("Loading…", palette) }
            else item(key = "family-retry") { LanternTonalButton(onClick = { version++ }) { Text("Try again") } }
            return@LazyColumn
        }
        item(key = "family-name") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    data.name, color = palette.ink, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold, fontSize = 24.sp,
                    lineHeight = 28.sp, modifier = Modifier.weight(1f, fill = false).semantics { heading() },
                )
                if (isOwner) LanternTonalButton(
                    onClick = { renaming = true },
                    modifier = Modifier.semantics { contentDescription = "Edit family name" },
                ) { Text("Edit") }
            }
        }
        item(key = "family-children") {
            StatPanel(
                "Children", palette,
                action = if (isOwner) ({ LanternButton(onClick = { adding = true }) { Text("Add a child") } }) else null,
            ) {
                if (data.children.isEmpty()) EmptyNote(
                    if (isOwner) "No children yet. Add one to get started." else "No children yet. The owner of this family adds them.", palette,
                )
                DividedRows(data.children, palette) { c ->
                    ChildRow(c, rules[c.id], digest[c.id], cards, palette) { editingId = c.id }
                }
            }
        }
        if (isOwner) item(key = "family-adults") {
            StatPanel("Adults", palette, action = { LanternButton(enabled = !busy, onClick = ::invite) { Text("Invite a parent") } }) {
                DividedRows(data.adults, palette) { a ->
                    AdultRow(
                        a, isMe = a.id == data.ownerId, busy = busy, palette = palette,
                        onEdit = onEditSelf, onMakeOwner = { pending = PeopleAction.OWNER to a }, onRemove = { pending = PeopleAction.REMOVE to a },
                    )
                }
                if (invites.isNotEmpty()) {
                    HorizontalDivider(color = palette.alt)
                    Text(
                        "Send the link to another adult. It works once and expires in 7 days. If they already have an account here, the family is added to it.",
                        color = palette.muted, fontSize = 13.sp,
                    )
                    DividedRows(invites, palette) { inv ->
                        InviteRow(inv, busy, palette, onShare = tokens[inv.id]?.let { token -> { share(token) } }, onRevoke = { revoking = inv })
                    }
                }
            }
        }
    }

    if (renaming && data != null) {
        RenameDialog(
            current = data.name,
            onSessionExpired = onSessionExpired,
            onCancel = { renaming = false },
            onSave = { api.renameHousehold(it) },
            onDone = { renaming = false; version++; onAccountChanged() },
        )
    }

    if (adding || editing != null) {
        ChildEditor(
            child = editing,
            api = api,
            palette = palette,
            cards = cards,
            isOwner = isOwner,
            onSessionExpired = onSessionExpired,
            familyName = data?.name.orEmpty(),
            onClose = { changed ->
                adding = false
                editingId = null
                if (changed) version++
            },
        )
    }

    revoking?.let { inv ->
        ConfirmDialog(
            title = "Revoke this link?",
            text = "Anyone holding this link will no longer be able to join. You can make a new one.",
            confirmLabel = "Revoke",
            palette = palette,
            danger = true,
            onCancel = { revoking = null },
            onConfirm = {
                revoking = null
                run({ tokens = tokens - inv.id }) { api.revokeInvite(inv.id) }
            },
        )
    }

    pending?.let { (action, member) ->
        ConfirmDialog(
            title = if (action == PeopleAction.OWNER) "Hand over ownership?" else "Remove ${member.username}?",
            text = if (action == PeopleAction.OWNER) {
                "Hand ownership to ${member.username}? You become a parent and can no longer add or remove people. Only the new owner can give it back."
            } else {
                "Remove ${member.username} from this family? Their account stays, and so do any other families they are in. Shared tablets they set up will need to be set up again."
            },
            confirmLabel = if (action == PeopleAction.OWNER) "Hand over ownership" else "Remove",
            palette = palette,
            danger = action == PeopleAction.REMOVE,
            onCancel = { pending = null },
            onConfirm = {
                pending = null
                if (action == PeopleAction.OWNER) run({ onAccountChanged() }) { api.handOverOwnership(member.id) }
                else run { api.removeParent(member.id) }
            },
        )
    }
}

/** A child: name and Edit, then their rules and this week's listening. */
@Composable
private fun ChildRow(child: Profile, rules: ChildRules?, week: KidDigest?, cards: List<LanternCard>, palette: LanternPalette, onEdit: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ProfileCircle(child)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(child.username, color = palette.ink, fontWeight = FontWeight.Bold)
            if (rules != null) {
                val book = rules.storyLockSlug?.let { slug -> cards.firstOrNull { it.slug == slug }?.title }
                Text(ruleChips(rules, book).joinToString(" · "), color = palette.ink, fontSize = 13.sp)
            }
            week?.let { Text(weekLine(it), color = palette.muted, fontSize = 13.sp) }
        }
        LanternTonalButton(onClick = onEdit, modifier = Modifier.semantics { contentDescription = "Edit ${child.username}" }) { Text("Edit") }
    }
}

@Composable
private fun AdultRow(adult: Profile, isMe: Boolean, busy: Boolean, palette: LanternPalette, onEdit: () -> Unit, onMakeOwner: () -> Unit, onRemove: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ProfileCircle(adult)
            Column(modifier = Modifier.weight(1f)) {
                Text(adult.username + if (isMe) " (you)" else "", color = palette.ink, fontWeight = FontWeight.Bold)
                Text(roleLabel(adult.role), color = palette.muted, fontSize = 13.sp)
            }
            if (isMe) LanternTonalButton(onClick = onEdit, modifier = Modifier.semantics { contentDescription = "Edit your account" }) { Text("Edit") }
        }
        // 56dp: under the name, past the 44dp circle and its gap.
        if (adult.role == "parent") Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(start = 56.dp)) {
            LanternTonalButton(enabled = !busy, onClick = onMakeOwner) { Text("Make owner") }
            LanternTonalButton(enabled = !busy, danger = true, onClick = onRemove) { Text("Remove") }
        }
    }
}

/** A waiting link. [onShare] is null when this screen didn't make it, as the link itself is then unknown. */
@Composable
private fun InviteRow(invite: InviteInfo, busy: Boolean, palette: LanternPalette, onShare: (() -> Unit)?, onRevoke: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                "Link made " + DateFormat.getDateInstance().format(Date((invite.createdAt * 1000).toLong())),
                color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 14.sp,
            )
            Text(
                expiresText(invite.expiresAt) + if (onShare == null) " · Its link was only shown when it was made. Revoke it and make a new one to share again." else "",
                color = palette.muted, fontSize = 13.sp,
            )
        }
        if (onShare != null) LanternTonalButton(onClick = onShare) { Text("Share") }
        LanternTonalButton(enabled = !busy, danger = true, onClick = onRevoke) { Text("Revoke") }
    }
}
