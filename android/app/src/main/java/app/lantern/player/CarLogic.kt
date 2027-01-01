package app.lantern.player

import java.util.Locale

/*
 * The rules behind the car screen (Android Auto): who may connect, what the browse tree holds, how a request from
 * the car becomes one of our books. Everything here is plain Kotlin so it can be tested; the session callbacks in
 * `CarLibrary.kt` only carry the answers. Every value that comes from a car (IDs, search text, page numbers) is
 * untrusted: it is checked for length and shape here, and an unknown value is an error result, never a crash.
 */

/** Android Auto's own package. Allowed to connect only while the installed copy is a system app. */
const val ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead"

const val CAR_ROOT_ID = "lantern_root"
/** The root a car asks for to show "what was playing last": its one child is the last book. */
const val CAR_RECENT_ID = "lantern_recent"

/** Longest media ID or search text accepted from a car. */
const val CAR_ID_MAX = 128
const val CAR_QUERY_MAX = 100

/** Most items one request returns, whatever page size was asked for (a car may ask for "everything"). */
const val CAR_MAX_PAGE_SIZE = 300

/** The one thing the car says when nobody is chosen on the phone. */
const val CAR_CHOOSE_TEXT = "Open Lantern on your phone and choose who's listening"

const val CAR_NOT_FOUND_TEXT = "That book isn't in your library."
const val CAR_NOT_DOWNLOADED_TEXT = "That book isn't on this phone. Connect to the internet to play it."
const val CAR_BAD_REQUEST_TEXT = "Lantern can't open that."

// ---- Who may connect ----

/** What the system says about a controller that wants in. */
data class CarCaller(
    val packageName: String,
    /** The system trusts it (system apps, notification access, media control permission). */
    val trusted: Boolean,
    /** The caller's user ID really belongs to [packageName]. */
    val uidHasPackage: Boolean,
)

/**
 * Whether a controller may connect or call a library function: this app, anything the system trusts, or Android
 * Auto itself when the installed copy is a system app (a lookalike with the same name from elsewhere is not).
 * One rule for connecting, for the session lookup and for every library callback.
 */
fun carCallerAllowed(caller: CarCaller, ownPackage: String, androidAutoIsSystemApp: Boolean): Boolean =
    caller.packageName == ownPackage ||
        caller.trusted ||
        (caller.packageName == ANDROID_AUTO_PACKAGE && caller.uidHasPackage && androidAutoIsSystemApp)

/** True when a controller is this app's own screen or widget, which keeps the ordinary way of starting a book. */
fun carCallerIsSelf(packageName: String, ownPackage: String): Boolean = packageName == ownPackage

/**
 * Whether the car may see and play anything yet. A signed-in person counts only when the app would not show
 * "Who's listening?" on opening: a home device shows the picker on every launch, so the person left over from
 * an earlier launch is not the person listening.
 */
fun carAccessOpen(signedIn: Boolean, homeDevice: Boolean, personChosen: Boolean): Boolean =
    signedIn && (!homeDevice || personChosen)

// ---- IDs ----

enum class CarTab(val id: String, val title: String) {
    CONTINUE("tab:continue", "Continue listening"),
    SHELF("tab:shelf", "Shelf"),
    UP_NEXT("tab:up_next", "Up Next"),
    COLLECTIONS("tab:collections", "Collections"),
    ALL("tab:all", "All books"),
}

sealed interface CarId {
    data object Root : CarId
    data object Recent : CarId
    data class Tab(val tab: CarTab) : CarId
    data class Collection(val name: String) : CarId
    data class Book(val slug: String) : CarId
    /** A queue item ("slug:track"); a car may hand one back. Only its book matters. */
    data class Track(val slug: String, val num: Int) : CarId
}

private const val BOOK_PREFIX = "book:"
private const val COLLECTION_PREFIX = "col:"

fun carBookId(slug: String) = BOOK_PREFIX + slug
fun carCollectionId(name: String) = COLLECTION_PREFIX + name

