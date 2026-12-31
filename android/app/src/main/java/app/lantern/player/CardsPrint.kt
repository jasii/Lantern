package app.lantern.player

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.compose.foundation.selection.toggleable
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/** Opens the Android share sheet for the PDF, through the app's FileProvider. Answers an error line, or null. */
private fun shareSheet(context: Context, file: File): String? = runCatching {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/pdf"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, SHEET_FILE)
        clipData = ClipData.newRawUri(SHEET_FILE, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, "Open or share the sheet").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    null
}.getOrElse { "No app could open the PDF. Install a PDF viewer and try again." }

/** Print sheet (web `PrintView`): pick library cards, choose the paper, make a PDF of their covers at card size. */
@Composable
internal fun PrintPage(
    api: LanternApi,
    palette: LanternPalette,
    cards: List<LanternCard>,
    onSessionExpired: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var query by rememberSaveable { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableIntStateOf(1) }
    var picked by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var paperName by rememberSaveable { mutableStateOf(Paper.LETTER.name) }
    var cropMarks by rememberSaveable { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    var made by remember { mutableStateOf<LanternApi.SheetFile?>(null) }
    var madeCards by remember { mutableIntStateOf(0) }
    val paper = Paper.valueOf(paperName)

    LaunchedEffect(query) {
        if (query.trim() != search) delay(250)
        if (query.trim() != search) { search = query.trim(); page = 1 }
    }
    // A card deleted since it was ticked is quietly let go.
    val known = remember(cards) { cards.map { it.slug }.toSet() }
    LaunchedEffect(known) { if (picked.any { it !in known }) picked = dropMissing(picked, known) }

    val bySlug = remember(cards) { cards.associateBy { it.slug } }
    val filtered = remember(cards, search) { filterPrintCards(cards.sortedBy { it.title.lowercase() }, search) }
    val pages = sheetPageTotal(filtered.size)
    val here = page.coerceIn(1, pages)
    val shown = sheetPageOf(filtered, here)
    val full = sheetFull(picked)
    val blocker = sheetBlocker(picked.size)

    fun toggle(slug: String) { made = null; picked = toggleSlug(picked, slug) }

    fun download() {
        if (blocker.isNotEmpty() || busy) return
        busy = true
        problem = ""
        made = null
        val slugs = picked
        scope.launch {
            api.makeSheet(context, slugs, paper.wire, cropMarks).fold(
                onSuccess = {
                    made = it
                    madeCards = slugs.size
                    shareSheet(context, it.file)?.let { err -> problem = err }
                },
                onFailure = {
                    if (it is SessionExpired) onSessionExpired()
                    val status = statusOf(it)
                    // Let go of the cards the server could not find, so the next try can work.
                    if (status == 404) picked = picked.filter { s -> s !in missingSlugs(detailOf(it)) }
                    problem = if (it is ApiStatusError) sheetProblem(status, detailOf(it)) else friendlyError(it, sheetProblem(500))
                },
            )
            busy = false
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item(key = "print-head") {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SectionTitle("Print sheet", palette)
                    EmptyNote("Pick cards, then make a sheet of their covers to cut out. Cards print at 54 x 85.6 mm, nine per page. Print at 100%, not \"fit to page\".", palette)
                }
            }
            item(key = "print-opts") {
                EditGroup("Sheet", palette) {
                    AbsPicker("Paper", Paper.values().map { it.name to it.label }, paperName, palette) { paperName = it; made = null }
                    SwitchRow(cropMarks, { cropMarks = it; made = null }, "Crop marks", "Short lines in the margin at every cut line.", palette)
                }
            }
            item(key = "print-pick-head") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionTitle("Cards in your library", palette)
                    EditField(query, { query = it.take(200) }, "Search title, author or track", palette)
                    if (full) EmptyNote("The sheet is full ($MAX_SHEET_CARDS cards). Remove one to add another.", palette)
                }
            }
            if (cards.isEmpty()) item(key = "print-none") { EmptyNote("The library has no cards yet.", palette) }
            else if (filtered.isEmpty()) item(key = "print-nomatch") { EmptyNote("No cards match. Try other words.", palette) }
            items(shown, key = { "print-${it.slug}" }) { c ->
                val on = c.slug in picked
                PickRow(c, on, blocked = !on && full, palette, coverUrl = api.absUrl(c.displayCoverUrl())) { toggle(c.slug) }
            }
            if (pages > 1) item(key = "print-pager") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                    AbsTonalButton("Previous", palette, enabled = here > 1) { page = here - 1; scope.launch { listState.animateScrollToItem(0) } }
                    Text("Page $here of $pages", color = palette.muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    AbsTonalButton("Next", palette, enabled = here < pages) { page = here + 1; scope.launch { listState.animateScrollToItem(0) } }
                }
            }
        }
        Surface(color = palette.surface, shadowElevation = 6.dp, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(sheetSummary(picked.size), color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp)
                        Text("${picked.size} of $MAX_SHEET_CARDS picked", color = palette.muted, fontSize = 13.sp)
                    }
                    if (picked.isNotEmpty()) TextButton(onClick = { picked = emptyList(); made = null }) { Text("Clear", color = palette.accentInk) }
                    AbsButton(if (busy) "Making the PDF…" else "Download PDF", palette, enabled = blocker.isEmpty() && !busy) { download() }
                }
                val m = made
                if (problem.isNotEmpty()) ErrorText(problem, palette)
                else if (m != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(sheetDoneText(m.pages, madeCards), color = palette.ink, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { shareSheet(context, m.file)?.let { problem = it } }) { Text("Open again", color = palette.accentInk) }
                }
                else if (blocker.isNotEmpty()) Text(blocker, color = palette.muted, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun SwitchRow(checked: Boolean, onChange: (Boolean) -> Unit, label: String, hint: String, palette: LanternPalette) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Text(hint, color = palette.muted, fontSize = 13.sp)
        }
        LanternSwitch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun PickRow(c: LanternCard, on: Boolean, blocked: Boolean, palette: LanternPalette, coverUrl: String?, onToggle: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = Modifier.fillMaxWidth().clip(shape).background(if (on) palette.alt else palette.surface)
            .border(if (on) 2.dp else 1.dp, if (on) palette.accentFill else palette.border, shape)
            .toggleable(value = on, enabled = !blocked || on, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        val art = Modifier.size(width = 44.dp, height = 70.dp).clip(RoundedCornerShape(8.dp)).background(palette.alt)
        CoverImage(model = coverUrl, title = c.title, palette = palette, contentDescription = null, contentScale = ContentScale.Crop, modifier = art)
        Column(modifier = Modifier.weight(1f)) {
            Text(c.title, color = if (blocked) palette.muted else palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (c.author.isNotBlank()) Text(c.author, color = palette.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Checkbox(
            checked = on, onCheckedChange = null, enabled = !blocked || on,
            colors = CheckboxDefaults.colors(checkedColor = palette.accentFill, uncheckedColor = palette.muted, checkmarkColor = palette.onAccent),
            modifier = Modifier.semantics { contentDescription = "Add ${c.title} to the sheet" },
        )
    }
}
