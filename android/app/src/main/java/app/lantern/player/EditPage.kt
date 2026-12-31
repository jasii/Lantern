package app.lantern.player

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch

/**
 * The full-screen page every person is edited on (a child, an account): title, Save at the top, then the groups of the
 * form. [saveLabel] is null while there is nothing to save yet; [loading] shows that, or [loadError], in place of [content].
 */
@Composable
internal fun EditPage(
    title: String,
    saveLabel: String?,
    palette: LanternPalette,
    busy: Boolean,
    error: String,
    loading: Boolean = false,
    loadError: String = "",
    onRetry: (() -> Unit)? = null,
    onSave: () -> Unit,
    onClose: () -> Unit,
    /** For content that scrolls by itself, such as a long list. */
    ownScroll: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = { if (!busy) onClose() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        FullScreenDialogWindow()
        Surface(modifier = Modifier.fillMaxSize(), color = palette.bg) {
            Column(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 6.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton(enabled = !busy, onClick = onClose) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = palette.ink)
                    }
                    Text(
                        title,
                        color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 22.sp, fontFamily = HeadingFont,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).semantics { heading() },
                    )
                    if (saveLabel != null && !loading) LanternButton(enabled = !busy, onClick = onSave) {
                        Text(if (busy) "Saving…" else saveLabel, fontWeight = FontWeight.Bold)
                    }
                }
                // Up here by the Save button, so it is seen from anywhere in the long form.
                if (error.isNotEmpty()) {
                    Text(
                        error, color = palette.dangerInk, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.fillMaxWidth().background(palette.alt).padding(horizontal = 16.dp, vertical = 10.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (loading) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (loadError.isEmpty()) Text("Loading…", color = palette.muted) else Text(loadError, color = palette.dangerInk)
                        if (loadError.isNotEmpty() && onRetry != null) LanternTonalButton(onClick = onRetry) { Text("Try again") }
                    }
                } else {
                    // On a tablet the form keeps a readable width in the middle.
                    Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                        Column(
                            modifier = Modifier.widthIn(max = 720.dp).fillMaxSize()
                                .then(if (ownScroll) Modifier else Modifier.verticalScroll(rememberScrollState()))
                                .padding(horizontal = 16.dp)
                                .then(if (ownScroll) Modifier else Modifier.padding(top = 8.dp, bottom = 24.dp)),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            content = content,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun Hint(text: String, palette: LanternPalette) {
    if (text.isNotEmpty()) Text(text, color = palette.muted, fontSize = 13.sp)
}

/**
 * The person's big circle with the buttons that change its photo. A photo is saved straight away: the form's Save is not
 * needed for it. [target] is null for someone who is not made yet, who can't have a photo.
 */
@Composable
internal fun EditPhoto(
    api: LanternApi,
    palette: LanternPalette,
    target: PhotoTarget?,
    name: String,
    avatar: String,
    color: String,
    photoUrl: String?,
    addFirst: String,
    onPhoto: (String?) -> Unit,
    onSessionExpired: () -> Unit,
) {
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    // The picked picture waiting in the crop screen (kept over a rotation).
    var cropUri by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        message = ""
        cropUri = uri.toString()
    }

    fun run(fallback: String, work: suspend () -> Result<String?>) {
        busy = true
        message = ""
        scope.launch {
            work().fold(onPhoto) { message = failText(it, fallback, onSessionExpired) }
            busy = false
        }
    }

    if (target != null) cropUri?.let { picked ->
        AvatarCropDialog(
            uriString = picked,
            palette = palette,
            onCancel = { cropUri = null },
            onDone = { jpeg ->
                cropUri = null
                run("Couldn't save the photo") { api.uploadAvatarPhoto(target, jpeg) }
            },
        )
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AvatarView(name.ifBlank { "?" }, avatar.ifBlank { null }, color.ifBlank { null }, photoUrl, 112.dp, description = name.ifBlank { null })
        if (target != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LanternTonalButton(enabled = !busy, onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                    Text(if (busy) "Working…" else if (photoUrl != null) "Change photo" else "Upload photo")
                }
                if (photoUrl != null) LanternTonalButton(enabled = !busy, danger = true, onClick = {
                    run("Couldn't remove the photo") { api.deleteAvatarPhoto(target).map { null } }
                }) { Text("Remove photo") }
            }
            ErrorText(message, palette)
        } else {
            Hint(addFirst, palette)
        }
    }
}

/** How a person looks without a photo: their emoji and their colour ("" for the automatic one). */
@Composable
internal fun ColumnScope.LookFields(name: String, avatar: String, onAvatar: (String) -> Unit, color: String, onColor: (String) -> Unit, palette: LanternPalette) {
    EditField(avatar, { onAvatar(cleanGlyphs(it)) }, "Emoji (up to 3)", palette, placeholder = "🦊")
    Hint("Shown on the \"Who's listening?\" screen. A photo replaces them.", palette)
    SubTitle("Color", palette)
    ColourPicker(color, profileColorHex(Profile(id = "", username = name.trim().ifEmpty { "?" })), palette, onColor)
}

/** The name of one setting inside a group. */
@Composable
internal fun SubTitle(text: String, palette: LanternPalette, modifier: Modifier = Modifier) {
    Text(text, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = modifier)
}

/** Server admin only: the password, the role and whether an account can sign in. [account] is null when adding one; [self] is the signed-in admin. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SignInGroup(
    account: ServerAccount?,
    self: Boolean,
    busy: Boolean,
    palette: LanternPalette,
    password: String,
    onPassword: (String) -> Unit,
    role: String,
    onRole: (String) -> Unit,
    active: Boolean,
    onActive: (Boolean) -> Unit,
) {
    var reveal by remember { mutableStateOf(false) }
    EditGroup("Sign-in and role", palette) {
        // The server refuses a password change on your own account here; Settings has the proper flow.
        if (self) Hint("Change your own password in Settings, where you confirm the current one.", palette) else LanternField(
            value = password, onValueChange = onPassword, singleLine = true, enabled = !busy,
            label = { Text(if (account == null) "Password" else "New password") },
            placeholder = { if (account != null) Text("Leave blank to keep the current one") },
            supportingText = { Text(PASSWORD_HINT) },
            visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = { TextButton(onClick = { reveal = !reveal }) { Text(if (reveal) "Hide" else "Show") } },
            modifier = Modifier.fillMaxWidth(),
        )
        SubTitle("Role", palette)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LanternChip("Child", selected = role == "kid", enabled = !self && !busy) { onRole("kid") }
            // Someone who joined a family by invite. The server doesn't hand this role out here, so it is only kept.
            if (account?.role == "parent") LanternChip("Parent", selected = role == "parent", enabled = !self && !busy) { onRole("parent") }
            LanternChip("Admin", selected = role == "admin", enabled = !self && !busy) { onRole("admin") }
        }
        if (role == "admin" && !self) Hint("Admins run this server and can change every family and account.", palette)
        if (account != null) LanternCheckRow(checked = active, onChange = onActive, modifier = Modifier.fillMaxWidth(), enabled = !self && !busy) {
            Text("Can sign in", color = palette.ink)
        }
        if (self) Hint("This is your account, so its role and sign-in can't be changed here.", palette)
    }
}

/** Server admin only: how loud an account may play. */
@Composable
internal fun VolumeGroup(volume: Int, palette: LanternPalette, onVolume: (Int) -> Unit) {
    EditGroup("Volume", palette) {
        Text("Max volume: $volume%", color = palette.ink, fontSize = 15.sp)
        Slider(
            value = volume.toFloat(), onValueChange = { onVolume(it.toInt()) }, valueRange = 10f..100f, steps = 17,
            modifier = Modifier.semantics { contentDescription = "Max volume" },
        )
    }
}