/** Slugs are made of letters, digits, dash and underscore. Nothing else is ever looked up or put in a path. */
fun isCarSlug(s: String): Boolean =
    s.length in 1..100 && s.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }

private fun isCarName(s: String): Boolean =
    s.isNotBlank() && s.length <= COLLECTION_NAME_MAX && s.none { it.isISOControl() }

/** What an ID from a car means, or null for anything we never made (including too long or odd characters). */
fun parseCarId(raw: String?): CarId? {
    if (raw == null || raw.isEmpty() || raw.length > CAR_ID_MAX) return null
    if (raw.any { it.isISOControl() }) return null
    when (raw) {
        CAR_ROOT_ID -> return CarId.Root
        CAR_RECENT_ID -> return CarId.Recent
    }
    CarTab.entries.firstOrNull { it.id == raw }?.let { return CarId.Tab(it) }
    if (raw.startsWith(BOOK_PREFIX)) {
        return raw.removePrefix(BOOK_PREFIX).takeIf(::isCarSlug)?.let { CarId.Book(it) }
    }
    if (raw.startsWith(COLLECTION_PREFIX)) {
        return raw.removePrefix(COLLECTION_PREFIX).takeIf(::isCarName)?.let { CarId.Collection(it) }
    }
    // A player queue id: "slug:track".
    val colon = raw.lastIndexOf(':')
    if (colon > 0) {
        val slug = raw.substring(0, colon)
        val num = raw.substring(colon + 1)
        if (isCarSlug(slug) && num.length in 1..4 && num.all { it in '0'..'9' }) {
            num.toInt().takeIf { it >= 1 }?.let { return CarId.Track(slug, it) }
        }
    }
    return null
}

// ---- What the tree holds ----

/** One entry the car shows: a folder, or a book that plays. */
data class CarNode(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val folder: Boolean,
    val slug: String? = null,
    val completion: CarCompletion? = null,
)

enum class CarProgress { NOT_PLAYED, PARTIAL, FULL }

/** The progress marks the car draws under a book. [percent] is 0 to 100. */
data class CarCompletion(val status: CarProgress, val percent: Double)

fun carCompletion(card: LanternCard): CarCompletion {
    val p = card.progress ?: return CarCompletion(CarProgress.NOT_PLAYED, 0.0)
    if (p.isFinished) return CarCompletion(CarProgress.FULL, 100.0)
    val fraction = card.listenProgress().first.coerceIn(0f, 1f)
    return if (fraction > 0f) CarCompletion(CarProgress.PARTIAL, fraction * 100.0) else CarCompletion(CarProgress.NOT_PLAYED, 0.0)
}

/** What the car can be shown right now. */
sealed interface CarState {
    /** Signed out, or a shared phone still at "Who's listening?". */
    data object NeedsChoice : CarState
    /** Signed in, but the library or the person's rules could not be read. [message] is ready to show. */
    data class Failed(val message: String) : CarState
    data class Ready(val view: ChildView, val cards: List<LanternCard>) : CarState
}

enum class CarFailure { SETUP_REQUIRED, BAD_VALUE, UNAVAILABLE, NOT_ALLOWED }

sealed interface CarOutcome<out T> {
    data class Ok<T>(val value: T) : CarOutcome<T>
    data class Fail(val kind: CarFailure, val message: String) : CarOutcome<Nothing>
}

/**
 * The books this person may see in the car, built from the same cards the phone shows: a child sees only what
 * their own library gives, a story lock leaves just that book, and a book that cannot play is left out.
 */
fun carVisibleCards(view: ChildView, cards: List<LanternCard>): List<LanternCard> {
    val onShelf = cards.filter { it.onShelf }
    return when (view) {
        ChildView.Open -> onShelf.filter { it.tracks.isNotEmpty() }
        ChildView.Shelf -> shelfList(onShelf, curated = true)
        is ChildView.Story -> listOfNotNull(storyCard(onShelf, view.slug))
    }
}

