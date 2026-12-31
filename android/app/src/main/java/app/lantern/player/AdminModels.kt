package app.lantern.player

/** Models for the server admin's Overview, People, History, Accounts and Library tabs. Shapes follow `frontend/src/admin/types.ts`. */

/** Plays and seconds listened, as the analytics endpoints report them. */
data class UsagePoint(val plays: Int = 0, val listenSec: Double = 0.0)

/** One group (an app or a category) with its totals. */
data class UsageGroup(val key: String, val plays: Int, val listenSec: Double)

data class TopCard(
    val key: String,
    val title: String,
    val coverUrl: String?,
    val inLibrary: Boolean,
    val plays: Int,
    val listenSec: Double,
)

data class AnalyticsSummary(
    val plays: Int,
    val listenSec: Double,
    val cards: Int,
    val people: Int,
    val daysActive: Int,
    /** Null until a play can be rated. */
    val finishedPct: Int?,
)

/** The period before the chosen range, for the "Up 3 on the period before" notes. */
data class PriorSummary(val plays: Int, val listenSec: Double, val cards: Int)

data class SeriesPoint(val date: String, val plays: Int, val listenSec: Double)

data class StatusCounts(val finished: Int = 0, val partial: Int = 0, val sampled: Int = 0) {
    val total: Int get() = finished + partial + sampled
    fun of(status: String): Int = when (status) {
        "finished" -> finished
        "partial" -> partial
        else -> sampled
    }
}

/** One row of the People list. [trend] is the listening seconds per bucket, for the sparkline. */
data class PersonRow(
    val id: String,
    val username: String,
    val role: String,
    val isActive: Boolean,
    val plays: Int,
    val listenSec: Double,
    val trend: List<Double>,
    val lastAt: Double?,
    val avatar: String? = null,
    val color: String? = null,
    val avatarUrl: String? = null,
    /** Family names; empty when the server did not send any. */
    val families: List<String> = emptyList(),
)

/** The person an analytics report is about, when it was asked for one. */
data class AnalyticsUser(
    val username: String,
    val role: String,
    val isActive: Boolean,
    val createdAt: Double,
    val avatar: String? = null,
    val color: String? = null,
    val avatarUrl: String? = null,
    val families: List<String> = emptyList(),
)

data class Analytics(
    val summary: AnalyticsSummary,
    val prior: PriorSummary?,
    val user: AnalyticsUser?,
    val rangeDays: Int,
    val totalPeople: Int,
    val bucketDays: Int,
    val series: List<SeriesPoint>,
    /** Sunday first. */
    val byWeekday: List<UsagePoint>,
    /** 24 entries. */
    val byHour: List<UsagePoint>,
    val topCards: List<TopCard>,
    val status: StatusCounts,
    val clients: List<UsageGroup>,
    val categories: List<UsageGroup>,
    val people: List<PersonRow>,
)

data class Play(
    val slug: String,
    val title: String,
    val coverUrl: String?,
    val inLibrary: Boolean,
    val startedAt: Double,
    val userId: String,
    val username: String,
    val client: String,
    val device: String?,
    val ip: String,
    val listenSec: Double,
    val estimated: Boolean,
    /** 0..1, or null when the card was removed. */
    val progress: Double?,
    /** finished, partial or sampled. */
    val status: String,
    val families: List<String> = emptyList(),
)

data class HistoryPage(val plays: List<Play>, val total: Int, val page: Int, val pages: Int)

/** An account as `GET /api/admin/users` lists it. Usage fields are null when the viewer may not see them. */
data class ServerAccount(
    val id: String,
    val username: String,
    /** admin (server admin), parent or kid. */
    val role: String,
    val isActive: Boolean,
    val hasPin: Boolean,
    val maxVolume: Int,
    val quietStart: String?,
    val quietEnd: String?,
    val dailyLimitMinutes: Int?,
    val requireApproval: Boolean,
    val avatar: String?,
    val color: String?,
    val createdAt: Double,
    val lastSeenAt: Double?,
    val lastSeenApp: String?,
    val lastSeenIp: String?,
    val failedLogins7d: Int?,
    val listenSec: Double?,
    val plays: Int?,
    val apps: List<String>?,
    /** Full address of the profile photo, or null. */
    val avatarUrl: String? = null,
    /** The families this account is in, with its role in each. */
    val households: List<HouseholdInfo> = emptyList(),
    /** Family names as the server lists them for a server admin; empty when absent. */
    val families: List<String> = emptyList(),
)

/** What the page of one account needs besides the account. [family] is set for a child who is in one. */
data class AccountOptions(val playerLayout: PlayerLayout, val family: AccountFamily?)

