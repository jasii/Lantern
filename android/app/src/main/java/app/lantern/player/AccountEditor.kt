package app.lantern.player

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Add ([account] null) or edit an account, full screen, as the web `AccountPage`. A child in a family opens on the same
 * page their parents use, with the account's own settings added. [self] is the signed-in server admin, whose role and
 * sign-in stay as they are. [onSaved] and [onDeleted] run after the server accepted the change; the page closes itself.
 */
@Composable
internal fun AccountEditor(
    api: LanternApi,
    palette: LanternPalette,
    account: ServerAccount?,
    self: Boolean,
    onClose: () -> Unit,
    onSaved: () -> Unit,
    onDeleted: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    // Read afresh: the list this was opened from can be older than the last change.
    var loaded by remember { mutableStateOf<Pair<ServerAccount, AccountOptions>?>(null) }
    var loadError by remember { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    if (account != null) LaunchedEffect(account.id, attempt) {
        loadError = ""
        runCatching {
            coroutineScope {
                val options = async { api.fetchAccountOptions(account.id) }
                val fresh = api.fetchServerAccounts().getOrThrow().firstOrNull { it.id == account.id } ?: account
                fresh to options.await().getOrThrow()
            }
        }.fold({ loaded = it }, { loadError = failText(it, "Couldn't load the account", onSessionExpired) })
    }

    val ready = loaded
    val family = ready?.second?.family
    when {
        account != null && ready == null -> EditPage(
            title = "Edit ${account.username}", saveLabel = null, palette = palette, busy = false, error = "",
            loading = true, loadError = loadError, onRetry = { attempt++ }, onSave = {}, onClose = onClose,
        ) {}
        ready != null && family != null && ready.first.role == "kid" -> {
            val a = ready.first
            ChildEditor(
                child = remember(a) { Profile(a.id, a.username, a.role, a.avatar, a.color, a.avatarUrl, a.hasPin) },
                api = api, palette = palette, cards = family.cards, isOwner = true, onSessionExpired = onSessionExpired,
                familyName = family.name, account = a, castDevices = family.castDevices,
                onRemoved = onDeleted,
                onClose = { changed ->
                    if (changed) onSaved()
                    onClose()
                },
            )
        }
        else -> AccountForm(api, palette, ready?.first, ready?.second?.playerLayout, self, onClose, onSaved, onDeleted, onSessionExpired)
    }
}

/** Everyone but a child in a family: name, look, sign-in, PIN, volume and player. */
@Composable
private fun AccountForm(
    api: LanternApi,
    palette: LanternPalette,
    account: ServerAccount?,
    savedLayout: PlayerLayout?,
    self: Boolean,
    onClose: () -> Unit,
    onSaved: () -> Unit,
    onDeleted: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val isNew = account == null
    var username by remember { mutableStateOf(account?.username ?: "") }
    var password by remember { mutableStateOf("") }
    var role by remember { mutableStateOf(account?.role ?: "kid") }
    var pin by remember { mutableStateOf("") }
    var clearPin by remember { mutableStateOf(false) }
    var volume by remember { mutableIntStateOf(account?.maxVolume ?: 85) }
    var avatar by remember { mutableStateOf(account?.avatar ?: "") }
    var color by remember { mutableStateOf(account?.color ?: "") }
    var photoUrl by remember { mutableStateOf(account?.avatarUrl) }
    var active by remember { mutableStateOf(account?.isActive ?: true) }
    var layout by remember { mutableStateOf(savedLayout ?: STANDARD_PLAYER_LAYOUT) }
    var changed by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val close = {
        if (changed) onSaved()
        onClose()
    }

    fun save() {
        error = accountFormError(isNew, username, password, pin, clearPin).orEmpty()
        if (error.isNotEmpty()) return
        val body = accountBody(isNew, username, password, role, account?.role, pin, clearPin, volume, avatar.trim(), color, active)
        scope.launch {
            busy = true
            val saved = if (account == null) api.createServerAccount(body) else runCatching {
                api.updateServerAccount(account.id, body).getOrThrow()
                changed = true
                if (layout != savedLayout) {
                    api.saveAccountPlayerLayout(account.id, layout).getOrThrow()
                    if (self) api.savedUser?.let { api.savedUser = it.copy(playerLayout = layout) }
                }
            }
            busy = false
            saved.fold({ changed = true; close() }, { error = failText(it, "Couldn't save the account", onSessionExpired) })
        }
    }

    EditPage(
        title = if (account == null) "Add account" else "Edit ${account.username}",
        saveLabel = if (isNew) "Add account" else "Save",
        palette = palette, busy = busy, error = error, onSave = ::save, onClose = close,
    ) {
        EditPhoto(
            api, palette, target = account?.let { PhotoTarget.Account(it.id) }, name = username, avatar = avatar, color = color, photoUrl = photoUrl,
            addFirst = "Add the account first, then you can add a photo.",
            onPhoto = { photoUrl = it; changed = true }, onSessionExpired = onSessionExpired,
        )

        EditGroup("Name and look", palette) {
            EditField(username, { username = it.take(40) }, "Username", palette)
            LookFields(username, avatar, { avatar = it }, color, { color = it }, palette)
        }

        SignInGroup(account, self, busy, palette, password, { password = it }, role, { role = it }, active, { active = it })

        EditGroup("Parent PIN", palette) {
            // Your own PIN is changed where the current one is asked for; an admin in no family has no such page.
            if (self && account?.hasPin == true && account.households.isNotEmpty()) {
                Hint("Change your own PIN under Family, Account, where you confirm the current one.", palette)
            } else {
                LanternField(
                    value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(8) }, singleLine = true, enabled = !clearPin,
                    label = { Text("PIN (4 to 8 numbers)") },
                    placeholder = { Text(if (account?.hasPin == true) "Leave blank to keep the current one" else "Optional") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (account?.hasPin == true) LanternCheckRow(checked = clearPin, onChange = { clearPin = it }, modifier = Modifier.fillMaxWidth()) {
                    Text("Remove the current PIN", color = palette.ink)
                }
            }
        }

        VolumeGroup(volume, palette) { volume = it }

        if (savedLayout != null) EditGroup("Player layout", palette) {
            PlayerLayoutEditor(layout, palette, onChange = { layout = it }, enabled = !busy, who = username.trim().ifEmpty { "this person" })
        }

        if (account != null && !self) LanternTonalButton(
            enabled = !busy, danger = true, modifier = Modifier.fillMaxWidth(), onClick = { confirming = true },
        ) { Text("Delete account") }
    }

    if (confirming && account != null) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("Delete ${account.username}?") },
        text = {
            Text("Their listening history and saved progress go too. This can't be undone.${if (account.role != "kid") " Shared tablets they set up will need to be set up again." else ""}")
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                confirming = false
                scope.launch {
                    error = ""
                    busy = true
                    api.deleteServerAccount(account.id).fold(
                        { onDeleted(); onClose() },
                        { error = failText(it, "Couldn't delete the account", onSessionExpired) },
                    )
                    busy = false
                }
            }) { Text("Delete", color = palette.dangerInk) }
        },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text("Keep account") } },
    )
}