/** The tabs under the root; a car shows at most four. A story lock has none: its one book is the root's child. */
fun carTabs(view: ChildView): List<CarTab> = when (view) {
    ChildView.Open -> listOf(CarTab.CONTINUE, CarTab.UP_NEXT, CarTab.COLLECTIONS, CarTab.ALL)
    ChildView.Shelf -> listOf(CarTab.CONTINUE, CarTab.SHELF, CarTab.COLLECTIONS)
    is ChildView.Story -> emptyList()
}

fun carBookNode(card: LanternCard) = CarNode(
    id = carBookId(card.slug),
    title = card.title.take(200),
    subtitle = card.author.take(200).ifBlank { null },
    folder = false,
    slug = card.slug,
    completion = carCompletion(card),
)

private fun carFolderNode(id: String, title: String, subtitle: String? = null) = CarNode(id = id, title = title, subtitle = subtitle, folder = true)

/** The book the person listened to last (even a finished one), or null when nothing was started. */
fun carLastBook(visible: List<LanternCard>): LanternCard? =
    visible.filter { (it.progress?.updatedAt ?: 0.0) > 0.0 }.maxByOrNull { it.progress?.updatedAt ?: 0.0 }

private fun carTabBooks(tab: CarTab, visible: List<LanternCard>): List<LanternCard> = when (tab) {
    CarTab.CONTINUE -> continueListening(visible)
    CarTab.UP_NEXT -> upNextCards(visible)
    // The shelf is already in the order the parent chose.
    CarTab.SHELF -> visible
    CarTab.ALL -> filterLibraryCards(visible, "all", null, "all", "", "title")
    CarTab.COLLECTIONS -> emptyList()
}

private val failedNeedsChoice = CarOutcome.Fail(CarFailure.SETUP_REQUIRED, CAR_CHOOSE_TEXT)
private val failedBadId = CarOutcome.Fail(CarFailure.BAD_VALUE, CAR_BAD_REQUEST_TEXT)

/** Why the car gets nothing from a state, or null when it is ready. */
fun carStateFailure(state: CarState): CarOutcome.Fail? = when (state) {
    CarState.NeedsChoice -> failedNeedsChoice
    is CarState.Failed -> CarOutcome.Fail(CarFailure.UNAVAILABLE, state.message)
    is CarState.Ready -> null
}

/** Every child of a folder, before paging. An ID that is not a folder of this person's tree is a failure. */
fun carAllChildren(parent: CarId?, state: CarState): CarOutcome<List<CarNode>> {
    carStateFailure(state)?.let { return it }
    state as CarState.Ready
    val visible = carVisibleCards(state.view, state.cards)
    val tabs = carTabs(state.view)
    return when (parent) {
        null -> failedBadId
        CarId.Root -> CarOutcome.Ok(
            if (state.view is ChildView.Story) visible.map(::carBookNode)
            else tabs.map { carFolderNode(it.id, it.title) },
        )
        CarId.Recent -> CarOutcome.Ok(listOfNotNull(carLastBook(visible)).map(::carBookNode))
        is CarId.Tab -> when {
            parent.tab !in tabs -> failedBadId
            parent.tab == CarTab.COLLECTIONS -> CarOutcome.Ok(
                visible.byCollection().map { (name, list) ->
                    carFolderNode(carCollectionId(name), name, countText(list.size, "book"))
                },
            )
            else -> CarOutcome.Ok(carTabBooks(parent.tab, visible).map(::carBookNode))
        }
        is CarId.Collection -> {
            if (CarTab.COLLECTIONS !in tabs) failedBadId
            else visible.byCollection().firstOrNull { it.first == parent.name }
                ?.let { CarOutcome.Ok(it.second.map(::carBookNode)) } ?: failedBadId
        }
        is CarId.Book, is CarId.Track -> failedBadId
    }
}

/**
 * One page of a list: [page] counts from 0. A negative page or a page size below 1 is a bad request; a page past the
 * end is empty. The page size is capped at [CAR_MAX_PAGE_SIZE] whatever the car asks for.
 */
