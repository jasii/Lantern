package app.lantern.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The pages the System tab opens. */
private enum class SystemPage { AI, PICTURES, DEVICES, TOKENS, CONNECT, YOUTUBE }

/**
 * The server admin's System tab: the library's own settings, and a row for each page behind it (the text AI,
 * picture making, family devices, device tokens and the AI connection steps).
 * The activity log and live streams stay on the Server tab. API keys are write-only: they are typed here, sent once,
 * never kept in saved state and never shown again (the server only says whether one exists and its last four characters).
 */
@Composable
internal fun AdminSystemSection(
    api: LanternApi,
    palette: LanternPalette,
    cards: List<LanternCard>,
    onCardsChanged: (List<LanternCard>) -> Unit,
    /** Called after the Lantern Recap was turned on or off for the server or for other families. */
    onRecapChanged: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    var page by rememberSaveable { mutableStateOf<SystemPage?>(null) }
    val tools = LocalAiTools.current
    // "Set up AI" anywhere in the app leads here.
    LaunchedEffect(tools.wanted) {
        when (tools.wanted ?: return@LaunchedEffect) {
            AiSetupPage.TEXT -> page = SystemPage.AI
            AiSetupPage.PICTURES -> page = SystemPage.PICTURES
        }
        tools.wanted = null
    }
    // Kept above the pages, so coming back lands at the same place and nothing is asked twice.
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val switches = rememberAdminLoad(Unit, "Couldn't load the settings", onSessionExpired) { api.fetchServerSettings() }
    val ai = rememberAdminLoad(Unit, "Couldn't load the AI settings", onSessionExpired) { api.fetchAiSettings() }
    val images = rememberAdminLoad(Unit, "Couldn't load the picture settings", onSessionExpired) { api.fetchImageSettings() }
    val devices = rememberAdminLoad(Unit, "Couldn't load the family devices", onSessionExpired) { api.fetchFamilyDevices() }
    val tokens = rememberAdminLoad(Unit, "Couldn't load the tokens", onSessionExpired) { api.fetchApiTokens() }
    val youtube = rememberAdminLoad(Unit, "Couldn't load the yt-dlp settings", onSessionExpired) { api.youtubeStatus() }
    var refreshStatus by remember { mutableStateOf("Looks for books added to or removed from the server.") }
    var refreshing by remember { mutableStateOf(false) }
    // What was just switched here, shown before the server has answered.
    var switched by remember { mutableStateOf<ServerSettings?>(null) }
    var allowError by remember { mutableStateOf("") }
    var recapError by remember { mutableStateOf("") }

    val back = { page = null }
    when (page) {
        SystemPage.AI -> return AiAssistantPage(api, palette, ai, onSessionExpired, back)
        SystemPage.PICTURES -> return PicturesPage(api, palette, images, onSessionExpired, back)
        SystemPage.DEVICES -> return FamilyDevicesPage(api, palette, devices, onSessionExpired, back)
        SystemPage.TOKENS -> return ApiTokensPage(api, palette, tokens, onSessionExpired, back)
        SystemPage.CONNECT -> return ConnectAiPage(api, palette, onSessionExpired, onMade = tokens.reload, onBack = back)
        SystemPage.YOUTUBE -> return YoutubeSettingsPage(api, palette, youtube, onSessionExpired, back)
        null -> Unit
    }

    val youtubeRow: (@Composable ColumnScope.() -> Unit)? = youtube.data?.takeIf { it.configured }?.let { status ->
        { SettingRow("yt-dlp", palette, detail = youtubeHint(status), chevron = true, onClick = { page = SystemPage.YOUTUBE }) }
    }
    val library = listOf<@Composable ColumnScope.() -> Unit>(
        {
            SettingRow("Refresh library", palette, detail = refreshStatus, enabled = !refreshing, actionIcon = Icons.Default.Refresh, onClick = {
                scope.launch {
                    refreshing = true
                    refreshStatus = "Refreshing…"
                    // The server looks for new and removed files on every library request, so fetching is enough.
                    api.fetchLibrary().fold(
                        onSuccess = { fresh ->
                            val (added, removed) = libraryDiff(cards.map { it.slug }, fresh.map { it.slug })
                            onCardsChanged(fresh)
                            refreshStatus = libraryRefreshText(fresh.size, added, removed)
                        },
                        onFailure = { refreshStatus = failText(it, "Could not refresh the library. Try again.", onSessionExpired) },
                    )
                    refreshing = false
                }
            })
        },
        {
            val now = switched ?: switches.data
            SettingRow(
                "Allow downloading cards as files", palette,
                detail = "When off, the download buttons are hidden and the files cannot be fetched.",
                checked = now?.allowDownloads == true, enabled = now != null,
                onCheckedChange = { next ->
                    switched = now?.copy(allowDownloads = next)
                    allowError = ""
                    scope.launch {
                        api.saveServerSettings(allowDownloads = next).fold(
                            // The cards carry the download links, so reload them to show or hide the buttons.
                            onSuccess = { switched = it; api.fetchLibrary().onSuccess(onCardsChanged) },
                            onFailure = { switched = now; allowError = failText(it, "Couldn't change the setting", onSessionExpired) },
                        )
                    }
                },
            ) { ErrorText(allowError, palette) }
            if (switches.error.isNotEmpty()) Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) { LoadError(switches.error, palette, switches.reload) }
        },
    )
    val recapAi = tools.of(AiFeature.TEXT)
    val recap = switched ?: switches.data
    val recapOn = recapAi.ready && recap?.recapEnabled == true
    fun saveRecap(next: ServerSettings, enabled: Boolean? = null, everyone: Boolean? = null) {
        val before = recap
        switched = next
        recapError = ""
        scope.launch {
            api.saveServerSettings(recapEnabled = enabled, recapEveryone = everyone).fold(
                onSuccess = { switched = it; onRecapChanged() },
                onFailure = { switched = before; recapError = failText(it, "Couldn't change the setting", onSessionExpired) },
            )
        }
    }
    val assistants = listOfNotNull<@Composable ColumnScope.() -> Unit>(
        { SettingRow(AI_TITLE, palette, detail = aiSummary(ai.data), chevron = true, onClick = { page = SystemPage.AI }) },
        { SettingRow("Pictures", palette, detail = imageSummary(images.data), chevron = true, onClick = { page = SystemPage.PICTURES }) },
        {
            SettingRow(
                "Lantern Recap", palette,
                detail = "A look back at the year's listening, every December." + if (recapAi.off) " Off until the AI is set up." else "",
                checked = recapOn, enabled = recapAi.ready && recap != null,
                onCheckedChange = { next -> recap?.let { saveRecap(it.copy(recapEnabled = next), enabled = next) } },
            ) { ErrorText(recapError, palette) }
            if (recapAi.off) AiSetupLink(recapAi, palette, Modifier.padding(start = 4.dp, bottom = 4.dp))
        },
        if (!recapOn) null else ({
            SettingRow(
                "Recap for all families", palette,
                detail = "When off, only your own family gets it. The AI writes lines for your family only; other families get built-in ones. " +
                    "Parents can turn it off for themselves and for each child.",
                checked = recap?.recapEveryone == true,
                onCheckedChange = { next -> recap?.let { saveRecap(it.copy(recapEveryone = next), everyone = next) } },
            )
        }),
    )
    val access = listOf<@Composable ColumnScope.() -> Unit>(
        {
            SettingRow(
                "Family devices", palette, detail = "Where kids pick their name without a password",
                value = devices.data?.size?.toString().orEmpty(), chevron = true, onClick = { page = SystemPage.DEVICES },
            )
        },
        {
            SettingRow(
                "Device tokens", palette, detail = "Let other apps use your account",
                value = tokens.data?.size?.toString().orEmpty(), chevron = true, onClick = { page = SystemPage.TOKENS },
            )
        },
        { SettingRow("Connect an AI assistant", palette, detail = "Let one look after your library", chevron = true, onClick = { page = SystemPage.CONNECT }) },
    )
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        item(key = "sys-library") { SettingsSection("Library", palette, library + listOfNotNull(youtubeRow)) }
        item(key = "sys-ai") { SettingsSection("AI", palette, assistants) }
        item(key = "sys-access") { SettingsSection("Devices and access", palette, access) }
    }
}

