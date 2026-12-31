package app.lantern.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * Add or edit a child, full screen: name, look, PIN and every listening rule. [child] is null to add one.
 * Closes with `onClose(true)` after anything was saved or removed, so the list reloads.
 * [account] is set when the server admin edits the child of any family: their account's own settings show too, and
 * [castDevices] are that family's.
 */
@Composable
fun ChildEditor(
    child: Profile?,
    api: LanternApi,
    palette: LanternPalette,
    cards: List<LanternCard>,
    isOwner: Boolean,
    onSessionExpired: () -> Unit,
    /** The family they are in, as written in their sign-in for other apps. */
    familyName: String = "",
    account: ServerAccount? = null,
    castDevices: List<CastDeviceInfo>? = null,
    /** Runs before [onClose] when the child was removed. */
    onRemoved: () -> Unit = {},
    onClose: (changed: Boolean) -> Unit,
) {
    // A child made by a save that then failed later is edited, not made twice, when the form is saved again.
    var created by remember { mutableStateOf<Pair<String, String>?>(null) } // id and the name it was saved with
    val id = child?.id ?: created?.first
    val savedName = child?.username ?: created?.second
    var name by remember { mutableStateOf(child?.username ?: "") }
    var avatar by remember { mutableStateOf(child?.avatar ?: "") }
    var color by remember { mutableStateOf(child?.color ?: "") }
    var photoUrl by remember { mutableStateOf(child?.avatarUrl) }
    var hadPin by remember { mutableStateOf(false) }
    var pinOn by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf("") }
    var hasApp by remember { mutableStateOf(false) }
    var appEditing by remember { mutableStateOf(false) }
    var appPassword by remember { mutableStateOf("") }
    var hours by remember { mutableStateOf("") }
    var minutes by remember { mutableStateOf("") }
    var quietStart by remember { mutableStateOf("") }
    var quietEnd by remember { mutableStateOf("") }
    var approval by remember { mutableStateOf(false) }
    var lockOn by remember { mutableStateOf(false) }
    var lockSlug by remember { mutableStateOf<String?>(null) }
    var curated by remember { mutableStateOf(false) }
    var birthday by remember { mutableStateOf<LocalDate?>(null) }
    var ageFilter by remember { mutableStateOf(false) }
    // Only a server that knows birthdays gets them. For a new child, the last library load says so.
    var agesSupported by remember { mutableStateOf(child == null && api.ageShelves.value?.shelves != null) }
    // Null while the server offers no Recap: the choice is then neither shown nor saved.
    var recap by remember { mutableStateOf<Boolean?>(null) }
    // Null when the server sends no choice of books to save on a device: the group is then hidden and nothing is saved for it.
    var offline by remember { mutableStateOf(if (child == null) OFFLINE_ALL else null) }
    var offlinePicked by remember { mutableStateOf<List<String>>(emptyList()) }
    var password by remember { mutableStateOf("") }
    var role by remember { mutableStateOf("kid") }
    var active by remember { mutableStateOf(account?.isActive ?: true) }
    var volume by remember { mutableIntStateOf(account?.maxVolume ?: 100) }
    var attempt by remember { mutableIntStateOf(0) }
    var playerLayout by remember { mutableStateOf(STANDARD_PLAYER_LAYOUT) }
    // Null until it loaded, so a failed load never saves a default over what is stored.
    var layoutAtOpen by remember { mutableStateOf<PlayerLayout?>(null) }
    var shelf by remember { mutableStateOf<List<String>>(emptyList()) }
    var shelfAtOpen by remember { mutableStateOf<List<String>>(emptyList()) }
    var loading by remember { mutableStateOf(child != null) }
    var loadError by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var changed by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // Casting: the child's choice and the family's devices. The choice is saved only once both were read, so a failed
    // read can never save a default over it. castAtOpen is what was read, to send only a real change.
    var castMode by remember { mutableStateOf(CAST_OFF) }
    var castChosen by remember { mutableStateOf<List<String>>(emptyList()) }
    var castAtOpen by remember { mutableStateOf<Pair<String, List<String>>?>(null) }
    var castInfo by remember { mutableStateOf(castDevices?.let { CastDevicesInfo(adult = true, castMode = CAST_ANY, devices = it, maxDevices = it.size) }) }
    var castRemoving by remember { mutableStateOf<CastDeviceInfo?>(null) }
    var castBusy by remember { mutableStateOf(false) }
    val nearbyCast = rememberNearbyCastDevices(active = Casting.available && castDevices == null)

    LaunchedEffect(Unit) {
        if (castDevices == null) api.fetchCastDevices().onSuccess { castInfo = it }
    }

    LaunchedEffect(child?.id, attempt) {
        if (child == null) { castAtOpen = CAST_OFF to emptyList(); return@LaunchedEffect }
        // Stay on the loading view when this fails: a blank form saved over their rules would wipe them.
        val rules = api.fetchChildRules(child.id).getOrElse { loadError = failText(it, "Couldn't load the rules", onSessionExpired); return@LaunchedEffect }
        // Older servers have no layout endpoint: the editor still opens, the section just stays hidden.
        api.fetchChildPlayerLayout(child.id).onSuccess { playerLayout = it; layoutAtOpen = it }
        val list = api.fetchChildShelf(child.id).getOrElse { loadError = failText(it, "Couldn't load the shelf", onSessionExpired); return@LaunchedEffect }
        val limit = splitLimit(rules.dailyLimitMinutes)
        hadPin = rules.pin
        pinOn = rules.pin
        hasApp = rules.hasAppPassword
        hours = limit.first
        minutes = limit.second
        quietStart = rules.quietStart
        quietEnd = rules.quietEnd
        approval = rules.requireApproval
        lockOn = rules.storyLock
        lockSlug = rules.storyLockSlug
        curated = rules.curated
        agesSupported = rules.hasAgeRules
        birthday = parseBirthday(rules.birthday)
        ageFilter = rules.ageFilter
        recap = rules.recap
        offline = rules.offline
        offlinePicked = rules.offlineCards
        // Older servers send no casting choice: the group stays hidden and nothing is saved for it.
        rules.castMode?.let { castMode = it; castChosen = rules.castDevices; castAtOpen = it to rules.castDevices }
        shelf = list
        shelfAtOpen = list
        avatar = rules.avatar ?: avatar
        color = rules.color ?: color
        photoUrl = rules.avatarUrl ?: photoUrl
        loading = false
    }

    fun applyLock(rules: ChildRules) {
        lockOn = rules.storyLock
        lockSlug = rules.storyLockSlug
    }

    fun save() {
        error = ""
        val change = pinChange(pinOn, hadPin, pin)
        childFormError(name, hours, minutes, quietStart, quietEnd, change == null)?.let { error = it; return }
        if (change is PinChange.Set && !pinValid(change.pin)) {
            error = "A PIN is 4 to 8 numbers."
            return
        }
        if (password.isNotEmpty()) chosenPasswordProblem(password, name)?.let { error = it; return }
        val trimmed = name.trim()
        val start = normalizeClock(quietStart).orEmpty()
        val end = normalizeClock(quietEnd).orEmpty()
        scope.launch {
            busy = true
            var childId = id
            if (childId == null) {
                val made = api.createChild(trimmed, avatar.trim(), color, (change as? PinChange.Set)?.pin)
                    .getOrElse { error = failText(it, "Couldn't add the child", onSessionExpired); busy = false; return@launch }
                childId = made
                created = made to trimmed
                changed = true
            } else if (account != null) {
                val changes = buildMap<String, Any?> {
                    if (trimmed != savedName) put("username", trimmed)
                    if (volume != account.maxVolume) put("max_volume", volume)
                    if (active != account.isActive) put("is_active", active)
                    if (password.isNotEmpty()) put("password", password)
                }
                if (changes.isNotEmpty()) {
                    api.updateServerAccount(childId, changes).onFailure { error = failText(it, "Couldn't save the account", onSessionExpired); busy = false; return@launch }
                    changed = true
                }
            } else if (trimmed != savedName) {
                api.renameChild(childId, trimmed).onSuccess { if (child == null) created = childId to trimmed }.onFailure { error = failText(it, "Couldn't rename", onSessionExpired); busy = false; return@launch }
                changed = true
            }
            val castNow = castMode to knownChosen(castChosen, castInfo?.devices.orEmpty())
            val sendCast = castInfo != null && castAtOpen != null && castNow != castAtOpen
            api.saveChildRules(
                childId, joinLimit(hours, minutes), start, end, approval, curated, avatar.trim(), color, change ?: PinChange.Keep,
                castMode = if (sendCast) castMode else null,
                castDevices = if (sendCast) castNow.second else null,
                age = if (agesSupported) AgeRules(birthday?.toString(), ageFilter && birthday != null) else null,
                recap = recap,
                offline = offline,
                offlineCards = offlinePicked,
            )
                .onFailure { error = failText(it, "Couldn't save the rules", onSessionExpired); busy = false; return@launch }
            changed = true
            if (shelf != shelfAtOpen) {
                api.saveChildShelf(childId, shelf).onFailure { error = failText(it, "Couldn't save the shelf", onSessionExpired); busy = false; return@launch }
                shelfAtOpen = shelf
            }
            if (layoutAtOpen != null && playerLayout != layoutAtOpen) {
                api.saveChildPlayerLayout(childId, playerLayout).onFailure { error = failText(it, "Couldn't save the player layout", onSessionExpired); busy = false; return@launch }
                layoutAtOpen = playerLayout
            }
            // Last: once they are an admin, a child's rules can't be saved any more.
            if (account != null && role != "kid") {
                api.updateServerAccount(childId, mapOf("role" to role)).onFailure { error = failText(it, "Couldn't change the role", onSessionExpired); busy = false; return@launch }
            }
            busy = false
            onClose(true)
        }
    }

    fun lockToCurrent(childId: String) {
        scope.launch {
            error = ""; busy = true
            api.lockChildToCurrent(childId).fold({ applyLock(it); changed = true }, { error = failText(it, "Couldn't lock", onSessionExpired) })
            busy = false
        }
    }

    EditPage(
        title = if (child != null) "Edit ${child.username}" else "Add a child",
        saveLabel = if (child != null || created != null) "Save" else "Add child",
        palette = palette, busy = busy, error = error, loading = loading, loadError = loadError,
        onRetry = { loadError = ""; attempt++ },
        onSave = { save() },
        onClose = { onClose(changed) },
    ) {
        EditPhoto(
            api, palette, target = id?.let { PhotoTarget.Child(it) }, name = name, avatar = avatar, color = color, photoUrl = photoUrl,
            addFirst = "Add the child first, then you can add a photo.",
            onPhoto = { photoUrl = it; changed = true }, onSessionExpired = onSessionExpired,
        )

        EditGroup("Name and look", palette) {
            EditField(name, { name = it.take(40) }, "Name", palette)
            // Without an app password no app can be signed in as them.
            if (child != null && hasApp && isNewName(child.username, name)) {
                Text(
                    RENAME_CHILD_WARNING, color = palette.dangerInk, fontSize = 13.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            LookFields(name, avatar, { avatar = it }, color, { color = it }, palette)
        }

        if (account != null) SignInGroup(
            account, self = false, busy = busy, palette = palette, password = password, onPassword = { password = it },
            role = role, onRole = { role = it }, active = active, onActive = { active = it },
        )

        EditGroup("PIN", palette) {
            LanternToggleRow(
                "Ask for a PIN to open this profile", pinOn, { pinOn = it },
                hint = if (pinOn) null else "Without a PIN, tapping their name opens straight away.",
            )
            if (pinOn) {
                LanternField(
                    value = pin, onValueChange = { pin = it.filter(Char::isDigit).take(8) }, singleLine = true,
                    label = { Text(if (hadPin) "New PIN" else "PIN") },
                    placeholder = { Text(if (hadPin) "Leave blank to keep the current one" else "4 to 8 numbers") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        EditGroup("Listening rules", palette) {
            SubTitle("Daily limit", palette)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LanternField(
                    value = hours, onValueChange = { hours = it.filter(Char::isDigit).take(2) }, singleLine = true,
                    label = { Text("Hours") }, placeholder = { Text("0") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f),
                )
                LanternField(
                    value = minutes, onValueChange = { minutes = it.filter(Char::isDigit).take(3) }, singleLine = true,
                    label = { Text("Minutes") }, placeholder = { Text("0") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f),
                )
            }
            Hint("Leave both empty for no limit.", palette)
            HorizontalDivider(color = palette.border)
            Row(verticalAlignment = Alignment.CenterVertically) {
                SubTitle("Quiet hours", palette, Modifier.weight(1f))
                if (quietStart.isNotEmpty() || quietEnd.isNotEmpty()) TextButton(onClick = { quietStart = ""; quietEnd = "" }) { Text("Clear") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TimeBox("From", quietStart, 19 * 60 + 30, palette, Modifier.weight(1f)) { quietStart = it }
                TimeBox("Until", quietEnd, 7 * 60, palette, Modifier.weight(1f)) { quietEnd = it }
            }
            Hint("Stories pause during quiet hours, by the server's clock. A range like 19:30 to 07:00 runs overnight.", palette)
            HorizontalDivider(color = palette.border)
            LanternToggleRow(if (account != null) "New books need a parent's approval" else "New books need my approval", approval, { approval = it })
        }

        EditGroup("Curated shelf", palette) {
            LanternToggleRow(
                "Only show the books I pick", curated, { curated = it },
                hint = if (curated) null else "The rest of the library stays behind a parent PIN.",
            )
            if (curated) ShelfEditor(shelf, cards, palette) { shelf = it }
        }

        if (agesSupported) EditGroup("Birthday and age", palette) {
            BirthdayBox(birthday, palette) { birthday = it }
            if (birthday != null) TextButton(onClick = { birthday = null; ageFilter = false }) { Text("Clear birthday") }
            LanternToggleRow(
                "Only show books for their age", ageFilter, { ageFilter = it },
                hint = when {
                    curated -> "The books you pick always show."
                    birthday == null -> "Add a birthday to use this."
                    else -> "Books they have started or saved stay when they grow out of them."
                },
                enabled = !curated && birthday != null,
            )
            val born = birthday
            if (born != null && !curated) {
                Text(
                    ageCountsLine(ageOn(born, LocalDate.now()), cards, ageFilter),
                    color = palette.ink, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }

        val castLoaded = castInfo
        if (castLoaded != null && castAtOpen != null) EditGroup("Casting", palette) {
            RadioRows(CAST_MODES, castMode, !busy, palette) { castMode = it }
            Hint(castModeHint(castMode), palette)
            if (castMode == CAST_CHOSEN) {
                SubTitle("Devices they may cast to", palette)
                if (castLoaded.devices.isEmpty()) Hint(CAST_NO_DEVICES_HINT, palette)
                castLoaded.devices.forEach { d ->
                    LanternCheckRow(
                        checked = d.deviceId in castChosen,
                        onChange = { castChosen = toggleChosen(castChosen, d.deviceId, it) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                    ) { Text(d.name, color = palette.ink) }
                }
            }
            // Another family's devices are only ticked here: adding and removing act on the signed-in person's own family.
            if (castDevices == null) {
                HorizontalDivider(color = palette.border)
                SubTitle("Family devices", palette)
                Hint("Speakers and TVs you can tick for a child. Changes here apply to the whole family.", palette)
                castLoaded.devices.forEach { d ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(d.name, color = palette.ink, modifier = Modifier.weight(1f))
                        IconButton(enabled = !busy && !castBusy, onClick = { castRemoving = d }, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Default.Delete, contentDescription = "Remove ${d.name}", tint = palette.dangerInk)
                        }
                    }
                }
                if (Casting.available) {
                    val addable = addableDevices(nearbyCast.devices, castLoaded.devices)
                    val full = castLoaded.devices.size >= castLoaded.maxDevices
                    SubTitle("Add a device", palette)
                    when {
                        full -> Hint("You have added as many devices as you can. Remove one to add another.", palette)
                        addable.isEmpty() -> Hint(if (castLoaded.devices.isEmpty()) "No devices found yet. $CAST_ADD_DEVICES_HINT" else CAST_ADD_DEVICES_HINT, palette)
                        else -> addable.forEach { d ->
                            LanternTonalButton(
                                enabled = !busy && !castBusy,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    scope.launch {
                                        error = ""; castBusy = true
                                        api.addCastDevice(d.deviceId, d.name).fold({ castInfo = it }, { error = failText(it, "Couldn't add the device", onSessionExpired) })
                                        castBusy = false
                                    }
                                },
                            ) { Text("Add ${d.name}") }
                        }
                    }
                } else if (castLoaded.devices.isEmpty()) {
                    Hint("No devices yet. $CAST_ADD_DEVICES_HINT", palette)
                }
            }
        }

        EditGroup("One book only", palette) {
            Hint("They can only play, pause and resume one book while locked.", palette)
            when {
                id == null -> Hint("Add them first. Then you can lock them to the book they are playing.", palette)
                else -> {
                    if (lockOn) {
                        val title = lockSlug?.let { s -> cards.firstOrNull { it.slug == s }?.title ?: s }.orEmpty()
                        Text("Locked to $title", color = palette.ink, fontWeight = FontWeight.Bold)
                    }
                    LanternTonalButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { lockToCurrent(id) }) { Text("Lock to what they're playing now") }
                    if (lockOn) LanternTonalButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                        scope.launch {
                            error = ""; busy = true
                            api.unlockChild(id).fold({ applyLock(it); changed = true }, { error = failText(it, "Couldn't unlock", onSessionExpired) })
                            busy = false
                        }
                    }) { Text("Unlock") }
                }
            }
        }

        offline?.let { choice ->
            EditGroup("Offline listening", palette) {
                SubTitle("Books they can save on a device", palette)
                RadioRows(offlineChoices(curated), offlineShown(choice, curated), !busy, palette) { offline = it }
                if (choice == OFFLINE_PICKED) ShelfEditor(offlinePicked, cards, palette) { offlinePicked = it }
                Hint("Offline listening still follows their shelf, story lock, quiet hours and daily limit.", palette)
            }
        }

        if (account != null) VolumeGroup(volume, palette) { volume = it }

        if (layoutAtOpen != null) EditGroup("Player layout", palette) {
            Hint("Which controls the player shows for them.", palette)
            PlayerLayoutEditor(playerLayout, palette, onChange = { playerLayout = it }, enabled = !busy, who = name.trim().ifEmpty { "this child" })
        }

        recap?.let { on ->
            EditGroup("Lantern Recap", palette) {
                LanternCheckRow(checked = on, onChange = { recap = it }, modifier = Modifier.fillMaxWidth(), enabled = !busy) {
                    Text("Show their year in stories every December", color = palette.ink)
                }
            }
        }

        EditGroup("App password", palette) {
            if (id == null) Hint("Lets them listen in an Audiobookshelf app, with only their allowed books.", palette)
            else AppSignIn(savedName.orEmpty(), familyName, api.serverUrl, palette)
            when {
                id == null -> Hint("Add them first. Then you can set an app password.", palette)
                appEditing -> {
                    LanternField(
                        value = appPassword, onValueChange = { appPassword = it }, singleLine = true,
                        label = { Text(if (hasApp) "New app password" else "App password") },
                        supportingText = { Text(PASSWORD_HINT) },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LanternTonalButton(enabled = !busy && appPassword.isNotEmpty(), onClick = {
                            chosenPasswordProblem(appPassword, name, "The app password")?.let { error = it; return@LanternTonalButton }
                            scope.launch {
                                error = ""; busy = true
                                api.setChildAppPassword(id, appPassword).fold(
                                    { hasApp = it.hasAppPassword; appPassword = ""; appEditing = false; changed = true },
                                    { error = failText(it, "Couldn't set the app password", onSessionExpired) },
                                )
                                busy = false
                            }
                        }) { Text("Save app password") }
                        TextButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = { appEditing = false; appPassword = "" }) { Text("Cancel") }
                    }
                }
                else -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (hasApp) "App password is set." else "No app password yet.",
                        color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.weight(1f),
                    )
                    LanternTonalButton(enabled = !busy, onClick = { appEditing = true }) { Text(if (hasApp) "Change" else "Set") }
                    if (hasApp) LanternTonalButton(enabled = !busy, danger = true, onClick = {
                        scope.launch {
                            error = ""; busy = true
                            api.clearChildAppPassword(id).fold(
                                { hasApp = it.hasAppPassword; changed = true },
                                { error = failText(it, "Couldn't remove the app password", onSessionExpired) },
                            )
                            busy = false
                        }
                    }) { Text("Remove") }
                }
            }
        }

        if (child != null && isOwner) {
            LanternTonalButton(
                enabled = !busy, danger = true, modifier = Modifier.fillMaxWidth(), onClick = { confirmRemove = true },
            ) { Text("Remove child") }
        }
    }

    castRemoving?.let { d ->
        AlertDialog(
            onDismissRequest = { castRemoving = null },
            title = { Text("Remove ${d.name}?") },
            text = { Text("Children who can only use chosen devices won't be able to play to it until it is added and ticked again.") },
            confirmButton = {
                TextButton(enabled = !castBusy, onClick = {
                    castRemoving = null
                    scope.launch {
                        error = ""; castBusy = true
                        api.removeCastDevice(d.deviceId).fold(
                            { castInfo = it; castChosen = knownChosen(castChosen, it.devices) },
                            { error = failText(it, "Couldn't remove the device", onSessionExpired) },
                        )
                        castBusy = false
                    }
                }) { Text("Remove", color = palette.dangerInk) }
            },
            dismissButton = { TextButton(onClick = { castRemoving = null }) { Text("Keep") } },
        )
    }

    if (confirmRemove && child != null) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Remove ${child.username}?") },
            text = { Text("Their listening history and saved progress go too. This can't be undone.") },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    confirmRemove = false
                    scope.launch {
                        error = ""; busy = true
                        api.deleteChild(child.id).fold({ busy = false; onRemoved(); onClose(true) }, { error = failText(it, "Couldn't remove", onSessionExpired); busy = false })
                    }
                }) { Text("Remove", color = palette.dangerInk) }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Keep") } },
        )
    }
}

