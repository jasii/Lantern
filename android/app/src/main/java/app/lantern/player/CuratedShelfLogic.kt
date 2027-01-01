package app.lantern.player

/**
 * Plain helpers for the "put this book on a child's shelf" button on a parent's library cards. Only children whose
 * "Only show the books I pick" rule is on have such a shelf.
 */

/** One child of `GET /api/household/children/curated-shelves`. */
data class CuratedChild(
    val id: String,
    val username: String,
    val avatar: String? = null,
    val color: String? = null,
    val avatarUrl: String? = null,
    val slugs: Set<String> = emptySet(),
)

/** One book on one child's shelf. */
data class ShelfPick(val childId: String, val slug: String)

/**
 * The curated shelves on screen. [pending] holds the changes still on their way (true: being added), which show
 * already and which no answer from the server may undo. [generation] changes on a sign-out or profile or household
 * switch, so a late answer can be dropped; [settled] counts finished changes, so a list asked for before one of
 * them can be asked for again.
 */
data class CuratedShelves(
    val children: List<CuratedChild> = emptyList(),
    val pending: Map<ShelfPick, Boolean> = emptyMap(),
    val generation: Int = 0,
    val settled: Int = 0,
) {
    fun cleared() = CuratedShelves(generation = generation + 1)

    fun loaded(list: List<CuratedChild>) = copy(children = overlay(list, pending))

    /** Shows the change at once. Null when there is no such child, or this book is already on its way for them. */
    fun begin(childId: String, slug: String): CuratedShelves? {
        val pick = ShelfPick(childId, slug)
        val child = children.firstOrNull { it.id == childId } ?: return null
        if (pick in pending) return null
        val next = pending + (pick to (slug !in child.slugs))
        return copy(children = overlay(children, next), pending = next)
    }

    /** The server's shelf for the child, with the changes still on their way kept on top. */
    fun succeeded(childId: String, slug: String, serverSlugs: List<String>): CuratedShelves {
        val next = pending - ShelfPick(childId, slug)
        val answered = children.map { if (it.id == childId) it.copy(slugs = serverSlugs.toSet()) else it }
        return copy(children = overlay(answered, next), pending = next, settled = settled + 1)
    }

    /** Puts this one book back as it was; other changes stay. */
    fun failed(childId: String, slug: String): CuratedShelves {
        val pick = ShelfPick(childId, slug)
        val wanted = pending[pick] ?: return this
        val back = children.map { if (it.id == childId) it.copy(slugs = withSlug(it.slugs, slug, !wanted)) else it }
        return copy(children = back, pending = pending - pick, settled = settled + 1)
    }
}

private fun withSlug(slugs: Set<String>, slug: String, on: Boolean): Set<String> = if (on) slugs + slug else slugs - slug

private fun overlay(children: List<CuratedChild>, pending: Map<ShelfPick, Boolean>): List<CuratedChild> =
    children.map { child ->
        val slugs = pending.entries.fold(child.slugs) { acc, (pick, on) ->
            if (pick.childId == child.id) withSlug(acc, pick.slug, on) else acc
        }
        if (slugs == child.slugs) child else child.copy(slugs = slugs)
    }

/** True when the book is on at least one of the shelves. */
fun onAnyShelf(children: List<CuratedChild>, slug: String): Boolean = children.any { slug in it.slugs }

/** What the button is called; null when no child has a curated shelf, and then there is no button. */
fun shelfButtonLabel(children: List<CuratedChild>, slug: String): String? {
    val only = children.singleOrNull() ?: return if (children.isEmpty()) null else "Add to a child's shelf"
    return if (slug in only.slugs) "Remove from ${only.username}'s shelf" else "Add to ${only.username}'s shelf"
}

/** The message after a change went through. */
fun shelfDoneText(childName: String, added: Boolean): String =
    if (added) "Added to $childName's shelf" else "Removed from $childName's shelf"
