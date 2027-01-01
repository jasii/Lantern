package app.lantern.player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "Keep my shelf on this phone": reads the signed-in person's library, picks what to keep with [planShelfSync],
 * and adds or removes auto-saved books. Only the person who is signed in when it starts; it stops the moment
 * somebody else is. It runs from [OfflineSync] (after listening is synced) and soon after the shelf, Up Next or
 * the setting change while the app is open.
 */
object ShelfSync {
    private val running = Mutex()
    private val again = AtomicBoolean(false)

    /** Returns whether a run finished. A request that arrives during a run makes it go round once more. */
    suspend fun run(api: LanternApi, offline: Offline): Boolean = withContext(Dispatchers.IO) {
        if (!running.tryLock()) {
            again.set(true)
            return@withContext false
        }
        try {
            var done: Boolean
            do {
                again.set(false)
                done = runOnce(api, offline)
            } while (again.get())
            done
        } finally {
            running.unlock()
        }
    }

    private suspend fun runOnce(api: LanternApi, offline: Offline): Boolean {
        val saved = api.savedUser ?: return false
        if (api.token == null) return false
        val uid = saved.id
        fun same() = sameShelfPerson(uid, offline.currentUserId(), api.signedInUserId)
        if (!same() || !offline.shelfOn) return false
        val adult = saved.role != "kid"
        val manifest = offline.manifest ?: return false
        if (!shelfSyncActive(offline.shelfOn, adult, manifest.mode)) return false

        // Without a connection the "library" is only the downloaded books, which says nothing about the shelf.
        val library = api.fetchLibrary().getOrNull()
        if (library == null || ConnectionState.offline || !same()) return false
        var view: ChildView = ChildView.Open
        if (!adult) {
            val me = api.fetchMe().getOrNull()
            if (me == null || ConnectionState.offline || !same()) return false
            view = childView(saved.role, me.childRules)
        }
        val candidates = shelfCandidates(view, library)
        val rules = manifest.rules
        val allowed = candidates.filter { canDownload(adult, manifest.mode, manifest.versions.keys, it.slug, rules) }
        val snap = offline.shelfSnapshot()
        val byAnyone = offline.handSavedByAnyone()
        val plan = planShelfSync(
            ShelfSyncInput(
                wanted = allowed.map { ShelfWant(it.slug, estimateBookBytes(manifest.sizes[it.slug], it)) },
                autoSaved = snap.auto,
                handSavedHere = snap.saved - snap.auto.keys,
                handSavedByAnyone = byAnyone,
                dismissed = snap.dismissed,
                playing = offline.playingSlug(),
                unsynced = offline.unsyncedSlugs(),
                limitBytes = shelfLimitBytes(offline.shelfGb),
                freeBytes = offline.freeBytes(),
                trusted = shelfReadTrusted(true, view, library.size, candidates.size),
            )
        )
        if (!same()) return false
        plan.remove.forEach { slug ->
            if (!same()) return false
            offline.removeAuto(slug)
        }
        val byslug = allowed.associateBy { it.slug }
        for (slug in plan.add) {
            // Switched off while books were being added: stop, or they would come back after "Remove them".
            if (!same() || !offline.shelfOn) return false
            val card = byslug[slug] ?: continue
            // One book that cannot be fetched (the server refused it) does not stop the others.
            offline.download(api, slug, CardMeta.of(card), auto = true)
        }
        if (!same()) return false
        offline.undismiss(plan.undismiss)
        if (offline.shelfOn) offline.noteShelfDidntFit(plan.didntFit.size)
        return true
    }
}