fun <T> carPageOf(all: List<T>, page: Int, pageSize: Int): List<T>? {
    if (page < 0 || pageSize < 1) return null
    val size = minOf(pageSize, CAR_MAX_PAGE_SIZE)
    val start = page.toLong() * size
    if (start >= all.size) return emptyList()
    return all.subList(start.toInt(), minOf(all.size.toLong(), start + size).toInt())
}

/** A page of a folder's children, or the failure. */
fun carChildren(parent: CarId?, state: CarState, page: Int, pageSize: Int): CarOutcome<List<CarNode>> {
    val all = when (val r = carAllChildren(parent, state)) {
        is CarOutcome.Fail -> return r
        is CarOutcome.Ok -> r.value
    }
    return carPageOf(all, page, pageSize)?.let { CarOutcome.Ok(it) } ?: failedBadId
}

/** The folder or book an ID names, for a "get item" request; null when this person's tree has no such thing. */
fun carItem(id: CarId?, state: CarState): CarOutcome<CarNode> {
    carStateFailure(state)?.let { return it }
    state as CarState.Ready
    val visible = carVisibleCards(state.view, state.cards)
    val tabs = carTabs(state.view)
    return when (id) {
        null -> failedBadId
        CarId.Root -> CarOutcome.Ok(carFolderNode(CAR_ROOT_ID, "Lantern"))
        CarId.Recent -> CarOutcome.Ok(carFolderNode(CAR_RECENT_ID, "Lantern"))
        is CarId.Tab -> if (id.tab in tabs) CarOutcome.Ok(carFolderNode(id.tab.id, id.tab.title)) else failedBadId
        is CarId.Collection ->
            if (CarTab.COLLECTIONS in tabs && visible.byCollection().any { it.first == id.name }) {
                CarOutcome.Ok(carFolderNode(carCollectionId(id.name), id.name))
            } else failedBadId
        is CarId.Book -> visible.firstOrNull { it.slug == id.slug }?.let { CarOutcome.Ok(carBookNode(it)) }
            ?: CarOutcome.Fail(CarFailure.BAD_VALUE, CAR_NOT_FOUND_TEXT)
        is CarId.Track -> failedBadId
    }
}

/** The IDs of every folder in this person's tree, for telling a car that its children changed. */
fun carFolderIds(state: CarState): List<String> {
    if (state !is CarState.Ready) return listOf(CAR_ROOT_ID)
    val visible = carVisibleCards(state.view, state.cards)
    val tabs = carTabs(state.view)
    val collections = if (CarTab.COLLECTIONS in tabs) visible.byCollection().map { carCollectionId(it.first) } else emptyList()
    return listOf(CAR_ROOT_ID, CAR_RECENT_ID) + tabs.map { it.id } + collections
}

/** A cheap summary of what the car would show, so a refresh that changed nothing is not announced. */
fun carFingerprint(state: CarState): Int = when (state) {
    CarState.NeedsChoice -> 1
    is CarState.Failed -> 2
    is CarState.Ready -> listOf(
        state.view,
        state.cards.map { c ->
            listOf(c.slug, c.title, c.author, c.coverUrl, c.tracks.size, c.inUpNext, c.onShelf, c.collections, c.isInProgress(), c.progress?.isFinished)
        },
    ).hashCode()
}

// ---- Search ----

/**
 * Search text from a car, made ready for matching: trimmed, spaces collapsed, lower case. "" for none; null when it
 * is too long or holds control characters (a bad request, not a search).
 */
fun cleanCarQuery(raw: String?): String? {
    if (raw == null) return ""
    val q = raw.trim()
    if (q.length > CAR_QUERY_MAX || q.any { it.isISOControl() }) return null
    return q.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ").lowercase(Locale.ROOT)
}

