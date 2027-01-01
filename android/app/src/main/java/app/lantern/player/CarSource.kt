package app.lantern.player

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import androidx.media3.session.MediaSession
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Whether a person has been chosen on this launch of the app. A home device shows "Who's listening?" on every
 * launch (the screens keep that in `profileChosen`), so a process with no screen, such as the playback service
 * started by a car, must not take the person left over from an earlier launch as the one listening. The screens
 * mirror their state here; it is false until one of them says otherwise.
 */
object ProfileChoice {
    @Volatile
    var chosen: Boolean = false
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun set(value: Boolean) {
        if (chosen == value) return
        chosen = value
        listeners.forEach { it() }
    }

    fun listen(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun unlisten(listener: () -> Unit) {
        listeners.remove(listener)
    }
}

/**
 * What the car shows, read from the same library the phone shows. Kept for a short while so the several calls a
 * car makes while browsing share one load; a change of person, a new picker state or a library that changed
 * clears it. No sign-in token or server address is kept here, only cards.
 */
class CarSource private constructor(context: Context) {
    companion object {
        private const val FRESH_MS = 20_000L

        @Volatile private var shared: CarSource? = null

        /** The instance if the car side was ever used in this process; never creates one. */
        fun peek(): CarSource? = shared

        fun shared(context: Context): CarSource =
            shared ?: synchronized(this) { shared ?: CarSource(context.applicationContext).also { shared = it } }
    }

    private val app = context.applicationContext
    private val api = LanternApi.shared(app)
    private val mutex = Mutex()

    private class Cached(val userId: String, val state: CarState.Ready, val at: Long)

    @Volatile private var cached: Cached? = null

    private val changeListeners = CopyOnWriteArrayList<() -> Unit>()

    /** Called (on any thread) when what the car shows may have changed. */
    fun onChanged(listener: () -> Unit) {
        changeListeners.add(listener)
    }

    fun removeOnChanged(listener: () -> Unit) {
        changeListeners.remove(listener)
    }

    private fun notifyChanged() = changeListeners.forEach { it() }

    /** The next [state] call reads the library again. */
    fun invalidate() {
        cached = null
    }

    /** Whether the car may see anything: signed in, and not waiting at "Who's listening?". */
    fun accessOpen(): Boolean {
        val user = api.savedUser
        val signedIn = user != null && api.signedInUserId == user.id
        return carAccessOpen(signedIn, homeDevice = api.familyToken != null, personChosen = ProfileChoice.chosen)
    }

    /** The signed-in person's id while the car has access, else null. */
    fun personId(): String? = if (accessOpen()) api.signedInUserId else null

    /**
     * The library as the car may see it. The picker rule and sign-in are checked on every call, before anything is
     * served from memory.
     */
    suspend fun state(): CarState {
        if (!accessOpen()) return CarState.NeedsChoice
        val user = api.savedUser ?: return CarState.NeedsChoice
        fresh(user.id)?.let { return it }
        return mutex.withLock {
            if (!accessOpen() || api.signedInUserId != user.id) return@withLock CarState.NeedsChoice
            fresh(user.id)?.let { return@withLock it }
            load(user)
        }
    }

    private fun fresh(userId: String): CarState.Ready? =
        cached?.takeIf { it.userId == userId && System.currentTimeMillis() - it.at < FRESH_MS }?.state

    private suspend fun load(user: LanternUser): CarState {
        val library = api.fetchLibrary()
        if (library.exceptionOrNull() is SessionExpired) return CarState.NeedsChoice
        val cards = library.getOrNull() ?: return CarState.Failed(friendlyError(library.exceptionOrNull()))
        var rules: ChildLimits? = null
        if (user.role == "kid") {
            // A child with no answer about their rules gets nothing: unknown rules are not "no rules".
            val me = api.fetchMe()
            if (me.exceptionOrNull() is SessionExpired) return CarState.NeedsChoice
            val info = me.getOrNull() ?: return CarState.Failed(friendlyError(me.exceptionOrNull()))
            rules = info.childRules
        }
        // The person changed while this loaded: whatever was read belongs to somebody else.
        if (!accessOpen() || api.signedInUserId != user.id) return CarState.NeedsChoice
        val state = CarState.Ready(childView(user.role, rules), cards)
        cached = Cached(user.id, state, System.currentTimeMillis())
        return state
    }

