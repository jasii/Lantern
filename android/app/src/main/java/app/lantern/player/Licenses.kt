package app.lantern.player

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private fun plain(value: Any?): Any? = when (value) {
    is JSONObject -> value.keys().asSequence().associateWith { plain(value.get(it)) }
    is JSONArray -> List(value.length()) { plain(value.get(it)) }
    JSONObject.NULL -> null
    else -> value
}

private fun readLicenses(context: Context): Licenses {
    val json = context.assets.open("licenses.json").bufferedReader().use { it.readText() }
    return licensesFrom(plain(JSONObject(json)) as Map<*, *>)
}

/** The projects Lantern is built with, and a page for each with its license. Opened from Settings. */
@Composable
internal fun LicensesPage(palette: LanternPalette, onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val licenses by produceState<Licenses?>(null) { value = withContext(Dispatchers.IO) { readLicenses(context) } }
    var openName by rememberSaveable { mutableStateOf<String?>(null) }
    // Kept above the project pages, so coming back lands at the same place.
    val listState = rememberLazyListState()
    BackHandler { if (openName != null) openName = null else onBack() }
    // The list is only made once it has its rows, or a restored scroll position would be lost.
    val data = licenses ?: return
    val open = openName?.let(data::project)
    if (open != null) {
        ProjectPage(open, open.text?.let { data.texts.getOrNull(it) }.orEmpty(), palette, onBack = { openName = null })
        return
    }
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        item(key = "head") {
            Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to Settings") }
                PageHeading("Open source licenses", "Lantern is built with these projects. Thank you to everyone who makes them.", palette)
            }
        }
        items(data.groups, key = { it.title }) { group ->
            SettingsSection(
                group.title, palette,
                group.items.map<LicensedProject, @Composable ColumnScope.() -> Unit> { project ->
                    { SettingRow(project.name, palette, detail = project.license, chevron = true, onClick = { openName = project.name }) }
                },
            )
        }
    }
}

@Composable
private fun ProjectPage(project: LicensedProject, text: String, palette: LanternPalette, onBack: () -> Unit) {
    val paragraphs = remember(text) { licenseParagraphs(text) }
    // Each project's own, so one does not open where the last one was left.
    val listState = key(project.name) { rememberLazyListState() }
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        item {
            Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to licenses") }
                PageHeading(project.name, project.license, palette)
                ActionGroup(palette, listOf<@Composable ColumnScope.() -> Unit>({ LinkRow("Project page", project.url, "Opens in your browser", palette) }))
            }
        }
        items(paragraphs) {
            Text(it, color = palette.ink, fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 12.dp))
        }
    }
}

@Composable
private fun PageHeading(title: String, about: String, palette: LanternPalette) {
    Column(modifier = Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            title, color = palette.ink, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, fontFamily = HeadingFont,
            modifier = Modifier.semantics { heading() },
        )
        Text(about, color = palette.muted, fontSize = 14.sp, lineHeight = 20.sp)
    }
}
