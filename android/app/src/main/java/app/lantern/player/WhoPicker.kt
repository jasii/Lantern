package app.lantern.player

import androidx.compose.foundation.selection.toggleable
import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Who's listening?" for a home device (web WhoPicker.tsx): the household's profiles, adults first.
 * A profile with a PIN opens the PIN pad; one without signs in on a tap. Every tile takes D-pad focus,
 * and TV gets bigger ones. With an auto profile saved, it goes straight to that profile's PIN pad.
 *
 * With the server out of reach, the profiles kept from the last time are shown instead. A child without a PIN who has
 * saved books on this device can be opened ([LanternApi.enterOffline]); everybody else needs the server and says so
 * when tapped. The server is tried again every [PICKER_RETRY_SEC] seconds, and the real list takes over when it answers.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WhoPicker(
    api: LanternApi,
    palette: LanternPalette,
    tv: Boolean,
    /** True after "Switch profile": don't open the saved profile until the next launch. */
    autoSuppressed: Boolean,
    onPicked: (LanternUser) -> Unit,
    /** An adult can still sign in with a password; also where a revoked device ends up. */
    onUsePassword: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var profiles by remember { mutableStateOf<List<Profile>?>(null) }
    // The kept profiles and which of them open with no connection; set only while the server is out of reach.
    var kept by remember { mutableStateOf<KeptProfiles?>(null) }
    // The last try for the list failed (with or without kept profiles to show).
    var loadFailed by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var entering by remember { mutableStateOf(false) }
    // Counts connection failures met while entering a profile: the list on screen is out of date, so ask again.
    var lostConnection by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf("") }
    var pinFor by remember { mutableStateOf<Profile?>(null) }
    var autoChecked by remember { mutableStateOf(false) }
    val first = remember { FocusRequester() }

    /** Returns an error message, or null once the switch worked. */
    suspend fun enter(profile: Profile, pin: String?): String? {
        var message: String? = null
        api.switchProfile(profile.id, pin)
            .onSuccess {
                if (pin != null) {
                    if (autoChecked) api.autoProfile = profile.id
                    else if (api.autoProfile == profile.id) api.autoProfile = null
                }
                onPicked(it)
            }
            .onFailure {
                // Revoked while the picker was open: carry on with a normal sign-in.
                if (api.familyToken == null) onUsePassword()
                else if (it is java.io.IOException) lostConnection++
                message = friendlyError(it, "Couldn't do that. Try again.")
            }
        return message
    }

    fun pick(profile: Profile) {
        error = ""
        if (profile.hasPin) {
            autoChecked = api.autoProfile == profile.id
            pinFor = profile
        } else {
            scope.launch { enter(profile, null)?.let { error = it } }
        }
    }

    /** Asks the server for the list. [initial] is the first try at launch, the only one that may open the auto profile. */
    suspend fun loadProfiles(initial: Boolean) {
        loading = true
        api.fetchProfiles()
            .onSuccess { list ->
                profiles = list
                kept = null
                // What was said while offline no longer applies.
                if (loadFailed) error = ""
                loadFailed = false
                if (autoProfileGone(api.autoProfile, list)) api.autoProfile = null
                if (initial) autoProfileFor(api.autoProfile, list, autoSuppressed)?.let { pick(it) }
            }
            .onFailure { e ->
                // A revoked device has already forgotten its token: go to the sign-in.
                if (api.familyToken == null) { onUsePassword(); loading = false; return }
                loadFailed = true
                val cache = api.familyCache().profiles
                if (showsCachedProfiles(e, cache)) {
                    val eligible = withContext(Dispatchers.IO) { api.offlineEligibleIds() }
                    kept = KeptProfiles(cache, eligible)
                    // The connection went while the real list was showing: the line above says it now.
                    if (profiles != null) error = ""
                    profiles = null
                } else {
                    error = "Couldn't reach the server. Try again."
                }
            }
        loading = false
    }

    fun pickKept(profile: Profile) {
        val list = kept ?: return
        offlineTapMessage(profile, profile.id in list.eligible)?.let { error = it; return }
        if (entering) return
        entering = true
        error = ""
        scope.launch {
            val user = withContext(Dispatchers.IO) { api.enterOffline(profile.id) }
            if (user == null) {
                // What was saved changed since the list was made.
                error = offlineTapMessage(profile, false).orEmpty()
                kept = list.copy(eligible = list.eligible - profile.id)
            } else {
                ConnectionState.markOffline()
                onPicked(user)
            }
            entering = false
        }
    }

    LaunchedEffect(Unit) { loadProfiles(initial = true) }
    LaunchedEffect(lostConnection) { if (lostConnection > 0 && !loading) loadProfiles(initial = false) }
    // While the server is out of reach, ask again now and then without a word; the real list takes over when it answers.
    LaunchedEffect(loadFailed) {
        while (loadFailed) {
            delay(PICKER_RETRY_SEC * 1000)
            if (!loading && !entering) loadProfiles(initial = false)
        }
    }
    val shown = profiles ?: kept?.profiles
    val keyFocus = showsKeyFocus(tv)
    LaunchedEffect(shown, pinFor) {
        if (keyFocus && pinFor == null && shown?.isNotEmpty() == true) runCatching { first.requestFocus() }
    }

    pinFor?.let { who ->
        PinPad(
            profile = who,
            palette = palette,
            tv = tv,
            autoChecked = autoChecked,
            onAutoChange = { autoChecked = it },
            onSubmit = { pin -> enter(who, pin) },
            onBack = { pinFor = null },
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            "Who's listening?",
            color = palette.ink,
            fontFamily = HeadingFont,
            fontWeight = FontWeight.ExtraBold,
            fontSize = if (tv) 44.sp else 32.sp,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        kept?.let { list ->
            Text(offlinePickerLine(list.eligible.isNotEmpty()), color = palette.ink, fontSize = if (tv) 18.sp else 14.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(12.dp))
        }
        if (error.isNotEmpty()) {
            Text(error, color = palette.ink, fontSize = if (tv) 18.sp else 14.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(12.dp))
        }
        if (profiles?.isEmpty() == true) {
            Text(
                "Nobody here yet. An adult can sign in with a password to add people.",
                color = palette.muted,
                fontSize = if (tv) 18.sp else 14.sp,
                textAlign = TextAlign.Center,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(if (tv) 28.dp else 18.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(if (tv) 28.dp else 18.dp),
        ) {
            shown?.forEachIndexed { i, profile ->
                val live = profiles != null
                // A dimmed tile still takes focus and a tap: it says why it cannot open.
                val state = if (live) null else offlineTileState(profile.id in kept?.eligible.orEmpty())
                ProfileTile(
                    profile, palette, tv, if (i == 0) Modifier.focusRequester(first) else Modifier,
                    dimmedState = state,
                ) { if (live) pick(profile) else pickKept(profile) }
            }
        }
        Spacer(Modifier.height(28.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (loadFailed) QuietButton("Try again", palette, tv, Icons.Default.Refresh) {
                if (!loading) scope.launch { loadProfiles(initial = false) }
            }
            QuietButton("Use a password", palette, tv, Icons.Default.Key, onUsePassword)
        }
    }
}

/** The profiles kept from the last good list, and the ids of those that open with no connection. */
private data class KeptProfiles(val profiles: List<Profile>, val eligible: Set<String>)

private const val PIN_DELETE = "Delete"

/** True when the focus ring helps: on TV, or while a keyboard or D-pad is in use. A finger never needs it. */
@Composable
private fun showsKeyFocus(tv: Boolean): Boolean = tv || LocalInputModeManager.current.inputMode == InputMode.Keyboard

/** Big digit grid for a child's finger; on TV a D-pad grid with the first key focused. */
@Composable
internal fun PinPad(
    profile: Profile,
    palette: LanternPalette,
    tv: Boolean,
    autoChecked: Boolean,
    onAutoChange: (Boolean) -> Unit,
    title: String = "Enter your PIN",
    /** False for a parent's PIN on a child's screen: there is no profile to open automatically. */
    showAuto: Boolean = true,
    /** Returns an error message, or null once the PIN worked. */
    onSubmit: suspend (String) -> String?,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val firstKey = remember { FocusRequester() }
    // By touch the page itself takes the focus: a keyboard's digits still arrive, but no key looks picked.
    val page = remember { FocusRequester() }
    val keyFocus = showsKeyFocus(tv)
    val view = LocalView.current
    fun buzz(effect: Int) { if (!tv) view.performHapticFeedback(effect) }
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { runCatching { (if (keyFocus) firstKey else page).requestFocus() } }

    fun submit() {
        if (busy || pin.length < PIN_MIN_DIGITS) return
        busy = true
        error = ""
        scope.launch {
            val message = onSubmit(pin) ?: return@launch
            buzz(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS)
            error = message
            pin = ""
            busy = false
        }
    }

    val keySize = if (tv) 76.dp else 84.dp
    val gap = if (tv) 10.dp else 12.dp
    val keyHandler = Modifier.onKeyEvent { e ->
        // Remote or keyboard digits and Backspace work too.
        if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
        val code = e.key.nativeKeyCode
        when {
            code in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 -> {
                pin = pinAfterKey(pin, '0' + (code - android.view.KeyEvent.KEYCODE_0)); true
            }
            code == android.view.KeyEvent.KEYCODE_DEL -> { pin = pin.dropLast(1); true }
            else -> false
        }
    }
    val heading: @Composable ColumnScope.() -> Unit = {
        AvatarView(profile, if (tv) 72.dp else 80.dp)
        Spacer(Modifier.height(8.dp))
        Text(title, color = palette.ink, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold, fontSize = if (tv) 28.sp else 26.sp)
        Text(profile.username, color = palette.muted, fontSize = 16.sp)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            repeat(maxOf(PIN_MIN_DIGITS, pin.length)) { i ->
                Box(
                    Modifier.size(14.dp).clip(CircleShape)
                        .background(if (i < pin.length) palette.accent else Color.Transparent)
                        .border(2.dp, palette.accent, CircleShape),
                )
            }
        }
        Text(
            error,
            color = palette.dangerInk,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.heightIn(min = 24.dp).padding(vertical = 4.dp),
        )
    }
    val grid: @Composable ColumnScope.() -> Unit = {
        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", PIN_DELETE, "0", "OK")
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            keys.chunked(3).forEachIndexed { r, row ->
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    row.forEachIndexed { c, label ->
                        val enabled = label != "OK" || (!busy && pin.length >= PIN_MIN_DIGITS)
                        PinKey(
                            label = label,
                            palette = palette,
                            size = keySize,
                            enabled = enabled,
                            modifier = if (r == 0 && c == 0) Modifier.focusRequester(firstKey) else Modifier,
                        ) {
                            buzz(HapticFeedbackConstants.VIRTUAL_KEY)
                            when (label) {
                                PIN_DELETE -> pin = pin.dropLast(1)
                                "OK" -> submit()
                                else -> pin = pinAfterKey(pin, label[0])
                            }
                        }
                    }
                }
            }
        }
    }
    val extras: @Composable ColumnScope.() -> Unit = {
        var autoFocused by remember { mutableStateOf(false) }
        val autoShape = RoundedCornerShape(12.dp)
        if (showAuto) Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clip(autoShape)
                .border(if (autoFocused) 3.dp else 0.dp, if (autoFocused) palette.accent else Color.Transparent, autoShape)
                .onFocusChanged { autoFocused = it.isFocused }
                .focusable()
                .toggleable(value = autoChecked, role = Role.Checkbox, onValueChange = onAutoChange)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Checkbox(
                checked = autoChecked,
                onCheckedChange = null,
                colors = CheckboxDefaults.colors(checkedColor = palette.accentFill, uncheckedColor = palette.muted, checkmarkColor = palette.onAccent),
            )
            Spacer(Modifier.width(8.dp))
            Text("Open this profile automatically", color = palette.ink, fontSize = if (tv) 18.sp else 15.sp)
        }
        if (showAuto) Spacer(Modifier.height(8.dp))
        QuietButton("Back", palette, tv, Icons.AutoMirrored.Filled.ArrowBack, onBack)
    }

    if (tv) {
        // The pad sits beside the name so the whole screen fits a 1080p TV without scrolling.
        Row(
            modifier = Modifier.fillMaxSize().background(palette.bg).systemBarsPadding().padding(24.dp).then(keyHandler),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.width(380.dp), horizontalAlignment = Alignment.CenterHorizontally) { heading(); Spacer(Modifier.height(12.dp)); extras() }
            Spacer(Modifier.width(48.dp))
            Column { grid() }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.bg)
                .systemBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp)
                .then(keyHandler)
                .focusRequester(page)
                .focusable(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            heading()
            grid()
            Spacer(Modifier.height(16.dp))
            extras()
        }
    }
}

