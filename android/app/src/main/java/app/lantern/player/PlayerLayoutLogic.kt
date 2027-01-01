package app.lantern.player

/**
 * Which controls the player shows for a profile. A layout is a preset name plus boolean flags; presets are only
 * flag sets (the values mirror backend/player_layout.py). Play/pause, the title and the error row always show.
 */
data class PlayerLayout(
    val preset: String = PLAYER_PRESET_STANDARD,
    val showScrubber: Boolean = true,
    /** False shows the progress bar read-only. */
    val canSeek: Boolean = true,
    val showPrevNext: Boolean = true,
    val showVolume: Boolean = true,
    val showSpeed: Boolean = true,
    val showRepeat: Boolean = true,
    val showSleep: Boolean = true,
    val showTrackList: Boolean = true,
    val showTrackIcon: Boolean = true,
) {
    /** The driving preset swaps in very large touch targets. */
    val large: Boolean get() = preset == PLAYER_PRESET_DRIVING

    fun flag(key: PlayerFlag): Boolean = when (key) {
        PlayerFlag.SCRUBBER -> showScrubber
        PlayerFlag.CAN_SEEK -> canSeek
        PlayerFlag.PREV_NEXT -> showPrevNext
        PlayerFlag.VOLUME -> showVolume
        PlayerFlag.SPEED -> showSpeed
        PlayerFlag.REPEAT -> showRepeat
        PlayerFlag.SLEEP -> showSleep
        PlayerFlag.TRACK_LIST -> showTrackList
        PlayerFlag.TRACK_ICON -> showTrackIcon
    }

    fun withFlag(key: PlayerFlag, on: Boolean): PlayerLayout = when (key) {
        PlayerFlag.SCRUBBER -> copy(showScrubber = on)
        PlayerFlag.CAN_SEEK -> copy(canSeek = on)
        PlayerFlag.PREV_NEXT -> copy(showPrevNext = on)
        PlayerFlag.VOLUME -> copy(showVolume = on)
        PlayerFlag.SPEED -> copy(showSpeed = on)
        PlayerFlag.REPEAT -> copy(showRepeat = on)
        PlayerFlag.SLEEP -> copy(showSleep = on)
        PlayerFlag.TRACK_LIST -> copy(showTrackList = on)
        PlayerFlag.TRACK_ICON -> copy(showTrackIcon = on)
    }
}

const val PLAYER_PRESET_STANDARD = "standard"
const val PLAYER_PRESET_SIMPLE = "simple"
const val PLAYER_PRESET_DRIVING = "driving"
const val PLAYER_PRESET_BEDTIME = "bedtime"
const val PLAYER_PRESET_CUSTOM = "custom"

/** The flags in the order the editor lists them; [key] is the JSON name the server uses. */
enum class PlayerFlag(val key: String, val label: String, val hint: String) {
    SCRUBBER("showScrubber", "Progress bar", "Shows how far along the track is"),
    CAN_SEEK("canSeek", "Drag to skip", "Off keeps the progress bar read-only"),
    PREV_NEXT("showPrevNext", "Previous and next", "Skip between tracks"),
    VOLUME("showVolume", "Volume", "Volume up and down buttons"),
    SPEED("showSpeed", "Speed", "Playback speed for stories"),
    REPEAT("showRepeat", "Repeat", "Loop the track or the whole card"),
    SLEEP("showSleep", "Sleep timer", "Stop playing after a while"),
    TRACK_LIST("showTrackList", "Track list", "Pick any track from the list"),
    TRACK_ICON("showTrackIcon", "Picture", "The pixel icon of the track"),
}

class PlayerPreset(val id: String, val label: String, val hint: String, val layout: PlayerLayout)

val PLAYER_PRESETS: List<PlayerPreset> = listOf(
    PlayerPreset(PLAYER_PRESET_STANDARD, "Standard", "Everything on", PlayerLayout()),
    PlayerPreset(
        PLAYER_PRESET_SIMPLE, "Simple", "Big buttons and a read-only progress bar",
        PlayerLayout(PLAYER_PRESET_SIMPLE, canSeek = false, showVolume = false, showSpeed = false, showRepeat = false, showSleep = false, showTrackList = false),
    ),
    PlayerPreset(
        PLAYER_PRESET_DRIVING, "Driving", "Huge play, previous and next, nothing else",
        PlayerLayout(
            PLAYER_PRESET_DRIVING, showScrubber = false, canSeek = false, showVolume = false, showSpeed = false, showRepeat = false,
            showSleep = false, showTrackList = false, showTrackIcon = false,
        ),
    ),
    PlayerPreset(
        PLAYER_PRESET_BEDTIME, "Bedtime", "Play, sleep timer and a read-only progress bar",
        PlayerLayout(PLAYER_PRESET_BEDTIME, canSeek = false, showPrevNext = false, showSpeed = false, showRepeat = false, showTrackList = false, showVolume = false),
    ),
)

/** The standard layout: what an older server (no `playerLayout`) or an unknown value means. */
val STANDARD_PLAYER_LAYOUT = PlayerLayout()

private fun presetById(id: String?): PlayerPreset? = PLAYER_PRESETS.firstOrNull { it.id == id }

/**
 * Builds the layout from a preset name and flag overrides read from the server's answer: the preset's flags, then
 * any flag present in [flags]. An unknown or missing preset counts as standard; "custom" starts from standard.
 */
fun resolvePlayerLayout(preset: String?, flags: Map<String, Boolean>): PlayerLayout {
    val known = preset == PLAYER_PRESET_CUSTOM || presetById(preset) != null
    val id = if (known) preset!! else PLAYER_PRESET_STANDARD
    var out = (presetById(id)?.layout ?: STANDARD_PLAYER_LAYOUT).copy(preset = id)
    PlayerFlag.entries.forEach { f -> flags[f.key]?.let { out = out.withFlag(f, it) } }
    return out
}

/** Choosing a preset fills all the flags. */
fun applyPlayerPreset(id: String): PlayerLayout = presetById(id)?.layout ?: STANDARD_PLAYER_LAYOUT.copy(preset = PLAYER_PRESET_CUSTOM)

/** Toggling any flag moves the layout to Custom, or back to a preset when the flags match one exactly. */
fun togglePlayerFlag(layout: PlayerLayout, key: PlayerFlag, on: Boolean): PlayerLayout {
    val next = layout.withFlag(key, on)
    val match = PLAYER_PRESETS.firstOrNull { it.layout.copy(preset = next.preset) == next }
    return next.copy(preset = match?.id ?: PLAYER_PRESET_CUSTOM)
}

/** The body of a save: the preset and every flag, so what is stored is exactly what the editor shows. */
fun playerLayoutBody(layout: PlayerLayout): Map<String, Any> =
    mutableMapOf<String, Any>("preset" to layout.preset).apply { PlayerFlag.entries.forEach { put(it.key, layout.flag(it)) } }

/** In the editor, "Drag to skip" means nothing while the progress bar is hidden. */
fun flagApplies(layout: PlayerLayout, key: PlayerFlag): Boolean = key != PlayerFlag.CAN_SEEK || layout.showScrubber