/** A child's family as the server admin's editor needs it: its name, cast devices and the cards it can play. */
data class AccountFamily(val name: String, val castDevices: List<CastDeviceInfo>, val cards: List<LanternCard>)

data class CardRef(val slug: String, val title: String, val tracks: Int, val duration: Double)

data class CategoryStat(val name: String, val cards: Int, val tracks: Int, val duration: Double, val size: Double)
data class LanguageStat(val code: String, val cards: Int, val duration: Double)
data class LengthBucket(val label: String, val cards: Int, val duration: Double)

data class LibraryStats(
    val cardCount: Int,
    val tracks: Int,
    val duration: Double,
    val avgDuration: Double,
    val size: Double,
    /** Cards added in the last 7 and 30 days; null when the library has no dates. */
    val last7: Int?,
    val last30: Int?,
    val collectionCount: Int,
    val cardsIn: Int,
    val cardsOut: Int,
    val categories: List<CategoryStat>,
    val languages: List<LanguageStat>,
    /** Category name, then language code, to a card count. */
    val matrix: Map<String, Map<String, Int>>,
    val buckets: List<LengthBucket>,
    val longest: List<CardRef>,
    val shortest: List<CardRef>,
    val missingAudio: List<CardRef>,
    val zeroDuration: List<CardRef>,
    val missingCover: List<CardRef>,
)

/** What a household has been given, from `GET /api/admin/sharing`. */
data class HouseholdShares(
    val id: String,
    val name: String,
    val autoNewCards: Boolean,
    /** Collection keys shared with the household. */
    val collections: List<String>,
    /** Cards shared one by one. */
    val cards: List<String>,
    val visibleCount: Int,
)

/** A card as the Collections tab lists it. */
data class CollectionBook(val slug: String, val title: String, val author: String, val cover: String?, val thumb: String? = null)

/** A collection from `GET /api/admin/collections`. [source] is auto, auto_override or manual. */
data class AdminCollection(
    val key: String,
    val name: String,
    val source: String,
    val hidden: Boolean,
    val slugs: List<String>,
    val cards: List<CollectionBook>,
    val coverUrl: String?,
    val customArt: Boolean,
    val thumbUrl: String? = null,
)

data class CollectionsData(val collections: List<AdminCollection>, val library: List<CollectionBook>)

/** A collection's picture after an upload, reset or AI apply. An automatic collection gets a new [key] when it first has its own art. */
data class CollectionArtResult(val key: String, val coverUrl: String?, val customArt: Boolean, val thumbUrl: String? = null)

/** An AI suggestion: [kind] is `new_collection` or an addition to an existing one. */
data class CollectionSuggestion(
    val id: Int,
    val kind: String,
    val collectionName: String,
    val reason: String,
    val cards: List<CollectionBook>,
)

/** The text AI assistant's settings from `GET /api/admin/ai/settings`. The key itself never comes back: only [hasKey] and its [keyLast4]. */
data class AiSettings(
    val provider: String,
    val model: String,
    val baseUrl: String,
    val enabled: Boolean,
    val styleRules: String,
    val hasKey: Boolean,
    val keyLast4: String,
    /** Suggested model per provider, shown as the model box's hint. */
    val defaultModels: Map<String, String>,
    /** What is wrong with the saved settings, or "". */
    val problem: String = "",
    /** What the saved model can do. */
    val abilities: AiAbilities? = null,
    /** After saving: that the model could not be checked, or "". */
    val note: String = "",
)

/** The models a provider lists, with what each can do. [error] is set when it could not be asked; the model name can still be typed. */
data class AiModels(val models: List<String>, val error: String, val details: Map<String, AiAbilities> = emptyMap())

/** What the provider said to a test. */
data class AiTest(val ok: Boolean, val message: String)

/** The server-wide switches from `GET /api/admin/settings`. */
data class ServerSettings(val allowDownloads: Boolean, val recapEnabled: Boolean, val recapEveryone: Boolean)

/** The picture-making settings from `GET /api/admin/ai/image-settings`. An empty [provider] means off. */
data class ImageSettings(
    val provider: String,
    val model: String,
    val style: String,
    val defaultStyle: String,
    val defaultModel: String,
    val defaultModels: Map<String, String>,
    val hasKey: Boolean,
    val keyLast4: String,
    /** The picture provider has no key of its own and borrows the AI assistant's. */
    val usesTextKey: Boolean,
    val ready: Boolean,
    val problem: String = "",
    val abilities: AiAbilities? = null,
    val note: String = "",
)

/** A family device from `GET /api/auth/family-devices`: a shared tablet or phone where kids pick their name. Times are epoch seconds. */
data class FamilyDevice(
    val id: String,
    val name: String,
    val createdAt: Double,
    val lastUsedAt: Double?,
    val createdBy: String?,
    val current: Boolean,
)
