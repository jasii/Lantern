package app.lantern.player

import androidx.media3.common.Player
import java.net.URI

/*
 * Casting to speakers and TVs: the rules that need no player and no network. The server side is `backend/cast.py`
 * and `backend/routes_cast.py`; the wording matches the web app (`frontend/src/lib/cast.ts`).
 */

/** How a child may cast: not at all, only to the devices the family ticked, or to any device. */
const val CAST_OFF = "off"
const val CAST_CHOSEN = "chosen"
const val CAST_ANY = "any"

/** The words for each choice, in the web order. */
val CAST_MODES: List<Pair<String, String>> = listOf(
    CAST_OFF to "Off",
    CAST_CHOSEN to "Only chosen devices",
    CAST_ANY to "Any device",
)

const val CAST_NO_DEVICES_HINT = "Add devices from the Lantern app on a phone at home."
const val CAST_NO_NEARBY_TEXT = "None of your devices are nearby."
const val CAST_ADD_DEVICES_HINT = "Be on your home Wi-Fi, with the speaker or TV switched on, to find it here."
const val CAST_OFFLINE_TEXT = "Connect to the internet to cast."

/** The line under the choices, as the web shows it. */
fun castModeHint(mode: String): String = when (mode) {
    CAST_CHOSEN -> "They can only play to the devices you tick."
    CAST_ANY -> "They can play to any speaker or TV they find."
    else -> "They can't play to speakers or TVs."
}

/** The mode from a saved value; anything unknown (an older server) is off. */
fun castModeOf(value: Any?): String = if (value == CAST_CHOSEN || value == CAST_ANY) value as String else CAST_OFF

/** A cast device by the ID the Cast framework gives it. Names change; the ID is what is trusted. */
data class CastDeviceInfo(val deviceId: String, val name: String)

/** The family's cast devices and the person's own choice, from `GET /api/cast/devices`. */
data class CastDevicesInfo(val adult: Boolean, val castMode: String, val devices: List<CastDeviceInfo>, val maxDevices: Int)

/**
 * What a person may cast to, as far as the app knows. [mode] is null while a child's rules have not loaded and
 * [allowedIds] is null while their device list has not loaded: for a child, not knowing means not allowed.
 */
data class CastRights(val adult: Boolean, val mode: String? = null, val allowedIds: Set<String>? = null)

/** Adults may cast to any device. */
val ADULT_CAST_RIGHTS = CastRights(adult = true)

/** Whether [deviceId] may be played to right now. A child needs the mode on and, for "chosen", the device on their list. */
fun castAllowed(rights: CastRights, deviceId: String?): Boolean {
    if (rights.adult) return true
    if (deviceId.isNullOrBlank()) return false
    return when (rights.mode) {
        CAST_ANY -> true
        CAST_CHOSEN -> rights.allowedIds?.contains(deviceId) == true
        else -> false
    }
}

/** What the cast button looks like for a person: nothing, Google's standard dialog, or our own list of allowed devices. */
enum class CastButtonKind { NONE, STANDARD, OWN_PICKER }

fun castButtonKind(available: Boolean, rights: CastRights): CastButtonKind = when {
    !available -> CastButtonKind.NONE
    rights.adult -> CastButtonKind.STANDARD
    rights.mode == CAST_ANY -> CastButtonKind.STANDARD
    rights.mode == CAST_CHOSEN -> CastButtonKind.OWN_PICKER
    else -> CastButtonKind.NONE
}

/**
 * The devices to offer a child in "chosen" mode: those found on the network whose ID is on their list, shown under
 * the name the family gave them, by name. Never matched by name.
 */
fun allowedNearby(nearby: List<CastDeviceInfo>, allowed: List<CastDeviceInfo>): List<CastDeviceInfo> {
    val names = allowed.associate { it.deviceId to it.name }
    return nearby.distinctBy { it.deviceId }
        .mapNotNull { n -> names[n.deviceId]?.let { CastDeviceInfo(n.deviceId, it.ifBlank { n.name }) } }
        .sortedBy { it.name.lowercase() }
}