private fun searchRank(card: LanternCard, query: String): Int? {
    val title = card.title.lowercase(Locale.ROOT)
    val author = card.author.lowercase(Locale.ROOT)
    return when {
        title == query -> 0
        title.startsWith(query) -> 1
        title.split(' ', '-', ':').any { it.startsWith(query) } -> 2
        title.contains(query) -> 3
        query.split(' ').all { "$title $author".contains(it) } -> 4
        author.contains(query) -> 5
        else -> null
    }
}

/** Books whose title or author match [query] (already cleaned), best match first, then A to Z. */
fun carSearch(visible: List<LanternCard>, query: String): List<LanternCard> {
    if (query.isEmpty()) return emptyList()
    return visible.mapNotNull { c -> searchRank(c, query)?.let { it to c } }
        .sortedWith(compareBy<Pair<Int, LanternCard>> { it.first }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.second.title })
        .map { it.second }
}

// ---- Playing from the car ----

/** What a play request from a car asks for, once resolved to one of our books. */
sealed interface CarPlayTarget {
    data class Book(val slug: String) : CarPlayTarget
    /** "Play" with nothing named: the last book. */
    data object ResumeLast : CarPlayTarget
    data object NotFound : CarPlayTarget
}

/**
 * Turns a car's request into a book of ours. Only our own IDs count: a request that carries a link or details of
 * its own is read for its ID or search text alone, and the rest is never used. An ID wins over search text; with
 * neither, the last book resumes.
 */
fun carPlayTarget(mediaId: String?, searchQuery: String?, visible: List<LanternCard>): CarPlayTarget {
    if (!mediaId.isNullOrEmpty()) {
        return when (val id = parseCarId(mediaId)) {
            is CarId.Book -> CarPlayTarget.Book(id.slug)
            is CarId.Track -> CarPlayTarget.Book(id.slug)
            else -> CarPlayTarget.NotFound
        }
    }
    val q = cleanCarQuery(searchQuery) ?: return CarPlayTarget.NotFound
    if (q.isEmpty()) return CarPlayTarget.ResumeLast
    return carSearch(visible, q).firstOrNull()?.let { CarPlayTarget.Book(it.slug) } ?: CarPlayTarget.NotFound
}

/** A refusal for the car to show: which kind of error, and our plain sentence. Null when the book may start. */
fun carLaunchFailure(result: LaunchResult): Pair<CarFailure, String>? = when (result) {
    LaunchResult.Started -> null
    LaunchResult.SignedOut -> CarFailure.SETUP_REQUIRED to CAR_CHOOSE_TEXT
    is LaunchResult.Resting -> CarFailure.NOT_ALLOWED to restCopy(result.rest).message
    LaunchResult.NotFound -> CarFailure.BAD_VALUE to CAR_NOT_FOUND_TEXT
    is LaunchResult.NotAllowed -> CarFailure.NOT_ALLOWED to result.message
    LaunchResult.NotDownloaded -> CarFailure.UNAVAILABLE to CAR_NOT_DOWNLOADED_TEXT
    is LaunchResult.Failed -> CarFailure.UNAVAILABLE to result.message
}

// ---- Covers ----

private const val COVER_PATH = "/cover/"

/** The address of a book's cover for the car. It names only the book; the app's own provider answers it. */
fun carCoverUri(authority: String, slug: String): String? =
    if (isCarSlug(slug)) "content://$authority$COVER_PATH$slug" else null

/** The slug in a cover address of ours, or null for anything else (another host, a query, a path that climbs). */
fun parseCarCoverUri(uri: String?, authority: String): String? {
    if (uri == null || uri.length > 300) return null
    val prefix = "content://$authority$COVER_PATH"
    if (!uri.startsWith(prefix)) return null
    return uri.substring(prefix.length).takeIf(::isCarSlug)
}

/**
 * Whether a picture address may be handed to a controller that is not this app: nothing, or one of our own cover
 * addresses. A web address, a file path or anything carrying a token never leaves.
 */
fun isCarSafeArtwork(uri: String?, authority: String): Boolean = uri == null || parseCarCoverUri(uri, authority) != null
