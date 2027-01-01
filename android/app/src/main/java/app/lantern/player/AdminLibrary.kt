package app.lantern.player

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/** Size, length, categories, languages and problems of the whole library. Server admin only. Mirrors the web `LibraryTab`. */
@Composable
internal fun AdminLibrarySection(api: LanternApi, palette: LanternPalette, onOpenCard: (String) -> Unit, onSessionExpired: () -> Unit) {
    val load = rememberAdminLoad(Unit, "Couldn't load the library statistics", onSessionExpired) { api.fetchLibraryStats() }
    val d = load.data

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (load.error.isNotEmpty()) item(key = "lib-error") { LoadError(load.error, palette, load.reload) }
        if (d == null) {
            if (load.error.isEmpty()) item(key = "lib-loading") { Text("Loading…", color = palette.muted, fontSize = 13.sp) }
            return@LazyColumn
        }
        item(key = "lib-tiles") { StatTiles(libraryTiles(d), palette) }
        item(key = "lib-categories") {
            StatPanel("Categories", palette) { MeterList(cardMeterRows(d.categories.map { Triple(capital(it.name), it.cards, it.duration) }), palette) }
        }
        item(key = "lib-languages") {
            StatPanel("Languages", palette) { MeterList(cardMeterRows(d.languages.map { Triple(langName(it.code), it.cards, it.duration) }), palette) }
        }
        item(key = "lib-details") {
            StatPanel("Category details", palette) {
                TableRow(listOf("Category", "Cards", "Tracks", "Length", "Size"), palette, header = true)
                d.categories.forEach { c ->
                    TableRow(
                        listOf(capital(c.name), "%,d".format(Locale.US, c.cards), "%,d".format(Locale.US, c.tracks), longDuration(c.duration), bytesText(c.size)),
                        palette,
                    )
                }
            }
        }
        item(key = "lib-matrix") {
            StatPanel("Category by language", palette) {
                Column(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    MatrixRow(listOf("Category") + d.languages.map { langName(it.code) }, palette, header = true)
                    d.categories.forEach { c ->
                        MatrixRow(
                            listOf(capital(c.name)) + d.languages.map { l -> d.matrix[c.name]?.get(l.code)?.let { n -> "%,d".format(Locale.US, n) } ?: "–" },
                            palette,
                        )
                    }
                }
            }
        }
        item(key = "lib-buckets") {
            StatPanel("Card length", palette) { MeterList(cardMeterRows(d.buckets.map { Triple(it.label, it.cards, it.duration) }), palette) }
        }
        item(key = "lib-longest") {
            StatPanel("Longest cards", palette) { CardList(d.longest, palette, onOpenCard, ::lengthNote) }
        }
        item(key = "lib-shortest") {
            StatPanel("Shortest cards", palette) { CardList(d.shortest, palette, onOpenCard, ::lengthNote) }
        }
        item(key = "lib-problems") {
            StatPanel("Problems", palette) {
                val problems = libraryProblems(d)
                if (problems.isEmpty()) EmptyNote("Every card has audio, a length and cover art.", palette)
                problems.forEach { (label, items) ->
                    Text("$label (${items.size})", color = palette.muted, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    CardList(items.take(20), palette, onOpenCard) { countText(it.tracks, "track") }
                }
            }
        }
    }
}

@Composable
private fun CardList(items: List<CardRef>, palette: LanternPalette, onOpenCard: (String) -> Unit, note: (CardRef) -> String) {
    if (items.isEmpty()) EmptyNote("None.", palette)
    items.forEach { c ->
        Column(modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpenCard(c.slug) }) {
            Text(c.title, color = palette.accentInk, fontWeight = FontWeight.Bold, maxLines = 2)
            Text(note(c), color = palette.muted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun TableRow(cells: List<String>, palette: LanternPalette, header: Boolean = false) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        cells.forEachIndexed { i, text ->
            Text(
                text, color = if (header) palette.muted else palette.ink, fontSize = 12.sp,
                fontWeight = if (header || i == 0) FontWeight.Bold else FontWeight.Normal,
                textAlign = if (i == 0) TextAlign.Start else TextAlign.End,
                modifier = Modifier.weight(if (i == 0) 1.5f else 1f),
            )
        }
    }
}

@Composable
private fun MatrixRow(cells: List<String>, palette: LanternPalette, header: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        cells.forEachIndexed { i, text ->
            Text(
                text, color = if (header) palette.muted else palette.ink, fontSize = 12.sp,
                fontWeight = if (header || i == 0) FontWeight.Bold else FontWeight.Normal,
                textAlign = if (i == 0) TextAlign.Start else TextAlign.End,
                modifier = Modifier.width(if (i == 0) 110.dp else 76.dp).padding(vertical = 2.dp),
            )
        }
    }
}
