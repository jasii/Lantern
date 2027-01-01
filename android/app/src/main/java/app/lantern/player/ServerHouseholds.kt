package app.lantern.player

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** What the Accounts tab has open for a family, on top of the list. */
internal sealed interface HouseholdDialog {
    object Create : HouseholdDialog
    /** The owner link that was just made; shown here once so it can be copied or shared. */
    data class Link(val name: String, val url: String) : HouseholdDialog
    data class Rename(val household: AdminHousehold) : HouseholdDialog
    data class Owner(val household: AdminHousehold) : HouseholdDialog
    data class Delete(val household: AdminHousehold) : HouseholdDialog
    data class Revoke(val waiting: WaitingHousehold) : HouseholdDialog
}

internal fun copyText(context: Context, text: String, label: String = "Invite link") {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
}

/** The waiting family as a card: its link can be shared again only while [token], made in this session, is known. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WaitingFamilyCard(w: WaitingHousehold, palette: LanternPalette, token: String?, onShare: () -> Unit, onRevoke: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = palette.surface), border = BorderStroke(1.dp, palette.alt)) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(w.householdName, color = palette.ink, fontWeight = FontWeight.Bold)
            Text("Waiting for owner", color = palette.muted, fontSize = 13.sp)
            Text(
                "Made " + DateFormat.getDateInstance().format(Date((w.createdAt * 1000).toLong())) + " · " + expiresText(w.expiresAt),
                color = palette.muted, fontSize = 12.sp,
            )
            if (token == null) {
                Text(
                    "Its link was only shown when it was made. Revoke it and make a new one to share again.",
                    color = palette.muted, fontSize = 12.sp,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (token != null) LanternTonalButton(onClick = onShare) { Text("Share link") }
                LanternTonalButton(danger = true, onClick = onRevoke) { Text("Revoke") }
            }
        }
    }
}

/** The heading above a family's accounts, with what can be done to the family. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FamilyHeading(h: AdminHousehold, palette: LanternPalette, onSharing: () -> Unit, onDialog: (HouseholdDialog) -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(modifier = Modifier.semantics { heading() }) { SectionTitle(h.name, palette) }
        Text(familySummary(h), color = palette.muted, fontSize = 13.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LanternTonalButton(onClick = onSharing) { Text("Sharing") }
            LanternTonalButton(onClick = { onDialog(HouseholdDialog.Rename(h)) }) { Text("Rename") }
            LanternTonalButton(onClick = { onDialog(HouseholdDialog.Owner(h)) }) { Text("Change owner") }
            LanternTonalButton(danger = true, onClick = { onDialog(HouseholdDialog.Delete(h)) }) { Text("Delete") }
        }
    }
}

/** Whichever family dialog is open. [onChanged] runs after anything on the server changed. */
@Composable
internal fun FamilyDialogs(
    dialog: HouseholdDialog?,
    api: LanternApi,
    palette: LanternPalette,
    onDialog: (HouseholdDialog?) -> Unit,
    onToken: (id: String, token: String?) -> Unit,
    onChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val context = LocalContext.current
    when (val d = dialog) {
        null -> {}
        HouseholdDialog.Create -> CreateHouseholdDialog(
            api = api,
            palette = palette,
            onSessionExpired = onSessionExpired,
            onCancel = { onDialog(null) },
            onLink = { name, id, token ->
                onToken(id, token)
                onChanged()
                onDialog(HouseholdDialog.Link(name, inviteUrl(api.serverUrl, token)))
            },
            onCreated = { onDialog(null); onChanged() },
        )
        is HouseholdDialog.Link -> AlertDialog(
            onDismissRequest = { onDialog(null) },
            title = { Text("${d.name} is waiting for its owner") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Send this link to the person who should run it. It works once and expires in 7 days. It is shown only now.", fontSize = 13.sp)
                    SelectionContainer { Text(d.url, fontSize = 12.sp) }
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = { copyText(context, d.url) }) { Text("Copy") }
                    TextButton(onClick = { shareText(context, ownerInviteMessage(d.name, d.url)) }) { Text("Share") }
                }
            },
            dismissButton = { TextButton(onClick = { onDialog(null) }) { Text("Done") } },
        )
        is HouseholdDialog.Rename -> RenameDialog(
            current = d.household.name,
            onSessionExpired = onSessionExpired,
            onCancel = { onDialog(null) },
            onSave = { name -> api.renameAdminHousehold(d.household.id, name) },
            onDone = { onDialog(null); onChanged() },
        )
        is HouseholdDialog.Owner -> ChangeOwnerDialog(
            api = api,
            household = d.household,
            palette = palette,
            onSessionExpired = onSessionExpired,
            onCancel = { onDialog(null) },
            onPick = { userId -> api.changeAdminHouseholdOwner(d.household.id, userId) },
            onDone = { onDialog(null); onChanged() },
        )
        is HouseholdDialog.Delete -> DeleteDialog(
            household = d.household,
            palette = palette,
            onSessionExpired = onSessionExpired,
            onCancel = { onDialog(null) },
            onDelete = { api.deleteAdminHousehold(d.household.id) },
            onDone = { onDialog(null); onChanged() },
        )
        is HouseholdDialog.Revoke -> RevokeDialog(
            waiting = d.waiting,
            palette = palette,
            onSessionExpired = onSessionExpired,
            onCancel = { onDialog(null) },
            onRevoke = { api.revokeOwnerInvite(d.waiting.id) },
            onDone = { onToken(d.waiting.id, null); onDialog(null); onChanged() },
        )
    }
}

