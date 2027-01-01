package app.lantern.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A page over the new card: the way back, its name, its rows, and what stays in reach below them. */
@Composable
internal fun CardPageFrame(
    backTo: String,
    title: String,
    palette: LanternPalette,
    onBack: () -> Unit,
    bottom: (@Composable ColumnScope.() -> Unit)? = null,
    content: LazyListScope.() -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize().imePadding()) {
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
            item(key = "page-head") {
                Column(modifier = Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to $backTo", color = palette.accentInk) }
                    PageTitle(title, palette)
                }
            }
            content()
        }
        if (bottom != null) {
            HorizontalDivider(color = palette.border)
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = bottom)
        }
    }
}

/** Category, age, language and description. */
@Composable
internal fun DetailsPage(state: CardDraftState, facets: CardFacets, palette: LanternPalette, onBack: () -> Unit) {
    CardPageFrame("the card", "Details", palette, onBack) {
        item(key = "details") {
            val form = state.form
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SuggestField("Category", form.category, mergeOptions(facets.categories), null, false, palette) { state.form = state.form.copy(category = it.take(CARD_CATEGORY_MAX)) }
                SuggestField("Age", form.age, AGE_OPTIONS, "4-7", false, palette) { state.form = state.form.copy(age = it.take(CARD_AGE_MAX)) }
                SuggestField("Language", form.language, mergeOptions(facets.languages, COMMON_LANGUAGES), "English", false, palette) { state.form = state.form.copy(language = it.take(CARD_LANGUAGE_MAX)) }
                EditField(form.description, { state.form = state.form.copy(description = it.take(CARD_DESCRIPTION_MAX)) }, "Description", palette, singleLine = false, minLines = 3, maxLines = 8)
            }
        }
    }
}

/** The card's picture: a large view of it and where it comes from. */
@Composable
internal fun CoverPage(
    api: LanternApi,
    state: CardDraftState,
    cover: DraftCover,
    version: Int,
    busy: Boolean,
    problem: String,
    palette: LanternPalette,
    onUpload: () -> Unit,
    onBack: () -> Unit,
    /** Whether the server can make pictures and this person may ask for one. */
    ai: Ai,
    onSessionExpired: () -> Unit,
    onAiCover: (DraftCover) -> Unit,
) {
    var aiOpen by rememberSaveable { mutableStateOf(false) }
    // Unless one is chosen: the uploaded picture, then one from the audio, then one made from the title.
    val shown = when (state.coverChoice) {
        CoverChoice.AUTO -> when (cover.source) {
            "upload" -> CoverChoice.UPLOAD
            "embedded" -> CoverChoice.EMBEDDED
            else -> CoverChoice.GENERATED
        }
        else -> state.coverChoice
    }
    val uploaded = cover.upload || cover.source == "upload"
    val titled = state.form.title.isNotBlank()
    CardPageFrame("the card", "Cover", palette, onBack) {
        item(key = "cover-view") {
            Box(Modifier.fillMaxWidth().padding(bottom = 16.dp), contentAlignment = Alignment.Center) {
                val shape = RoundedCornerShape(14.dp)
                Box(Modifier.width(160.dp).height(252.dp).clip(shape).background(palette.alt).border(1.dp, palette.border, shape)) {
                    CoverArt(api, state.draftId, cover, state.coverChoice, version, state.form.title, palette)
                }
            }
        }
        item(key = "cover-choices") {
            // The maker keeps its picture while the page is scrolled.
            if (aiOpen) KeepComposed()
            val rows = buildList<@Composable ColumnScope.() -> Unit> {
                if (state.hasEmbeddedCover) add { ChoiceRow("Picture from the audio", shown == CoverChoice.EMBEDDED, palette) { state.coverChoice = CoverChoice.EMBEDDED } }
                add {
                    ChoiceRow(
                        pictureName(cover), shown == CoverChoice.UPLOAD, palette, enabled = state.draftId.isNotEmpty() && !busy,
                        hint = when {
                            busy -> "Sending…"
                            state.draftId.isEmpty() -> "Add audio first"
                            uploaded -> ""
                            else -> "Choose a picture"
                        },
                    ) { if (uploaded) state.coverChoice = CoverChoice.UPLOAD else onUpload() }
                }
                if (uploaded) add {
                    TextButton(enabled = !busy, onClick = onUpload, modifier = Modifier.padding(start = ACTION_ROW_TEXT_START - 12.dp).heightIn(min = 48.dp)) {
                        Text(if (cover.from != null) "Use your own picture" else "Choose another picture", color = palette.accentInk)
                    }
                }
                if (ai.state != AiState.NONE || cover.ai) add {
                    val can = cover.ai || (ai.ready && state.draftId.isNotEmpty() && titled)
                    ChoiceRow(
                        "Made with AI", shown == CoverChoice.AI, palette, enabled = can && !busy, tag = "AI",
                        hint = when {
                            cover.ai -> ""
                            !ai.ready -> aiBlockedText(ai, "Needs a picture service first")
                            state.draftId.isEmpty() -> "Add audio first"
                            !titled -> "Give the card a title first"
                            else -> "A new picture from the title and description"
                        },
                    ) { if (cover.ai) state.coverChoice = CoverChoice.AI else aiOpen = true }
                    if (ai.off) AiSetupLink(ai, palette, Modifier.padding(start = ACTION_ROW_TEXT_START - 12.dp))
                }
                if (ai.ready && cover.ai && !aiOpen) add {
                    TextButton(enabled = titled && !busy, onClick = { aiOpen = true }, modifier = Modifier.padding(start = ACTION_ROW_TEXT_START - 12.dp).heightIn(min = 48.dp)) {
                        Text(if (titled) "Make another" else "Give the card a title first", color = if (titled) palette.accentInk else palette.muted)
                    }
                }
                if (aiOpen && ai.ready) add {
                    Box(Modifier.padding(16.dp)) {
                        AiArtPanel(
                            palette, onSessionExpired,
                            generate = { api.generateDraftCover(state.draftId, state.form, it) },
                            apply = { api.applyDraftCover(state.draftId, it) },
                            onApplied = { onAiCover(it); aiOpen = false },
                            onCancel = { aiOpen = false },
                        )
                    }
                }
                add { ChoiceRow("Just the title", shown == CoverChoice.GENERATED, palette, hint = "The title on a plain colored card") { state.coverChoice = CoverChoice.GENERATED } }
                add { ChoiceRow("No cover", shown == CoverChoice.NONE, palette) { state.coverChoice = CoverChoice.NONE } }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionGroup(palette, rows)
                ErrorText(problem, palette)
            }
        }
    }
}

@Composable
private fun ChoiceRow(title: String, on: Boolean, palette: LanternPalette, hint: String = "", enabled: Boolean = true, tag: String = "", onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().selectable(selected = on, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        RadioButton(selected = on, onClick = null, enabled = enabled)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = if (enabled) palette.ink else palette.muted, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                if (tag.isNotEmpty()) Pill(tag, palette.alt, palette.accentInk)
            }
            if (hint.isNotEmpty()) Text(hint, color = palette.muted, fontSize = 13.sp)
        }
    }
}

/** Keeps the list item this is in composed while it is scrolled away, so what it holds is not lost. */
@Composable
internal fun KeepComposed() {
    val pin = LocalPinnableContainer.current
    DisposableEffect(pin) {
        val held = pin?.pin()
        onDispose { held?.release() }
    }
}
