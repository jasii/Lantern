package app.lantern.player

/** A collection that can be shared with a family. */
data class ShareCollection(val key: String, val name: String, val count: Int)

/** What one family is given, with everything it could be given, from `GET /api/admin/households/{id}/sharing`. */
data class FamilySharing(
    val id: String,
    val name: String,
    val autoNewCards: Boolean,
    /** Whether the family's parents may add cards; null on an older server. */
    val addCards: String?,
    /** Keys of the collections shared as a whole. */
    val collections: Set<String>,
    /** Cards shared one by one. */
    val cards: Set<String>,
    val allCollections: List<ShareCollection>,
    val library: List<CollectionBook>,
)

/** [items] with the picked ones first, each part in the order it had. */
fun <T> pickedFirst(items: List<T>, picked: (T) -> Boolean): List<T> = items.filter(picked) + items.filterNot(picked)

fun collectionsMatching(all: List<ShareCollection>, query: String): List<ShareCollection> =
    query.trim().let { q -> all.filter { it.name.contains(q, ignoreCase = true) } }

fun cardsMatching(all: List<CollectionBook>, query: String): List<CollectionBook> =
    query.trim().let { q -> all.filter { "${it.title} ${it.author}".contains(q, ignoreCase = true) } }

/** What the list says when there is nothing in it. */
fun shareEmptyText(query: String, collections: Boolean): String = when {
    query.isNotBlank() -> "Nothing matches your search."
    collections -> "No collections yet."
    else -> "No cards yet."
}

/** A family someone tapped the name of, and who it was tapped for: two families can have the same name. */
data class FamilyTarget(val name: String, val personId: String)

/**
 * Where the heading of [target]'s family is among the rows of the Accounts tab, or null when it isn't there.
 * [before] is how many rows come above the first family.
 */
fun familyRow(groups: List<FamilyGroup>, target: FamilyTarget, before: Int): Int? {
    val named = groups.indices.filter { groups[it].family?.name == target.name }
    val at = named.firstOrNull { i -> groups[i].accounts.any { it.id == target.personId } } ?: named.firstOrNull() ?: return null
    return before + groups.take(at).sumOf { 1 + it.accounts.size }
}