@Composable
private fun CreateHouseholdDialog(
    api: LanternApi,
    palette: LanternPalette,
    onSessionExpired: () -> Unit,
    onCancel: () -> Unit,
    onLink: (name: String, id: String, token: String) -> Unit,
    onCreated: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var withLink by remember { mutableStateOf(true) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = { if (!busy) onCancel() },
        title = { Text("Create a family") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LanternField(
                    value = name, onValueChange = { name = it }, singleLine = true,
                    label = { Text("Family name") }, modifier = Modifier.fillMaxWidth(),
                )
                Column(Modifier.selectableGroup()) {
                    RadioRow(withLink, "Invite the owner with a link") { withLink = true }
                    RadioRow(!withLink, "Set up the owner now") { withLink = false }
                }
                if (!withLink) {
                    LanternField(
                        value = username, onValueChange = { username = it }, singleLine = true,
                        label = { Text("Owner's username") }, modifier = Modifier.fillMaxWidth(),
                    )
                    LanternField(
                        value = password, onValueChange = { password = it }, singleLine = true,
                        label = { Text("Owner's password") }, supportingText = { Text(PASSWORD_HINT) }, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    LanternField(
                        value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(8) }, singleLine = true,
                        label = { Text("Owner's PIN (4 to 8 numbers)") }, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    )
                }
                ErrorText(error, palette)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    val problem = if (withLink) householdNameError(name) else ownerNowError(name, username, password, pin)
                    if (problem != null) {
                        error = problem
                        return@TextButton
                    }
                    scope.launch {
                        error = ""
                        busy = true
                        if (withLink) {
                            api.createOwnerInvite(name.trim()).fold(
                                onSuccess = { (id, token) -> onLink(name.trim(), id, token) },
                                onFailure = { error = failText(it, "Couldn't make the link", onSessionExpired) },
                            )
                        } else {
                            api.createHouseholdWithOwner(name.trim(), username.trim(), password, pin.trim()).fold(
                                onSuccess = { onCreated() },
                                onFailure = { error = failText(it, "Couldn't create the family", onSessionExpired) },
                            )
                        }
                        busy = false
                    }
                },
            ) { Text(if (withLink) "Make owner link" else "Create family") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onCancel) { Text("Cancel") } },
    )
}

/** Stays open while the call runs; a failure shows inside it and keeps what was typed. */
@Composable
internal fun RenameDialog(
    current: String,
    onSessionExpired: () -> Unit,
    onCancel: () -> Unit,
    onSave: suspend (String) -> Result<Unit>,
    onDone: () -> Unit,
) {
    var name by remember { mutableStateOf(current) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) onCancel() },
        title = { Text("Rename $current") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LanternField(
                    value = name, onValueChange = { name = it }, singleLine = true,
                    label = { Text("Family name") }, modifier = Modifier.fillMaxWidth(),
                )
                if (isNewName(current, name)) Text(
                    RENAME_FAMILY_WARNING, color = MaterialTheme.colorScheme.error, fontSize = 13.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && householdNameError(name) == null,
                onClick = {
                    scope.launch {
                        error = ""
                        busy = true
                        onSave(name.trim()).fold(
                            onSuccess = { onDone() },
                            onFailure = { error = failText(it, "Couldn't rename", onSessionExpired) },
                        )
                        busy = false
                    }
                },
            ) { Text("Save name") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onCancel) { Text("Cancel") } },
    )
}

