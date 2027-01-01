package app.lantern.player

data class LanternUser(
    val id: String,
    val username: String,
    val role: String,
    val maxVolume: Int,
    /** Runs the server (uploads, system). `role` is admin|parent|kid; "admin" is the server admin. */
    val serverAdmin: Boolean = role == "admin",
    /** Which player controls this profile gets; standard when the server sends none. */
    val playerLayout: PlayerLayout = STANDARD_PLAYER_LAYOUT,
    /** Emoji or word, colour and photo address (full URL) of this profile; null when the server sends none. */
    val avatar: String? = null,
    val color: String? = null,
    val avatarUrl: String? = null,
    /** The family's "add cards" setting (off, ask or auto); null when the server has not said. */
    val addCards: String? = null,
)

data class LanternTrack(
    val num: Int,
    val title: String,
    val duration: Double,
    val iconUrl: String?,
    val audioUrl: String,
    /** Chapter tracks only: the part of the file this track covers, in seconds. Null for a whole-file track. */
    val startSec: Double? = null,
    val endSec: Double? = null,
    /** Set when a server admin renamed the track: the title it had before. */
    val originalTitle: String? = null,
    /** The icon is the automatic number icon, so there is nothing to remove. */
    val iconDefault: Boolean = false,
    /** A server admin chose this icon, so removing it brings the card's own icon back. */
    val iconChosen: Boolean = false,
)

enum class AppThemeMode(val label: String) {
    LIGHT("Light"),
    DARK("Dark"),
    NIGHT("Night"),
    AMOLED("AMOLED");

    companion object {
        /** Parses a saved value. "AMOLED" is its own theme again; unknown values fall back to Light. */
        fun fromSaved(saved: String?): AppThemeMode =
            entries.firstOrNull { it.name == saved?.uppercase() } ?: LIGHT
    }
}

data class LanternProgress(
    val trackNum: Int,
    val positionSec: Double,
    val totalSec: Double,
    val isFinished: Boolean,
    val updatedAt: Double = 0.0,
)

data class LanternCard(
    val slug: String,
    val archiveName: String,
    val archiveSize: Long,
    val title: String,
    val author: String,
    val cardId: String,
    val category: String,
    val languages: String,
    val description: String,
    val coverUrl: String?,
    val tracks: List<LanternTrack>,
    val progress: LanternProgress? = null,
    val playCount: Int = 0,
    val totalListenSec: Double = 0.0,
    val totalDurationSec: Double = 0.0,
    val addedAt: Double = 0.0,
    val inUpNext: Boolean = false,
    val collections: List<String> = emptyList(),
    val version: String = "",
    /** False only in the "More books" list, for books a parent has not put on this child's shelf. */
    val onShelf: Boolean = true,
    /** The tracks are chapters of one file (see `startSec`/`endSec`), not separate files. */
    val chapterTracks: Boolean = false,
    /** The age range the card says it is for ("4-7"), or "". */
    val age: String = "",
    /** "audiobookshelf" for a book from an Audiobookshelf server, "" for an uploaded card. */
    val source: String = "",
    /** Where the original .7z can be fetched ("" for Audiobookshelf books and offline copies). */
    val downloadUrl: String = "",
    val thumbUrl: String? = null,
    /** How many dB louder (+) or quieter (-) the book plays to even out the volume; 0 when the server sent none. */
    val gainDb: Double = 0.0,
    /** When the track order last changed, or null when it never has. */
    val tracksChangedAt: Double? = null,
    /** Edits show on top of the stored .7z, so a download offers both. False from a server that doesn't say. */
    val hasEdits: Boolean = false,
)

/** Only Audiobookshelf cards can change their track icons and be exported as a card file. */
fun LanternCard.isAbs(): Boolean = source == "audiobookshelf"

/** Fast scaled-down thumbnail for grids/lists, falling back to full-resolution [coverUrl]. */
fun LanternCard.displayCoverUrl(): String? = thumbUrl ?: coverUrl

fun LanternCard.coverFileName(): String =
    "${title.replace(Regex("[\\\\/:*?\"<>|]+"), "_").trim().ifEmpty { slug }}.jpg"

/** Base language codes: "['es-es', 'es-419']" gives [es]. */
fun LanternCard.languageCodes(): List<String> =
    languages.replace(Regex("[\\[\\]'\"]"), "")
        .split(Regex("[\\s,;/]+"))
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() && it != "null" && it != "none" }
        .map {
            when (it) {
                "english" -> "en"
                "spanish", "español", "espanol" -> "es"
                else -> it.split('-', '_').first()
            }
        }
        .filter { it.isNotEmpty() }
        .distinct()

