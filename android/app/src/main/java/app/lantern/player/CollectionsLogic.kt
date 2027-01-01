package app.lantern.player

/** The longest collection name the server accepts. */
const val COLLECTION_NAME_MAX = 60

/** The web `SOURCE` labels: Auto, Edited, Custom. */
fun collectionSourceLabel(source: String): String = when (source) {
    "auto" -> "Auto"
    "auto_override" -> "Edited"
    else -> "Custom"
}

/** Visible collections first, then the hidden (deleted automatic) ones that can be restored. */
fun splitCollections(all: List<AdminCollection>): Pair<List<AdminCollection>, List<AdminCollection>> =
    all.filter { !it.hidden } to all.filter { it.hidden }

/** The name for a new or renamed collection, or null when it is blank or too long. */
fun cleanCollectionName(raw: String): String? = raw.trim().takeIf { it.isNotEmpty() && it.length <= COLLECTION_NAME_MAX }

/** Library cards that can still be added: not in the collection and matching [query] in title or author. */
fun addableBooks(library: List<CollectionBook>, inCollection: List<String>, query: String): List<CollectionBook> {
    val have = inCollection.toSet()
    val q = query.trim().lowercase()
    return library.filter { it.slug !in have && (q.isEmpty() || "${it.title} ${it.author}".lowercase().contains(q)) }
}

/** [set] with [item] added or taken out. */
fun <T> toggled(set: Set<T>, item: T): Set<T> = if (item in set) set - item else set + item

/** The collection's cards with the picked ones added at the end, with no repeats. */
fun slugsWithAdded(current: List<String>, picked: Collection<String>): List<String> = current + picked.filter { it !in current }

/** What an accepted suggestion sends: its cards except the ones unticked. */
fun suggestionSlugs(s: CollectionSuggestion, skipped: Set<String>): List<String> = s.cards.map { it.slug }.filter { it !in skipped }

/** The web `askAi` result line. */
fun askAiMessage(message: String?, added: Int?): String = when {
    !message.isNullOrBlank() -> message
    added != null && added > 0 -> "${countText(added, "new suggestion")}."
    else -> "No new suggestions."
}

/** The tab text: the label, with the waiting suggestions in brackets when there are any. */
fun adminTabLabel(tab: FamilyTab, pendingSuggestions: Int): String =
    if (tab == FamilyTab.ADMIN_COLLECTIONS && pendingSuggestions > 0) "${tab.label} ($pendingSuggestions)" else tab.label

/** The people the Listening tab can show: the adult first (as "You"), then the household's children. */
data class ListeningPerson(val id: String, val name: String)

fun listeningPeople(selfId: String, kids: List<Profile>): List<ListeningPerson> =
    listOf(ListeningPerson(selfId, "You")) + kids.map { ListeningPerson(it.id, it.username) }

/** The chosen person, or the adult when that child has gone since the pick. */
fun listeningPick(picked: String, selfId: String, kids: List<Profile>): String =
    if (picked == selfId || kids.any { it.id == picked }) picked else selfId
