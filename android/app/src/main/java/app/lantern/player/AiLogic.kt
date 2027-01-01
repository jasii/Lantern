package app.lantern.player

/** Which AI features can be used, and the words about them. Wording matches the web `lib/ai.ts`. */

enum class AiFeature(val key: String) { TEXT("text"), PICTURES("pictures"), NAMING("naming") }

/** The page of Admin > System that sets something up. */
enum class AiSetupPage { TEXT, PICTURES }

/** How one feature stands on the server. [problem] says what is wrong with the saved settings, "" when nothing is set up yet. */
data class AiFeatureStatus(val ready: Boolean, val problem: String, val setup: AiSetupPage)

/** The answer of `GET /api/admin/ai/status`; [Loading] until it is here, [Unknown] when it could not be asked. */
sealed class AiStatus {
    object Loading : AiStatus()
    object Unknown : AiStatus()
    data class Known(val features: Map<AiFeature, AiFeatureStatus>) : AiStatus()
}

enum class AiState {
    /** Not for this person, so nothing is shown. */
    NONE,
    LOADING,
    /** It can be set up. */
    OFF,
    READY,
}

data class Ai(val state: AiState, val problem: String = "", val page: AiSetupPage = AiSetupPage.TEXT) {
    val ready get() = state == AiState.READY
    val off get() = state == AiState.OFF
    val linkText get() = if (problem.isNotEmpty()) "Fix AI setup" else "Set up AI"
}

/** How a feature stands for this person. */
fun aiFor(feature: AiFeature, admin: Boolean, status: AiStatus): Ai = when {
    !admin -> Ai(AiState.NONE)
    status is AiStatus.Loading -> Ai(AiState.LOADING)
    // The server still says no in words when it isn't set up. A feature an older server doesn't name counts the same.
    else -> (status as? AiStatus.Known)?.features?.get(feature)
        ?.let { Ai(if (it.ready) AiState.READY else AiState.OFF, if (it.ready) "" else it.problem, it.setup) }
        ?: Ai(AiState.READY)
}

/** What a model can do; null when there is no way to know. */
data class AiAbilities(val text: Boolean?, val pictures: Boolean?, val listens: Boolean?)

/** What a text model is good for here, or "" when that is unknown. Only OpenAI and Gemini are sent audio. */
fun textModelNote(provider: String, can: AiAbilities?): String = when {
    can?.text == null -> ""
    !can.text -> "This model can't answer in text. Choose another one."
    can.listens == true && (provider == "openai" || provider == "gemini") -> "Can suggest collections and card details, and name tracks from the audio."
    else -> "Can suggest collections and card details. Can't name tracks from the audio."
}

fun pictureModelNote(can: AiAbilities?): String = when (can?.pictures) {
    null -> ""
    true -> "Can make pictures."
    false -> "This model can't make pictures. Choose another one."
}

/** The line after saving. A problem is told in full above the form; a note only says it couldn't be checked. */
fun aiSavedText(problem: String, note: String): String = when {
    problem.isNotEmpty() -> "Saved, but it won't work yet."
    note.isNotEmpty() -> "Saved. $note"
    else -> "Saved."
}

/** What the chosen model can do: from the provider's list, or as saved when it is the saved model. An empty model is the default one. */
fun chosenAbilities(
    provider: String, model: String, list: AiModels?,
    savedProvider: String, savedModel: String, savedAbilities: AiAbilities?, defaults: Map<String, String>,
): AiAbilities? {
    val chosen = model.trim().ifEmpty { defaults[provider].orEmpty() }
    val kept = savedModel.trim().ifEmpty { defaults[savedProvider].orEmpty() }
    return list?.details?.get(chosen) ?: savedAbilities.takeIf { savedProvider == provider && kept == chosen }
}

/** The menu of the model box, as value to label: the default, a saved name the list doesn't have, then the list. */
fun modelChoices(value: String, models: List<String>, defaultModel: String): List<Pair<String, String>> = buildList {
    add("" to if (defaultModel.isNotEmpty()) "Default ($defaultModel)" else "Choose a model")
    if (value.isNotEmpty() && value !in models) add(value to value)
    models.forEach { add(it to it) }
}

/** The line under the model box. [asked] is whether the list could be asked for. */
fun modelHint(loading: Boolean, error: String, asked: Boolean, mustType: Boolean, note: String): String = when {
    loading -> "Loading the models…"
    error.isNotEmpty() -> "Could not list the models. $error"
    !asked && !mustType -> "Add your key and save to see every model."
    else -> note
}

/** Under an AI action that can't be used yet, what is in the way. */
fun aiBlockedText(ai: Ai, what: String): String = when {
    ai.off -> ai.problem.ifEmpty { what }
    ai.state == AiState.LOADING -> "Checking the AI settings…"
    else -> ""
}
