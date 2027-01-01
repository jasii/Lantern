package app.lantern.player

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.autofill.AutofillType
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PhoneSettings(
    api: LanternApi,
    playingCard: LanternCard?,
    controller: androidx.media3.session.MediaController?,
    palette: LanternPalette,
    themeSetting: ThemeSetting,
    onSetTheme: (ThemeSetting) -> Unit,
    scheduleDarkFrom: Int,
    scheduleLightFrom: Int,
    onSetSchedule: (darkFrom: Int, lightFrom: Int) -> Unit,
    locked: Boolean,
    /** A child's session: only the theme and Switch profile. */
    kid: Boolean,
    /** Compose state from the caller: this device has a home-device token. */
    homeDevice: Boolean,
    /** The adult belongs to a household (so Switch profile can make this phone a home device). */
    hasHousehold: Boolean = true,
    recapStatus: RecapStatus?,
    onRecapEnabled: (Boolean) -> Unit,
    onShowRecap: () -> Unit,
    /** Turns the phone into the black screen-free player. */
    onScreenFree: () -> Unit = {},
    onRefresh: suspend () -> String,
    onSignOut: () -> Unit,
    /** Back to "Who's listening?": ends this session and keeps the device token. */
    onSwitchProfile: () -> Unit,
    me: MeInfo?,
    /** The adult's library, for the books a card can be linked to. */
    cards: List<LanternCard> = emptyList(),
    /** Moves the account to another household; returns an error message, or null when it worked. */
    onSwitchHousehold: suspend (HouseholdInfo) -> String?,
    /** The adult saved their own player layout; the caller reloads the saved user. */
    onPlayerLayoutSaved: () -> Unit = {},
    /** The server stopped accepting the sign-in (a call answered 401). */
    onSessionExpired: () -> Unit = {},
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var refreshStatus by remember { mutableStateOf("") }
    val update = rememberUpdateCheck()
    var showDownloads by rememberSaveable { mutableStateOf(false) }
    var showLinkedCards by rememberSaveable { mutableStateOf(false) }
    var showPlayerLayout by rememberSaveable { mutableStateOf(false) }
    var showLicenses by rememberSaveable { mutableStateOf(false) }
    // Kept above the pages Settings opens, so coming back lands at the same place.
    val listState = rememberLazyListState()
    if (showDownloads) {
        DownloadsPage(palette = palette, adult = !locked && !kid, onBack = { showDownloads = false })
        return
    }

    if (showPlayerLayout && !locked && !kid) {
        PlayerLayoutPage(api, palette, onSaved = onPlayerLayoutSaved, onBack = { showPlayerLayout = false })
        return
    }

    if (showLicenses && !locked && !kid) {
        LicensesPage(palette, onBack = { showLicenses = false })
        return
    }

    val offline = remember { Offline.get(context) }
    val layout = settingsLayout(
        locked = locked,
        kid = kid,
        homeDevice = homeDevice,
        hasHousehold = hasHousehold,
        playingStories = playingCard != null && playingCard.isStories(),
        manyHouseholds = (me?.households?.size ?: 0) > 1,
        childDownloads = childMayKeepBooks(offline.manifest?.mode),
    )

    if (showLinkedCards && layout.nfcLinks) {
        NfcLinksPage(api, cards, palette, onBack = { showLinkedCards = false }, onSessionExpired = onSessionExpired)
        return
    }

    // A server too old for linked cards has no row for them.
    val links = rememberNfcLinksCount(api, layout.nfcLinks)
    val full = !locked && !kid

    val appearance = buildList<@Composable ColumnScope.() -> Unit> {
        if (layout.theme) add { ThemeRow(themeSetting, onSetTheme, scheduleDarkFrom, scheduleLightFrom, onSetSchedule, palette) }
        if (layout.theme) add {
            SettingRow("Dark style", palette, detail = "Used whenever the app is dark") {
                LanternSegments(DARK_STYLES.map { it to it.label }, themeSetting.darkStyle) { onSetTheme(themeSetting.copy(darkStyle = it)) }
            }
        }
    }
    val listening = buildList<@Composable ColumnScope.() -> Unit> {
        if (full) add {
            SettingRow(
                "Player layout", palette, detail = "Which controls your player shows",
                value = playerLayoutName(api.savedUser?.playerLayout ?: STANDARD_PLAYER_LAYOUT), chevron = true, onClick = { showPlayerLayout = true },
            )
        }
        if (layout.speed && playingCard != null) add {
            var speed by remember(playingCard.slug) { mutableStateOf(api.speedFor(playingCard)) }
            SettingRow("Playback speed", palette, detail = playingCard.title) {
                SpeedControl(speed, palette, { v ->
                    speed = v
                    api.setSpeed(playingCard.slug, v)
                    controller?.setPlaybackSpeed(v)
                })
            }
        }
        if (layout.autoplay) add {
            var autoplay by remember { mutableStateOf(api.autoplay) }
            SettingRow(
                "Autoplay", palette,
                detail = if (autoplay) "Books start playing when you open them" else "Books wait for you to press Play",
                checked = autoplay, onCheckedChange = { autoplay = it; api.autoplay = it },
            )
        }
        if (layout.evenVolume) add {
            var on by remember { mutableStateOf(api.evenVolume) }
            SettingRow("Even volume", palette, detail = "Quiet books are turned up and loud ones down", checked = on, onCheckedChange = { on = it; api.evenVolume = it })
        }
        if (layout.recap && recapStatus?.available != false) add {
            val on = recapStatus?.enabled ?: true
            SettingRow("Lantern Recap", palette, detail = if (on) "Your year in stories, every December" else "Off", checked = on, onCheckedChange = onRecapEnabled)
            if (recapStatus?.canRestore == true) {
                LanternTonalButton(onClick = onShowRecap, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) { Text("Show Recap") }
            }
        }
    }
    val screenFree = buildList<@Composable ColumnScope.() -> Unit> {
        if (layout.screenFree) add {
            SettingRow(
                "Start screen-free mode", palette,
                detail = "A black screen with a small picture and a few simple buttons. Tap a card to listen. Hold the picture to leave.",
                chevron = true, onClick = onScreenFree,
            )
        }
        if (layout.screenFreeGreen) add {
            var on by remember { mutableStateOf(api.screenFreeGreen) }
            SettingRow(
                "Green books button", palette,
                detail = if (on) "Screen-free mode shows a green button for choosing another book" else "Off: in screen-free mode, only a tapped card changes the book",
                checked = on, onCheckedChange = { on = it; api.screenFreeGreen = it },
            )
        }
    }
    val books = buildList<@Composable ColumnScope.() -> Unit> {
        if (layout.downloads) add {
            val size by produceState("", context) {
                value = withContext(Dispatchers.IO) {
                    runCatching { formatBytes(MediaCaches.downloadUsedBytes(context) + MediaCaches.streamUsedBytes(context)) }.getOrDefault("")
                }
            }
            SettingRow(
                "Saved for offline", palette, detail = if (kid) "Books saved on this phone" else "Saved books and the streaming cache",
                value = if (kid) "" else size, chevron = true, onClick = { showDownloads = true },
            )
        }
        if (links.show) add {
            SettingRow(NFC_LINKS_TITLE, palette, detail = NFC_LINKS_DETAIL, value = links.count?.toString().orEmpty(), chevron = true, onClick = { showLinkedCards = true })
        }
        if (layout.refresh) add {
            SettingRow("Refresh library", palette, detail = refreshStatus, onClick = {
                refreshStatus = "Refreshing..."
                scope.launch { refreshStatus = onRefresh() }
            })
        }
    }
    val device = buildList<@Composable ColumnScope.() -> Unit> {
        if (layout.autoOpen) add {
            var autoOn by remember { mutableStateOf(api.autoProfile != null && api.autoProfile == api.savedUser?.id) }
            SettingRow(
                "Open this profile automatically", palette,
                detail = if (autoOn) "This device opens ${api.savedUser?.username.orEmpty()} when the app starts (the PIN is still asked)" else "Off",
                checked = autoOn, onCheckedChange = { autoOn = it; api.autoProfile = if (it) api.savedUser?.id else null },
            )
        }
        if (layout.car) add {
            var open by rememberSaveable { mutableStateOf(false) }
            SettingRow("Use Lantern in the car", palette, detail = if (open) CAR_HELP_TEXT else "How to allow it in Android Auto", expanded = open, onClick = { open = !open })
        }
        // Hidden under the parent lock: a pinned screen blocks installing.
        if (layout.updates) add {
            SettingRow("Check for updates", palette, detail = update.status, onClick = update.run) {
                update.percent?.let { UpdateProgress(it, palette) }
            }
        }
    }
    val account = buildList<@Composable ColumnScope.() -> Unit> {
        if (full) add { ProfilePhotoRow(api, palette, scope, onSaved = onPlayerLayoutSaved) }
        if (layout.household) add {
            var message by remember { mutableStateOf("") }
            SettingRow("Family", palette, detail = message.ifEmpty { "Switch to another family" }) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    me?.households?.forEach { h ->
                        LanternChip(householdLine(h), selected = h.id == me.activeHouseholdId) {
                            if (h.id != me.activeHouseholdId) scope.launch { message = onSwitchHousehold(h) ?: "" }
                        }
                    }
                }
            }
        }
        if (full) add { ChangePasswordRow(api, palette, onSessionExpired) }
        if (layout.switchProfile) add {
            SettingRow("Switch profile", palette, detail = "Back to Who's listening?", chevron = true, onClick = onSwitchProfile)
        }
        if (layout.signOut) add {
            SettingRow("Sign out", palette, detail = "${api.savedUser?.username.orEmpty()} on ${api.serverUrl.substringAfter("://")}", onClick = onSignOut)
        }
    }
    val about = buildList<@Composable ColumnScope.() -> Unit> {
        if (layout.version) add { SettingRow("Version", palette, value = Updater.installedVersion(context)) }
        if (layout.licenses) add {
            SettingRow("Open source licenses", palette, detail = "The projects Lantern is built with", chevron = true, onClick = { showLicenses = true })
        }
    }

    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        item(key = "appearance") { SettingsSection("Appearance", palette, appearance) }
        item(key = "listening") { SettingsSection("Listening", palette, listening) }
        item(key = "screen_free") { SettingsSection("Screen-free mode", palette, screenFree) }
        item(key = "books") { SettingsSection("Books and cards", palette, books) }
        item(key = "device") { SettingsSection("This device", palette, device) }
        item(key = "account") { SettingsSection("Account", palette, account) }
        if (layout.tip) item(key = "support") { SupportSection(palette) }
        item(key = "about") { SettingsSection("About Lantern", palette, about) }
    }
}

