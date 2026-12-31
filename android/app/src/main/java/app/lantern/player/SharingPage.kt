package app.lantern.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** The page with what one family is given: new cards automatically, whole collections, and single cards (web `SharingPage`). */
@Composable
internal fun SharingPage(
    api: LanternApi,
    palette: LanternPalette,
    family: AdminHousehold,
    onClose: () -> Unit,
    onSaved: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val load = rememberAdminLoad(family.id, "Couldn't load the sharing settings", onSessionExpired) { api.fetchFamilySharing(family.id) }
    val sharing = load.data
    if (sharing == null) {
        EditPage(
            title = "Cards for ${family.name}", saveLabel = null, palette = palette, busy = false, error = "",
            loading = true, loadError = load.error, onRetry = load.reload, onSave = {}, onClose = onClose,
        ) {}
    } else SharingForm(api, palette, sharing, onClose, onSaved, onSessionExpired)
}

@Composable
private fun SharingForm(
    api: LanternApi,
    palette: LanternPalette,
    sharing: FamilySharing,
    onClose: () -> Unit,
    onSaved: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    var auto by remember { mutableStateOf(sharing.autoNewCards) }
    var addCards by remember { mutableStateOf(sharing.addCards) }
    var collections by remember { mutableStateOf(sharing.collections) }
    var cards by remember { mutableStateOf(sharing.cards) }
    var onCollections by remember { mutableStateOf(true) }
    var query by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    // Sorted once, so a row stays where it is when it is ticked.
    val allCollections = remember { pickedFirst(sharing.allCollections) { it.key in sharing.collections } }
    val library = remember { pickedFirst(sharing.library) { it.slug in sharing.cards } }
    val shownCollections = remember(query) { collectionsMatching(allCollections, query) }
    val shownCards = remember(query) { cardsMatching(library, query) }

    fun save() {
        scope.launch {
            busy = true
            error = ""
            api.saveFamilySharing(sharing.id, auto, addCards, collections, cards).fold(
                onSuccess = { onSaved(); onClose() },
                onFailure = { error = failText(it, "Couldn't save the sharing settings", onSessionExpired) },
            )
            busy = false
        }
    }

    EditPage(
        title = "Cards for ${sharing.name}", saveLabel = "Save", palette = palette, busy = busy, error = error,
        onSave = { save() }, onClose = onClose, ownScroll = true,
    ) {
        LazyColumn(state = rememberLazyListState(), modifier = Modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
            item(key = "sh-new") {
                Box(Modifier.padding(bottom = 16.dp)) {
                    EditGroup("New cards", palette) {
                        LanternToggleRow("Gets new cards automatically", auto, { auto = it }, enabled = !busy)
                    }
                }
            }
            if (addCards != null) item(key = "sh-adding") {
                Box(Modifier.padding(bottom = 16.dp)) {
                    EditGroup("Parents adding cards", palette) {
                        LanternSegments(ADD_CARDS_CHOICES.map { it.wire to it.label }, addCards) { addCards = it }
                        Hint(ADD_CARDS_CHOICES.firstOrNull { it.wire == addCards }?.help.orEmpty(), palette)
                    }
                }
            }
            item(key = "sh-title") {
                Column(Modifier.padding(start = 4.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SectionTitle("Shared cards", palette)
                    Hint(if (onCollections) "Cards added to a shared collection later are shared too." else "For cards outside the shared collections.", palette)
                }
            }
            // Stays on screen far down the list.
            stickyHeader(key = "sh-tools") {
                Column(Modifier.fillMaxWidth().background(palette.bg).padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LanternSegments(listOf(true to "Collections (${collections.size})", false to "Single cards (${cards.size})"), onCollections) { onCollections = it }
                    LanternSearchField(query, { query = it }, if (onCollections) "Search collections" else "Search cards")
                }
            }
            if ((if (onCollections) shownCollections else shownCards).isEmpty()) {
                item(key = "sh-none") { EmptyNote(shareEmptyText(query, onCollections), palette) }
            }
            if (onCollections) itemsIndexed(shownCollections, key = { _, c -> "sh-c-${c.key}" }) { i, c ->
                Row(
                    Modifier.groupSlice(first = i == 0, last = i == shownCollections.lastIndex, palette)
                        .toggleable(value = c.key in collections, enabled = !busy, role = Role.Checkbox) { collections = toggled(collections, c.key) }
                        .fillMaxWidth().heightIn(min = 52.dp).padding(start = 16.dp, end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(c.name, color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.weight(1f))
                    Text(countText(c.count, "card"), color = palette.muted, fontSize = 13.sp)
                    Checkbox(checked = c.key in collections, onCheckedChange = null, enabled = !busy, modifier = Modifier.padding(horizontal = 8.dp))
                }
            } else itemsIndexed(shownCards, key = { _, b -> "sh-b-${b.slug}" }) { i, b ->
                BookRow(
                    b, palette,
                    Modifier.groupSlice(first = i == 0, last = i == shownCards.lastIndex, palette)
                        .toggleable(value = b.slug in cards, enabled = !busy, role = Role.Checkbox) { cards = toggled(cards, b.slug) },
                ) { Checkbox(checked = b.slug in cards, onCheckedChange = null, enabled = !busy, modifier = Modifier.padding(horizontal = 8.dp)) }
            }
        }
    }
}