/** yt-dlp: its version, updating it, going back and where it comes from. */
@Composable
private fun YoutubeSettingsPage(api: LanternApi, palette: LanternPalette, load: AdminLoad<YoutubeStatus>, onSessionExpired: () -> Unit, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var asking by remember { mutableStateOf(false) }
    var autoOverride by remember { mutableStateOf<Boolean?>(null) }
    val status = load.data
    // Look again on opening, and keep looking while an update or a way back runs.
    LaunchedEffect(Unit) { load.reload() }
    LaunchedEffect(status, load.error) {
        if (status?.busy != null) {
            delay(2000)
            load.reload()
        }
    }

    fun run(fallback: String, call: suspend () -> Result<YoutubeStatus>) {
        busy = true
        error = ""
        scope.launch {
            call().onFailure { error = failText(it, fallback, onSessionExpired) }
            load.reload()
            busy = false
        }
    }

    SystemPageFrame("yt-dlp", "The open source program that gets the audio for cards made from a YouTube link.", palette, onBack) {
        if (status == null) Waiting(load, palette)
        else {
            FormPanel(palette) {
                if (!status.available) Text("yt-dlp isn't running.", color = palette.dangerInk, fontSize = 14.sp)
                Hint("Version: ${status.version ?: "Unknown"}", palette)
                Hint("Last checked: ${status.checkedAt?.let { dayAgoText(it) } ?: "Not yet"}", palette)
                status.problem?.let { Text(it, color = palette.dangerInk, fontSize = 14.sp) }
                ErrorText(error.ifEmpty { load.error }, palette)
                if (status.busy != null) Hint(if (status.busy == "rollback") "Going back…" else "Updating…", palette)
                val idle = status.available && status.busy == null && !busy
                AbsButton("Update now", palette, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = idle) {
                    run("Couldn't update") { api.updateYoutube() }
                }
                status.previous?.let {
                    AbsTonalButton("Go back to $it", palette, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = idle) { asking = true }
                }
            }
            val auto = autoOverride ?: status.autoUpdate
            ActionGroup(palette, listOf<@Composable ColumnScope.() -> Unit>({
                SettingRow(
                    "Update by itself", palette, detail = "Checks once a day", checked = auto, enabled = status.available,
                    onCheckedChange = { next ->
                        autoOverride = next
                        error = ""
                        scope.launch {
                            api.setYoutubeAutoUpdate(next).onFailure {
                                autoOverride = !next
                                error = failText(it, "Couldn't change the setting", onSessionExpired)
                            }
                        }
                    },
                )
            }, {
                LinkRow("yt-dlp on GitHub", YTDLP_URL, "Opens in your browser", palette)
            }))
        }
    }
    val previous = status?.previous
    if (asking && previous != null) ConfirmDialog(
        "Go back to $previous?", "The version in use now is replaced.", "Go back", palette, danger = false,
        onConfirm = { asking = false; run("Couldn't go back") { api.rollbackYoutube() } },
        onCancel = { asking = false },
    )
}