/** Light, dark, the phone's own choice, or by the clock; the two times show only for the clock. */
@Composable
private fun ThemeRow(
    setting: ThemeSetting,
    onSet: (ThemeSetting) -> Unit,
    darkFrom: Int,
    lightFrom: Int,
    onSetSchedule: (darkFrom: Int, lightFrom: Int) -> Unit,
    palette: LanternPalette,
) {
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val is24 = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    SettingRow("Theme", palette) {
        LanternSegments(ThemeChoice.entries.map { it to it.label }, setting.choice) { onSet(setting.copy(choice = it)) }
        if (setting.choice == ThemeChoice.SCHEDULE) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                LanternTonalButton(onClick = { editing = "dark" }, modifier = Modifier.weight(1f)) { Text("Dark from ${formatClockMinutes(darkFrom, is24)}") }
                LanternTonalButton(onClick = { editing = "light" }, modifier = Modifier.weight(1f)) { Text("Light from ${formatClockMinutes(lightFrom, is24)}") }
            }
        }
    }
    editing?.let { which ->
        ScheduleTimeDialog(
            title = if (which == "dark") "Dark from" else "Light from",
            initialMinutes = if (which == "dark") darkFrom else lightFrom,
            is24Hour = is24,
            onDismiss = { editing = null },
            onConfirm = { minutes ->
                editing = null
                if (which == "dark") onSetSchedule(minutes, lightFrom) else onSetSchedule(darkFrom, minutes)
            },
        )
    }
}