@Composable
private fun PinKey(
    label: String,
    palette: LanternPalette,
    size: androidx.compose.ui.unit.Dp,
    enabled: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(18.dp)
    val go = label == "OK"
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(if (go && enabled) palette.accentFill else palette.surface)
            .border(if (focused) 4.dp else 1.dp, if (focused) palette.accent else palette.border, shape)
            .onFocusChanged { focused = it.isFocused }
            .focusable(enabled)
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        if (label == PIN_DELETE) {
            Icon(Icons.AutoMirrored.Outlined.Backspace, contentDescription = "Delete", tint = palette.ink, modifier = Modifier.size(28.dp))
        } else Text(
            label,
            color = if (go && enabled) palette.onAccent else if (enabled) palette.ink else palette.muted,
            fontFamily = HeadingFont,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 28.sp,
        )
    }
}

@Composable
private fun ProfileTile(
    profile: Profile,
    palette: LanternPalette,
    tv: Boolean,
    modifier: Modifier,
    /** Set when the tile cannot open right now (no connection): it is dimmed and a screen reader says this. */
    dimmedState: String? = null,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val circle = if (tv) 160.dp else 104.dp
    val shape = RoundedCornerShape(24.dp)
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .width(if (tv) 200.dp else 128.dp)
            .clip(shape)
            .border(if (focused) 4.dp else 0.dp, if (focused) palette.accent else Color.Transparent, shape)
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .then(if (dimmedState != null) Modifier.semantics { stateDescription = dimmedState } else Modifier)
            .clickable(onClick = onClick)
            .padding(10.dp),
    ) {
        // Only the picture fades: the name stays at full strength in every theme.
        AvatarView(profile, circle, if (dimmedState != null) Modifier.alpha(0.45f) else Modifier)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
                profile.username,
                color = palette.ink,
                fontSize = if (tv) 24.sp else 17.sp,
                fontFamily = HeadingFont,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (profile.hasPin) {
                Icon(Icons.Default.Lock, "Locked with a PIN", Modifier.size(if (tv) 22.dp else 16.dp), tint = palette.muted)
            }
        }
        if (profile.role != "kid") Text(roleLabel(profile.role), color = palette.muted, fontSize = if (tv) 16.sp else 12.sp)
    }
}

