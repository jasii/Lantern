package app.lantern.player

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** Any adult: their own name, picture, PIN, whose history their plays count for, and their player. One save for all of it. */
@Composable
internal fun AccountSection(
    api: LanternApi,
    palette: LanternPalette,
    accountName: String,
    me: MeInfo?,
    onAccountChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val user = api.savedUser
    val selfId = user?.id.orEmpty()
    val hasPin = me?.hasPin ?: true
    val savedListening = me?.listeningFor
    var username by remember(accountName) { mutableStateOf(accountName) }
    var photoUrl by remember(selfId) { mutableStateOf(user?.avatarUrl) }
    var currentPin by remember { mutableStateOf("") }
    var newPin by remember { mutableStateOf("") }
    var listening by remember(savedListening) { mutableStateOf(savedListening ?: ListeningFor()) }
    var savedLayout by remember(selfId) { mutableStateOf(user?.playerLayout ?: STANDARD_PLAYER_LAYOUT) }
    var layout by remember(selfId) { mutableStateOf(savedLayout) }
    // Null until they have loaded.
    var children by remember { mutableStateOf<List<Profile>?>(null) }
    var childrenError by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        api.fetchHousehold().fold({ children = it.children }, { childrenError = failText(it, "Couldn't load the children", onSessionExpired) })
    }

    val listeningChanged = savedListening != null && !listening.sameAs(savedListening)
    val changed = username.trim() != accountName || currentPin.isNotEmpty() || newPin.isNotEmpty() || listeningChanged || layout != savedLayout

    fun reset() {
        username = accountName
        currentPin = ""
        newPin = ""
        listening = savedListening ?: ListeningFor()
        layout = savedLayout
        error = ""
    }

    fun save() {
        note = ""
        error = ownAccountError(username, hasPin, currentPin, newPin, if (listeningChanged) listening else null).orEmpty()
        if (error.isNotEmpty()) return
        val name = username.trim().takeIf { it != accountName }
        scope.launch {
            busy = true
            val done = runCatching {
                if (name != null || newPin.isNotEmpty()) {
                    api.updateAccount(name, currentPin, newPin.ifEmpty { null }).getOrThrow()
                    currentPin = ""
                    newPin = ""
                }
                if (listeningChanged) api.saveListeningFor(listening).getOrThrow()
                if (layout != savedLayout) savedLayout = api.saveMyPlayerLayout(layout).getOrThrow().also { layout = it }
            }
            done.fold({ note = "Changes saved." }, { error = failText(it, "Couldn't save", onSessionExpired) })
            busy = false
            // Also after a failure: what was saved before it already counts.
            onAccountChanged()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (note.isNotEmpty() && !changed) Text(
                note, color = palette.okInk, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            StatPanel("Profile", palette) {
                EditPhoto(
                    api, palette, PhotoTarget.Me, name = username, avatar = user?.avatar.orEmpty(), color = user?.color.orEmpty(), photoUrl = photoUrl,
                    addFirst = "",
                    onPhoto = { photoUrl = it; note = if (it != null) "Photo saved." else "Photo removed."; onAccountChanged() },
                    onSessionExpired = onSessionExpired,
                )
                Hint("Shown in the account menu and the family lists.", palette)
                EditField(username, { username = it.take(40) }, "Name", palette)
                Hint("This is also the name you sign in with.", palette)
            }
            StatPanel("PIN", palette) {
                if (hasPin) PinField("Current PIN", currentPin) { currentPin = it }
                PinField("New PIN (4 to 8 numbers)", newPin) { newPin = it }
                Hint("One PIN for you, the same in every family you are in.", palette)
            }
            if (savedListening != null && children?.isEmpty() != true) StatPanel("Count my listening for", palette) {
                ListeningForFields(user, accountName, children, childrenError, listening, !busy, palette) { listening = it }
            }
            StatPanel("Player layout", palette) {
                PlayerLayoutEditor(layout, palette, onChange = { layout = it }, enabled = !busy)
            }
        }
        // Below the page, so it is in reach whatever was changed.
        if (changed) {
            HorizontalDivider(color = palette.border)
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (error.isNotEmpty()) Text(error, color = palette.dangerInk, fontSize = 14.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LanternTonalButton(enabled = !busy, onClick = ::reset) { Text("Cancel") }
                    LanternButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = ::save) { Text(if (busy) "Saving…" else "Save changes") }
                }
            }
        }
    }
}

@Composable
private fun PinField(label: String, value: String, onValue: (String) -> Unit) {
    LanternField(
        value = value, onValueChange = { onValue(it.filter(Char::isDigit).take(8)) }, singleLine = true,
        label = { Text(label) }, modifier = Modifier.fillMaxWidth(),
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
    )
}

/** Whose history and statistics an adult's own plays are saved to, for playing something for a child on the adult's account. */
@Composable
private fun ColumnScope.ListeningForFields(
    user: LanternUser?,
    accountName: String,
    children: List<Profile>?,
    childrenError: String,
    value: ListeningFor,
    enabled: Boolean,
    palette: LanternPalette,
    onChange: (ListeningFor) -> Unit,
) {
    if (children == null) {
        if (childrenError.isEmpty()) Hint("Loading…", palette) else ErrorText(childrenError, palette)
        return
    }
    val selfId = user?.id.orEmpty()
    Hint(
        "When you play something on your account, it is added to the history and statistics of everyone ticked here. Handy when you play for a child, in the car for example.",
        palette,
    )
    val self = Profile(id = selfId, username = accountName, role = "parent", avatar = user?.avatar, color = user?.color, avatarUrl = user?.avatarUrl)
    (listOf(self) + children).forEach { p ->
        LanternCheckRow(
            checked = if (p.id == selfId) value.me else p.id in value.children,
            onChange = { onChange(value.toggled(p.id, selfId, it)) },
            modifier = Modifier.fillMaxWidth(), enabled = enabled,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ProfileCircle(p, 32.dp)
                Text(p.username + if (p.id == selfId) " (you)" else "", color = palette.ink)
            }
        }
    }
    if (value.children.isNotEmpty()) LanternToggleRow(
        "Use up their daily listening time", value.usesDailyTime, { onChange(value.copy(usesDailyTime = it)) },
        hint = "When off, what you play for a child doesn't shorten the time they have left today.", enabled = enabled,
    )
    Hint("Your place in each book stays on your account.", palette)
}