/** [scope] is the page's own, so an upload carries on when this row scrolls out of view. */
@Composable
private fun ProfilePhotoRow(api: LanternApi, palette: LanternPalette, scope: kotlinx.coroutines.CoroutineScope, onSaved: () -> Unit) {
    val owner = api.savedUser?.id
    var photoUrl by remember(owner) { mutableStateOf(api.savedUser?.avatarUrl) }
    var busy by remember(owner) { mutableStateOf(false) }
    var status by remember(owner) { mutableStateOf("") }
    // The picked picture waiting in the crop screen (kept over a rotation).
    var cropUri by rememberSaveable(owner) { mutableStateOf<String?>(null) }
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        status = ""
        cropUri = uri.toString()
    }
    cropUri?.let { picked ->
        AvatarCropDialog(
            uriString = picked,
            palette = palette,
            onCancel = { cropUri = null },
            onDone = { jpeg ->
                cropUri = null
                busy = true
                scope.launch {
                    api.uploadAvatarPhoto(PhotoTarget.Me, jpeg).fold(
                        { photoUrl = it; status = "Saved"; onSaved() },
                        { status = friendlyError(it, "Couldn't save the photo") },
                    )
                    busy = false
                }
            },
        )
    }
    val me = api.savedUser
    SettingRow(
        "Profile photo", palette,
        detail = status.ifEmpty { "Shown beside your name. Without one, your emoji or first letter shows." },
        leading = { AvatarView(me?.username ?: "", me?.avatar, me?.color, photoUrl, 48.dp) },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(start = 60.dp)) {
            LanternTonalButton(
                enabled = !busy,
                onClick = {
                    picker.launch(
                        androidx.activity.result.PickVisualMediaRequest(
                            androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly,
                        ),
                    )
                },
            ) { Text(if (busy) "Working…" else "Upload photo") }
            if (photoUrl != null) {
                TextButton(
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        busy = true
                        status = ""
                        scope.launch {
                            api.deleteAvatarPhoto(PhotoTarget.Me).fold(
                                { photoUrl = null; status = "Removed"; onSaved() },
                                { status = friendlyError(it, "Couldn't remove the photo") },
                            )
                            busy = false
                        }
                    },
                ) { Text("Remove") }
            }
        }
    }
}