/**
 * A page opened from the System tab: the way back, its name, what it is for, then its panels. With [unsaved] changes,
 * leaving asks first; [onSave] says whether saving worked.
 */
@Composable
private fun SystemPageFrame(
    title: String,
    about: String,
    palette: LanternPalette,
    onBack: () -> Unit,
    unsaved: Boolean = false,
    onSave: suspend () -> Boolean = { true },
    content: @Composable ColumnScope.() -> Unit,
) {
    var leaving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val back = { if (unsaved) leaving = true else onBack() }
    BackHandler(onBack = back)
    if (leaving) {
        AlertDialog(
            onDismissRequest = { leaving = false },
            title = { Text("Save your changes?") },
            confirmButton = { TextButton(onClick = { leaving = false; scope.launch { if (onSave()) onBack() } }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { leaving = false; onBack() }) { Text("Don't save") } },
        )
    }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TextButton(onClick = back, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to System") }
        Column(modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                title, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, fontFamily = HeadingFont,
                modifier = Modifier.semantics { heading() },
            )
            Text(about, color = palette.muted, fontSize = 14.sp, lineHeight = 20.sp)
        }
        content()
    }
}

/** One outlined panel around a form. */
@Composable
private fun FormPanel(palette: LanternPalette, content: @Composable ColumnScope.() -> Unit) {
    ActionGroup(palette, listOf { Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content) })
}

/** What a form or list shows before its data is here: the reason it failed, or that it is loading. */
@Composable
private fun Waiting(load: AdminLoad<*>, palette: LanternPalette) {
    if (load.error.isNotEmpty()) LoadError(load.error, palette, load.reload) else Hint("Loading…", palette)
}

/** A device or token in a list: its name, lines about it, and a button that takes it away. */
@Composable
private fun RemovableRow(title: String, details: List<String>, action: String, enabled: Boolean, palette: LanternPalette, start: Dp = 16.dp, onRemove: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().padding(start = start, end = 8.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 14.sp, lineHeight = 20.sp)
            details.forEach { Text(it, color = palette.muted, fontSize = 13.sp, lineHeight = 18.sp) }
        }
        TextButton(
            enabled = enabled, onClick = onRemove,
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            // Every row has the same button, so it reads out with the row's name.
            Text(action, color = palette.dangerInk, modifier = Modifier.clearAndSetSemantics { contentDescription = "$action $title" })
        }
    }
}

