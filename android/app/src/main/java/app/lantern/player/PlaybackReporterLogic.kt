package app.lantern.player

/** A heartbeat goes out this often while a book plays online. */
const val HEARTBEAT_EVERY_MS = 8_000L

/** While a book plays, the rest rules are looked at again this often. */
const val REST_CHECK_EVERY_MS = 60_000L

/** The most the account's maximum volume lets the listener reach, as a share of full volume. */
private const val VOLUME_CEILING_PCT = 85

/** The book and track a player media id ("slug:track") points to. */
data class MediaRef(val slug: String, val track: Int)

/** Reads a media id made by `lanternMediaItems`; null for anything else. */
fun parseMediaRef(mediaId: String?): MediaRef? {
    val slug = slugOfMediaId(mediaId) ?: return null
    val track = mediaId?.substringAfterLast(':', "")?.toIntOrNull() ?: return null
    return MediaRef(slug, track)
}

/** What the reporter saw at one tick. [mediaId] is null while nothing is loaded. */
data class ReporterInput(
    val nowMs: Long,
    val signedInId: String?,
    val mediaId: String?,
    val playing: Boolean,
    val offline: Boolean,
    val heartbeatInFlight: Boolean = false,
    val restCheckInFlight: Boolean = false,
)

/**
 * What to do after one tick. [record] is the call for `Offline.recordTick`: the book and track, or null for the
 * "nothing is playing" call that closes an open stretch of listening. [stop] means pause, stop and clear the
 * queue because nobody, or somebody else, is signed in. [userChanged] is true when the signed-in person differs
 * from the last tick. [heartbeat] and [checkRest] are only set when that work should start now.
 */
data class ReporterDecision(
    val userChanged: Boolean,
    val stop: Boolean,
    val record: MediaRef?,
    val heartbeat: MediaRef?,
    val checkRest: Boolean,
)

/**
 * The reporter's timing and ownership rules, without any player or network. One heartbeat per
 * [HEARTBEAT_EVERY_MS] while playing online, and only under the person who started the playback; listening is
 * never recorded for someone else.
 */
class ReporterMachine {
    private var lastUser: String? = null
    private var owner: String? = null
    private var lastBeatMs: Long? = null
    private var restBaseMs: Long? = null

    /** Who started the playback now going, or null when nothing is loaded. */
    val ownerId: String? get() = owner

    fun step(input: ReporterInput): ReporterDecision {
        val userChanged = input.signedInId != lastUser
        lastUser = input.signedInId
        val ref = parseMediaRef(input.mediaId)
        if (ref == null) {
            owner = null
            restBaseMs = null
            return ReporterDecision(userChanged, stop = false, record = null, heartbeat = null, checkRest = false)
        }
        if (owner == null) owner = input.signedInId
        if (input.signedInId == null || owner != input.signedInId) {
            owner = null
            restBaseMs = null
            return ReporterDecision(userChanged, stop = true, record = null, heartbeat = null, checkRest = false)
        }
        var beat: MediaRef? = null
        val last = lastBeatMs
        if (input.playing && !input.offline && !input.heartbeatInFlight && (last == null || input.nowMs - last >= HEARTBEAT_EVERY_MS)) {
            beat = ref
            lastBeatMs = input.nowMs
        }
        var check = false
        if (input.playing) {
            val base = restBaseMs ?: input.nowMs.also { restBaseMs = it }
            if (!input.restCheckInFlight && input.nowMs - base >= REST_CHECK_EVERY_MS) {
                check = true
                restBaseMs = input.nowMs
            }
        } else {
            restBaseMs = null
        }
        return ReporterDecision(userChanged, stop = false, record = ref, heartbeat = beat, checkRest = check)
    }
}

/** The share of full volume an account may reach: its maximum, never above 85%. */
fun volumeCap(maxVolume: Int): Float = maxVolume.coerceIn(0, 100).coerceAtMost(VOLUME_CEILING_PCT) / 100f

/**
 * The volume a book starts at without a screen. A different person gets their own cap; the same person
 * keeps a volume they already lowered and is only ever brought down to the cap, never up.
 */
fun volumeOnStart(current: Float, cap: Float, userChanged: Boolean): Float =
    if (userChanged) cap else minOf(current, cap)

/**
 * Finds the card for [slug] by asking each source in turn (the registry, the offline store, then the library);
 * the first one that has it wins and a source that throws counts as not having it.
 */
suspend fun lookupCard(slug: String, sources: List<suspend (String) -> LanternCard?>): LanternCard? {
    for (source in sources) {
        val card = runCatching { source(slug) }.getOrNull()
        if (card != null) return card
    }
    return null
}

/** The session id prefix of this device. */
fun sessionPrefix(television: Boolean): String = if (television) "tv-" else "android-"

/** How often the reporter ticks: the phone every half second, the TV every second, as the screens did. */
fun reporterTickMs(television: Boolean): Long = if (television) 1_000L else 500L