/** The devices found on this Wi-Fi that the family has not added yet. */
fun addableDevices(nearby: List<CastDeviceInfo>, known: List<CastDeviceInfo>): List<CastDeviceInfo> {
    val ids = known.map { it.deviceId }.toSet()
    return nearby.distinctBy { it.deviceId }.filter { it.deviceId !in ids }.sortedBy { it.name.lowercase() }
}

/**
 * The device to introduce the cast button with: the first (by name) this person could use. Null once the
 * introduction was [shown] on this phone, so more devices never bring it back.
 */
fun introTarget(visible: List<CastDeviceInfo>, shown: Boolean): CastDeviceInfo? =
    if (shown) null else visible.minByOrNull { it.name.lowercase() }

/** The words for a refusal the server sends as a code (quiet hours, story lock, shelf), or null for any other text. */
fun castRefusalText(detail: String?): String? =
    if (detail?.trim() == "rest") "It's rest time, so nothing can play right now." else refusalMessage(detail)

/** The family's chosen devices that are still on the list, in the list's order (the server refuses an unknown one). */
fun knownChosen(chosen: List<String>, devices: List<CastDeviceInfo>): List<String> =
    devices.map { it.deviceId }.filter { it in chosen }

/** Ticks or unticks one device in the chosen list. */
fun toggleChosen(chosen: List<String>, deviceId: String, on: Boolean): List<String> =
    if (on) (if (deviceId in chosen) chosen else chosen + deviceId) else chosen.filter { it != deviceId }

// ---------------------------------------------------------------------------
// The server's answers, read from plain maps (the API layer turns its JSON into these)
// ---------------------------------------------------------------------------

/** One track of a cast session: the link is the address a cast device plays, relative to the server. */
data class CastTrackLink(val num: Int, val title: String, val duration: Double, val path: String, val contentType: String)

/** `POST /api/cast/sessions`: per-track links for one book, good for 12 hours. */
data class CastSessionInfo(
    val id: String,
    val expiresAtSec: Long,
    val title: String,
    val author: String,
    val tracks: List<CastTrackLink>,
    val coverPath: String?,
)

private val CAST_PATH = Regex("^/public/cast/[A-Za-z0-9_-]{43}/(?:[1-9][0-9]{0,3}|cover)$")

/** True for exactly the paths the server hands out for cast: `/public/cast/<token>/<track>` or `.../cover`. */
fun isCastPath(path: String?): Boolean = path != null && CAST_PATH.matches(path)

/**
 * True when [uri] is a full address of a cast link: http or https, no sign-in in it, no query or fragment, and a
 * path of the cast shape. Anything else (a normal Lantern address, a file, a link with a token header) is no cast link.
 */
fun isCastLink(uri: String?): Boolean {
    if (uri.isNullOrBlank()) return false
    val parsed = runCatching { URI(uri) }.getOrNull() ?: return false
    if (parsed.scheme != "http" && parsed.scheme != "https") return false
    if (parsed.userInfo != null || parsed.query != null || parsed.fragment != null || parsed.host.isNullOrBlank()) return false
    return isCastPath(parsed.rawPath)
}

/** The full address of a cast link, or null when [path] is not a cast path or [serverUrl] is not an http(s) address. */
fun castUrl(serverUrl: String, path: String?): String? {
    if (!isCastPath(path)) return null
    val base = serverUrl.trim().trimEnd('/')
    if (!(base.startsWith("http://") || base.startsWith("https://"))) return null
    return base + path
}

private fun Any?.asMap(): Map<*, *>? = this as? Map<*, *>

private fun Map<*, *>.text(key: String): String = (this[key] as? String).orEmpty()

private fun Map<*, *>.number(key: String): Double? = (this[key] as? Number)?.toDouble()