/** Type the household's name to confirm, as the web page asks. */
@Composable
private fun DeleteDialog(
    household: AdminHousehold,
    palette: LanternPalette,
    onSessionExpired: () -> Unit,
    onCancel: () -> Unit,
    onDelete: suspend () -> Result<Unit>,
    onDone: () -> Unit,
) {
    var typed by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) onCancel() },
        title = { Text("Delete ${household.name}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(deleteWarning(household), fontSize = 13.sp)
                LanternField(
                    value = typed, onValueChange = { typed = it }, singleLine = true,
                    label = { Text("Type ${household.name} to confirm") }, modifier = Modifier.fillMaxWidth(),
                )
                ErrorText(error, palette)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && deleteConfirmed(typed, household),
                onClick = {
                    scope.launch {
                        error = ""
                        busy = true
                        onDelete().fold(
                            onSuccess = { onDone() },
                            onFailure = { error = failText(it, "Couldn't delete", onSessionExpired) },
                        )
                        busy = false
                    }
                },
            ) { Text("Delete family", color = palette.dangerInk) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onCancel) { Text("Cancel") } },
    )
}

@Composable
private fun RevokeDialog(
    waiting: WaitingHousehold,
    palette: LanternPalette,
    onSessionExpired: () -> Unit,
    onCancel: () -> Unit,
    onRevoke: suspend () -> Result<Unit>,
    onDone: () -> Unit,
) {
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) onCancel() },
        title = { Text("Revoke the owner link for ${waiting.householdName}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("The link stops working and ${waiting.householdName} is no longer waiting for an owner.")
                ErrorText(error, palette)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        error = ""
                        busy = true
                        onRevoke().fold(
                            onSuccess = { onDone() },
                            onFailure = { error = failText(it, "Couldn't revoke", onSessionExpired) },
                        )
                        busy = false
                    }
                },
            ) { Text("Revoke", color = palette.dangerInk) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onCancel) { Text("Cancel") } },
    )
}

/** The new owner has to be a parent of this household already; the web page works the same way. */
@Composable
private fun ChangeOwnerDialog(
    api: LanternApi,
    household: AdminHousehold,
    palette: LanternPalette,
    onSessionExpired: () -> Unit,
    onCancel: () -> Unit,
    onPick: suspend (String) -> Result<Unit>,
    onDone: () -> Unit,
) {
    var candidates by remember { mutableStateOf<List<Profile>?>(null) }
    var choice by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(household.id) {
        api.fetchHouseholdParents(household.id).fold(
            onSuccess = { candidates = it; choice = it.firstOrNull()?.id.orEmpty() },
            onFailure = { error = failText(it, "Couldn't load the parents", onSessionExpired) },
        )
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onCancel() },
        title = { Text("Change owner of ${household.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val list = candidates
                when {
                    list == null -> if (error.isEmpty()) Text("Loading…", color = palette.muted, fontSize = 13.sp)
                    list.isEmpty() -> Text(
                        "${household.name} has no parent to hand ownership to. The owner invites a parent first.",
                        color = palette.muted, fontSize = 13.sp,
                    )
                    else -> {
                        Text("New owner (now ${ownerLabel(household)})", color = palette.muted, fontSize = 13.sp)
                        Column(Modifier.selectableGroup()) {
                            list.forEach { p -> RadioRow(choice == p.id, p.username) { choice = p.id } }
                        }
                    }
                }
                ErrorText(error, palette)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && choice.isNotEmpty(),
                onClick = {
                    scope.launch {
                        error = ""
                        busy = true
                        onPick(choice).fold(
                            onSuccess = { onDone() },
                            onFailure = { error = failText(it, "Couldn't change the owner", onSessionExpired) },
                        )
                        busy = false
                    }
                },
            ) { Text("Change owner") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onCancel) { Text("Cancel") } },
    )
}

/** One choice of a few: the whole row selects, reads as a radio button, and is at least 48dp tall. */
@Composable
private fun RadioRow(selected: Boolean, label: String, onSelect: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = selected, role = Role.RadioButton, onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, fontSize = 14.sp)
    }
}