/** One choice out of a few, as a list of radio buttons. */
@Composable
private fun RadioRows(choices: List<Pair<String, String>>, selected: String, enabled: Boolean, palette: LanternPalette, onPick: (String) -> Unit) {
    Column(Modifier.selectableGroup()) {
        choices.forEach { (value, label) ->
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(selected = selected == value, enabled = enabled, role = Role.RadioButton) { onPick(value) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                RadioButton(selected = selected == value, onClick = null, enabled = enabled)
                Text(label, color = palette.ink, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/** What to type into an Audiobookshelf app to sign in as a child. [name] is the saved one. */
@Composable
private fun AppSignIn(name: String, family: String, server: String, palette: LanternPalette) {
    Hint("Lets $name listen in an Audiobookshelf app, with only their allowed books. In the app, sign in with:", palette)
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("Server" to server, "Username" to appSignInName(name, family), "Password" to "The app password you set here").forEach { (label, value) ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(label, color = palette.muted, fontSize = 14.sp, modifier = Modifier.width(80.dp))
                    Text(value, color = palette.ink, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

/** One end of the quiet hours: a box like a text field that opens the clock. [value] is "19:30", or empty when not set. */
@Composable
private fun TimeBox(label: String, value: String, startAt: Int, palette: LanternPalette, modifier: Modifier = Modifier, onPick: (String) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    val is24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val at = clockMinutes(value)
    Column(
        modifier = modifier.clip(LanternButtonShape).background(palette.bg).border(1.dp, palette.border, LanternButtonShape)
            .clickable(role = Role.Button) { picking = true }.padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(label, color = palette.muted, fontSize = 12.sp)
        Text(
            at?.let { formatClockMinutes(it, is24) } ?: value.ifEmpty { "Not set" },
            color = if (value.isEmpty()) palette.muted else palette.ink, fontSize = 16.sp,
        )
    }
    if (picking) {
        ScheduleTimeDialog(
            title = if (label == "From") "Quiet from" else "Quiet until",
            initialMinutes = at ?: startAt, is24Hour = is24,
            onDismiss = { picking = false },
            onConfirm = { picking = false; onPick("%02d:%02d".format(java.util.Locale.ROOT, it / 60, it % 60)) },
        )
    }
}

/** The child's birthday: a box like a text field that opens a calendar. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BirthdayBox(value: LocalDate?, palette: LanternPalette, onPick: (LocalDate) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth().clip(LanternButtonShape).background(palette.bg).border(1.dp, palette.border, LanternButtonShape)
            .clickable(role = Role.Button) { picking = true }.padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text("Birthday", color = palette.muted, fontSize = 12.sp)
        Text(
            value?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG)) ?: "Not set",
            color = if (value == null) palette.muted else palette.ink, fontSize = 16.sp,
        )
    }
    if (picking) {
        // The server takes no date in the future or more than 25 years back.
        val today = LocalDate.now()
        val earliest = today.minusYears(25)
        val state = rememberDatePickerState(
            initialSelectedDateMillis = value?.let { pickerMillis(it) },
            yearRange = minOf(earliest.year, value?.year ?: earliest.year)..maxOf(today.year, value?.year ?: today.year),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis in pickerMillis(earliest)..pickerMillis(today)
                override fun isSelectableYear(year: Int) = year in earliest.year..today.year
            },
        )
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton(
                    enabled = state.selectedDateMillis != null,
                    onClick = { picking = false; state.selectedDateMillis?.let { onPick(pickedDate(it)) } },
                ) { Text("Set") }
            },
            dismissButton = { TextButton(onClick = { picking = false }) { Text("Cancel") } },
        ) {
            DatePicker(state = state, modifier = Modifier.verticalScroll(rememberScrollState()))
        }
    }
}

/** A child's curated shelf: books in order with arrow buttons, and a search over the library to add more. */
@Composable
private fun ShelfEditor(slugs: List<String>, cards: List<LanternCard>, palette: LanternPalette, onChange: (List<String>) -> Unit) {
    var query by remember { mutableStateOf("") }
    val bySlug = remember(cards) { cards.associateBy { it.slug } }
    val matches = remember(cards, slugs, query) {
        val q = query.trim().lowercase()
        cards
            .filter { it.slug !in slugs && it.tracks.isNotEmpty() }
            .filter { q.isEmpty() || "${it.title} ${it.author}".lowercase().contains(q) }
            .sortedBy { it.title.lowercase() }
            .take(30)
    }

    if (slugs.isEmpty()) {
        Hint("Nothing on the shelf yet. With the shelf on, they see no books until you add some.", palette)
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            slugs.forEachIndexed { i, slug ->
                val card = bySlug[slug]
                val title = card?.title ?: slug
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(palette.alt).padding(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Cover(card?.displayCoverUrl(), palette)
                    Text(title, color = palette.ink, fontSize = 14.sp, maxLines = 2, modifier = Modifier.weight(1f))
                    IconButton(enabled = i > 0, onClick = { onChange(moveItem(slugs, i, i - 1)) }) {
                        Icon(Icons.Default.ArrowUpward, contentDescription = "Move $title up")
                    }
                    IconButton(enabled = i < slugs.size - 1, onClick = { onChange(moveItem(slugs, i, i + 1)) }) {
                        Icon(Icons.Default.ArrowDownward, contentDescription = "Move $title down")
                    }
                    IconButton(onClick = { onChange(removeFromList(slugs, slug)) }) {
                        Icon(Icons.Default.Close, contentDescription = "Remove $title")
                    }
                }
            }
        }
    }
    LanternSearchField(query, { query = it }, "Find a book to add", container = palette.bg)
    if (matches.isEmpty()) {
        Hint(if (query.isNotBlank()) "No books match." else "Every book is already on the shelf.", palette)
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            matches.forEach { c ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Cover(c.displayCoverUrl(), palette)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(c.title, color = palette.ink, fontSize = 14.sp, maxLines = 2)
                        if (c.author.isNotBlank()) Text(c.author, color = palette.muted, fontSize = 12.sp, maxLines = 1)
                    }
                    LanternTonalButton(onClick = { onChange(addToList(slugs, c.slug)) }) { Text("Add") }
                }
            }
        }
    }
}

@Composable
private fun Cover(url: String?, palette: LanternPalette) {
    CoverImage(
        model = url,
        title = "",
        palette = palette,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.size(40.dp).clip(RoundedCornerShape(6.dp)).background(palette.surface),
    )
}