/** Reads a session answer; null when anything is missing or a link is not a cast link, so nothing odd is ever played. */
fun parseCastSession(root: Map<String, Any?>): CastSessionInfo? {
    val id = root.text("id").ifBlank { return null }
    val tracksIn = root["tracks"] as? List<*> ?: return null
    val tracks = tracksIn.map { raw ->
        val t = raw.asMap() ?: return null
        val path = t.text("url")
        if (!isCastPath(path)) return null
        val num = t.number("num")?.toInt()?.takeIf { it > 0 } ?: return null
        CastTrackLink(num, t.text("title").ifBlank { "Track $num" }, t.number("duration") ?: 0.0, path, t.text("contentType").ifBlank { return null })
    }
    if (tracks.isEmpty()) return null
    val cover = root["cover"].asMap()?.text("url")?.takeIf { it.isNotEmpty() }
    if (cover != null && !isCastPath(cover)) return null
    return CastSessionInfo(id, root.number("expiresAt")?.toLong() ?: 0L, root.text("title"), root.text("author"), tracks, cover)
}

/** Reads `GET /api/cast/devices`; an unknown mode is off. */
fun parseCastDevices(root: Map<String, Any?>): CastDevicesInfo {
    val list = (root["devices"] as? List<*>).orEmpty().mapNotNull { raw ->
        val d = raw.asMap() ?: return@mapNotNull null
        val id = d.text("deviceId").ifBlank { return@mapNotNull null }
        CastDeviceInfo(id, d.text("name").ifBlank { id })
    }
    return CastDevicesInfo(
        adult = root["adult"] == true,
        castMode = castModeOf(root["castMode"]),
        devices = list,
        maxDevices = root.number("maxDevices")?.toInt() ?: 50,
    )
}

/** A person's rights from their own rules and the device list the server gave them. A child with no answer yet gets none. */
fun castRightsOf(adult: Boolean, mode: String?, devices: List<CastDeviceInfo>?): CastRights =
    if (adult) ADULT_CAST_RIGHTS else CastRights(adult = false, mode = mode, allowedIds = devices?.map { it.deviceId }?.toSet())

// ---------------------------------------------------------------------------
// Items for a cast device
// ---------------------------------------------------------------------------

/** What one queue item for the receiver holds, before it becomes a player item. */
data class CastItemSpec(
    val mediaId: String,
    val url: String,
    val contentType: String,
    val title: String,
    val artist: String,
    val album: String,
    val coverUrl: String?,
    val durationMs: Long,
)

/** One item per track of the session, each its own file: positions are inside the track, with no clipping. Null if any link is not a cast link. */
fun castItemSpecs(slug: String, session: CastSessionInfo, serverUrl: String): List<CastItemSpec>? {
    val cover = session.coverPath?.let { castUrl(serverUrl, it) ?: return null }
    return session.tracks.map { t ->
        CastItemSpec(
            mediaId = "$slug:${t.num}",
            url = castUrl(serverUrl, t.path) ?: return null,
            contentType = t.contentType,
            title = t.title,
            artist = session.author,
            album = session.title,
            coverUrl = cover,
            durationMs = (t.duration * 1000).toLong().coerceAtLeast(0L),
        )
    }
}

/**
 * Where in the session's items a start request lands. [requestedIds] are the media ids of the phone's own items
 * and [startIndex] the one to start at. Null when the ids are of another book or the track is not in the session.
 */
fun castStartIndex(slug: String, requestedIds: List<String>, startIndex: Int, session: CastSessionInfo): Int? {
    if (requestedIds.isEmpty() || requestedIds.any { slugOfMediaId(it) != slug }) return null
    val wanted = parseMediaRef(requestedIds.getOrNull(startIndex.coerceAtLeast(0)))?.track ?: return null
    return session.tracks.indexOfFirst { it.num == wanted }.takeIf { it >= 0 }
}

// ---------------------------------------------------------------------------
// Requests that overtake each other, and links that run out
// ---------------------------------------------------------------------------

/** Numbers each request to the server; only the newest may change the player. Used on the main thread. */
class RequestGate {
    private var latest = 0L