/** A quiet way out of a page: the app's warm pill with accent text, like Switch in the account menu. */
@Composable
internal fun QuietButton(label: String, palette: LanternPalette, tv: Boolean, icon: ImageVector? = null, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .background(palette.alt)
            .border(if (focused) 3.dp else 0.dp, if (focused) palette.accent else Color.Transparent, CircleShape)
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 8.dp),
    ) {
        if (icon != null) Icon(icon, contentDescription = null, tint = palette.accentInk, modifier = Modifier.size(if (tv) 24.dp else 20.dp))
        Text(label, color = palette.accentInk, fontFamily = HeadingFont, fontSize = if (tv) 20.sp else 17.sp, fontWeight = FontWeight.Bold)
    }
}

/** The household chooser after a password sign-in (web login). Each row: name and your role in it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HouseholdChooser(
    palette: LanternPalette,
    tv: Boolean,
    households: List<HouseholdInfo>,
    error: String,
    onPick: (HouseholdInfo) -> Unit,
    onCancel: () -> Unit,
) {
    val first = remember { FocusRequester() }
    val keyFocus = showsKeyFocus(tv)
    LaunchedEffect(Unit) { if (keyFocus) runCatching { first.requestFocus() } }
    BackHandler(onBack = onCancel)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            "Which family?",
            color = palette.ink,
            fontFamily = HeadingFont,
            fontWeight = FontWeight.ExtraBold,
            fontSize = if (tv) 40.sp else 30.sp,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        if (error.isNotEmpty()) {
            Text(error, color = palette.dangerInk, fontSize = if (tv) 18.sp else 14.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(12.dp))
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.widthIn(max = if (tv) 520.dp else 420.dp).fillMaxWidth()) {
            households.forEachIndexed { i, h ->
                var focused by remember { mutableStateOf(false) }
                val shape = RoundedCornerShape(16.dp)
                Column(
                    modifier = (if (i == 0) Modifier.focusRequester(first) else Modifier)
                        .fillMaxWidth()
                        .clip(shape)
                        .background(palette.surface)
                        .border(if (focused) 4.dp else 1.dp, if (focused) palette.accent else palette.border, shape)
                        .onFocusChanged { focused = it.isFocused }
                        .focusable()
                        .clickable { onPick(h) }
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                ) {
                    Text(h.name, color = palette.ink, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold, fontSize = if (tv) 24.sp else 19.sp)
                    Text(roleLabel(h.role), color = palette.muted, fontSize = if (tv) 16.sp else 13.sp)
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        QuietButton("Cancel", palette, tv, onClick = onCancel)
    }
}