    /**
     * The phone loaded the library (a refresh, a pull): when it differs from what the car last saw, the car's copy is
     * dropped and listeners are told. [all] loads (a parent's "all books" view) are never what a car may see.
     */
    fun libraryLoaded(userId: String?, cards: List<LanternCard>, all: Boolean) {
        if (all || userId == null) return
        val last = cached ?: return
        if (last.userId != userId) return
        val changed = carFingerprint(last.state) != carFingerprint(CarState.Ready(last.state.view, cards))
        if (changed) {
            cached = null
            notifyChanged()
        }
    }

    /** The person changed, signed out or chose at the picker: everything the car saw is stale. */
    fun personChanged() {
        cached = null
        notifyChanged()
    }

    // ---- Android Auto is a system app? ----

    fun androidAutoIsSystemApp(): Boolean = isSystemApp(app, ANDROID_AUTO_PACKAGE)
}

/** True when [pkg] is installed as part of the system (or an update of a system app). Missing counts as no. */
fun isSystemApp(context: Context, pkg: String): Boolean = try {
    @Suppress("DEPRECATION")
    val info = context.packageManager.getApplicationInfo(pkg, 0)
    info.flags and ApplicationInfo.FLAG_SYSTEM != 0
} catch (_: PackageManager.NameNotFoundException) {
    false
} catch (_: RuntimeException) {
    false
}

/** What the system says about a controller, as the rule in [carCallerAllowed] wants it. */
fun MediaSession.ControllerInfo.carCaller(context: Context): CarCaller {
    val owned = try {
        context.packageManager.getPackagesForUid(uid)?.contains(packageName) == true
    } catch (_: RuntimeException) {
        false
    }
    return CarCaller(packageName = packageName, trusted = isTrusted, uidHasPackage = owned)
}

/** The one place the rule is applied to a real controller. */
fun carControllerAllowed(context: Context, source: CarSource, controller: MediaSession.ControllerInfo): Boolean {
    val own = context.packageName
    // Own app and trusted callers never need the package-manager lookups below.
    if (controller.packageName == own || controller.isTrusted) return true
    return carCallerAllowed(controller.carCaller(context), own, source.androidAutoIsSystemApp())
}

/** The authority of the cover provider. */
fun coverAuthority(context: Context) = "${context.packageName}.covers"

/** The cover address of a book as a Uri, or null when the slug is not valid. */
fun coverUriFor(context: Context, slug: String): Uri? = carCoverUri(coverAuthority(context), slug)?.let(Uri::parse)

/**
 * Read permission on covers, given to the package of a connected controller and taken back when it disconnects,
 * when the person changes, or when the service ends. Nobody else can open a cover.
 */
object CoverGrants {
    private const val MAX_PER_PACKAGE = 600
    private val lock = Any()
    private val granted = HashMap<String, MutableSet<Uri>>()

    fun grant(context: Context, pkg: String, uri: Uri) {
        synchronized(lock) {
            val set = granted.getOrPut(pkg) { mutableSetOf() }
            if (uri in set) return
            if (set.size >= MAX_PER_PACKAGE) revokeLocked(context, pkg)
            runCatching { context.grantUriPermission(pkg, uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                .onSuccess { granted.getOrPut(pkg) { mutableSetOf() }.add(uri) }
        }
    }

    fun revokePackage(context: Context, pkg: String) = synchronized(lock) { revokeLocked(context, pkg) }

    fun revokeAll(context: Context) = synchronized(lock) { granted.keys.toList().forEach { revokeLocked(context, it) } }

    private fun revokeLocked(context: Context, pkg: String) {
        granted.remove(pkg)?.forEach { uri ->
            runCatching { context.revokeUriPermission(pkg, uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }
}