@Composable
private fun CheckLine(checked: Boolean, label: String, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    LanternCheckRow(checked, onChange, Modifier.fillMaxWidth(), enabled) { Text(label, fontSize = 14.sp, modifier = Modifier.weight(1f)) }
}

/** A provider picker as a drop-down, like the web select. */
@Composable
private fun ProviderPicker(options: List<Pair<String, String>>, value: String, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        LanternTonalButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(providerLabel(options, value), modifier = Modifier.weight(1f))
            Text("▾")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (v, label) ->
                DropdownMenuItem(text = { Text(label) }, onClick = { open = false; onPick(v) })
            }
        }
    }
}

/** The write-only key box. The typed text is kept with plain `remember` by the caller so it never reaches saved state. */
@Composable
private fun KeyField(value: String, onChange: (String) -> Unit, hint: String) {
    LanternField(
        value = value, onValueChange = onChange, singleLine = true,
        label = { Text("API key") }, supportingText = { Text(hint) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false),
        modifier = Modifier.fillMaxWidth(),
    )
}

/** A provider's models as they are asked for: once [wanted], and again after [reload]. */
@Stable
private class ModelsLoad(val list: AiModels?, val loading: Boolean, val asked: Boolean, val reload: () -> Unit)

@Composable
private fun rememberModels(provider: String, wanted: Boolean, onSessionExpired: () -> Unit, fetch: suspend () -> Result<AiModels>): ModelsLoad {
    var round by remember { mutableIntStateOf(0) }
    val id = "$provider $round"
    var got by remember { mutableStateOf<Pair<String, AiModels>?>(null) }
    LaunchedEffect(id, wanted) {
        if (wanted && got?.first != id) got = id to fetch().getOrElse { AiModels(emptyList(), failText(it, "Try again later.", onSessionExpired)) }
    }
    val here = got?.takeIf { it.first == id }?.second
    return ModelsLoad(here, loading = wanted && here == null, asked = wanted || here != null, reload = { round++ })
}

/** The model as a menu of what the key can use. A name that isn't listed can still be typed. */
@Composable
private fun ModelPicker(
    value: String,
    onChange: (String) -> Unit,
    models: ModelsLoad,
    defaultModel: String,
    /** A server of one's own may have no list, so the name is typed when there is nothing to choose from. */
    mustType: Boolean,
    /** What the chosen model can do. */
    note: String,
    palette: LanternPalette,
) {
    var typing by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf(false) }
    val list = models.list?.models.orEmpty()
    val error = models.list?.error.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (typing || (mustType && list.isEmpty() && !models.loading)) {
            LanternField(
                value = value, onValueChange = onChange, singleLine = true,
                label = { Text("Model") }, placeholder = { Text(defaultModel.ifEmpty { "Model name" }) },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            val choices = modelChoices(value, list, defaultModel)
            Text("Model", fontSize = 13.sp, fontWeight = FontWeight.Bold)
            Box {
                LanternTonalButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(choices.firstOrNull { it.first == value }?.second ?: value, modifier = Modifier.weight(1f))
                    Text("▾")
                }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    choices.forEach { (v, label) -> DropdownMenuItem(text = { Text(label) }, onClick = { open = false; onChange(v) }) }
                    DropdownMenuItem(text = { Text("Type a name…") }, onClick = { open = false; typing = true })
                }
            }
        }
        if (typing) TextButton(onClick = { typing = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Choose from the list") }
        val hint = modelHint(models.loading, error, models.asked, mustType, note)
        if (error.isNotEmpty() && !models.loading) ErrorText(hint, palette) else Hint(hint, palette)
    }
}

private const val AI_TITLE = "Suggestions and track names"

@Composable
private fun AiAssistantPage(api: LanternApi, palette: LanternPalette, load: AdminLoad<AiSettings>, onSessionExpired: () -> Unit, onBack: () -> Unit) {
    val initial = load.data
    if (initial == null) SystemPageFrame(AI_TITLE, AI_ABOUT, palette, onBack) { Waiting(load, palette) }
    else AiForm(api, palette, initial, onSaved = load.reload, onSessionExpired = onSessionExpired, onBack = onBack)
}