fun LanternCard.languageTags(): List<String> {
    val codes = languageCodes()
    return listOf("en", "es").filter { it in codes }.map { it.uppercase() }
}

fun languageLabel(code: String): String = when (code) {
    "all" -> "All Languages"
    "en" -> "English"
    "es" -> "Spanish"
    else -> code.uppercase()
}

/** Collections by name, each with its cards in title order. */
fun List<LanternCard>.byCollection(): List<Pair<String, List<LanternCard>>> =
    flatMap { card -> card.collections.map { it to card } }
        .groupBy({ it.first }, { it.second })
        .map { (name, list) -> name to list.sortedBy { it.title.lowercase() } }
        .sortedBy { it.first.lowercase() }

data class LiveStreamInfo(
    val sessionId: String,
    val username: String,
    val cardTitle: String,
    val trackNum: Int,
    val trackTitle: String,
    val clientName: String,
    val ipAddress: String,
    val positionSec: Double,
    val durationSec: Double,
    val state: String,
    val userId: String = "",
    val families: List<String> = emptyList(),
)

data class ActivityLogInfo(
    val id: Long,
    val timestamp: Double,
    val username: String,
    val eventType: String,
    val cardTitle: String,
    val clientName: String,
    val ipAddress: String,
    val userId: String = "",
    val families: List<String> = emptyList(),
)

/** Stories books are the only ones that may play faster or slower than 1x. */
fun LanternCard.isStories(): Boolean = category.equals("stories", ignoreCase = true)

/** Preset speeds: the quick chips in the speed control and the steps the TV cycles through. */
val PLAYBACK_SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)

/** Fraction of the book listened (0..1) and seconds left, from the tracks before the current one. */
fun LanternCard.listenProgress(): Pair<Float, Double> {
    val p = progress ?: return 0f to 0.0
    val total = tracks.sumOf { it.duration }.takeIf { it > 0 } ?: totalDurationSec.takeIf { it > 0 } ?: p.totalSec
    val listened = (tracks.filter { it.num < p.trackNum }.sumOf { it.duration } + p.positionSec).coerceIn(0.0, total.coerceAtLeast(0.0))
    return (if (total > 0) (listened / total).toFloat() else 0f) to (total - listened)
}

fun formatLeft(sec: Double): String {
    val m = (sec / 60).toInt()
    if (m < 1) return "under 1 m left"
    val h = m / 60
    return if (h > 0) "$h h ${m % 60} m left" else "$m m left"
}

data class RecapStatus(
    val inSeason: Boolean,
    val enabled: Boolean,
    val dismissed: Boolean,
    val eligible: Boolean,
    val show: Boolean,
    val year: Int,
    /** False while the server admin has the Recap off or its AI isn't set up: there is nothing to turn on then. */
    val available: Boolean = true,
) {
    /** December, enabled and eligible, but hidden by the user: offer to bring it back. */
    val canRestore get() = inSeason && enabled && eligible && dismissed
}

data class RecapBook(val title: String, val author: String, val coverUrl: String?, val minutes: Int)

data class RecapSlide(
    val id: String,
    val title: String,
    val big: String,
    val sub: String,
    val line: String,
    val books: List<RecapBook>,
    val facts: List<String>,
)

data class Recap(val label: String, val year: Int, val slides: List<RecapSlide>)

/** What `GET /api/admin/card-facets` lists: the categories and languages the library already uses. */
data class CardFacets(val categories: List<String> = emptyList(), val languages: List<String> = emptyList())

/** One icon from the icon library (`GET /api/admin/icons`). */
data class LibraryIcon(val id: String, val url: String, val titles: List<String>, val count: Int)

data class IconPage(val items: List<LibraryIcon>, val total: Int, val canDraw: Boolean = false)

/** A picture the AI made, waiting to be used or discarded. [url] is a full address. */
data class ArtPreview(val previewId: String, val url: String)

/** The parts of a card the server sends back after an edit. */
data class EditedCard(
    val title: String,
    val author: String,
    val category: String,
    val age: String,
    val languages: String,
    val description: String,
    val coverUrl: String?,
    val tracks: List<LanternTrack>,
    val thumbUrl: String? = null,
    val tracksChangedAt: Double? = null,
    val hasEdits: Boolean = false,
)

/** One export of an Audiobookshelf card as a card file. */
data class ExportJob(
    val jobId: String,
    val status: String,
    /** 0 to 1. */
    val progress: Double = 0.0,
    val step: String = "",
    val error: String = "",
    val fileName: String = "",
    val size: Long? = null,
)