    /** Starts a request and makes every earlier one stale. */
    fun next(): Long = ++latest

    /** Makes every request so far stale (the cast ended, or the person changed). */
    fun invalidate() {
        latest++
    }

    fun isCurrent(id: Long): Boolean = id == latest
}

/** A link is good for 12 hours; this much slack before that counts as run out. */
const val CAST_LINK_SLACK_SEC = 60L

/**
 * Whether a failed cast load should be answered with one new session: only when the links really are past their
 * time and a new one was not already made for this cast. [retried] is true after the single attempt, so it cannot loop.
 */
fun shouldRenewLink(retried: Boolean, nowSec: Long, expiresAtSec: Long): Boolean =
    !retried && expiresAtSec > 0 && nowSec + CAST_LINK_SLACK_SEC >= expiresAtSec

// ---------------------------------------------------------------------------
// Volume and speed on the receiver
// ---------------------------------------------------------------------------

/** The receiver's volume goes from 0 to this many steps in Media3 (`RemoteCastPlayer`). */
const val CAST_VOLUME_STEPS = 20

/** The most steps an account may set on the receiver: the phone's cap rule ([volumeCap]) on the receiver's scale. */
fun castStepsCap(maxVolume: Int): Int = (volumeCap(maxVolume) * CAST_VOLUME_STEPS + 0.001f).toInt()

/** The steps to bring the receiver down to when it is above the cap, or null when it is fine. */
fun castVolumeCorrection(currentSteps: Int, maxVolume: Int): Int? = castStepsCap(maxVolume).takeIf { currentSteps > it }

/** The volume buttons move the receiver 10% (two steps) at a time, never past the cap or below zero. */
fun castVolumeAfterPress(currentSteps: Int, up: Boolean, maxVolume: Int): Int =
    (currentSteps + if (up) 2 else -2).coerceIn(0, castStepsCap(maxVolume))

/** A receiver's volume in steps as a share of full, for the volume bar. */
fun castStepsToPct(steps: Int): Int = (steps.coerceIn(0, CAST_VOLUME_STEPS) * 100) / CAST_VOLUME_STEPS

/** The speed a receiver can play, kept in what it supports. */
fun castSpeed(requested: Float, min: Float, max: Float): Float = requested.coerceIn(min, max)

// ---------------------------------------------------------------------------
// Sleep timer on a cast device
// ---------------------------------------------------------------------------

/**
 * "End of chapter" on a cast device cannot use the local player's pause-at-end flag, so the app pauses at the
 * moment the receiver moves on by itself (or starts a repeating one-item book over), and stays at the start of the next chapter.
 */
fun pauseAtChapterEnd(choice: Int, casting: Boolean, transitionReason: Int): Boolean =
    casting && choice == SleepTimer.END_OF_CHAPTER &&
        (transitionReason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || transitionReason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)

// ---------------------------------------------------------------------------
// Moving between the phone and a device
// ---------------------------------------------------------------------------

/** What the phone was doing when playback moved to a device, so it can be picked up again at the same place. */
data class CastHandoff(
    val slug: String,
    val trackNum: Int,
    val positionMs: Long,
    val speed: Float,
    val playWhenReady: Boolean,
    /** The player's repeat mode, so a book that repeats keeps repeating on the other side. */
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
)

/** The handoff from the player's current item, or null when nothing of ours is loaded. */
fun castHandoffOf(
    mediaId: String?, positionMs: Long, speed: Float, playWhenReady: Boolean, repeatMode: Int = Player.REPEAT_MODE_OFF,
): CastHandoff? {
    val ref = parseMediaRef(mediaId) ?: return null
    return CastHandoff(ref.slug, ref.track, positionMs.coerceAtLeast(0L), speed, playWhenReady, repeatMode)
}

/** The index of the handoff's track among a card's tracks (0 when it is gone), so the phone starts there. */
fun handoffTrackIndex(handoff: CastHandoff, trackNums: List<Int>): Int = trackNums.indexOf(handoff.trackNum).coerceAtLeast(0)