private const val AI_ABOUT = "Suggests collections and card details, and names tracks from the audio (OpenAI and Google Gemini only). " +
    "Nothing changes until you accept. Sends book titles, authors and descriptions to the provider, and the start of each track you ask it to name. " +
    "Never usernames."

@Composable
private fun AiForm(api: LanternApi, palette: LanternPalette, initial: AiSettings, onSaved: () -> Unit, onSessionExpired: () -> Unit, onBack: () -> Unit) {
    var saved by remember { mutableStateOf(initial) }
    var provider by rememberSaveable { mutableStateOf(initial.provider) }
    var model by rememberSaveable { mutableStateOf(initial.model) }
    var baseUrl by rememberSaveable { mutableStateOf(initial.baseUrl) }
    var enabled by rememberSaveable { mutableStateOf(initial.enabled) }
    var rules by rememberSaveable { mutableStateOf(initial.styleRules) }
    // The key stays out of saved state on purpose.
    var key by remember { mutableStateOf("") }
    var clearKey by rememberSaveable { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val tools = LocalAiTools.current
    val custom = provider == "custom"
    // Only the saved provider can be asked, with the saved key.
    val canAsk = saved.provider == provider && (saved.hasKey || (custom && saved.baseUrl.isNotBlank()))
    val models = rememberModels(provider, wanted = canAsk && key.isEmpty(), onSessionExpired) { api.fetchAiModels() }

    suspend fun save(): Boolean {
        val before = saved
        val newKey = key.isNotBlank() || clearKey
        val request = aiSaveRequest(provider, model, baseUrl, enabled, rules, key, clearKey)
        return api.saveAiSettings(request, saved).fold(
            onSuccess = {
                saved = it; provider = it.provider; model = it.model; baseUrl = it.baseUrl; enabled = it.enabled; rules = it.styleRules
                key = ""; clearKey = false; status = aiSavedText(it.problem, it.note)
                if (newKey || it.provider != before.provider || it.baseUrl != before.baseUrl || models.list?.error?.isNotEmpty() == true) models.reload()
                tools.reload(); onSaved(); true
            },
            onFailure = { status = failText(it, "Couldn't save", onSessionExpired); false },
        )
    }

    fun run(work: suspend () -> Unit) {
        scope.launch {
            busy = true
            status = "Working…"
            work()
            busy = false
        }
    }

    val unsaved = provider != saved.provider || model != saved.model || baseUrl != saved.baseUrl || enabled != saved.enabled ||
        rules != saved.styleRules || key.isNotBlank() || clearKey
    SystemPageFrame(AI_TITLE, AI_ABOUT, palette, onBack, unsaved, onSave = { save() }) { FormPanel(palette) {
        ErrorText(saved.problem, palette)
        Text("Provider", fontSize = 13.sp, fontWeight = FontWeight.Bold)
        ProviderPicker(AI_PROVIDERS, provider) { provider = it; model = if (it == saved.provider) saved.model else "" }
        if (custom) {
            LanternField(
                value = baseUrl, onValueChange = { baseUrl = it }, singleLine = true,
                label = { Text("Base URL") }, placeholder = { Text("http://localhost:1234/v1") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        KeyField(key, { key = it }, aiKeyHint(saved, provider))
        if (saved.hasKey) CheckLine(clearKey, "Remove saved key") { clearKey = it }
        key(provider) {
            val can = chosenAbilities(provider, model, models.list, saved.provider, saved.model, saved.abilities, saved.defaultModels)
            ModelPicker(model, { model = it }, models, saved.defaultModels[provider].orEmpty(), mustType = custom, textModelNote(provider, can), palette)
        }
        LanternToggleRow("Suggest automatically", enabled, { enabled = it }, hint = "After uploads and new collections")
        LanternField(
            value = rules, onValueChange = { rules = it }, minLines = 4,
            label = { Text("Preferences") }, modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LanternButton(enabled = !busy, onClick = { run { save() } }) { Text("Save") }
            LanternTonalButton(enabled = !busy, onClick = {
                run {
                    if (!save()) return@run
                    // Saving wrote its own line.
                    status = "Working…"
                    api.testAi().fold(
                        onSuccess = {
                            status = it.message
                            // An answer clears a problem the look-up had found.
                            if (it.ok) { saved = saved.copy(problem = ""); tools.reload(); onSaved() }
                        },
                        onFailure = { status = failText(it, "Couldn't reach the provider", onSessionExpired) },
                    )
                }
            }) { Text("Test") }
        }
        StatusLine(status, palette)
    } }
}

/** How the last save or test went, read out when it changes. */
@Composable
private fun StatusLine(text: String, palette: LanternPalette) {
    Text(text, color = palette.muted, fontSize = 13.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

private const val PICTURES_ABOUT = "Lets you make card and collection pictures with AI. " +
    "Sends the title, author and description of a card to the provider. Never usernames."

@Composable
private fun PicturesPage(api: LanternApi, palette: LanternPalette, load: AdminLoad<ImageSettings>, onSessionExpired: () -> Unit, onBack: () -> Unit) {
    val initial = load.data
    if (initial == null) SystemPageFrame("Pictures", PICTURES_ABOUT, palette, onBack) { Waiting(load, palette) }
    else ImageForm(api, palette, initial, onSaved = load.reload, onSessionExpired = onSessionExpired, onBack = onBack)
}

@Composable
private fun ImageForm(api: LanternApi, palette: LanternPalette, initial: ImageSettings, onSaved: () -> Unit, onSessionExpired: () -> Unit, onBack: () -> Unit) {
    var saved by remember { mutableStateOf(initial) }
    var provider by rememberSaveable { mutableStateOf(initial.provider) }
    var model by rememberSaveable { mutableStateOf(initial.model) }
    var style by rememberSaveable { mutableStateOf(initial.style) }
    var key by remember { mutableStateOf("") }
    var clearKey by rememberSaveable { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val tools = LocalAiTools.current
    val on = provider.isNotEmpty()
    // Only the saved provider can be asked, with the saved key.
    val models = rememberModels(provider, wanted = on && key.isEmpty() && saved.hasKey && saved.provider == provider, onSessionExpired) { api.fetchImageModels() }

    suspend fun save(): Boolean {
        val before = saved
        val newKey = key.isNotBlank() || clearKey
        return api.saveImageSettings(imageSaveRequest(provider, model, style, key, clearKey)).fold(
            onSuccess = {
                saved = it; provider = it.provider; model = it.model; style = it.style
                key = ""; clearKey = false; status = imageSavedText(it)
                if (newKey || it.provider != before.provider || models.list?.error?.isNotEmpty() == true) models.reload()
                tools.reload(); onSaved(); true
            },
            onFailure = { status = failText(it, "Couldn't save", onSessionExpired); false },
        )
    }

    fun run(doing: String, work: suspend () -> Unit) {
        scope.launch {
            busy = true
            status = doing
            work()
            busy = false
        }
    }

    val unsaved = provider != saved.provider || model != saved.model || style != saved.style || key.isNotBlank() || clearKey
    SystemPageFrame("Pictures", PICTURES_ABOUT, palette, onBack, unsaved, onSave = { save() }) { FormPanel(palette) {
        ErrorText(saved.problem, palette)
        Text("Provider", fontSize = 13.sp, fontWeight = FontWeight.Bold)
        ProviderPicker(IMAGE_PROVIDERS, provider) { provider = it; model = if (it == saved.provider) saved.model else "" }
        if (on) {
            KeyField(key, { key = it }, imageKeyHint(saved, provider))
            if (saved.hasKey) CheckLine(clearKey, "Remove saved key") { clearKey = it }
            key(provider) {
                val can = chosenAbilities(provider, model, models.list, saved.provider, saved.model, saved.abilities, saved.defaultModels)
                ModelPicker(model, { model = it }, models, saved.defaultModels[provider].orEmpty().ifEmpty { saved.defaultModel }, mustType = false, pictureModelNote(can), palette)
            }
            LanternField(
                value = style, onValueChange = { style = it }, minLines = 4,
                label = { Text("Style") }, placeholder = { Text(saved.defaultStyle) },
                modifier = Modifier.fillMaxWidth(),
            )
            Hint("Leave style empty to use the default.", palette)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LanternButton(enabled = !busy, onClick = { run("Saving…") { save() } }) { Text("Save") }
            if (on) LanternTonalButton(enabled = !busy, onClick = {
                run("Making a test picture. This can take a minute…") {
                    if (!save()) return@run
                    // Saving wrote its own line.
                    status = "Making a test picture. This can take a minute…"
                    api.testImages().fold(
                        onSuccess = {
                            status = it.message
                            // A picture clears a problem the look-up had found.
                            if (it.ok) { saved = saved.copy(problem = "", ready = true); tools.reload(); onSaved() }
                        },
                        onFailure = { status = failText(it, "Couldn't reach the provider", onSessionExpired) },
                    )
                }
            }) { Text("Test") }
        }
        StatusLine(imageReadyHint(saved, on, status), palette)
        if (on) Hint("Test saves your changes, then makes one picture. Your provider may charge for it.", palette)
    } }
}

/** The family devices by who added them. Each person is one line that opens to their devices, so a long list stays short. */
@Composable
private fun FamilyDevicesPage(api: LanternApi, palette: LanternPalette, load: AdminLoad<List<FamilyDevice>>, onSessionExpired: () -> Unit, onBack: () -> Unit) {
    var open by rememberSaveable { mutableStateOf(listOf<String>()) }
    // The people whose whole list is showing, not just the devices used last.
    var full by rememberSaveable { mutableStateOf(listOf<String>()) }
    var confirm by remember { mutableStateOf<FamilyDevice?>(null) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val devices = load.data

    SystemPageFrame(
        "Family devices",
        "Kids pick their own name on these without a password. Make one from your account menu with your PIN. " +
            "Removing a device sends it back to the normal sign-in.",
        palette, onBack,
    ) {
        ErrorText(error, palette)
        if (devices != null && load.error.isNotEmpty()) LoadError(load.error, palette, load.reload)
        when {
            devices == null -> Waiting(load, palette)
            devices.isEmpty() -> Hint("No family devices yet.", palette)
            else -> {
                val groups = deviceGroups(devices)
                ActionGroup(palette, groups.map { g ->
                    {
                        // One person's devices have nothing to fold away for.
                        val shown = groups.size == 1 || g.who in open
                        SettingRow(
                            g.who, palette, detail = deviceGroupDetail(g),
                            expanded = shown.takeIf { groups.size > 1 },
                            onClick = if (groups.size == 1) null else ({ open = if (shown) open - g.who else open + g.who; full = full - g.who }),
                        )
                        if (shown) Column(Modifier.padding(bottom = 6.dp)) {
                            val visible = if (g.who in full) g.devices else shortList(g.devices)
                            visible.forEach { d ->
                                RemovableRow(deviceTitle(d), listOf(deviceDetail(d)), "Remove", !busy, palette, start = 32.dp) { confirm = d }
                            }
                            if (g.devices.size > visible.size) TextButton(
                                onClick = { full = full + g.who }, modifier = Modifier.padding(start = 20.dp).heightIn(min = 48.dp),
                            ) { Text("Show ${g.devices.size - visible.size} more") }
                        }
                    }
                })
            }
        }
    }

    confirm?.let { d ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Remove ${d.name}?") },
            text = { Text("It goes back to the normal sign-in.") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    scope.launch {
                        busy = true
                        error = ""
                        api.revokeFamilyDevice(d.id).onFailure { error = failText(it, "Couldn't remove the device", onSessionExpired) }
                        load.reload()
                        busy = false
                    }
                }) { Text("Remove", color = palette.dangerInk) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

/** A token that was just made. Held with plain `remember` so it is never in saved state, and gone once dismissed. */
@Composable
private fun TokenOnce(token: String, palette: LanternPalette, label: String) {
    val context = LocalContext.current
    var status by remember(token) { mutableStateOf("") }
    Text("Copy this now, it is shown once:", color = palette.ink, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    SelectionContainer { Text(token, color = palette.ink, fontSize = 13.sp, fontFamily = FontFamily.Monospace) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        LanternTonalButton(onClick = { copyText(context, token, label); status = "Copied" }) { Text("Copy") }
        LanternTonalButton(onClick = { shareText(context, token, "Share token") }) { Text("Share") }
        Hint(status, palette)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApiTokensPage(api: LanternApi, palette: LanternPalette, load: AdminLoad<List<ApiToken>>, onSessionExpired: () -> Unit, onBack: () -> Unit) {
    var making by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    var expiryDays by rememberSaveable { mutableIntStateOf(DEFAULT_TOKEN_EXPIRY_DAYS) }
    var scopeName by rememberSaveable { mutableStateOf(TokenScope.FULL.name) }
    var created by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<ApiToken?>(null) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val tokens = load.data

    SystemPageFrame(
        "Device tokens",
        "A token lets another app or device use your account without a password. Anyone who has it can use it, so keep it private.",
        palette, onBack,
    ) {
        if (making) FormPanel(palette) {
            LanternField(
                value = name, onValueChange = { name = it }, singleLine = true,
                label = { Text("Name") }, placeholder = { Text("e.g. Living Room Player") },
                modifier = Modifier.fillMaxWidth(),
            )
            Text("Access", color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TokenScope.values().forEach { sc ->
                    LanternChip(sc.label, selected = scopeName == sc.name, modifier = Modifier.minimumInteractiveComponentSize()) { scopeName = sc.name }
                }
            }
            Text("Expires", color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TOKEN_EXPIRY_CHOICES.forEach { c ->
                    // Never is stored as 0, as a saved state cannot hold null here.
                    val value = c.days ?: 0
                    LanternChip(c.label, selected = expiryDays == value, modifier = Modifier.minimumInteractiveComponentSize()) { expiryDays = value }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                LanternButton(enabled = !busy && name.isNotBlank(), modifier = Modifier.heightIn(min = 48.dp), onClick = {
                    scope.launch {
                        busy = true
                        error = ""
                        api.createApiToken(name, expiryDays.takeIf { it > 0 }, TokenScope.valueOf(scopeName)).fold(
                            onSuccess = { created = it; name = ""; making = false; load.reload() },
                            onFailure = { error = failText(it, "Couldn't make the token", onSessionExpired) },
                        )
                        busy = false
                    }
                }) { Text("Create token") }
                TextButton(enabled = !busy, onClick = { making = false; name = "" }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
            }
        } else LanternButton(onClick = { making = true; created = "" }, modifier = Modifier.heightIn(min = 48.dp)) { Text("New token") }
        ErrorText(error, palette)
        if (created.isNotEmpty()) FormPanel(palette) { TokenOnce(created, palette, "Device token") }
        if (tokens != null && load.error.isNotEmpty()) LoadError(load.error, palette, load.reload)
        when {
            tokens == null -> Waiting(load, palette)
            tokens.isEmpty() -> Hint("No tokens yet.", palette)
            else -> ActionGroup(palette, tokens.map { t ->
                { RemovableRow(t.name, listOf(tokenDetail(t), tokenAccessLine(t)), "Revoke", !busy, palette) { confirm = t } }
            })
        }
    }

    confirm?.let { t ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Revoke ${t.name}?") },
            text = { Text("Anything using this token stops working straight away.") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    scope.launch {
                        busy = true
                        error = ""
                        api.revokeApiToken(t.id).onFailure { error = failText(it, "Couldn't revoke the token", onSessionExpired) }
                        load.reload()
                        busy = false
                    }
                }) { Text("Revoke", color = palette.dangerInk) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SnippetBlock(label: String, text: String, palette: LanternPalette) {
    val context = LocalContext.current
    var status by remember(text) { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = { copyText(context, text, label); status = "Copied" }) { Text(status.ifEmpty { "Copy" }) }
        TextButton(onClick = { shareText(context, text, "Share") }) { Text("Share") }
    }
    SelectionContainer { Text(text, color = palette.ink, fontSize = 12.sp, fontFamily = FontFamily.Monospace) }
}

@Composable
private fun ConnectAiPage(api: LanternApi, palette: LanternPalette, onSessionExpired: () -> Unit, onMade: () -> Unit, onBack: () -> Unit) {
    var token by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snippets = buildAiSnippets(api.serverUrl, token)
    SystemPageFrame(
        "Connect an AI assistant",
        "Let an AI assistant such as Claude Code look after your library. Address: ${mcpUrl(api.serverUrl)}",
        palette, onBack,
    ) { FormPanel(palette) {
        Hint("Anyone with the token can change the library. It only works for the assistant and stops working after a year. To cut access sooner, revoke the token under Device tokens.", palette)
        LanternButton(enabled = !busy, onClick = {
            scope.launch {
                busy = true
                error = ""
                api.createApiToken("AI assistant", 365, TokenScope.MCP).fold(
                    onSuccess = { token = it; onMade() },
                    onFailure = { error = failText(it, "Couldn't make the token", onSessionExpired) },
                )
                busy = false
            }
        }) { Text("Make a token for AI") }
        if (error.isNotEmpty()) Text(error, color = palette.dangerInk, fontSize = 13.sp)
        if (token.isNotEmpty()) TokenOnce(token, palette, "AI token")
        else Hint("Make a token first, or replace $TOKEN_PLACEHOLDER with one you already have.", palette)
        SnippetBlock("Claude Code", snippets.claudeCode, palette)
        SnippetBlock("Antigravity", snippets.antigravity, palette)
        SnippetBlock("Other apps", snippets.other, palette)
    } }
}
