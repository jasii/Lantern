package app.lantern.player

/** How a start without a screen ended. */
sealed interface LaunchResult {
    data object Started : LaunchResult
    data object SignedOut : LaunchResult
    data class Resting(val rest: Rest) : LaunchResult
    data object NotFound : LaunchResult
    /** A child's shelf or story lock keeps this book out; [message] is ready to show. */
    data class NotAllowed(val message: String) : LaunchResult
    /** Offline, and this book is not on the device. */
    data object NotDownloaded : LaunchResult
    data class Failed(val message: String) : LaunchResult
}

/** What the launcher learned before deciding. */
data class LaunchFacts(
    val signedIn: Boolean,
    /** The card as the library (or the downloads, offline) has it; null when it is not there. */
    val card: LanternCard?,
    /** Set when the library could not be loaded at all (not a connection problem: that falls back to downloads). */
    val loadFailure: String? = null,
    val rest: Rest? = null,
    /** A child's rules; null for an adult. */
    val childRules: ChildLimits? = null,
    /** The books the library listed, which for a curated child is the shelf. */
    val shelfSlugs: Set<String> = emptySet(),
    val offline: Boolean = false,
    val downloaded: Boolean = false,
    val trackIdx: Int? = null,
    val posMs: Long? = null,
)

/** The outcome of [planLaunch]: play from a track and position, or end with a [LaunchResult]. */
sealed interface LaunchPlan {
    data class Go(val trackIdx: Int, val posMs: Long) : LaunchPlan
    data class End(val result: LaunchResult) : LaunchPlan
}

/**
 * Whether a book may start without a screen, in the order the screens check: signed in, resting, then the
 * book itself (shelf and story lock, then offline availability).
 */
fun planLaunch(slug: String, facts: LaunchFacts): LaunchPlan {
    fun end(r: LaunchResult) = LaunchPlan.End(r)
    if (!facts.signedIn) return end(LaunchResult.SignedOut)
    facts.rest?.let { return end(LaunchResult.Resting(it)) }
    val refusal = refusalAfterFailure(slug, facts.childRules, facts.shelfSlugs)
    val card = facts.card
    if (card == null) {
        if (refusal != null) return end(LaunchResult.NotAllowed(refusal))
        facts.loadFailure?.let { return end(LaunchResult.Failed(it)) }
        return end(if (facts.offline) LaunchResult.NotDownloaded else LaunchResult.NotFound)
    }
    if (refusal != null) return end(LaunchResult.NotAllowed(refusal))
    if (card.tracks.isEmpty()) return end(LaunchResult.NotFound)
    if (facts.offline && !facts.downloaded) return end(LaunchResult.NotDownloaded)
    val (idx, pos) = launchStart(card, facts.trackIdx, facts.posMs)
    return LaunchPlan.Go(idx, pos)
}

/**
 * Where to start: the track and position asked for (a track alone starts at its beginning), else where the
 * person left off. A track number outside the book falls back to the saved place.
 */
fun launchStart(card: LanternCard, trackIdx: Int?, posMs: Long?): Pair<Int, Long> {
    if (trackIdx != null && trackIdx in card.tracks.indices) return trackIdx to (posMs ?: 0L).coerceAtLeast(0L)
    return card.resumePoint()
}