/**
 * An adult changes their own password. The server signs the other devices out and hands this one a fresh sign-in,
 * which the api stores before the success text shows. Nothing typed here is kept over a rotation.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ChangePasswordRow(api: LanternApi, palette: LanternPalette, onSessionExpired: () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var done by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun submit() {
        val bad = passwordChangeProblem(current, next, repeat, api.savedUser?.username.orEmpty())
        if (bad != null) { error = bad; done = ""; return }
        busy = true
        error = ""
        done = ""
        scope.launch {
            api.changePassword(current, next).fold(
                onSuccess = { current = ""; next = ""; repeat = ""; done = PASSWORD_CHANGED_TEXT },
                onFailure = { error = failText(it, "Couldn't change the password", onSessionExpired) },
            )
            busy = false
        }
    }
    SettingRow(
        "Change password", palette,
        detail = if (open) "" else done.ifEmpty { "Your other devices will be signed out" },
        // The whole row opens the form; once open only the Cancel button closes it, so taps near the fields do nothing.
        onClick = if (open) null else ({ open = true }),
    ) {
        if (open) Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            LanternField(
                value = current, onValueChange = { current = it; error = "" }, singleLine = true, enabled = !busy,
                label = { Text("Current password") }, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth().autofillAs(AutofillType.Password) { current = it },
            )
            LanternField(
                value = next, onValueChange = { next = it; error = "" }, singleLine = true, enabled = !busy,
                label = { Text("New password") }, supportingText = { Text(PASSWORD_HINT) }, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth().autofillAs(AutofillType.NewPassword) { next = it },
            )
            LanternField(
                value = repeat, onValueChange = { repeat = it; error = "" }, singleLine = true, enabled = !busy,
                label = { Text("Repeat new password") }, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (!busy) submit() }),
                modifier = Modifier.fillMaxWidth().autofillAs(AutofillType.NewPassword) { repeat = it },
            )
            if (error.isNotEmpty()) Text(error, color = palette.dangerInk, fontSize = 13.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (done.isNotEmpty()) Text(done, color = palette.okInk, fontSize = 13.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                LanternButton(enabled = !busy, onClick = ::submit, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (busy) "Saving..." else "Change password") }
                TextButton(enabled = !busy, onClick = { open = false; error = ""; current = ""; next = ""; repeat = "" }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
            }
        }
    }
}

@Composable
internal fun SettingCard(
    title: String,
    detail: String,
    palette: LanternPalette,
    onClick: (() -> Unit)? = null,
    /** Accessibility role of a tappable row; null leaves it to the control inside. */
    role: Role? = null,
    /** Short value shown at the right edge, before the chevron. */
    trailing: String = "",
    /** Marks a row that opens another screen. */
    chevron: Boolean = false,
    content: @Composable () -> Unit = {},
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = palette.surface),
        border = BorderStroke(1.dp, palette.alt),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(role = role, onClick = onClick) else Modifier),
    ) {
        Row(
            modifier = Modifier.padding(16.dp).heightIn(min = if (onClick != null) 48.dp else 0.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                if (detail.isNotEmpty()) Text(detail, color = palette.muted, fontSize = 13.sp)
                content()
            }
            if (trailing.isNotEmpty()) Text(trailing, color = palette.muted, fontSize = 13.sp)
            if (chevron) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = palette.muted, modifier = Modifier.size(24.dp))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScheduleTimeDialog(title: String, initialMinutes: Int, is24Hour: Boolean, onDismiss: () -> Unit, onConfirm: (Int) -> Unit) {
    val state = rememberTimePickerState(initialHour = initialMinutes / 60, initialMinute = initialMinutes % 60, is24Hour = is24Hour)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { TimePicker(state = state) },
        confirmButton = { TextButton(onClick = { onConfirm(state.hour * 60 + state.minute) }) { Text("Set") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * "Use your cards while Lantern is closed": what to change in Android's own settings so a tapped original card opens
 * Lantern, and whether that is set up now. Looked at again each time the app comes back from those settings.
 */
@Composable
internal fun CardOpeningSetting(palette: LanternPalette) {
    val context = LocalContext.current
    var selected by remember { mutableStateOf(OriginalApp.lanternHandlesCards(context)) }
    var otherLabel by remember { mutableStateOf(OriginalApp.label(context)) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                selected = OriginalApp.lanternHandlesCards(context)
                otherLabel = OriginalApp.label(context)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val ui = cardOpeningUi(selected, otherLabel, android.os.Build.VERSION.SDK_INT)
    SettingCard(ui.title, "", palette) {
        ui.lines.forEach { Text(it, color = palette.muted, fontSize = 13.sp) }
        ui.buttons.forEach { b ->
            TextButton(
                onClick = {
                    OriginalApp.openLinkSettings(context, if (b.target == CardOpeningTarget.ORIGINAL) ORIGINAL_APP_PACKAGE else context.packageName)
                },
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(b.text) }
        }
    }
}
