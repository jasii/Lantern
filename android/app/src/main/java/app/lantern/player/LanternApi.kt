package app.lantern.player

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okio.BufferedSink
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class LanternApi(context: Context) {
    companion object {
        @Volatile private var shared: LanternApi? = null

        /**
         * The one instance for things with no screen: the playback service and the launcher. Screens still build
         * their own. That is safe: sign-in state lives in the shared "lantern_prefs" file (one in-memory copy per
         * process) and [ConnectionState], and only the password sign-in step that is still waiting for a household
         * is kept inside an instance, which only a screen uses.
         */
        fun shared(context: Context): LanternApi =
            shared ?: synchronized(this) { shared ?: LanternApi(context.applicationContext).also { shared = it } }

        /**
         * Held only for the short check-and-store of a sign-in (never over a network call, the main thread takes it
         * too), so a session renewed for a child opened with no connection never lands on top of a person who was
         * chosen or signed out meanwhile. Process wide: every instance shares the same prefs.
         */
        private val storeLock = Any()

        /** One renewal of a child's session at a time; held over the network call, so only background threads wait on it. */
        private val renewLock = ReentrantLock()

        /** Writes the saved library, one at a time. */
        private val librarySaver = java.util.concurrent.Executors.newSingleThreadExecutor()

        /** The last parsed library answer and its ETag, for every instance. */
        @Volatile private var heldLibrary: HeldLibrary<Pair<List<LanternCard>, AgeShelves>>? = null

        /** One read of the saved library at a time, so it is parsed once. */
        private val heldLock = Any()

        /** /api/auth/me for everyone who asks at about the same time, on every instance. */
        private val meAnswer = SharedAnswer<MeAnswer>(ME_REUSE_MS, { it.ok })

        /** Guards read-change-write of the family cache. */
        private val cacheLock = Any()
    }

    /** For things that outlive a screen (downloads, sync), never an Activity. */
    val appContext: Context = context.applicationContext
    private val prefs = context.getSharedPreferences("lantern_prefs", Context.MODE_PRIVATE)
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val appName = ClientInfo.appName(context)
    private val userAgent = ClientInfo.userAgent(context)

    val client = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder().header("User-Agent", userAgent)
            // Chapters of a one-file book come as tracks of their own (start and end inside the file).
            if (wantsChapterTracks(request.url.encodedPath)) builder.header(FEATURES_HEADER, "chapters")
            // Anything but a read may change what the server says about this person, unless the caller knows better.
            val writes = request.method != "GET" && request.method != "HEAD" && request.tag(SameMe::class.java) == null
            if (writes) meAnswer.changed()
            try {
                chain.proceed(builder.build())
            } finally {
                if (writes) meAnswer.changed()
            }
        }
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** For the first checks of a launch or profile choice, see [ConnectDeadline]. Shares the connection pool. */
    private val launchClient: OkHttpClient by lazy {
        client.newBuilder().connectTimeout(LAUNCH_CONNECT_MS, TimeUnit.MILLISECONDS)
            .eventListenerFactory(ConnectDeadline(LAUNCH_CONNECT_MS)).build()
    }

    private fun checkClient(quick: Boolean) = if (quick) launchClient else client

    /** Tags a write that changes nothing in /api/auth/me, so a shared answer stays good. */
    private object SameMe

    private class MeAnswer(val code: Int, val body: String) {
        val ok get() = code in 200..299
    }

    /** GET /api/auth/me, shared (see [SharedAnswer]). Each caller reads the answer its own way. */
    private fun askMe(tok: String, fresh: Boolean, quick: Boolean): MeAnswer {
        val server = serverUrl
        return meAnswer.get(Triple(server, tok, signedInUserId), fresh, quick) {
            val req = Request.Builder().url("$server/api/auth/me").header("Authorization", "Bearer $tok").build()
            checkClient(quick).newCall(req).execute().use { res -> MeAnswer(res.code, res.body?.string().orEmpty()) }
        }
    }

    var serverUrl: String
        get() = prefs.getString("server_url", "http://") ?: "http://"
        set(value) {
            val next = value.trimEnd('/')
            // The cached household belongs to one server.
            if (next != serverUrl) {
                clearFamilyCache()
                heldLibrary = null
            }
            prefs.edit().putString("server_url", next).apply()
        }

    /** Appearance choice plus dark style; older installs only saved "theme_mode", which is migrated on read. */
    var themeSetting: ThemeSetting
        get() = migrateThemeSetting(prefs.getString("theme_choice", null), prefs.getString("dark_style", null), prefs.getString("theme_mode", null))
        set(value) {
            prefs.edit()
                .putString("theme_choice", value.choice.name)
                .putString("dark_style", value.darkStyle.name)
                // Kept so an older build still reads something sensible.
                .putString("theme_mode", if (value.choice == ThemeChoice.DARK) value.darkStyle.name else AppThemeMode.LIGHT.name)
                .apply()
        }

    /** Minutes since midnight when the Schedule appearance turns dark. */
    var scheduleDarkFrom: Int
        get() = prefs.getInt("schedule_dark_from", DEFAULT_DARK_FROM)
        set(value) = prefs.edit().putInt("schedule_dark_from", value).apply()

    /** Minutes since midnight when the Schedule appearance turns light. */
    var scheduleLightFrom: Int
        get() = prefs.getInt("schedule_light_from", DEFAULT_LIGHT_FROM)
        set(value) = prefs.edit().putInt("schedule_light_from", value).apply()

    /** The TV app has one cycling Theme row: it reads the resolved look and writes Light or a dark mode. */
    var themeMode: AppThemeMode
        get() {
            val s = themeSetting
            val now = java.time.LocalTime.now()
            return effectiveThemeMode(s.choice, s.darkStyle, false, scheduleDarkFrom, scheduleLightFrom, now.hour * 60 + now.minute)
        }
        set(value) {
            themeSetting = migrateThemeSetting(null, null, value.name)
        }

    var screenGuardSec: Int
        get() = prefs.getInt("screen_guard_sec", if (prefs.getBoolean("oled_burn_in_protection", true)) 25 else 0)
        set(value) = prefs.edit().putInt("screen_guard_sec", value).apply()

    /** Start playing as soon as a book is opened, instead of waiting for Play. */
    var autoplay: Boolean
        get() = prefs.getBoolean("autoplay", true)
        set(value) = prefs.edit().putBoolean("autoplay", value).apply()

    /** The green books button of the screen-free player. Per device, for every profile on it; only a parent changes it. */
    var screenFreeGreen: Boolean
        get() = prefs.getBoolean("screen_free_green", true)
        set(value) = prefs.edit().putBoolean("screen_free_green", value).apply()

    /** Even volume: books play at the gain the server measured for them. Per device; the playback service follows it at once. */
    var evenVolume: Boolean
        get() = prefs.getBoolean("even_volume", true)
        set(value) {
            prefs.edit().putBoolean("even_volume", value).apply()
            EvenVolume.enabled = value
        }

    /** Playback speed remembered per book; anything but a Stories book plays at 1x. */
    fun speedFor(card: LanternCard?): Float {
        if (card == null || !card.isStories()) return 1f
        return prefs.getFloat("speed_${card.slug}", 1f).takeIf { it in MIN_SPEED..MAX_SPEED } ?: 1f
    }

    fun setSpeed(slug: String, speed: Float) = prefs.edit().putFloat("speed_$slug", snapSpeed(speed)).apply()

    /**
     * The id of the signed-in person, or null when nobody is: someone with a session, or a child opened at the picker
     * with no connection ([offlinePerson], see [enterOffline]). Cheap enough to read twice a second.
     */
    val signedInUserId: String?
        get() = signedInId(prefs.getString("auth_token", null) != null, prefs.getString("user_id", null), prefs.getString("offline_person", null))

    /** The child chosen at the picker with no connection and no session yet, or null. */
    private val offlinePerson: String?
        get() = prefs.getString("offline_person", null)

    var token: String?
        get() = prefs.getString("auth_token", null)
        set(value) = prefs.edit().apply {
            putString("auth_token", value)
            // A real session ends the wait for one.
            if (value != null) remove("offline_person")
        }.apply()

    /**
     * Marks this device as a home device for one household (the first adult sign-in makes it). Kept in the
     * same prefs as the sign-in token, never logged, and only ever sent to [serverUrl].
     */
    var familyToken: String?
        get() = prefs.getString("family_token", null)
        set(value) {
            // The cached household belongs to one home device.
            if (value != familyToken) clearFamilyCache()
            prefs.edit().apply { if (value == null) remove("family_token") else putString("family_token", value) }.apply()
        }

    private var familyDeviceId: String?
        get() = prefs.getString("family_device_id", null)
        set(value) = prefs.edit().apply { if (value == null) remove("family_device_id") else putString("family_device_id", value) }.apply()

    /** The profile this device opens on its own at launch (its PIN is still asked), or null. */
    var autoProfile: String?
        get() = prefs.getString("auto_profile", null)
        set(value) = prefs.edit().apply { if (value == null) remove("auto_profile") else putString("auto_profile", value) }.apply()

    /** Sent back to the server never by this app yet; kept so a later release can renew the session. */
    private var refreshToken: String?
        get() = prefs.getString("refresh_token", null)
        set(value) = prefs.edit().apply { if (value == null) remove("refresh_token") else putString("refresh_token", value) }.apply()

    /** Signed in with a password to a household that is not chosen yet; kept in memory only. */
    private var pendingToken: String? = null

    private fun clearFamily() {
        familyToken = null
        familyDeviceId = null
        autoProfile = null
        clearFamilyCache()
        // Without the home device a child opened offline can no longer get a session.
        prefs.edit().remove("offline_person").apply()
    }

    // ---- What the picker remembers for a time with no connection ----

    private fun clearFamilyCache() {
        synchronized(cacheLock) { prefs.edit().remove("family_cache").apply() }
    }

    /** The last household the server sent and the children's last known accounts; empty when none is kept. Never has a token. */
    fun familyCache(): FamilyCache = synchronized(cacheLock) {
        val raw = prefs.getString("family_cache", null) ?: return FamilyCache()
        runCatching { cacheFromJson(JSONObject(raw)) }.getOrDefault(FamilyCache())
    }

    private fun changeFamilyCache(change: (FamilyCache) -> FamilyCache) {
        synchronized(cacheLock) {
            val before = familyCache()
            val after = change(before)
            if (after != before) prefs.edit().putString("family_cache", cacheToJson(after).toString()).apply()
        }
    }

    private fun cacheToJson(c: FamilyCache): JSONObject = JSONObject()
        .put("profiles", org.json.JSONArray().also { arr ->
            c.profiles.forEach {
                arr.put(
                    JSONObject().put("id", it.id).put("username", it.username).put("role", it.role)
                        .put("avatar", it.avatar ?: JSONObject.NULL).put("color", it.color ?: JSONObject.NULL)
                        .put("avatarUrl", it.avatarUrl ?: JSONObject.NULL).put("hasPin", it.hasPin)
                )
            }
        })
        .put("users", org.json.JSONArray().also { arr ->
            c.users.values.forEach {
                arr.put(
                    JSONObject().put("id", it.id).put("username", it.username).put("role", it.role)
                        .put("maxVolume", it.maxVolume).put("serverAdmin", it.serverAdmin)
                        .put("playerLayout", JSONObject(playerLayoutBody(it.playerLayout)))
                        .put("avatar", it.avatar ?: JSONObject.NULL).put("color", it.color ?: JSONObject.NULL)
                        .put("avatarUrl", it.avatarUrl ?: JSONObject.NULL)
                        .put("addCards", it.addCards ?: JSONObject.NULL)
                )
            }
        })

    private fun cacheFromJson(o: JSONObject): FamilyCache {
        fun JSONObject.text(key: String) = if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }
        val profiles = o.optJSONArray("profiles")?.let { a ->
            List(a.length()) { i ->
                a.getJSONObject(i).let {
                    Profile(it.getString("id"), it.getString("username"), it.optString("role", "kid"), it.text("avatar"), it.text("color"), it.text("avatarUrl"), it.optBoolean("hasPin", false))
                }
            }
        }.orEmpty()
        val users = o.optJSONArray("users")?.let { a ->
            List(a.length()) { i ->
                a.getJSONObject(i).let {
                    val role = it.optString("role", "kid")
                    LanternUser(
                        it.getString("id"), it.getString("username"), role, it.optInt("maxVolume", 100),
                        it.optBoolean("serverAdmin", role == "admin"), parseLayout(it.optJSONObject("playerLayout")),
                        it.text("avatar"), it.text("color"), it.text("avatarUrl"), it.text("addCards"),
                    )
                }
            }
        }.orEmpty()
        return FamilyCache(profiles, users.associateBy { it.id })
    }

    var savedUser: LanternUser?
        get() {
            val id = prefs.getString("user_id", null) ?: return null
            val name = prefs.getString("user_name", null) ?: return null
            val role = prefs.getString("user_role", "kid") ?: "kid"
            val maxVol = prefs.getInt("user_max_vol", 100)
            val layout = prefs.getString("user_player_layout", null)?.let { raw -> runCatching { parseLayout(JSONObject(raw)) }.getOrNull() } ?: STANDARD_PLAYER_LAYOUT
            return LanternUser(
                id, name, role, maxVol, prefs.getBoolean("user_server_admin", role == "admin"), layout,
                avatar = prefs.getString("user_avatar", null),
                color = prefs.getString("user_color", null),
                avatarUrl = prefs.getString("user_avatar_url", null),
                addCards = prefs.getString("user_add_cards", null),
            )
        }
        set(value) {
            prefs.edit().apply { putUser(value) }.apply()
            // A child's account is kept for the picker with no connection (the volume cap must hold there too).
            if (value != null && value.role == "kid") changeFamilyCache { it.withUser(value) }
        }

    /** Writes (or, for null, removes) the saved person's keys, so a caller can do it in the same edit as other keys. */
    private fun SharedPreferences.Editor.putUser(value: LanternUser?) {
        if (value == null) {
            remove("user_id")
            remove("user_name")
            remove("user_role")
            remove("user_max_vol")
            remove("user_server_admin")
            remove("user_player_layout")
            remove("user_avatar")
            remove("user_color")
            remove("user_avatar_url")
            remove("user_add_cards")
        } else {
            putString("user_add_cards", value.addCards)
            putString("user_avatar", value.avatar)
            putString("user_color", value.color)
            putString("user_avatar_url", value.avatarUrl)
            putString("user_id", value.id)
            putString("user_name", value.username)
            putString("user_role", value.role)
            putInt("user_max_vol", value.maxVolume)
            putBoolean("user_server_admin", value.serverAdmin)
            putString("user_player_layout", JSONObject(playerLayoutBody(value.playerLayout)).toString())
        }
    }

    fun absUrl(path: String?): String? {
        if (path.isNullOrBlank()) return null
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        return joinServerUrl(serverUrl, path)
    }

    /**
     * Runs a call to our server. A connection failure marks the app offline and, when [fallback] has an answer
     * from what is stored on the device, uses it instead of failing.
     */
    private fun <T> withOffline(fallback: () -> Fallback<T>?, call: () -> T): Result<T> {
        val result = runCatching(call)
        if (result.isSuccess) {
            ConnectionState.markOnline()
            return result
        }
        if (result.exceptionOrNull() is IOException) {
            ConnectionState.markOffline()
            runCatching(fallback).getOrNull()?.let { return Result.success(it.value) }
        }
        return result
    }

    /** What the server said to an error: its `detail` text, or null. */
    private fun errorDetail(res: Response): String? = runCatching { parseErrorDetail(res.body?.string()).message }.getOrNull()

    /** The sentence in an error body's `detail`, whether it is text or an object with a `message`; null when there is none. */
    private fun detailText(o: JSONObject): String? = when (val d = o.opt("detail")) {
        is String -> d.takeIf { it.isNotBlank() }
        is JSONObject -> d.optString("message").takeIf { it.isNotBlank() }
        else -> null
    }

    /** The family names an admin response lists for a person (`families`); empty when absent. */
    private fun JSONObject.familyNames(): List<String> = optJSONArray("families")?.let { a ->
        List(a.length()) { a.optString(it) }.filter { it.isNotBlank() }
    }.orEmpty()

    private fun parseHouseholds(arr: org.json.JSONArray?): List<HouseholdInfo> =
        if (arr == null) emptyList() else List(arr.length()) { i ->
            val h = arr.getJSONObject(i)
            HouseholdInfo(h.getString("id"), h.optString("name"), h.optString("role"))
        }

    private fun parseUser(u: JSONObject) = LanternUser(
        id = u.getString("id"),
        username = u.getString("username"),
        role = u.optString("role", "kid"),
        maxVolume = u.optInt("maxVolume", 100),
        serverAdmin = if (u.has("serverAdmin")) u.optBoolean("serverAdmin") else u.optString("role") == "admin",
        playerLayout = parseLayout(u.optJSONObject("playerLayout")),
        avatar = u.str("avatar")?.takeIf { it.isNotBlank() },
        color = u.str("color")?.takeIf { it.isNotBlank() },
        avatarUrl = absUrl(u.str("avatarUrl")),
        addCards = parseAddCards(u.opt("addCards")),
    )

    /** The server's resolved layout; a missing one (older server) is standard. */
    private fun parseLayout(o: JSONObject?): PlayerLayout {
        if (o == null) return STANDARD_PLAYER_LAYOUT
        val flags = PlayerFlag.entries.mapNotNull { f -> if (o.has(f.key) && o.opt(f.key) is Boolean) f.key to o.getBoolean(f.key) else null }.toMap()
        return resolvePlayerLayout(o.optString("preset").ifEmpty { null }, flags)
    }

    /** A child's layout, for a parent editing it. */
    suspend fun fetchChildPlayerLayout(id: String): Result<PlayerLayout> = withContext(Dispatchers.IO) {
        runCatching { parseLayout(adminCall("/api/household/children/$id/player-layout")) }
    }

    suspend fun saveChildPlayerLayout(id: String, layout: PlayerLayout): Result<PlayerLayout> = withContext(Dispatchers.IO) {
        runCatching { parseLayout(adminCall("/api/household/children/$id/player-layout", "PUT", JSONObject(playerLayoutBody(layout)))) }
    }

    /** Saves the signed-in adult's own layout and keeps it on the saved user. */
    suspend fun saveMyPlayerLayout(layout: PlayerLayout): Result<PlayerLayout> = withContext(Dispatchers.IO) {
        runCatching {
            val saved = parseLayout(adminCall("/api/me/player-layout", "PUT", JSONObject(playerLayoutBody(layout))))
            savedUser?.let { savedUser = it.copy(playerLayout = saved) }
            saved
        }
    }

    /** Keeps a sign-in answer: the session, and the home device when the server made one. */
    private fun startSession(obj: JSONObject): LanternUser {
        val user = parseUser(obj.getJSONObject("user"))
        synchronized(storeLock) {
            token = obj.getString("token")
            refreshToken = obj.optString("refreshToken").ifEmpty { null }
            savedUser = user
        }
        pendingToken = null
        // Maybe another person or household.
        heldLibrary = null
        obj.optString("deviceToken").takeIf { it.isNotEmpty() }?.let { dev ->
            familyToken = dev
            familyDeviceId = obj.optJSONObject("device")?.optString("id")?.ifEmpty { null }
        }
        return user
    }

    /**
     * Password sign-in. An adult in one household is signed in (and this device becomes that household's
     * home device); one in several gets [SignInResult.ChooseHousehold] and must call [chooseHousehold].
     */
    suspend fun login(url: String, username: String, password: String, deviceName: String, family: String? = null): Result<SignInResult> = withContext(Dispatchers.IO) {
        runCatching {
            require(ServerAuth.isSafeAddress(url.trim())) { "Use https:// for a server outside your home network" }
            // A device token belongs to one server; a different address means it no longer applies.
            if (url.trim().trimEnd('/') != serverUrl) clearFamily()
            serverUrl = url.trim().trimEnd('/')
            val body = JSONObject()
                .put("username", username.trim())
                .put("password", password)
                .put("client", "app")
                .put("device_name", deviceName)
                .apply { family?.trim()?.takeIf { it.isNotEmpty() }?.let { put("family", it.take(60)) } }
                .toString()
                .toRequestBody(jsonMediaType)

            val req = Request.Builder()
                .url("$serverUrl/api/auth/login")
                // Already a home device of this family: it stays the same one instead of becoming another.
                .apply { familyToken?.let { header(FAMILY_HEADER, it) } }
                .post(body)
                .build()

            client.newCall(req).execute().use { res ->
                // 403 carries the reason (children sign in from the profile screen): show it as the server wrote it.
                if (!res.isSuccessful) throw loginFailure(res.code, res.body?.string(), res.header("Retry-After"))
                val obj = JSONObject(res.body?.string() ?: "{}")
                if (obj.optBoolean("needsHousehold")) {
                    pendingToken = obj.getString("token")
                    SignInResult.ChooseHousehold(parseHouseholds(obj.optJSONArray("households")))
                } else {
                    SignInResult.SignedIn(startSession(obj))
                }
            }
        }
    }

    /** Plain call for the invite screens: a 4xx here is an answer for the person, never an ended session. */
    private fun inviteCall(base: String, path: String, body: JSONObject?): Triple<Int, JSONObject, String?> {
        val b = Request.Builder().url("$base$path")
        if (body != null) b.post(body.toString().toRequestBody(jsonMediaType))
        client.newCall(b.build()).execute().use { res ->
            val obj = runCatching { JSONObject(res.body?.string().orEmpty()) }.getOrDefault(JSONObject())
            return Triple(res.code, obj, res.header("Retry-After"))
        }
    }

    /** Looks at an invite link on [url] (nothing signed in, nothing saved). */
    suspend fun lookupInvite(url: String, token: String): Result<InviteLookup> = withContext(Dispatchers.IO) {
        runCatching {
            val base = url.trim().trimEnd('/')
            require(ServerAuth.isSafeAddress(base)) { "Use https:// for a server outside your home network" }
            val (code, obj, retry) = inviteCall(base, "/api/invites/${Uri.encode(token)}", null)
            if (code !in 200..299) error(inviteLookupFailure(code, retry))
            InviteLookup(
                kind = obj.optString("kind"),
                householdName = obj.optString("householdName").takeIf { !obj.isNull("householdName") && it.isNotBlank() },
                valid = obj.optBoolean("valid"),
                status = obj.optString("status"),
            )
        }
    }

    /** Uses an invite to make a new account, which the server signs straight in to its household. */
    suspend fun acceptInvite(
        url: String, token: String, username: String, password: String, pin: String, householdName: String?,
    ): Result<SignInResult> = withContext(Dispatchers.IO) {
        runCatching {
            val base = url.trim().trimEnd('/')
            require(ServerAuth.isSafeAddress(base)) { "Use https:// for a server outside your home network" }
            val body = JSONObject().put("username", username.trim()).put("password", password).put("pin", pin)
            householdName?.trim()?.takeIf { it.isNotEmpty() }?.let { body.put("household_name", it) }
            val (code, obj, retry) = inviteCall(base, "/api/invites/${Uri.encode(token)}/accept", body)
            if (code !in 200..299) error(inviteAcceptFailure(code, detailText(obj), retry))
            if (!obj.has("token") || !obj.has("user")) error("Your account was made. Sign in with it.")
            // A device token belongs to one server; a different address means it no longer applies.
            if (base != serverUrl) clearFamily()
            serverUrl = base
            SignInResult.SignedIn(startSession(obj))
        }
    }

    /**
     * Picks the household for the session: after a password sign-in, or from Settings. The server
     * re-issues the session and makes this device that household's home device.
     */
    suspend fun chooseHousehold(id: String, deviceName: String): Result<LanternUser> = withContext(Dispatchers.IO) {
        val tok = pendingToken ?: token ?: return@withContext Result.failure(IllegalStateException("Not logged in"))
        runCatching {
            // The server keeps the same session for the new household, so the old token is not revoked.
            val body = JSONObject().put("id", id).put("client", "app").put("device_name", deviceName)
                .toString().toRequestBody(jsonMediaType)
            val req = Request.Builder()
                .url("$serverUrl/api/auth/household")
                .header("Authorization", "Bearer $tok")
                .apply { familyToken?.let { header(FAMILY_HEADER, it) } }
                .post(body)
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) error(errorDetail(res) ?: "Couldn't switch family (${res.code})")
                // The saved library belongs to the household just left.
                startSession(JSONObject(res.body?.string() ?: "{}")).also { forgetSavedLibrary(it.id) }
            }
        }
    }

    /** Forgets a half-finished sign-in (the household chooser was dismissed). */
    fun cancelPendingSignIn() {
        pendingToken?.let { revoke(it) }
        pendingToken = null
    }

    /**
     * Who this account is right now: server admin flag and the households it belongs to. [fresh] does not reuse an
     * answer just received; [quick] is for the first check of a launch.
     */
    suspend fun fetchMe(fresh: Boolean = false, quick: Boolean = false): Result<MeInfo> = withContext(Dispatchers.IO) {
        if (!hasSession()) return@withContext Result.failure(IllegalStateException("Not logged in"))
        withOffline(fallback = { offlineMe()?.let { Fallback(it) } }) {
            askMe(sessionToken(), fresh, quick).let { res ->
                if (res.code == 401) throw SessionExpired()
                if (!res.ok) error("Status check failed (${res.code})")
                val obj = JSONObject(res.body.ifEmpty { "{}" })
                val u = obj.optJSONObject("user")
                val serverAdmin = obj.optBoolean("server_admin", u?.optBoolean("serverAdmin") ?: false)
                // Keep the saved flag in step with the server so a later launch shows the right tabs.
                val freshLayout = if (u?.has("playerLayout") == true) parseLayout(u.optJSONObject("playerLayout")) else null
                savedUser?.let {
                    // Older servers send no photo fields: keep what is stored then.
                    val next = it.copy(
                        serverAdmin = serverAdmin,
                        playerLayout = freshLayout ?: it.playerLayout,
                        avatar = if (u?.has("avatar") == true) u.str("avatar") else it.avatar,
                        color = if (u?.has("color") == true) u.str("color") else it.color,
                        avatarUrl = if (u?.has("avatarUrl") == true) absUrl(u.str("avatarUrl")) else it.avatarUrl,
                        // Read afresh each time: an older server sends none, and then only the server admin may add.
                        addCards = if (u != null) parseAddCards(u.opt("addCards")) else it.addCards,
                    )
                    if (next != it) savedUser = next
                }
                MeInfo(
                    serverAdmin = serverAdmin,
                    households = parseHouseholds(obj.optJSONArray("households")),
                    activeHouseholdId = obj.optJSONObject("household")?.optString("id")?.ifEmpty { null },
                    householdRole = obj.optJSONObject("household")?.optString("role")?.ifEmpty { null },
                    childRules = u?.optJSONObject("childRules")?.let {
                        ChildLimits(
                            storyLock = it.optBoolean("storyLock", false),
                            storyLockSlug = it.optString("storyLockSlug").takeIf { s -> s.isNotBlank() && s != "null" },
                            curated = it.optBoolean("curated", false),
                            // Absent on an older server: unknown, which a child's app treats as not allowed.
                            castMode = it.optString("castMode").takeIf { m -> m == CAST_OFF || m == CAST_CHOSEN || m == CAST_ANY },
                        )
                    },
                    parentUnlocked = u?.optBoolean("parentUnlocked", false) ?: false,
                    hasPin = u?.optBoolean("hasParentPin", true) ?: true,
                    supportHidden = u?.optBoolean("supportHidden", true) ?: true,
                    listeningFor = u?.optJSONObject("listeningFor")?.let {
                        ListeningFor(
                            me = it.optBoolean("me", true),
                            children = it.optJSONArray("children")?.let { a -> List(a.length()) { n -> a.optString(n) } }.orEmpty(),
                            usesDailyTime = it.optBoolean("usesDailyTime", false),
                        )
                    },
                )
            }
        }
    }

    suspend fun verifyPin(pin: String): Boolean = withContext(Dispatchers.IO) {
        val tok = token ?: return@withContext false
        runCatching {
            val body = JSONObject().put("pin", pin).toString().toRequestBody(jsonMediaType)
            val req = Request.Builder()
                .url("$serverUrl/api/auth/verify-pin")
                .header("Authorization", "Bearer $tok")
                .post(body)
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    /** False when no parent PIN exists that could unlock the device again. Unknown (offline) counts as no. */
    suspend fun canLock(quick: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val tok = token ?: return@withContext false
        runCatching {
            val res = askMe(tok, fresh = false, quick = quick)
            res.ok && JSONObject(res.body).optJSONObject("user")?.optBoolean("canLock", false) ?: false
        }.getOrDefault(false)
    }

    /**
     * Whether this account may listen right now. Success(null) means yes; Success(rest) means quiet hours
     * or the daily limit apply (`rest` in /api/auth/me). Failure when the server cannot be reached.
     */
    suspend fun fetchRest(fresh: Boolean = false, quick: Boolean = false): Result<Rest?> = withContext(Dispatchers.IO) {
        if (!hasSession()) return@withContext Result.failure(IllegalStateException("Not logged in"))
        // Without a connection a child's stored rules decide; failure (not null) when none are stored.
        withOffline(fallback = { offlineRest() }) {
            askMe(sessionToken(), fresh, quick).let { res ->
                if (!res.ok) error("Status check failed (${res.code})")
                // /api/auth/me nests it under "user"; read the top level too in case that changes.
                val body = JSONObject(res.body.ifEmpty { "{}" })
                val rest = body.optJSONObject("user")?.optJSONObject("rest") ?: body.optJSONObject("rest")
                parseRest(rest?.optString("reason"), rest?.optString("until"))
            }
        }
    }

    /**
     * The age shelves of the last library load from the server, with who it was for (read them through
     * [shelvesFor]). Null without a connection or after a failed load.
     */
    val ageShelves = kotlinx.coroutines.flow.MutableStateFlow<AgeShelves?>(null)

    /** The cards and age shelves of a library answer, from the network or the saved copy. */
    private fun parseLibrary(body: String, person: String?): Pair<List<LanternCard>, AgeShelves> {
        val root = JSONObject(body)
        val shelves = AgeShelves(person, parseAgeShelves(root.optJSONArray("ageShelves")))
        val arr = root.optJSONArray("cards") ?: return emptyList<LanternCard>() to shelves
        val cards = buildList {
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                val meta = c.optJSONObject("card") ?: JSONObject()
                val tracksArr = c.optJSONArray("tracks")
                val tracks = buildList {
                    if (tracksArr != null) {
                        for (j in 0 until tracksArr.length()) {
                            val t = tracksArr.getJSONObject(j)
                            add(
                                LanternTrack(
                                    num = t.getInt("num"),
                                    title = t.optString("title", "Track ${j + 1}"),
                                    duration = t.optDouble("duration", 0.0),
                                    iconUrl = absUrl(t.str("iconUrl")),
                                    audioUrl = absUrl(t.getString("audioUrl")) ?: "",
                                    startSec = t.optDoubleOrNull("startSec"),
                                    endSec = t.optDoubleOrNull("endSec"),
                                    originalTitle = if (t.has("originalTitle") && !t.isNull("originalTitle")) t.optString("originalTitle") else null,
                                    iconDefault = t.optBoolean("iconDefault", false),
                                    iconChosen = t.optBoolean("iconChosen", false),
                                )
                            )
                        }
                    }
                }
                val progObj = c.optJSONObject("progress")
                val progress = progObj?.let {
                    LanternProgress(
                        trackNum = it.optInt("track_num", 1),
                        positionSec = it.optDouble("position_sec", 0.0),
                        totalSec = it.optDouble("total_sec", 0.0),
                        isFinished = it.optInt("is_finished", 0) == 1,
                        updatedAt = it.optDouble("updated_at", 0.0),
                    )
                }
                val statsObj = c.optJSONObject("stats")
                add(
                    LanternCard(
                        slug = c.getString("slug"),
                        archiveName = c.optString("archiveName", ""),
                        archiveSize = c.optLong("archiveSize", 0L),
                        title = meta.optString("Title", c.optString("archiveName", "Card")),
                        author = meta.optString("Author", ""),
                        cardId = meta.optString("CardID", ""),
                        version = meta.optString("Version", ""),
                        category = meta.optString("Category", "stories"),
                        languages = meta.optString("Languages", "en"),
                        description = meta.optString("Description", ""),
                        coverUrl = absUrl(c.str("coverUrl")),
                        thumbUrl = absUrl(c.str("thumbUrl")),
                        tracks = tracks,
                        progress = progress,
                        addedAt = c.optDouble("addedAt", 0.0),
                        playCount = statsObj?.optInt("play_count", 0) ?: 0,
                        totalListenSec = statsObj?.optDouble("total_listen_sec", 0.0) ?: 0.0,
                        totalDurationSec = c.optDouble("totalDuration", tracks.sumOf { it.duration }),
                        inUpNext = c.optBoolean("inUpNext", false),
                        onShelf = c.optBoolean("onShelf", true),
                        chapterTracks = c.optBoolean("chapterTracks", false),
                        age = meta.optString("AgeRange", ""),
                        source = c.optString("source", ""),
                        downloadUrl = absUrl(c.str("downloadUrl")).orEmpty(),
                        gainDb = gainDbOf(c.opt("gainDb")),
                        tracksChangedAt = meta.optDoubleOrNull("TracksChangedAt"),
                        hasEdits = c.optBoolean("hasEdits", false),
                        collections = c.optJSONArray("collections")
                            ?.let { arr -> List(arr.length()) { n -> arr.getString(n) } }
                            .orEmpty(),
                    )
                )
            }
        }
        return cards to shelves
    }

    private val libraryStore by lazy { LibraryStore(File(appContext.cacheDir, "library")) }

    /** Gzips and writes off to the side, in order, so saving never delays the answer to the screen. */
    private fun saveLibrary(server: String, person: String, etag: String?, body: String, ticket: Int) {
        librarySaver.execute {
            libraryStore.save(nfcLinksKey(server, person), etag, body, ticket) { signedInUserId == person }
        }
    }

    /**
     * The signed-in person's library as last saved, or null when there is none or it can't be read. Reading it tells
     * nobody else (downloads, car, widget) and says nothing about the connection.
     */
    suspend fun savedLibrary(): Pair<List<LanternCard>, AgeShelves>? = withContext(Dispatchers.IO) {
        val person = signedInUserId ?: return@withContext null
        val key = nfcLinksKey(serverUrl, person)
        synchronized(heldLock) { heldFor(heldLibrary, key, all = false)?.value ?: loadLibraryCopy(key, person) }
    }

    /** Parses the saved copy and, when it has an ETag, holds it in memory. Call with [heldLock]. */
    private fun loadLibraryCopy(key: String, person: String): Pair<List<LanternCard>, AgeShelves>? = runCatching {
        val ticket = libraryStore.ticket()
        val saved = libraryStore.load(key) ?: return null
        val parsed = parseLibrary(saved.body, person)
        if (saved.etag != null && ticket == libraryStore.ticket()) heldLibrary = HeldLibrary(key, saved.etag, parsed)
        parsed
    }.getOrNull()

    /**
     * The answer to send If-None-Match for. A launch asks before the saved copy was read, so it is read here first
     * when nothing is held for this person yet.
     */
    private fun heldAnswer(key: String?, person: String?, all: Boolean): HeldLibrary<Pair<List<LanternCard>, AgeShelves>>? {
        if (all || key == null || person == null) return null
        return synchronized(heldLock) {
            if (heldLibrary?.key != key && libraryStore.load(key)?.etag != null) loadLibraryCopy(key, person)
            heldFor(heldLibrary, key, all)
        }
    }

    /** Deletes the saved library of [person]; a request still in flight does not write it back. */
    fun forgetSavedLibrary(person: String?) {
        heldLibrary = null
        if (person != null) libraryStore.forget(nfcLinksKey(serverUrl, person))
    }

    /** [all] asks for the whole library with `onShelf` per book; the server only allows it right after a parent PIN. */
    suspend fun fetchLibrary(all: Boolean = false, quick: Boolean = false): Result<List<LanternCard>> = withContext(Dispatchers.IO) {
        if (!hasSession()) return@withContext Result.failure(IllegalStateException("Not logged in"))
        val person = signedInUserId
        var loadedShelves: AgeShelves? = null
        // Set only by a full network answer: what gets saved. The ticket and server are the request's own.
        var answer: String? = null
        var etag: String? = null
        val ticket = libraryStore.ticket()
        val server = serverUrl
        val key = person?.let { nfcLinksKey(server, it) }
        val held = heldAnswer(key, person, all)
        // Without a connection the downloaded books are the library.
        val library = withOffline(fallback = { offlineLibrary()?.let { Fallback(it) } }) {
            val tok = sessionToken()
            val req = Request.Builder()
                .url("$server/api/library" + if (all) "?all=1" else "")
                .header("Authorization", "Bearer $tok")
                .apply { if (held != null) header("If-None-Match", held.etag) }
                .build()

            checkClient(quick).newCall(req).execute().use { res ->
                if (res.code == 401) throw SessionExpired()
                // Nothing changed: the answer asked about still holds.
                if (res.code == 304 && held != null) {
                    loadedShelves = held.value.second
                    return@use held.value.first
                }
                if (!res.isSuccessful) error("Library fetch failed (${res.code})")
                val body = res.body?.string() ?: "{}"
                val (cards, shelves) = parseLibrary(body, person)
                loadedShelves = shelves
                answer = body
                etag = res.header("ETag")
                cards
            }
        }
        val saved = answer
        val shelvesNow = loadedShelves
        if (!all && saved != null && shelvesNow != null && person != null && key != null && library.isSuccess && person == signedInUserId) {
            if (ticket == libraryStore.ticket()) {
                heldLibrary = etag?.let { HeldLibrary(key, it, library.getOrThrow() to shelvesNow) }
            }
            saveLibrary(server, person, etag, saved, ticket)
        }
        // The whole-library view says nothing about the shelves of the usual one. A fallback or a failure leaves them empty.
        if (!all && person == signedInUserId) ageShelves.value = loadedShelves?.takeIf { library.isSuccess }
        library.onSuccess { if (!ConnectionState.offline) offlineStore()?.noteLibrary(this@LanternApi, it) }
        // The car shows the same library: tell it when this load changed what it would show.
        library.onSuccess {
            CarSource.peek()?.libraryLoaded(signedInUserId, it, all)
            WidgetSync.libraryLoaded(all)
        }
        library
    }

    /** Null when the server sends no `ageShelves`. */
    private fun parseAgeShelves(arr: org.json.JSONArray?): List<AgeShelf>? = arr?.let { a ->
        List(a.length()) { i ->
            val o = a.getJSONObject(i)
            val slugs = o.optJSONArray("slugs")
            AgeShelf(o.optString("childId"), o.optString("name"), if (slugs == null) emptyList() else List(slugs.length()) { slugs.getString(it) })
        }
    }

    /** The offline store for the saved profile, or null when nobody is signed in. */
    private fun offlineStore(): Offline? {
        val saved = savedUser ?: return null
        return Offline.get(appContext).also { it.bind(saved.id, saved.role != "kid") }
    }

    /** Downloaded books as the library; null when none are downloaded, so the failure shows as before. */
    private fun offlineLibrary(): List<LanternCard>? =
        offlineStore()?.offlineLibrary()?.takeIf { it.isNotEmpty() }

    /** `Rest` from the stored manifest; null (no stored manifest) keeps the failure. */
    private fun offlineRest(): Fallback<Rest?>? {
        val verdict = offlineStore()?.verdict() ?: return null
        return Fallback(restFor(verdict, System.currentTimeMillis()))
    }

    /** Who this is when the server cannot be reached: the saved profile with the child rules of the manifest. */
    private fun offlineMe(): MeInfo? {
        val saved = savedUser ?: return null
        val manifest = offlineStore()?.manifest ?: return null
        val rules = manifest.rules
        return MeInfo(
            serverAdmin = saved.serverAdmin,
            households = emptyList(),
            activeHouseholdId = null,
            childRules = if (saved.role == "kid" && rules.restricted) {
                ChildLimits(storyLock = rules.storyLock, storyLockSlug = rules.storyLockSlug, curated = rules.curated)
            } else null,
        )
    }

    /** A parent's PIN on a Child session opens More books for a while. Fails with a message ready to show. */
    suspend fun parentUnlock(pin: String): Result<Unit> = withContext(Dispatchers.IO) {
        val tok = token ?: return@withContext Result.failure(IllegalStateException("Not logged in"))
        runCatching {
            val body = JSONObject().put("pin", pin).toString().toRequestBody(jsonMediaType)
            val req = Request.Builder().url("$serverUrl/api/auth/parent-unlock")
                .header("Authorization", "Bearer $tok").post(body).build()
            client.newCall(req).execute().use { res ->
                if (res.code == 401 && res.header("Retry-After") == null) throw SessionExpired()
                if (!res.isSuccessful) throw FamilyException(res.code, pinFailureText(res.code, errorDetail(res), res.header("Retry-After")))
            }
        }
    }

    /** Closes More books on the server; the child's own session carries on. */
    suspend fun endUnlock(): Result<Unit> = withContext(Dispatchers.IO) {
        val tok = token ?: return@withContext Result.failure(IllegalStateException("Not logged in"))
        runCatching {
            val req = Request.Builder().url("$serverUrl/api/auth/end-unlock")
                .header("Authorization", "Bearer $tok").post("".toRequestBody(jsonMediaType)).build()
            client.newCall(req).execute().use { res -> if (!res.isSuccessful) error("Failed (${res.code})") }
        }
    }

    /** Adds a book to this child's curated shelf (only works while a parent's PIN is fresh). */
    suspend fun addToShelf(slug: String): Result<Unit> = withContext(Dispatchers.IO) {
        val tok = token ?: return@withContext Result.failure(IllegalStateException("Not logged in"))
        runCatching {
            val body = JSONObject().put("slug", slug).toString().toRequestBody(jsonMediaType)
            val req = Request.Builder().url("$serverUrl/api/household/children/me/shelf")
                .header("Authorization", "Bearer $tok").post(body).build()
            client.newCall(req).execute().use { res ->
                if (res.code == 401) throw SessionExpired()
                if (!res.isSuccessful) {
                    val detail = errorDetail(res)
                    throw FamilyException(res.code, refusalMessage(detail) ?: detail ?: "Failed (${res.code})")
                }
            }
        }
    }

    suspend fun clearProgress(slug: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val tok = token ?: error("Not logged in")
            val req = Request.Builder()
                .url("$serverUrl/api/library/${Uri.encode(slug)}/clear-progress")
                .header("Authorization", "Bearer $tok")
                .post("".toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) error("Failed (${res.code})")
            }
        }
    }

    suspend fun markFinished(slug: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val tok = token ?: error("Not logged in")
            val req = Request.Builder()
                .url("$serverUrl/api/library/${Uri.encode(slug)}/mark-finished")
                .header("Authorization", "Bearer $tok")
                .post("".toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) error("Failed (${res.code})")
            }
        }
    }

    suspend fun setUpNext(slug: String, add: Boolean): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val tok = token ?: error("Not logged in")
            val builder = Request.Builder()
                .url("$serverUrl/api/library/${Uri.encode(slug)}/up-next")
                .header("Authorization", "Bearer $tok")
            val req = if (add) builder.post("".toRequestBody(jsonMediaType)).build() else builder.delete().build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) error("Failed (${res.code})")
                add
            }
        }
    }

    suspend fun sendHeartbeat(
        sessionId: String,
        card: LanternCard,
        track: LanternTrack,
        positionSec: Double,
        durationSec: Double,
        state: String,
        /** When set, nothing is sent unless this person is still the one signed in. */
        asUser: String? = null,
    ) = withContext(Dispatchers.IO) {
        val tok = token ?: return@withContext
        if (asUser != null && signedInUserId != asUser) return@withContext
        withOffline(fallback = { null }) {
            val body = JSONObject()
                .put("session_id", sessionId)
                .put("card_slug", card.slug)
                .put("card_title", card.title)
                .put("track_num", track.num)
                .put("track_title", track.title)
                .put("position_sec", positionSec)
                .put("duration_sec", durationSec)
                .put("state", state)
                .put("client_name", appName)
                .toString()
                .toRequestBody(jsonMediaType)

            val req = Request.Builder()
                .url("$serverUrl/api/streams/heartbeat")
                .header("Authorization", "Bearer $tok")
                .post(body)
                .build()
            client.newCall(req).execute().close()
        }
    }

    // ---- Offline ----

    /** A session, or a child waiting for one ([offlinePerson]). */
    private fun hasSession() = token != null || offlinePerson != null

    /**
     * The token for a call to the server, for use on a background thread inside the call. With none stored, a child
     * opened at the picker with no connection ([enterOffline]) gets a fresh session of their own from the home device
     * (no PIN: only a child without one is ever opened this way). A failed connection ([IOException]) passes through,
     * so [withOffline] falls back to what is saved; a refusal (401, 403, 404: the device was revoked, a PIN was
     * added, the person is gone) is [SessionExpired], which sends the app back to the picker.
     * With [forUser], the call is for that person only: it fails when somebody else is signed in.
     */
    private fun sessionToken(forUser: String? = null): String {
        fun mismatch() = forUser != null && signedInUserId != forUser
        token?.let { if (mismatch()) throw IllegalStateException("Not logged in"); return it }
        if (offlinePerson == null || mismatch()) throw IllegalStateException("Not logged in")
        return renewLock.withLock {
            // Another thread may have renewed while this one waited.
            token?.let { if (mismatch()) throw IllegalStateException("Not logged in"); return it }
            val person = offlinePerson ?: throw IllegalStateException("Not logged in")
            if (mismatch()) throw IllegalStateException("Not logged in")
            // No lock is held over the network: sign-out runs on the main thread.
            val obj = try {
                familyCall("/api/auth/switch", JSONObject().put("user_id", person), quickClient)
            } catch (e: FamilyException) {
                if (e.code == 401 || e.code == 403 || e.code == 404) throw SessionExpired()
                throw e
            }
            val user = parseUser(obj.getJSONObject("user"))
            val fresh = obj.getString("token")
            val stored = synchronized(storeLock) {
                // Chosen differently or signed out while the reply was on its way: it is not this person's to keep.
                if (offlinePerson != person || token != null || user.id != person) false
                else {
                    prefs.edit().apply {
                        putString("auth_token", fresh)
                        obj.optString("refreshToken").ifEmpty { null }.let { if (it == null) remove("refresh_token") else putString("refresh_token", it) }
                        putUser(user)
                        remove("offline_person")
                    }.apply()
                    true
                }
            }
            if (!stored) {
                revoke(fresh)
                throw IllegalStateException("Not logged in")
            }
            if (user.role == "kid") changeFamilyCache { it.withUser(user) }
            fresh
        }
    }

    private fun offlineCall(path: String, body: JSONObject? = null, asUser: String? = null, put: Boolean = false, sameMe: Boolean = false): String {
        val tok = sessionToken(asUser)
        val b = Request.Builder().url("$serverUrl$path").header("Authorization", "Bearer $tok")
        if (sameMe) b.tag(SameMe::class.java, SameMe)
        if (body != null) body.toString().toRequestBody(jsonMediaType).let { if (put) b.put(it) else b.post(it) }
        client.newCall(b.build()).execute().use { res ->
            if (res.code == 401) throw SessionExpired()
            if (res.code == 404) throw IllegalStateException("This book can't be saved offline")
            if (!res.isSuccessful) error("Offline request failed (${res.code})")
            return res.body?.string().orEmpty()
        }
    }

    /** What this person may keep offline, and a child's rules: the raw manifest JSON. */
    suspend fun fetchOfflineManifest(): Result<String> = withContext(Dispatchers.IO) { runCatching { offlineCall("/api/offline/manifest") } }

    /** One card's files and tracks for a download (404 when it is not allowed offline): raw JSON. */
    suspend fun fetchOfflineCard(slug: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching { offlineCall("/api/offline/cards/${java.net.URLEncoder.encode(slug, "UTF-8")}") }
    }

    /**
     * Tells the server every book [asUser] has saved on this device, so the offline manifest keeps the ones they
     * have outgrown. An older server does not know the call; the caller carries on whatever the result.
     */
    suspend fun reportSavedBooks(deviceId: String, slugs: List<String>, asUser: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            offlineCall("/api/offline/saved", JSONObject().put("deviceId", deviceId).put("slugs", org.json.JSONArray(slugs)), asUser, put = true, sameMe = true)
            Unit
        }
    }

    /**
     * Sends offline listening ([events], at most 500) and, with [includeManifest], returns the fresh manifest JSON
     * (null otherwise). Every event in the batch is dealt with by the server: accepted, duplicate or rejected.
     * With [asUser] (whose events these are), nothing is sent unless that person is still the one signed in, so
     * their listening never goes out under somebody else's session.
     */
    suspend fun syncOffline(deviceId: String, events: List<ListenEvent>, includeManifest: Boolean, asUser: String? = null): Result<String?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val arr = org.json.JSONArray()
                events.forEach {
                    arr.put(
                        JSONObject().put("id", it.id).put("slug", it.slug).put("track", it.track).put("position", it.position)
                            .put("seconds", it.seconds).put("startedAt", it.startedAt).put("endedAt", it.endedAt)
                    )
                }
                val raw = offlineCall(
                    "/api/offline/sync",
                    JSONObject().put("deviceId", deviceId).put("events", arr).put("includeManifest", includeManifest),
                    asUser,
                    // Without listening to report it only fetches the manifest.
                    sameMe = events.isEmpty(),
                )
                ConnectionState.markOnline()
                JSONObject(raw).optJSONObject("manifest")?.toString()
            }.onFailure { if (it is IOException) ConnectionState.markOffline() }
        }

    // ---- Lantern Recap ----

    private fun recapCall(path: String, method: String = "GET", body: String? = null): JSONObject {
        val tok = token ?: error("Not logged in")
        val b = Request.Builder().url("$serverUrl$path").header("Authorization", "Bearer $tok")
        when (method) {
            "POST" -> b.post((body ?: "").toRequestBody(jsonMediaType))
            "PUT" -> b.put((body ?: "{}").toRequestBody(jsonMediaType))
        }
        client.newCall(b.build()).execute().use { res ->
            if (!res.isSuccessful) error("Failed (${res.code})")
            return JSONObject(res.body?.string().orEmpty().ifBlank { "{}" })
        }
    }

    suspend fun recapStatus(): Result<RecapStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val o = recapCall("/api/recap/status")
            RecapStatus(
                inSeason = o.optBoolean("inSeason"),
                enabled = o.optBoolean("enabled", true),
                dismissed = o.optBoolean("dismissed"),
                eligible = o.optBoolean("eligible"),
                show = o.optBoolean("show"),
                year = o.optInt("year"),
                available = o.optBoolean("available", true),
            )
        }
    }

    suspend fun fetchRecap(): Result<Recap> = withContext(Dispatchers.IO) {
        runCatching {
            val o = recapCall("/api/recap")
            val arr = o.optJSONArray("slides") ?: org.json.JSONArray()
            val slides = (0 until arr.length()).map { i ->
                val s = arr.getJSONObject(i)
                val booksArr = s.optJSONArray("books") ?: org.json.JSONArray()
                val factsArr = s.optJSONArray("facts") ?: org.json.JSONArray()
                RecapSlide(
                    id = s.optString("id"),
                    title = s.optString("title"),
                    big = s.optString("big"),
                    sub = s.optString("sub"),
                    line = s.optString("line"),
                    books = (0 until booksArr.length()).map { j ->
                        val b = booksArr.getJSONObject(j)
                        RecapBook(
                            title = b.optString("title"),
                            author = b.optString("author"),
                            coverUrl = absUrl(b.optString("cover", "").takeIf { it.isNotBlank() && it != "null" }),
                            minutes = b.optInt("minutes"),
                        )
                    },
                    facts = (0 until factsArr.length()).map { factsArr.getString(it) },
                )
            }
            Recap(label = o.optString("label"), year = o.optInt("year"), slides = slides)
        }
    }

    suspend fun dismissRecap(): Result<Unit> = withContext(Dispatchers.IO) { runCatching { recapCall("/api/recap/dismiss", "POST"); Unit } }

    suspend fun restoreRecap(): Result<Unit> = withContext(Dispatchers.IO) { runCatching { recapCall("/api/recap/restore", "POST"); Unit } }

    suspend fun setRecapEnabled(on: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { recapCall("/api/me/prefs", "PUT", JSONObject().put("recapEnabled", on).toString()); Unit }
    }

    /** Runs a device call. A 401 means the device was revoked: forget the token. */
    private fun familyCall(path: String, body: JSONObject?, http: OkHttpClient = client): JSONObject {
        val fam = familyToken ?: throw FamilyException(401, "This device can't show the picker any more.")
        val builder = Request.Builder().url("$serverUrl$path").header(FAMILY_HEADER, fam)
        val req = if (body == null) builder.get().build() else builder.post(body.toString().toRequestBody(jsonMediaType)).build()
        http.newCall(req).execute().use { res ->
            if (res.code == 401) {
                clearFamily()
                throw FamilyException(401, "This device can't show the picker any more.")
            }
            if (!res.isSuccessful) {
                val msg = pinFailureText(res.code, errorDetail(res), res.header("Retry-After"))
                throw FamilyException(res.code, msg)
            }
            return JSONObject(res.body?.string() ?: "{}")
        }
    }

    /** For the calls that must not hang for the full connect timeout away from home: the profile list and a child's renewed session. */
    private val quickClient: OkHttpClient by lazy { client.newBuilder().connectTimeout(PICKER_CONNECT_SEC, TimeUnit.SECONDS).build() }

    /**
     * This household's profiles, adults first. A 401 forgets the device token ([familyToken] turns null).
     * A list that came through is also kept for [familyCache].
     */
    suspend fun fetchProfiles(): Result<List<Profile>> = withContext(Dispatchers.IO) {
        runCatching {
            val arr = familyCall("/api/auth/profiles", null, quickClient).getJSONArray("profiles")
            orderProfiles(List(arr.length()) { i ->
                val k = arr.getJSONObject(i)
                Profile(
                    id = k.getString("id"),
                    username = k.getString("username"),
                    role = k.optString("role", "kid"),
                    avatar = k.optString("avatar").takeIf { it.isNotBlank() && it != "null" },
                    color = k.optString("color").takeIf { it.isNotBlank() && it != "null" },
                    avatarUrl = absUrl(k.optString("avatarUrl").takeIf { it.isNotBlank() && it != "null" }),
                    hasPin = k.optBoolean("hasPin", false),
                )
            }).also { list -> changeFamilyCache { it.withProfiles(list) } }
        }
    }

    /** Signs in as a profile; the server checks the PIN when the profile has one. */
    suspend fun switchProfile(userId: String, pin: String?): Result<LanternUser> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("user_id", userId).apply { if (!pin.isNullOrEmpty()) put("pin", pin) }
            val obj = familyCall("/api/auth/switch", body)
            val user = parseUser(obj.getJSONObject("user"))
            val old = synchronized(storeLock) {
                val before = token
                token = obj.getString("token")
                refreshToken = obj.optString("refreshToken").ifEmpty { null }
                savedUser = user
                before
            }
            heldLibrary = null
            old?.takeIf { it != token }?.let(::revoke)
            user
        }
    }

    /** Whether [enterOffline] would open [profile] now. Reads files: not for the main thread. */
    private fun canEnterOffline(cache: FamilyCache, profile: Profile): Boolean {
        val user = cache.users[profile.id]
        // Cheap checks first; only a possible candidate reads the device's files.
        if (!offlineEligible(profile, user, hasUsableBooks = true)) return false
        return Offline.get(appContext).hasUsableSavedBooks(profile.id)
    }

    /** The ids of the cached profiles that can be opened with no connection (see [offlineEligible]). Not for the main thread. */
    fun offlineEligibleIds(): Set<String> {
        val cache = familyCache()
        return cache.profiles.filter { canEnterOffline(cache, it) }.map { it.id }.toSet()
    }

    /**
     * Opens a child at the picker with no connection: their last known account becomes the saved person and
     * [signedInUserId] says so, and a session of their own is asked for as soon as the server answers
     * ([sessionToken]). Returns null (nothing changed) when the child may not be opened this way.
     *
     * The previous person's session is never reused: it is revoked (best effort) and removed together with the
     * switch, in one edit, so no reader sees the new person next to the old token. The one exception is a session that
     * already belongs to this same child, which is kept as it is. Not for the main thread.
     */
    fun enterOffline(profileId: String): LanternUser? {
        val cache = familyCache()
        val profile = cache.profiles.firstOrNull { it.id == profileId } ?: return null
        val user = cache.users[profileId] ?: return null
        if (!canEnterOffline(cache, profile)) return null
        val dropped = synchronized(storeLock) {
            val current = savedUser
            val old = token
            if (current != null && current.id == profileId && old != null) return current
            prefs.edit().apply {
                remove("auth_token")
                remove("refresh_token")
                putString("offline_person", profileId)
                putUser(user)
            }.apply()
            old
        }
        heldLibrary = null
        dropped?.let { revoke(it) }
        WidgetSync.check()
        return user
    }

    /**
     * Makes this phone a home device for the signed-in adult's household (so "Switch profile" can show everyone).
     * The server wants no PIN while the session is under ten minutes old, else a 403 ([FamilyException] with code 403)
     * asks for the parent [pin]; 429 means too many tries. The device token is only kept when the server sent one.
     */
    suspend fun makeHomeDevice(pin: String?, name: String): Result<Unit> = withContext(Dispatchers.IO) {
        val tok = token ?: return@withContext Result.failure(IllegalStateException("Not logged in"))
        runCatching {
            val body = JSONObject().put("client", "app").put("name", name).apply { if (!pin.isNullOrEmpty()) put("pin", pin) }
            val req = Request.Builder().url("$serverUrl/api/auth/family-device")
                .header("Authorization", "Bearer $tok").post(body.toString().toRequestBody(jsonMediaType)).build()
            client.newCall(req).execute().use { res ->
                if (res.code == 401 && res.header("Retry-After") == null) throw SessionExpired()
                if (!res.isSuccessful) throw FamilyException(res.code, pinFailureText(res.code, errorDetail(res), res.header("Retry-After")))
                val obj = JSONObject(res.body?.string() ?: "{}")
                val dev = obj.optString("deviceToken").takeIf { it.isNotEmpty() } ?: error("Couldn't set up this phone. Try again.")
                familyToken = dev
                familyDeviceId = obj.optString("id").ifEmpty { null }
            }
        }
    }

    fun logout() {
        // Tell the server too, so the token stops working. Offline, sign out here anyway.
        val old = synchronized(storeLock) {
            val before = token
            token = null
            refreshToken = null
            savedUser = null
            // A child opened with no connection is signed out too.
            prefs.edit().remove("offline_person").apply()
            before
        }
        heldLibrary = null
        old?.let { revoke(it) }
        // The home screen widget forgets the person at once, with its cover.
        WidgetSync.check()
    }

    private fun revoke(tok: String) {
        val req = Request.Builder()
            .url("$serverUrl/api/auth/logout")
            .header("Authorization", "Bearer $tok")
            .post("".toRequestBody(jsonMediaType))
            .build()
        client.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = Unit
            override fun onResponse(call: Call, response: Response) = response.close()
        })
    }

    suspend fun fetchAdminStreams(): Result<List<LiveStreamInfo>> = withContext(Dispatchers.IO) {
        val tok = token ?: return@withContext Result.failure(IllegalStateException("Not logged in"))
        runCatching {
            val req = Request.Builder()
                .url("$serverUrl/api/admin/streams")
                .header("Authorization", "Bearer $tok")
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) error("Streams fetch failed (${res.code})")
                val arr = JSONObject(res.body?.string() ?: "{}").optJSONArray("streams") ?: return@use emptyList()
                buildList {
                    for (i in 0 until arr.length()) {
                        val s = arr.getJSONObject(i)
                        add(
                            LiveStreamInfo(
                                sessionId = s.optString("session_id"),
                                username = s.optString("username"),
                                cardTitle = s.optString("card_title"),
                                trackNum = s.optInt("track_num", 1),
                                trackTitle = s.optString("track_title"),
                                clientName = s.optString("client_name"),
                                ipAddress = s.optString("ip_address"),
                                positionSec = s.optDouble("position_sec", 0.0),
                                durationSec = s.optDouble("duration_sec", 0.0),
                                state = s.optString("state", "playing"),
                                userId = s.optString("user_id"),
                                families = s.familyNames(),
                            )
                        )
                    }
                }
            }
        }
    }

    suspend fun fetchAdminLogs(): Result<List<ActivityLogInfo>> = withContext(Dispatchers.IO) {
        val tok = token ?: return@withContext Result.failure(IllegalStateException("Not logged in"))
        runCatching {
            val req = Request.Builder()
                .url("$serverUrl/api/admin/logs?limit=40")
                .header("Authorization", "Bearer $tok")
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) error("Logs fetch failed (${res.code})")
                val arr = JSONObject(res.body?.string() ?: "{}").optJSONArray("logs") ?: return@use emptyList()
                buildList {
                    for (i in 0 until arr.length()) {
                        val l = arr.getJSONObject(i)
                        add(
                            ActivityLogInfo(
                                id = l.optLong("id"),
                                timestamp = l.optDouble("timestamp", 0.0),
                                username = l.str("username").orEmpty(),
                                eventType = l.optString("event_type", ""),
                                cardTitle = l.str("card_title").orEmpty(),
                                clientName = l.str("client_name").orEmpty(),
                                ipAddress = l.str("ip_address").orEmpty(),
                                userId = l.str("user_id").orEmpty(),
                                families = l.familyNames(),
                            )
                        )
                    }
                }
            }
        }
    }

    // ---- Parent controls, approvals, weekly digest (parents only) ----

    private fun adminCall(path: String, method: String = "GET", body: JSONObject? = null, readTimeoutSec: Long? = null, tokenOverride: String? = null, sameMe: Boolean = false): JSONObject {
        val tok = tokenOverride ?: token ?: error("Not logged in")
        val b = Request.Builder().url("$serverUrl$path").header("Authorization", "Bearer $tok")
        val payload = (body?.toString() ?: "{}").toRequestBody(jsonMediaType)
        when (method) {
            "POST" -> b.post(payload)
            "PATCH" -> b.patch(payload)
            "PUT" -> b.put(payload)
            "DELETE" -> b.delete(payload)
        }
        if (sameMe) b.tag(SameMe::class.java, SameMe)
        // Making a picture with AI can take minutes: the caller may ask for a longer wait.
        val caller = if (readTimeoutSec == null) client else client.newBuilder().readTimeout(readTimeoutSec, TimeUnit.SECONDS).build()
        caller.newCall(b.build()).execute().use { res ->
            val text = res.body?.string().orEmpty()
            // A proxy in front of the server (a sign-in page) answers with HTML or plain text, not our JSON.
            val fromProxy = !(res.header("Content-Type") ?: "").contains("json") && text.isNotBlank()
            if (fromProxy) error("A sign-in page in front of the server blocked this. Try on home Wi-Fi, or ask whoever runs the server.")
            if (res.code == 401) throw SessionExpired()
            if (!res.isSuccessful) {
                val detail = runCatching { JSONObject(text).optString("detail") }.getOrNull().orEmpty()
                error(detail.ifBlank { "Failed (${res.code})" })
            }
            return JSONObject(text.ifBlank { "{}" })
        }
    }

    // ---- Household view: children, rules, shelf, people, invites (adults of the active household) ----

    private fun profileOf(u: JSONObject, role: String) = Profile(
        id = u.optString("id"),
        username = u.optString("username"),
        role = role,
        avatar = u.optString("avatar").takeIf { !u.isNull("avatar") && it.isNotBlank() },
        color = u.optString("color").takeIf { !u.isNull("color") && it.isNotBlank() },
        avatarUrl = absUrl(u.optString("avatarUrl").takeIf { !u.isNull("avatarUrl") && it.isNotBlank() }),
        hasPin = u.optInt("has_pin", 0) != 0,
    )

    private fun parseRules(o: JSONObject) = ChildRules(
        pin = o.optBoolean("pin", false),
        hasAppPassword = o.optBoolean("hasAppPassword", false),
        dailyLimitMinutes = if (o.isNull("dailyLimitMinutes")) null else o.optInt("dailyLimitMinutes"),
        quietStart = if (o.isNull("quietStart")) "" else o.optString("quietStart"),
        quietEnd = if (o.isNull("quietEnd")) "" else o.optString("quietEnd"),
        requireApproval = o.optBoolean("requireApproval", false),
        storyLock = o.optBoolean("storyLock", false),
        storyLockSlug = if (o.isNull("storyLockSlug")) null else o.optString("storyLockSlug").ifBlank { null },
        curated = o.optBoolean("curated", false),
        avatar = if (o.isNull("avatar")) null else o.optString("avatar").ifBlank { null },
        color = if (o.isNull("color")) null else o.optString("color").ifBlank { null },
        avatarUrl = absUrl(if (o.isNull("avatarUrl")) null else o.optString("avatarUrl").ifBlank { null }),
        // Null when an older server sends no casting fields, so a save then leaves them alone.
        castMode = if (o.has("castMode")) castModeOf(o.optString("castMode")) else null,
        castDevices = o.optJSONArray("castDevices")?.let { a -> List(a.length()) { a.optString(it) }.filter { it.isNotBlank() } }.orEmpty(),
        birthday = if (o.isNull("birthday")) null else o.optString("birthday").ifBlank { null },
        ageFilter = o.optBoolean("ageFilter", false),
        hasAgeRules = o.has("birthday"),
        recap = if (o.optBoolean("recapAvailable", false)) o.optBoolean("recap", true) else null,
        // Null when an older server sends no offline choice, so a save then leaves it alone.
        offline = o.str("offline"),
        offlineCards = o.optJSONArray("offlineCards")?.let { a -> List(a.length()) { a.optString(it) }.filter { it.isNotBlank() } }.orEmpty(),
    )

    suspend fun fetchHousehold(): Result<HouseholdData> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("/api/household")
            val h = o.getJSONObject("household")
            val arr = o.optJSONArray("members")
            HouseholdData(
                id = h.optString("id"),
                name = h.optString("name"),
                ownerId = h.optString("ownerId"),
                role = h.optString("role"),
                members = buildList {
                    if (arr != null) for (i in 0 until arr.length()) {
                        val m = arr.getJSONObject(i)
                        add(profileOf(m, m.optString("role", "kid")))
                    }
                },
            )
        }
    }

    suspend fun fetchChildRules(id: String): Result<ChildRules> = withContext(Dispatchers.IO) {
        runCatching { parseRules(adminCall("/api/household/children/$id/rules")) }
    }

    /**
     * Saves a child's rules. A null limit or blank quiet time clears that rule; [pin] says what happens to the PIN
     * (leaving it out of the body keeps the current one). Returns the rules as the server saved them.
     */
    suspend fun saveChildRules(
        id: String,
        dailyLimitMinutes: Int?,
        quietStart: String,
        quietEnd: String,
        requireApproval: Boolean,
        curated: Boolean,
        avatar: String,
        color: String,
        pin: PinChange,
        castMode: String? = null,
        castDevices: List<String>? = null,
        age: AgeRules? = null,
        recap: Boolean? = null,
        offline: String? = null,
        offlineCards: List<String> = emptyList(),
    ): Result<ChildRules> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("dailyLimitMinutes", dailyLimitMinutes ?: JSONObject.NULL)
                .put("quietStart", if (quietStart.isEmpty()) JSONObject.NULL else quietStart)
                .put("quietEnd", if (quietEnd.isEmpty()) JSONObject.NULL else quietEnd)
                .put("requireApproval", requireApproval)
                .put("curated", curated)
                .put("avatar", avatar)
                .put("color", color)
            // Only sent when the casting choice was read, so a failed read never saves a default over it.
            if (castMode != null) body.put("castMode", castMode).put("castDevices", org.json.JSONArray(castDevices.orEmpty()))
            // Left out for a server that does not know them.
            if (age != null) body.put("birthday", age.birthday ?: JSONObject.NULL).put("ageFilter", age.ageFilter)
            if (recap != null) body.put("recap", recap)
            if (offline != null) body.put("offline", offline).put("offlineCards", org.json.JSONArray(offlineCards))
            when (pin) {
                PinChange.Keep -> {}
                PinChange.Remove -> body.put("pin", JSONObject.NULL)
                is PinChange.Set -> body.put("pin", pin.pin)
            }
            parseRules(adminCall("/api/household/children/$id/rules", "PUT", body))
        }
    }

    // ---- Cards a family linked to a book ----

    /** What a tap on a card needs to know about the family's links. */
    sealed interface NfcLinksResult {
        /** [stale] is true when the server could not be asked and the copy kept on this phone is used. */
        data class Got(val links: NfcLinks, val stale: Boolean = false) : NfcLinksResult
        /** An older server without the route: no links, and nothing changes. */
        data object Unsupported : NfcLinksResult
        data class Failed(val error: Throwable) : NfcLinksResult
    }

    private val nfcStore by lazy { NfcLinksStore(File(appContext.filesDir, "nfc_links")) }

    /** Counts saved links, so an open "Linked cards" list reloads after a card is linked by tapping. */
    val nfcSaves = kotlinx.coroutines.flow.MutableStateFlow(0)

    private fun nfcKey(): String? = signedInUserId?.let { nfcLinksKey(serverUrl, it) }

    /** Short waits: a tap should play now, not after the connection gives up. */
    private val nfcClient: OkHttpClient by lazy {
        client.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).callTimeout(6, TimeUnit.SECONDS).build()
    }

    /**
     * The family's links for the person signed in. A good answer is kept on the phone; when the server cannot be
     * reached that copy is used (so linked cards work offline); a 404 means no links and drops the copy.
     */
    suspend fun nfcLinks(): NfcLinksResult = withContext(Dispatchers.IO) {
        val key = nfcKey() ?: return@withContext NfcLinksResult.Failed(IllegalStateException("Not logged in"))
        try {
            val req = Request.Builder().url("$serverUrl/api/nfc/links").header("Authorization", "Bearer ${sessionToken()}").build()
            nfcClient.newCall(req).execute().use { res ->
                when {
                    res.code == 401 -> NfcLinksResult.Failed(SessionExpired())
                    res.code == 404 -> { nfcStore.forget(key); NfcLinksResult.Unsupported }
                    !res.isSuccessful -> throw IOException("Links fetch failed")
                    else -> {
                        val links = parseNfcLinks(JSONObject(res.body?.string() ?: "{}").toPlain())
                        nfcStore.save(key, links)
                        NfcLinksResult.Got(links)
                    }
                }
            }
        } catch (e: SessionExpired) {
            NfcLinksResult.Failed(e)
        } catch (e: Exception) {
            nfcStore.load(key)?.let { NfcLinksResult.Got(it, stale = true) } ?: NfcLinksResult.Failed(e)
        }
    }

    /** Drops this person's kept copy (a parent signing out or changing family). A child's stays for use with no connection. */
    fun forgetNfcLinks() { nfcKey()?.let { nfcStore.forget(it) } }

    private fun kept(links: NfcLinks): NfcLinks = links.also { l -> nfcKey()?.let { nfcStore.save(it, l) } }

    /**
     * Links a card to a book and says how it plays (parents). [originalTitle] is the original card's name: left null the
     * server keeps the one it has, "" clears it (an older server ignores it). Returns the new list; fails with the
     * server's own words when it refuses.
     */
    suspend fun saveNfcLink(
        cardId: String, slug: String, start: NfcStart = NfcStart.RESUME, loop: Boolean = false, originalTitle: String? = null,
    ): Result<NfcLinks> = withContext(Dispatchers.IO) {
        val body = JSONObject().put("slug", slug).put("start", start.wire).put("loop", loop)
        if (originalTitle != null) body.put("originalTitle", originalTitle)
        runCatching { kept(parseNfcLinks(adminCall("/api/nfc/links/${Uri.encode(cardId)}", "PUT", body).toPlain())).also { nfcSaves.value++ } }
    }

    /**
     * Gives a linked card the original card's name, only when it has none yet (parents): a name a parent typed is never
     * replaced. Fails (quietly, for the caller) on an older server, which has no such route.
     */
    suspend fun fillNfcOriginalTitle(cardId: String, title: String): Result<NfcLinks> = withContext(Dispatchers.IO) {
        runCatching {
            kept(parseNfcLinks(adminCall("/api/nfc/links/${Uri.encode(cardId)}/original-title", "PUT", JSONObject().put("title", title)).toPlain()))
                .also { nfcSaves.value++ }
        }
    }

    suspend fun removeNfcLink(cardId: String): Result<NfcLinks> = withContext(Dispatchers.IO) {
        runCatching { kept(parseNfcLinks(adminCall("/api/nfc/links/${Uri.encode(cardId)}", "DELETE").toPlain())) }
    }

    /** The family's switch for relinking cards whose own book is in the library (parents). */
    suspend fun setNfcRelink(allow: Boolean): Result<NfcLinks> = withContext(Dispatchers.IO) {
        runCatching { kept(parseNfcLinks(adminCall("/api/nfc/relink", "PUT", JSONObject().put("allow", allow)).toPlain())) }
    }

    // ---- Casting to speakers and TVs ----

    /** The family's cast devices (an adult), or a child's own choice and the devices they may use. */
    suspend fun fetchCastDevices(): Result<CastDevicesInfo> = withContext(Dispatchers.IO) {
        runCatching { parseCastDevices(adminCall("/api/cast/devices").toPlain()) }
    }

    /** Adds a cast device to the family list, or renames it (adults). Returns the new list. */
    suspend fun addCastDevice(deviceId: String, name: String): Result<CastDevicesInfo> = withContext(Dispatchers.IO) {
        runCatching {
            parseCastDevices(adminCall("/api/cast/devices", "POST", JSONObject().put("deviceId", deviceId).put("name", name)).toPlain())
        }
    }

    /** Takes a device off the family list and off every child (adults). Returns the new list. */
    suspend fun removeCastDevice(deviceId: String): Result<CastDevicesInfo> = withContext(Dispatchers.IO) {
        runCatching { parseCastDevices(adminCall("/api/cast/devices/${Uri.encode(deviceId)}", "DELETE").toPlain()) }
    }

    /**
     * Asks for links a cast device can play one book from. Blocking: call off the main thread. The device ID and name
     * are sent so the server checks the child's casting rules too. Fails with the server's own words when it refuses.
     */
    fun startCastSessionBlocking(slug: String, deviceId: String, deviceName: String): CastSessionInfo {
        val body = JSONObject().put("slug", slug).put("deviceId", deviceId).put("deviceName", deviceName)
        val answer = adminCall("/api/cast/sessions", "POST", body).toPlain()
        return parseCastSession(answer) ?: error("The server sent links this app can't use.")
    }

    /** Ends a cast session on the server, under the sign-in it was made with ([asToken]) when that is no longer the current one. Best effort: the caller ignores a failure. Blocking: call off the main thread. */
    fun endCastSessionBlocking(sessionId: String, asToken: String? = null) {
        adminCall("/api/cast/sessions/${Uri.encode(sessionId)}", "DELETE", tokenOverride = asToken)
    }

    /** Sets the password this child uses in an Audiobookshelf app. */
    suspend fun setChildAppPassword(id: String, password: String): Result<ChildRules> = withContext(Dispatchers.IO) {
        runCatching { parseRules(adminCall("/api/household/children/$id/app-password", "PUT", JSONObject().put("password", password))) }
    }

    /** Removes the child's app password, so Audiobookshelf apps can no longer sign in as them. */
    suspend fun clearChildAppPassword(id: String): Result<ChildRules> = withContext(Dispatchers.IO) {
        runCatching { parseRules(adminCall("/api/household/children/$id/app-password", "DELETE")) }
    }

    /** Turns the story lock off. */
    suspend fun unlockChild(id: String): Result<ChildRules> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("storyLock", false).put("storyLockSlug", JSONObject.NULL)
            parseRules(adminCall("/api/household/children/$id/rules", "PUT", body))
        }
    }

    /** Locks the child to the book they are playing now. The server answers 409 "Nothing has been played yet" when there is none. */
    suspend fun lockChildToCurrent(id: String): Result<ChildRules> = withContext(Dispatchers.IO) {
        runCatching { parseRules(adminCall("/api/household/children/$id/lock-current", "POST")) }
    }

    suspend fun fetchChildShelf(id: String): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val arr = adminCall("/api/household/children/$id/shelf").optJSONArray("slugs")
            if (arr == null) emptyList() else List(arr.length()) { arr.getString(it) }
        }
    }

    suspend fun saveChildShelf(id: String, slugs: List<String>): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            adminCall("/api/household/children/$id/shelf", "PUT", JSONObject().put("slugs", org.json.JSONArray(slugs)))
            Unit
        }
    }

    /** The children with a curated shelf, and what is on each. Fails on an older server. */
    suspend fun fetchCuratedShelves(): Result<List<CuratedChild>> = withContext(Dispatchers.IO) {
        runCatching {
            adminCall("/api/household/children/curated-shelves").optJSONArray("children").mapObjects { o ->
                CuratedChild(
                    id = o.getString("id"),
                    username = o.optString("username"),
                    avatar = if (o.isNull("avatar")) null else o.optString("avatar").ifBlank { null },
                    color = if (o.isNull("color")) null else o.optString("color").ifBlank { null },
                    avatarUrl = absUrl(if (o.isNull("avatarUrl")) null else o.optString("avatarUrl").ifBlank { null }),
                    slugs = parseSlugs(o).toSet(),
                )
            }
        }
    }

    /** Puts one book on a child's curated shelf, or takes it off; returns the shelf as it then is. */
    suspend fun setOnChildShelf(id: String, slug: String, on: Boolean): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val shelf = "/api/household/children/$id/shelf"
            parseSlugs(
                if (on) adminCall(shelf, "POST", JSONObject().put("slug", slug), sameMe = true)
                else adminCall("$shelf/${Uri.encode(slug)}", "DELETE", sameMe = true),
            )
        }
    }

    private fun parseSlugs(o: JSONObject): List<String> {
        val arr = o.getJSONArray("slugs")
        return List(arr.length()) { arr.getString(it) }
    }

    /** Makes a child account in the active household (owner only) and returns its id. */
    suspend fun createChild(name: String, avatar: String, color: String, pin: String?): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("username", name).put("role", "kid").put("avatar", avatar).put("color", color)
                .put("parent_pin", pin ?: JSONObject.NULL)
            adminCall("/api/admin/users", "POST", body).getString("id")
        }
    }

    /** Renames a child (any adult of the household). */
    suspend fun renameChild(id: String, name: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/users/$id", "PATCH", JSONObject().put("username", name)); Unit }
    }

    /** Removes a child account with its history (owner only). */
    suspend fun deleteChild(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/users/$id", "DELETE"); Unit }
    }

    suspend fun removeParent(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/household/parents/$id", "DELETE"); Unit }
    }

    suspend fun handOverOwnership(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/household/owner", "POST", JSONObject().put("user_id", id)); Unit }
    }

    suspend fun renameHousehold(name: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/household", "PATCH", JSONObject().put("name", name)); Unit }
    }

    suspend fun fetchInvites(): Result<List<InviteInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            val arr = adminCall("/api/household/invites").optJSONArray("invites")
            if (arr == null) emptyList() else List(arr.length()) {
                val o = arr.getJSONObject(it)
                InviteInfo(o.optString("id"), o.optDouble("createdAt", 0.0), o.optDouble("expiresAt", 0.0))
            }
        }
    }

    /** Makes a single-use parent invite. Returns (id, token); the token is only ever shown now. */
    suspend fun createInvite(): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("/api/household/invites", "POST")
            o.getString("id") to o.getString("token")
        }
    }

    suspend fun revokeInvite(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/household/invites/$id", "DELETE"); Unit }
    }

    // ---- Server admin: households (names, owners and head counts only) ----

    private fun parseAdminHousehold(o: JSONObject) = AdminHousehold(
        id = o.getString("id"),
        name = o.optString("name"),
        ownerUsername = if (o.isNull("ownerUsername")) null else o.optString("ownerUsername").ifEmpty { null },
        adults = o.optInt("adults"),
        children = o.optInt("children"),
        createdAt = o.optDouble("createdAt", 0.0),
    )

    suspend fun fetchAdminHouseholds(): Result<List<AdminHousehold>> = withContext(Dispatchers.IO) {
        runCatching {
            val arr = adminCall("/api/admin/households").optJSONArray("households")
            if (arr == null) emptyList() else List(arr.length()) { parseAdminHousehold(arr.getJSONObject(it)) }
        }
    }

    /** Households that wait for an owner to open their link: the named "new household" invites. */
    suspend fun fetchWaitingHouseholds(): Result<List<WaitingHousehold>> = withContext(Dispatchers.IO) {
        runCatching {
            val arr = adminCall("/api/admin/household-invites").optJSONArray("invites")
            val all = if (arr == null) emptyList() else List(arr.length()) {
                val o = arr.getJSONObject(it)
                WaitingHousehold(
                    o.optString("id"),
                    if (o.isNull("householdName")) "" else o.optString("householdName"),
                    o.optDouble("createdAt", 0.0),
                    o.optDouble("expiresAt", 0.0),
                )
            }
            waitingOnly(all)
        }
    }

    /** What one family is given, and everything it could be given. */
    suspend fun fetchFamilySharing(householdId: String): Result<FamilySharing> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("/api/admin/households/$householdId/sharing")
            fun names(key: String): Set<String> = o.optJSONArray(key).let { a -> List(a?.length() ?: 0) { a!!.optString(it) } }.toSet()
            val choices = o.optJSONObject("choices")
            FamilySharing(
                id = o.optString("id", householdId),
                name = o.optString("name"),
                autoNewCards = o.optBoolean("autoNewCards"),
                addCards = parseAddCards(o.opt("addCards")),
                collections = names("collections"),
                cards = names("cards"),
                allCollections = choices?.optJSONArray("collections").mapObjects { ShareCollection(it.optString("key"), it.optString("name"), it.optInt("count")) },
                library = choices?.optJSONArray("library").mapObjects {
                    CollectionBook(it.optString("slug"), it.optString("title"), it.str("author").orEmpty(), absUrl(it.str("thumb")))
                },
            )
        }
    }

    /** Replaces what a family is given. A null [addCards] leaves that setting as it is. */
    suspend fun saveFamilySharing(householdId: String, autoNewCards: Boolean, addCards: String?, collections: Set<String>, cards: Set<String>): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = JSONObject()
                    .put("autoNewCards", autoNewCards)
                    .put("collections", org.json.JSONArray(collections.toList()))
                    .put("cards", org.json.JSONArray(cards.toList()))
                if (addCards != null) body.put("addCards", addCards)
                adminCall("/api/admin/households/$householdId/sharing", "PUT", body); Unit
            }
        }

    /** Makes a named owner link. Returns (id, token); the token is only ever shown now. */
    suspend fun createOwnerInvite(name: String): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("/api/admin/household-invites", "POST", JSONObject().put("name", name))
            o.getString("id") to o.getString("token")
        }
    }

    suspend fun revokeOwnerInvite(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/household-invites/$id", "DELETE"); Unit }
    }

    suspend fun createHouseholdWithOwner(name: String, username: String, password: String, pin: String): Result<AdminHousehold> =
        withContext(Dispatchers.IO) {
            runCatching {
                val owner = JSONObject().put("username", username).put("password", password).put("pin", pin)
                parseAdminHousehold(adminCall("/api/admin/households", "POST", JSONObject().put("name", name).put("owner", owner)))
            }
        }

    suspend fun renameAdminHousehold(id: String, name: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/households/$id", "PATCH", JSONObject().put("name", name)); Unit }
    }

    suspend fun changeAdminHouseholdOwner(id: String, userId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/households/$id/owner", "POST", JSONObject().put("user_id", userId)); Unit }
    }

    suspend fun deleteAdminHousehold(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/households/$id", "DELETE", JSONObject().put("confirm", true)); Unit }
    }

    /** The parents (not the owner, not children) of one household, for choosing a new owner. Server admin only. */
    suspend fun fetchHouseholdParents(householdId: String): Result<List<Profile>> = withContext(Dispatchers.IO) {
        runCatching {
            val arr = adminCall("/api/admin/users").optJSONArray("users") ?: return@runCatching emptyList()
            val users = List(arr.length()) { arr.getJSONObject(it) }.map { u ->
                val hs = u.optJSONArray("households")
                AdminAccount(
                    u.getString("id"),
                    u.optString("username"),
                    if (hs == null) emptyList() else parseHouseholds(hs),
                )
            }
            parentsOf(users, householdId)
        }
    }

    // ---- Server admin: statistics, history, accounts, library stats and sharing ----

    private fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() && it != "null" }
    private fun JSONObject.dbl(key: String): Double? = if (isNull(key) || !has(key)) null else optDouble(key)
    private fun JSONObject.int(key: String): Int? = if (isNull(key) || !has(key)) null else optInt(key)
    private fun <T> org.json.JSONArray?.mapObjects(f: (JSONObject) -> T): List<T> =
        if (this == null) emptyList() else List(length()) { f(getJSONObject(it)) }

    private fun parsePoint(o: JSONObject) = UsagePoint(o.optInt("plays"), o.optDouble("listenSec", 0.0))
    private fun parseGroup(o: JSONObject) = UsageGroup(o.optString("key"), o.optInt("plays"), o.optDouble("listenSec", 0.0))

    private fun parseAnalytics(o: JSONObject): Analytics {
        val s = o.getJSONObject("summary")
        val prior = o.optJSONObject("prior")
        val u = o.optJSONObject("user")
        val st = o.optJSONObject("status")
        return Analytics(
            summary = AnalyticsSummary(
                s.optInt("plays"), s.optDouble("listenSec", 0.0), s.optInt("cards"), s.optInt("people"), s.optInt("daysActive"), s.int("finishedPct"),
            ),
            prior = prior?.let { PriorSummary(it.optInt("plays"), it.optDouble("listenSec", 0.0), it.optInt("cards")) },
            user = u?.let { AnalyticsUser(it.optString("username"), it.optString("role"), it.optInt("is_active", 1) != 0, it.optDouble("created_at", 0.0), it.str("avatar"), it.str("color"), absUrl(it.str("avatarUrl")), it.familyNames()) },
            rangeDays = o.optInt("rangeDays"),
            totalPeople = o.optInt("totalPeople"),
            bucketDays = o.optInt("bucketDays", 1),
            series = o.optJSONArray("series").mapObjects { SeriesPoint(it.optString("date"), it.optInt("plays"), it.optDouble("listenSec", 0.0)) },
            byWeekday = o.optJSONArray("byWeekday").mapObjects(::parsePoint),
            byHour = o.optJSONArray("byHour").mapObjects(::parsePoint),
            topCards = o.optJSONArray("topCards").mapObjects {
                TopCard(it.optString("key"), it.optString("title"), absUrl(it.str("coverUrl")), it.optBoolean("inLibrary"), it.optInt("plays"), it.optDouble("listenSec", 0.0))
            },
            status = StatusCounts(st?.optInt("finished") ?: 0, st?.optInt("partial") ?: 0, st?.optInt("sampled") ?: 0),
            clients = o.optJSONArray("clients").mapObjects(::parseGroup),
            categories = o.optJSONArray("categories").mapObjects(::parseGroup),
            people = o.optJSONArray("people").mapObjects {
                val trend = it.optJSONArray("trend")
                PersonRow(
                    it.optString("id"), it.optString("username"), it.optString("role"), it.optBoolean("isActive", true),
                    it.optInt("plays"), it.optDouble("listenSec", 0.0),
                    if (trend == null) emptyList() else List(trend.length()) { i -> trend.optDouble(i, 0.0) },
                    it.dbl("lastAt"),
                    it.str("avatar"), it.str("color"), absUrl(it.str("avatarUrl")), it.familyNames(),
                )
            },
        )
    }

    /** Server-wide statistics for the last [days] days (0 for all time), or for one person. */
    suspend fun fetchAnalytics(days: Int, userId: String? = null, householdScope: Boolean = false): Result<Analytics> = withContext(Dispatchers.IO) {
        runCatching {
            val who = userId?.let { "&user_id=" + URLEncoder.encode(it, "UTF-8") }.orEmpty()
            parseAnalytics(adminCall("/api/admin/analytics?days=$days$who${if (householdScope) "&scope=household" else ""}"))
        }
    }

    /** One page of plays, newest first. [query] searches card, person, app, device and IP. */
    suspend fun fetchHistory(days: Int, query: String = "", userId: String? = null, page: Int = 1, pageSize: Int = 20, householdScope: Boolean = false): Result<HistoryPage> =
        withContext(Dispatchers.IO) {
            runCatching {
                val who = userId?.let { "&user_id=" + URLEncoder.encode(it, "UTF-8") }.orEmpty()
                val q = if (query.isBlank()) "" else "&q=" + URLEncoder.encode(query.trim(), "UTF-8")
                val o = adminCall("/api/admin/history?days=$days&page=$page&page_size=$pageSize$q$who${if (householdScope) "&scope=household" else ""}")
                HistoryPage(
                    plays = o.optJSONArray("plays").mapObjects {
                        Play(
                            slug = it.optString("slug"), title = it.optString("title"), coverUrl = absUrl(it.str("coverUrl")),
                            inLibrary = it.optBoolean("inLibrary"), startedAt = it.optDouble("startedAt", 0.0),
                            userId = it.optString("userId"), username = it.optString("username"), client = it.optString("client"),
                            device = it.str("device"), ip = it.optString("ip"), listenSec = it.optDouble("listenSec", 0.0),
                            estimated = it.optBoolean("estimated"), progress = it.dbl("progress"), status = it.optString("status"),
                            families = it.familyNames(),
                        )
                    },
                    total = o.optInt("total"), page = o.optInt("page", 1), pages = o.optInt("pages", 1),
                )
            }
        }

    private fun parseServerAccount(u: JSONObject) = ServerAccount(
        id = u.optString("id"), username = u.optString("username"), role = u.optString("role"),
        isActive = u.optInt("is_active", 1) != 0, hasPin = u.optInt("has_pin", 0) != 0, maxVolume = u.optInt("max_volume", 85),
        quietStart = u.str("quiet_start"), quietEnd = u.str("quiet_end"), dailyLimitMinutes = u.int("daily_limit_minutes"),
        requireApproval = u.optInt("require_approval", 0) != 0, avatar = u.str("avatar"), color = u.str("color"),
        avatarUrl = absUrl(u.str("avatarUrl")),
        createdAt = u.optDouble("created_at", 0.0), lastSeenAt = u.dbl("lastSeenAt"), lastSeenApp = u.str("lastSeenApp"),
        lastSeenIp = u.str("lastSeenIp"), failedLogins7d = u.int("failedLogins7d"), listenSec = u.dbl("listenSec"), plays = u.int("plays"),
        apps = u.optJSONArray("apps")?.let { a -> List(a.length()) { a.optString(it) } },
        households = u.optJSONArray("households")?.let(::parseHouseholds).orEmpty(),
        families = u.familyNames(),
    )

    suspend fun fetchServerAccounts(): Result<List<ServerAccount>> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/users").optJSONArray("users").mapObjects(::parseServerAccount) }
    }

    private fun mapToJson(m: Map<String, Any?>): JSONObject = JSONObject().also { j -> m.forEach { (k, v) -> j.put(k, v ?: JSONObject.NULL) } }

    /** Adds an account (server admin). [fields] come from `accountBody`. */
    suspend fun createServerAccount(fields: Map<String, Any?>): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/users", "POST", mapToJson(fields)); Unit }
    }

    suspend fun updateServerAccount(id: String, fields: Map<String, Any?>): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/users/$id", "PATCH", mapToJson(fields)); Unit }
    }

    /** What the page of one account needs besides the account (server admin). */
    suspend fun fetchAccountOptions(id: String): Result<AccountOptions> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("/api/admin/users/$id/options")
            AccountOptions(
                playerLayout = parseLayout(o.optJSONObject("playerLayout")),
                family = o.optJSONObject("family")?.let { f ->
                    AccountFamily(
                        name = f.optString("name"),
                        castDevices = f.optJSONArray("castDevices").mapObjects { CastDeviceInfo(it.optString("deviceId"), it.optString("name")) },
                        cards = f.optJSONArray("cards").mapObjects(::parsePickCard),
                    )
                },
            )
        }
    }

    /** A card with only what choosing a child's books needs. */
    private fun parsePickCard(c: JSONObject): LanternCard {
        val meta = c.optJSONObject("card")
        return LanternCard(
            slug = c.optString("slug"), archiveName = c.optString("archiveName"), archiveSize = 0L,
            title = meta?.str("Title") ?: c.optString("archiveName", "Card"), author = meta?.str("Author").orEmpty(),
            cardId = "", category = "", languages = "", description = "",
            coverUrl = absUrl(c.str("coverUrl")), thumbUrl = absUrl(c.str("thumbUrl")), age = meta?.str("AgeRange").orEmpty(),
            tracks = c.optJSONArray("tracks").mapObjects { LanternTrack(num = it.optInt("num"), title = "", duration = 0.0, iconUrl = null, audioUrl = "") },
        )
    }

    suspend fun saveAccountPlayerLayout(id: String, layout: PlayerLayout): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/users/$id/player-layout", "PUT", JSONObject(playerLayoutBody(layout))); Unit }
    }

    suspend fun deleteServerAccount(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/users/$id", "DELETE"); Unit }
    }

    suspend fun fetchLibraryStats(): Result<LibraryStats> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("/api/admin/library/stats")
            val t = o.getJSONObject("totals")
            val c = o.getJSONObject("collections")
            val r = o.optJSONObject("recent")
            val p = o.getJSONObject("problems")
            fun ref(x: JSONObject) = CardRef(x.optString("slug"), x.optString("title"), x.optInt("tracks"), x.optDouble("duration", 0.0))
            val matrix = o.optJSONObject("matrix")
            LibraryStats(
                cardCount = t.optInt("cards"), tracks = t.optInt("tracks"), duration = t.optDouble("duration", 0.0),
                avgDuration = t.optDouble("avgDuration", 0.0), size = t.optDouble("size", 0.0),
                last7 = r?.int("last7"), last30 = r?.int("last30"),
                collectionCount = c.optInt("count"), cardsIn = c.optInt("cardsIn"), cardsOut = c.optInt("cardsOut"),
                categories = o.optJSONArray("categories").mapObjects {
                    CategoryStat(it.optString("name"), it.optInt("cards"), it.optInt("tracks"), it.optDouble("duration", 0.0), it.optDouble("size", 0.0))
                },
                languages = o.optJSONArray("languages").mapObjects { LanguageStat(it.optString("code"), it.optInt("cards"), it.optDouble("duration", 0.0)) },
                matrix = if (matrix == null) emptyMap() else matrix.keys().asSequence().associateWith { cat ->
                    val row = matrix.getJSONObject(cat)
                    row.keys().asSequence().associateWith { lang -> row.optInt(lang) }
                },
                buckets = o.optJSONArray("buckets").mapObjects { LengthBucket(it.optString("label"), it.optInt("cards"), it.optDouble("duration", 0.0)) },
                longest = o.optJSONArray("longest").mapObjects(::ref),
                shortest = o.optJSONArray("shortest").mapObjects(::ref),
                missingAudio = p.optJSONArray("missingAudio").mapObjects(::ref),
                zeroDuration = p.optJSONArray("zeroDuration").mapObjects(::ref),
                missingCover = p.optJSONArray("missingCover").mapObjects(::ref),
            )
        }
    }

    private fun parseShares(arr: org.json.JSONArray?): List<HouseholdShares> = arr.mapObjects {
        fun strings(key: String) = it.optJSONArray(key)?.let { a -> List(a.length()) { i -> a.optString(i) } } ?: emptyList()
        HouseholdShares(it.optString("id"), it.optString("name"), it.optBoolean("autoNewCards"), strings("collections"), strings("cards"), it.optInt("visibleCount"))
    }

    /** Every household with what is shared with it (server admin). */
    suspend fun fetchSharing(): Result<List<HouseholdShares>> = withContext(Dispatchers.IO) {
        runCatching { parseShares(adminCall("/api/admin/sharing").optJSONArray("households")) }
    }

    /** Shares ([on]) or unshares one card or collection with one household; returns that household's new row. */
    suspend fun setShared(householdId: String, kind: ShareKind, id: String, on: Boolean): Result<List<HouseholdShares>> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("households", org.json.JSONArray(listOf(householdId)))
                .put("collections", org.json.JSONArray(if (kind == ShareKind.COLLECTION) listOf(id) else emptyList<String>()))
                .put("cards", org.json.JSONArray(if (kind == ShareKind.CARD) listOf(id) else emptyList<String>()))
            parseShares(adminCall("/api/admin/sharing/${if (on) "share" else "unshare"}", "POST", body).optJSONArray("households"))
        }
    }

    /** Renames the signed-in adult and/or changes their PIN (the current PIN is needed to change it). */
    suspend fun updateAccount(username: String?, currentPin: String?, newPin: String?): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
            username?.let { body.put("username", it) }
            newPin?.let { body.put("current_pin", currentPin ?: ""); body.put("new_pin", it) }
            val o = adminCall("/api/auth/me", "PATCH", body)
            // Keep the saved name in step so the next launch shows it.
            o.optString("username").takeIf { it.isNotBlank() }?.let { n -> savedUser?.let { u -> savedUser = u.copy(username = n) } }
            Unit
        }
    }

    /** Whose history and statistics the signed-in adult's own plays are added to. */
    suspend fun saveListeningFor(value: ListeningFor): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("me", value.me).put("children", org.json.JSONArray(value.children)).put("usesDailyTime", value.usesDailyTime)
            adminCall("/api/me/listening-for", "PUT", body)
            Unit
        }
    }

    /** Closes the "Support Lantern" line for this account, on every device. */
    suspend fun hideSupport(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/me/prefs", "PUT", JSONObject().put("supportHidden", true)); Unit }
    }

    suspend fun fetchApprovals(): Result<Approvals> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("/api/admin/approvals")
            val arr = o.optJSONArray("cards")
            Approvals(
                kids = o.optInt("kids", 0),
                cards = buildList {
                    if (arr != null) for (i in 0 until arr.length()) {
                        val c = arr.getJSONObject(i)
                        add(
                            PendingCard(
                                slug = c.optString("slug"),
                                title = c.optString("title"),
                                author = c.optString("author"),
                                coverUrl = absUrl(c.str("coverUrl")),
                            )
                        )
                    }
                },
            )
        }
    }

    suspend fun approveCard(slug: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/approvals/${java.net.URLEncoder.encode(slug, "UTF-8").replace("+", "%20")}", "POST"); Unit }
    }

    suspend fun approveAllCards(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/approvals", "POST"); Unit }
    }

    /** The weekly digest: the active household's children, or (server admin, [allKids]) every child on the server. */
    suspend fun fetchDigest(allKids: Boolean = false): Result<List<KidDigest>> = withContext(Dispatchers.IO) {
        runCatching {
            val arr = adminCall("/api/admin/digest" + if (allKids) "" else "?scope=household").optJSONArray("kids") ?: return@runCatching emptyList()
            fun cards(a: org.json.JSONArray?): List<DigestCard> = buildList {
                if (a != null) for (i in 0 until a.length()) {
                    val c = a.getJSONObject(i)
                    add(DigestCard(c.optString("title"), c.optInt("plays", 0)))
                }
            }
            buildList {
                for (i in 0 until arr.length()) {
                    val k = arr.getJSONObject(i)
                    add(
                        KidDigest(
                            id = k.optString("id"),
                            username = k.optString("username"),
                            empty = k.optBoolean("empty", true),
                            plays = k.optInt("plays", 0),
                            listenSec = k.optDouble("listenSec", 0.0),
                            topCards = cards(k.optJSONArray("topCards")),
                            newFavourites = cards(k.optJSONArray("newFavourites")),
                            usualHour = if (k.isNull("usualHour")) null else k.optInt("usualHour"),
                            avatar = k.str("avatar"),
                            color = k.str("color"),
                            avatarUrl = absUrl(k.str("avatarUrl")),
                            families = k.familyNames(),
                        )
                    )
                }
            }
        }
    }

    // ---- Card editing (server admin) ----

    private fun parseEdited(c: JSONObject): EditedCard {
        val meta = c.optJSONObject("card") ?: JSONObject()
        val arr = c.optJSONArray("tracks")
        val tracks = if (arr == null) emptyList() else List(arr.length()) { i ->
            val t = arr.getJSONObject(i)
            LanternTrack(
                num = t.optInt("num", i + 1),
                title = t.optString("title", "Track ${i + 1}"),
                duration = t.optDouble("duration", 0.0),
                iconUrl = absUrl(t.str("iconUrl")),
                audioUrl = absUrl(t.str("audioUrl")) ?: "",
                startSec = t.optDoubleOrNull("startSec"),
                endSec = t.optDoubleOrNull("endSec"),
                originalTitle = if (t.has("originalTitle") && !t.isNull("originalTitle")) t.optString("originalTitle") else null,
                iconDefault = t.optBoolean("iconDefault", false),
                iconChosen = t.optBoolean("iconChosen", false),
            )
        }
        return EditedCard(
            title = meta.optString("Title", ""),
            author = meta.optString("Author", ""),
            category = meta.optString("Category", ""),
            age = meta.optString("AgeRange", ""),
            languages = meta.optString("Languages", ""),
            description = meta.optString("Description", ""),
            coverUrl = absUrl(c.str("coverUrl")),
            thumbUrl = absUrl(c.str("thumbUrl")),
            tracks = tracks,
            tracksChangedAt = meta.optDoubleOrNull("TracksChangedAt"),
            hasEdits = c.optBoolean("hasEdits", false),
        )
    }

    private fun artExtraBody(extra: String): JSONObject =
        JSONObject().also { if (extra.isNotBlank()) it.put("extra", extra.trim().take(500)) }

    private fun cardPath(slug: String) = "/api/admin/cards/${Uri.encode(slug)}"

    private fun editedFrom(o: JSONObject): EditedCard = parseEdited(o.getJSONObject("card"))

    suspend fun fetchCardFacets(): Result<CardFacets> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("/api/admin/card-facets")
            fun list(key: String) = o.optJSONArray(key)?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty()
            CardFacets(list("categories"), list("languages"))
        }
    }

    /** Saves the changed details ([changes] holds only those fields, see `editBody`). */
    suspend fun saveCardDetails(slug: String, changes: Map<String, String>): Result<EditedCard> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
            changes.forEach { (k, v) -> body.put(k, v) }
            editedFrom(adminCall(cardPath(slug), "PATCH", body))
        }
    }

    /** Renames tracks: displayed track number to the new title, "" puts a track back to its own title. */
    suspend fun saveTrackTitles(slug: String, titles: Map<String, String>): Result<EditedCard> = withContext(Dispatchers.IO) {
        runCatching {
            val t = JSONObject()
            titles.forEach { (k, v) -> t.put(k, v) }
            editedFrom(adminCall("${cardPath(slug)}/tracks/titles", "PUT", JSONObject().put("titles", t)))
        }
    }

    /** Saves a new track order ([order] holds the numbers shown now). The server rebuilds the card, which can take minutes. */
    suspend fun saveTrackOrder(slug: String, order: List<Int>, changedAt: Double?): Result<EditedCard> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("order", org.json.JSONArray(order)).put("changedAt", changedAt ?: JSONObject.NULL)
            editedFrom(adminCall("${cardPath(slug)}/tracks/order", "PUT", body, readTimeoutSec = 600))
        }
    }

    /** Starts copying a card into a draft for a new one; answers the job's id. */
    suspend fun duplicateCard(slug: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/cards/duplicate", "POST", JSONObject().put("slug", slug)).getString("jobId") }
    }

    /** Sends a picture as the multipart `file` field of a PUT, the way the web does. */
    private fun putFile(path: String, name: String, mime: String, bytes: ByteArray, tooBig: String = "That picture is over 10 MB."): JSONObject {
        val tok = token ?: error("Not logged in")
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", name, bytes.toRequestBody(mime.toMediaType()))
            .build()
        val req = Request.Builder().url("$serverUrl$path").header("Authorization", "Bearer $tok").put(multipart).build()
        client.newCall(req).execute().use { res ->
            val text = res.body?.string().orEmpty()
            if (res.code == 401) throw SessionExpired()
            if (!res.isSuccessful) {
                val detail = runCatching { JSONObject(text).optString("detail") }.getOrNull().orEmpty()
                error(if (res.code == 413) tooBig else detail.ifBlank { "The picture could not be saved. Try again." })
            }
            return JSONObject(text.ifBlank { "{}" })
        }
    }

    private fun readPicked(context: Context, uri: Uri): Pair<String, ByteArray> {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("Couldn't read that picture.")
        return resolveFileName(context, uri) to bytes
    }

    /**
     * Sets the profile photo of [target]. [jpeg] is the cropped picture (see [cropAvatarJpeg]). Returns the new photo
     * address (full URL, new each time so the old picture is not shown from cache).
     */
    suspend fun uploadAvatarPhoto(target: PhotoTarget, jpeg: ByteArray): Result<String?> = withContext(Dispatchers.IO) {
        runCatching {
            val url = absUrl(putFile(target.path, "photo.jpg", "image/jpeg", jpeg, "That picture is over 5 MB.").str("avatarUrl"))
            if (target == PhotoTarget.Me) savedUser?.let { savedUser = it.copy(avatarUrl = url) }
            url
        }
    }

    /** Removes a profile photo; the emoji or letter shows again. */
    suspend fun deleteAvatarPhoto(target: PhotoTarget): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            adminCall(target.path, "DELETE")
            if (target == PhotoTarget.Me) savedUser?.let { savedUser = it.copy(avatarUrl = null) }
        }
    }

    suspend fun uploadCardArt(context: Context, slug: String, uri: Uri, mime: String): Result<EditedCard> = withContext(Dispatchers.IO) {
        runCatching {
            val (name, bytes) = readPicked(context, uri)
            editedFrom(putFile("${cardPath(slug)}/art", name, mime, bytes))
        }
    }

    suspend fun resetCardArt(slug: String): Result<EditedCard> = withContext(Dispatchers.IO) {
        runCatching { editedFrom(adminCall("${cardPath(slug)}/art", "DELETE")) }
    }

    suspend fun generateCardArt(slug: String, extra: String): Result<ArtPreview> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("${cardPath(slug)}/art/generate", "POST", artExtraBody(extra), readTimeoutSec = 600)
            ArtPreview(o.getString("previewId"), absUrl(o.getString("url")) ?: o.getString("url"))
        }
    }

    suspend fun applyCardArt(slug: String, previewId: String): Result<EditedCard> = withContext(Dispatchers.IO) {
        runCatching { editedFrom(adminCall("${cardPath(slug)}/art/apply", "POST", JSONObject().put("previewId", previewId))) }
    }

    // ---- Collections (server admin) ----

    private fun collectionPath(key: String) = "/api/admin/collections/${Uri.encode(key)}"

    private fun parseBook(o: JSONObject) = CollectionBook(
        slug = o.optString("slug"),
        title = o.optString("title"),
        author = o.optString("author"),
        cover = absUrl(o.str("cover")),
        thumb = absUrl(o.str("thumb")),
    )

    private fun parseCollectionArt(o: JSONObject) = CollectionArtResult(
        o.getString("key"),
        absUrl(o.str("coverUrl")),
        o.optBoolean("customArt"),
        absUrl(o.str("thumbUrl")),
    )

    suspend fun fetchCollections(): Result<CollectionsData> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("/api/admin/collections")
            CollectionsData(
                collections = o.optJSONArray("collections").mapObjects { c ->
                    AdminCollection(
                        key = c.optString("key"), name = c.optString("name"), source = c.optString("source"),
                        hidden = c.optBoolean("hidden"),
                        slugs = c.optJSONArray("slugs")?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty(),
                        cards = c.optJSONArray("cards").mapObjects(::parseBook),
                        coverUrl = absUrl(c.str("coverUrl")), customArt = c.optBoolean("customArt"),
                        thumbUrl = absUrl(c.str("thumbUrl")),
                    )
                },
                library = o.optJSONArray("library").mapObjects(::parseBook),
            )
        }
    }

    /** Creates an empty collection and returns its key. */
    suspend fun createCollection(name: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            adminCall("/api/admin/collections", "POST", JSONObject().put("name", name).put("slugs", org.json.JSONArray())).getString("key")
        }
    }

    /** Renames and/or replaces the cards (in order). A null leaves that part alone. Returns the key, which changes for an automatic collection. */
    suspend fun updateCollection(key: String, name: String? = null, slugs: List<String>? = null): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
            if (name != null) body.put("name", name)
            if (slugs != null) body.put("slugs", org.json.JSONArray(slugs))
            adminCall(collectionPath(key), "PATCH", body).getString("key")
        }
    }

    /** Shares a collection with every household (what the web does for a new collection unless it is unticked). */
    suspend fun shareCollectionWithAll(key: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("households", org.json.JSONArray(listOf("all")))
                .put("collections", org.json.JSONArray(listOf(key)))
                .put("cards", org.json.JSONArray())
            adminCall("/api/admin/sharing/share", "POST", body); Unit
        }
    }

    suspend fun deleteCollection(key: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall(collectionPath(key), "DELETE"); Unit }
    }

    suspend fun restoreCollection(key: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("${collectionPath(key)}/restore", "POST"); Unit }
    }

    suspend fun uploadCollectionArt(context: Context, key: String, uri: Uri, mime: String): Result<CollectionArtResult> = withContext(Dispatchers.IO) {
        runCatching {
            val (name, bytes) = readPicked(context, uri)
            parseCollectionArt(putFile("${collectionPath(key)}/art", name, mime, bytes))
        }
    }

    suspend fun resetCollectionArt(key: String): Result<CollectionArtResult> = withContext(Dispatchers.IO) {
        runCatching { parseCollectionArt(adminCall("${collectionPath(key)}/art", "DELETE")) }
    }

    suspend fun generateCollectionArt(key: String, extra: String): Result<ArtPreview> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("${collectionPath(key)}/art/generate", "POST", artExtraBody(extra), readTimeoutSec = 600)
            ArtPreview(o.getString("previewId"), absUrl(o.getString("url")) ?: o.getString("url"))
        }
    }

    suspend fun applyCollectionArt(key: String, previewId: String): Result<CollectionArtResult> = withContext(Dispatchers.IO) {
        runCatching { parseCollectionArt(adminCall("${collectionPath(key)}/art/apply", "POST", JSONObject().put("previewId", previewId))) }
    }

    /** Asks the AI for suggestions (for one collection, or all). Returns the line to show. The call can take a minute. */
    suspend fun askAiForSuggestions(key: String? = null): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().also { if (key != null) it.put("collection_key", key) }
            val o = adminCall("/api/admin/ai/suggest", "POST", body, readTimeoutSec = 600)
            askAiMessage(o.str("message"), if (o.isNull("added") || !o.has("added")) null else o.optInt("added"))
        }
    }

    // ---- Server admin: System settings (AI assistant, pictures, downloads, family devices) ----

    private fun parseModelMap(o: JSONObject?): Map<String, String> =
        o?.keys()?.asSequence()?.associateWith { o.optString(it) }.orEmpty()

    private fun parseAbilities(o: JSONObject?): AiAbilities? = o?.let {
        fun can(name: String): Boolean? = if (it.has(name) && !it.isNull(name)) it.optBoolean(name) else null
        AiAbilities(can("text"), can("pictures"), can("listens"))
    }

    /** Which AI features can be used now, and what is wrong with those that can't (server admin). */
    suspend fun fetchAiStatus(): Result<AiStatus> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("/api/admin/ai/status")
            AiStatus.Known(
                AiFeature.entries.mapNotNull { f ->
                    o.optJSONObject(f.key)?.let {
                        f to AiFeatureStatus(it.optBoolean("ready"), it.str("problem").orEmpty(), if (it.str("setup") == "pictures") AiSetupPage.PICTURES else AiSetupPage.TEXT)
                    }
                }.toMap(),
            )
        }
    }

    private fun parseAiSettings(o: JSONObject, defaults: Map<String, String>) = AiSettings(
        provider = o.optString("provider", "anthropic"),
        model = o.str("model").orEmpty(),
        baseUrl = o.str("base_url").orEmpty(),
        enabled = o.optBoolean("enabled", false),
        styleRules = o.str("style_rules").orEmpty(),
        hasKey = o.optBoolean("has_key", false),
        keyLast4 = o.str("key_last4").orEmpty(),
        defaultModels = o.optJSONObject("defaultModels")?.let { parseModelMap(it) } ?: defaults,
        problem = o.str("problem").orEmpty(),
        abilities = parseAbilities(o.optJSONObject("abilities")),
        note = o.str("note").orEmpty(),
    )

    private fun parseImageSettings(o: JSONObject) = ImageSettings(
        provider = o.str("provider").orEmpty(),
        model = o.str("model").orEmpty(),
        style = o.str("style").orEmpty(),
        defaultStyle = o.str("defaultStyle").orEmpty(),
        defaultModel = o.str("defaultModel").orEmpty(),
        defaultModels = parseModelMap(o.optJSONObject("defaultModels")),
        hasKey = o.optBoolean("has_key", false),
        keyLast4 = o.str("key_last4").orEmpty(),
        usesTextKey = o.optBoolean("uses_text_key", false),
        ready = o.optBoolean("ready", false),
        problem = o.str("problem").orEmpty(),
        abilities = parseAbilities(o.optJSONObject("abilities")),
        note = o.str("note").orEmpty(),
    )

    suspend fun fetchAiSettings(): Result<AiSettings> = withContext(Dispatchers.IO) {
        runCatching { parseAiSettings(adminCall("/api/admin/ai/settings"), emptyMap()) }
    }

    /** Saves the AI assistant's settings. A null key keeps the saved one. The key is only ever sent, never kept or shown. */
    suspend fun saveAiSettings(r: AiSaveRequest, previous: AiSettings?): Result<AiSettings> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("provider", r.provider).put("model", r.model).put("base_url", r.baseUrl)
                .put("enabled", r.enabled).put("style_rules", r.styleRules)
                .put("api_key", r.apiKey ?: JSONObject.NULL).put("clear_key", r.clearKey)
            parseAiSettings(adminCall("/api/admin/ai/settings", "PUT", body), previous?.defaultModels.orEmpty())
        }
    }

    suspend fun fetchAiModels(): Result<AiModels> = fetchModels("/api/admin/ai/models")

    suspend fun fetchImageModels(): Result<AiModels> = fetchModels("/api/admin/ai/image-models")

    private suspend fun fetchModels(path: String): Result<AiModels> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall(path, readTimeoutSec = 60)
            val arr = o.optJSONArray("models")
            val details = o.optJSONArray("details").mapObjects { d -> d.optString("id") to parseAbilities(d)!! }.toMap()
            AiModels(List(arr?.length() ?: 0) { arr!!.optString(it) }, o.str("error").orEmpty(), details)
        }
    }

    /** Asks the provider a trivial question. The server answers "Connected" or why not, also when it fails. */
    suspend fun testAi(): Result<AiTest> = runTest("/api/admin/ai/test", 60)

    /** Makes one small picture with the saved settings, which can take minutes. */
    suspend fun testImages(): Result<AiTest> = runTest("/api/admin/ai/image-test", 600)

    private suspend fun runTest(path: String, seconds: Long): Result<AiTest> = withContext(Dispatchers.IO) {
        runCatching { adminCall(path, "POST", readTimeoutSec = seconds).let { AiTest(it.optBoolean("ok"), it.optString("message", "Done.")) } }
    }

    suspend fun fetchImageSettings(): Result<ImageSettings> = withContext(Dispatchers.IO) {
        runCatching { parseImageSettings(adminCall("/api/admin/ai/image-settings")) }
    }

    suspend fun saveImageSettings(r: ImageSaveRequest): Result<ImageSettings> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("provider", r.provider).put("model", r.model).put("style", r.style)
                .put("api_key", r.apiKey ?: JSONObject.NULL).put("clear_key", r.clearKey)
            parseImageSettings(adminCall("/api/admin/ai/image-settings", "PUT", body))
        }
    }

    private fun parseServerSettings(o: JSONObject) =
        ServerSettings(o.optBoolean("allowDownloads", false), o.optBoolean("recapEnabled", true), o.optBoolean("recapEveryone", true))

    suspend fun fetchServerSettings(): Result<ServerSettings> = withContext(Dispatchers.IO) {
        runCatching { parseServerSettings(adminCall("/api/admin/settings")) }
    }

    /** Changes the switches that are given and leaves the others as they are. */
    suspend fun saveServerSettings(allowDownloads: Boolean? = null, recapEnabled: Boolean? = null, recapEveryone: Boolean? = null): Result<ServerSettings> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
            allowDownloads?.let { body.put("allowDownloads", it) }
            recapEnabled?.let { body.put("recapEnabled", it) }
            recapEveryone?.let { body.put("recapEveryone", it) }
            parseServerSettings(adminCall("/api/admin/settings", "PUT", body))
        }
    }

    /** Every household's family devices (server admin). */
    suspend fun fetchFamilyDevices(): Result<List<FamilyDevice>> = withContext(Dispatchers.IO) {
        runCatching {
            adminCall("/api/auth/family-devices").optJSONArray("devices").mapObjects { d ->
                FamilyDevice(
                    id = d.optString("id"), name = d.optString("name"), createdAt = d.optDouble("created_at", 0.0),
                    lastUsedAt = d.dbl("last_used_at"), createdBy = d.str("created_by"), current = d.optBoolean("current", false),
                )
            }
        }
    }

    suspend fun revokeFamilyDevice(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/auth/family-devices/${java.net.URLEncoder.encode(id, "UTF-8")}", "DELETE"); Unit }
    }

    suspend fun fetchApiTokens(): Result<List<ApiToken>> = withContext(Dispatchers.IO) {
        runCatching {
            adminCall("/api/auth/tokens").optJSONArray("tokens").mapObjects { t ->
                ApiToken(
                    id = t.optString("id"), name = t.optString("name"), createdAt = t.optDouble("created_at", 0.0), lastUsedAt = t.dbl("last_used_at"),
                    // An older server sends neither: no expiry, full access.
                    expiresAt = t.dbl("expires_at"), scope = tokenScopeOf(t.str("scope")),
                )
            }
        }
    }

    /** Makes a token. The value is only in this answer; the server keeps a hash. */
    suspend fun createApiToken(
        name: String,
        expiresDays: Int? = DEFAULT_TOKEN_EXPIRY_DAYS,
        scope: TokenScope = TokenScope.FULL,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("name", tokenNameOrDefault(name))
                .put("expires_days", expiresDays ?: JSONObject.NULL)
                .put("scope", scope.wire)
            adminCall("/api/auth/tokens", "POST", body).getString("token")
        }
    }

    /**
     * Changes the signed-in adult's password. The server ends every other session and answers with a fresh
     * token pair for this one; both are stored right away, where sign-in keeps them, so this device stays signed in.
     */
    suspend fun changePassword(current: String, new: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("current_password", current).put("new_password", new).put("client", "app")
            val obj = adminCall("/api/auth/password", "POST", body)
            val fresh = obj.optString("token").ifEmpty { null } ?: throw SessionExpired()
            token = fresh
            refreshToken = obj.optString("refreshToken").ifEmpty { null }
            Unit
        }
    }

    suspend fun revokeApiToken(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/auth/tokens/${java.net.URLEncoder.encode(id, "UTF-8")}", "DELETE"); Unit }
    }

    suspend fun fetchSuggestions(): Result<List<CollectionSuggestion>> = withContext(Dispatchers.IO) {
        runCatching {
            adminCall("/api/admin/ai/suggestions?status=pending").optJSONArray("suggestions").mapObjects { s ->
                CollectionSuggestion(
                    id = s.optInt("id"), kind = s.optString("kind"), collectionName = s.optString("collection_name"),
                    reason = s.optString("reason").takeIf { it != "null" }.orEmpty(),
                    cards = s.optJSONArray("cards").mapObjects(::parseBook),
                )
            }
        }
    }

    suspend fun acceptSuggestion(id: Int, slugs: List<String>, name: String?): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("slugs", org.json.JSONArray(slugs))
            if (name != null) body.put("name", name)
            adminCall("/api/admin/ai/suggestions/$id/accept", "POST", body); Unit
        }
    }

    suspend fun rejectSuggestion(id: Int): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/ai/suggestions/$id/reject", "POST"); Unit }
    }

    suspend fun fetchIcons(query: String, page: Int): Result<IconPage> = withContext(Dispatchers.IO) {
        runCatching { iconPage(adminCall(iconsPath(query, page))) }
    }

    /** The pictures a person who adds cards may choose from: the library, as far as their family can see it. */
    suspend fun fetchCardIcons(query: String, page: Int): Result<IconPage> = withContext(Dispatchers.IO) {
        runCatching { iconPage(adminCall(iconsPath(query, page).replace("/api/admin/icons", "/api/admin/cards/icons"))) }
    }

    /** A picture for each name, in order; null where nothing fits. */
    suspend fun matchCardIcons(titles: List<String>): Result<List<TrackIcon?>> = withContext(Dispatchers.IO) {
        runCatching {
            val arr = adminCall("/api/admin/cards/icons/match", "POST", JSONObject().put("titles", org.json.JSONArray(titles))).optJSONArray("icons")
            List(titles.size) { i -> arr?.optJSONObject(i)?.let { trackIcon(it) } }
        }
    }

    /** Has a picture drawn for a name (server admin, with picture making set up). */
    suspend fun drawCardIcon(title: String): Result<TrackIcon> = withContext(Dispatchers.IO) {
        runCatching { trackIcon(adminCall("/api/admin/cards/icons/draw", "POST", JSONObject().put("title", title), readTimeoutSec = 600)) ?: error("No picture came back") }
    }

    private fun trackIcon(o: JSONObject): TrackIcon? {
        val id = o.str("id") ?: return null
        return TrackIcon(id, absUrl(o.str("url")) ?: return null)
    }

    private fun iconPage(o: JSONObject): IconPage {
            val arr = o.optJSONArray("items")
            val items = if (arr == null) emptyList() else List(arr.length()) { i ->
                val it = arr.getJSONObject(i)
                val titles = it.optJSONArray("titles")?.let { a -> List(a.length()) { n -> a.optString(n) } }.orEmpty()
                LibraryIcon(it.getString("id"), absUrl(it.str("url")) ?: "", titles, it.optInt("count", 0))
            }
            return IconPage(items, o.optInt("total", items.size), o.optBoolean("canDraw"))
    }

    suspend fun setTrackIcon(slug: String, num: Int, iconId: String): Result<EditedCard> = withContext(Dispatchers.IO) {
        runCatching { editedFrom(adminCall("${cardPath(slug)}/tracks/$num/icon", "PUT", JSONObject().put("iconId", iconId))) }
    }

    suspend fun uploadTrackIcon(context: Context, slug: String, num: Int, uri: Uri): Result<EditedCard> = withContext(Dispatchers.IO) {
        runCatching {
            val (name, bytes) = readPicked(context, uri)
            editedFrom(putFile("${cardPath(slug)}/tracks/$num/icon", name, "image/png", bytes))
        }
    }

    suspend fun clearTrackIcon(slug: String, num: Int): Result<EditedCard> = withContext(Dispatchers.IO) {
        runCatching { editedFrom(adminCall("${cardPath(slug)}/tracks/$num/icon", "DELETE")) }
    }

    // ---- Export an Audiobookshelf card as a card file ----

    private fun parseJob(o: JSONObject) = ExportJob(
        jobId = o.getString("jobId"),
        status = o.optString("status", "queued"),
        progress = o.optDouble("progress", 0.0),
        step = o.optString("step", ""),
        error = o.optString("error", ""),
        fileName = o.optString("fileName", ""),
        size = if (o.has("size") && !o.isNull("size")) o.optLong("size") else null,
    )

    suspend fun startExport(slug: String, mode: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/abs-cards/${Uri.encode(slug)}/export", "POST", JSONObject().put("mode", mode)).getString("jobId") }
    }

    /** The card's newest export, or null when it has none (404). */
    suspend fun fetchLatestExport(slug: String): Result<ExportJob?> = withContext(Dispatchers.IO) {
        runCatching {
            try {
                parseJob(adminCall("/api/admin/abs-cards/${Uri.encode(slug)}/export")) as ExportJob?
            } catch (e: IllegalStateException) {
                if (e.message == "No export for this card") null else throw e
            }
        }
    }

    suspend fun fetchExportJob(id: String): Result<ExportJob> = withContext(Dispatchers.IO) {
        runCatching { parseJob(adminCall("/api/admin/abs-export/jobs/${Uri.encode(id)}")) }
    }

    suspend fun cancelExport(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/admin/abs-export/jobs/${Uri.encode(id)}/cancel", "POST"); Unit }
    }

    /** Saves a finished export to [dest] (a document the person chose). */
    suspend fun downloadExport(context: Context, id: String, dest: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val tok = token ?: error("Not logged in")
            val req = Request.Builder().url("$serverUrl/api/admin/abs-export/jobs/${Uri.encode(id)}/download")
                .header("Authorization", "Bearer $tok").build()
            // A card file can be big and slow to start: no read timeout while it streams.
            client.newBuilder().readTimeout(0, TimeUnit.SECONDS).build().newCall(req).execute().use { res ->
                if (res.code == 401) throw SessionExpired()
                if (!res.isSuccessful) error(errorDetail(res) ?: "The download failed (${res.code})")
                val input = res.body?.byteStream() ?: error("The download failed")
                val out = context.contentResolver.openOutputStream(dest) ?: error("Couldn't write the file.")
                input.use { src -> out.use { src.copyTo(it) } }
                Unit
            }
        }
    }

    // ---- A card's .7z with its edits ----

    suspend fun startEditedArchive(slug: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/cards/${Uri.encode(slug)}/edited-archive", "POST").getString("jobId") }
    }

    suspend fun fetchEditedArchive(id: String): Result<ExportJob> = withContext(Dispatchers.IO) {
        runCatching { parseJob(adminCall("/api/edited-archives/${Uri.encode(id)}")) }
    }

    /** Stops the job, or deletes its file when it has finished. */
    suspend fun cancelEditedArchive(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("/api/edited-archives/${Uri.encode(id)}/cancel", "POST"); Unit }
    }

    /** Saves a finished copy to [dest] (a document the person chose). */
    suspend fun downloadEditedArchive(context: Context, id: String, dest: Uri): Result<Unit> =
        downloadFile(context, "$serverUrl/api/edited-archives/${Uri.encode(id)}/download", dest)

    /** Saves an authenticated file (e.g. a card's .7z or full-resolution cover) to [dest]. */
    suspend fun downloadFile(context: Context, url: String, dest: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val tok = token ?: error("Not logged in")
            val req = Request.Builder().url(url).header("Authorization", "Bearer $tok").build()
            // A card file can be big and slow to start: no read timeout while it streams.
            client.newBuilder().readTimeout(0, TimeUnit.SECONDS).build().newCall(req).execute().use { res ->
                if (res.code == 401) throw SessionExpired()
                if (!res.isSuccessful) error(errorDetail(res) ?: "The download failed (${res.code})")
                val input = res.body?.byteStream() ?: error("The download failed")
                val out = context.contentResolver.openOutputStream(dest) ?: error("Couldn't write the file.")
                input.use { src -> out.use { src.copyTo(it) } }
                Unit
            }
        }
    }

    /** Saves a card's original .7z (its `downloadUrl`) to [dest]. */
    suspend fun downloadArchive(context: Context, url: String, dest: Uri): Result<Unit> = downloadFile(context, url, dest)

    suspend fun uploadArchives(context: Context, uris: List<Uri>): Result<List<String>> = withContext(Dispatchers.IO) {
        val tok = token ?: return@withContext Result.failure(IllegalStateException("Not logged in"))
        runCatching {
            val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            uris.forEach { uri ->
                val name = resolveFileName(context, uri)
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Cannot read $name")
                multipart.addFormDataPart(
                    "files",
                    name,
                    bytes.toRequestBody("application/x-7z-compressed".toMediaType())
                )
            }
            val req = Request.Builder()
                .url("$serverUrl/api/admin/archives/upload")
                .header("Authorization", "Bearer $tok")
                .post(multipart.build())
                .build()

            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) error("Upload failed (${res.code})")
                val arr = JSONObject(res.body?.string() ?: "{}").optJSONArray("results") ?: return@use emptyList()
                buildList {
                    for (i in 0 until arr.length()) {
                        val r = arr.getJSONObject(i)
                        val fn = r.optString("filename")
                        if (r.optBoolean("ok")) add("Uploaded: $fn")
                        else add("Failed $fn: ${r.optString("error")}")
                    }
                }
            }
        }
    }

    // ---- Server admin: Audiobookshelf servers and the book import ----
    // API keys go out only in the body of add/edit and are never kept, returned or logged.

    private fun JSONObject.strings(key: String): List<String> = optJSONArray(key)?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty()

    private fun parseAbsSource(o: JSONObject) = AbsSource(
        id = o.getString("id"),
        name = o.optString("name"),
        baseUrl = o.optString("baseUrl"),
        hasKey = o.optBoolean("hasKey"),
        lastOkAt = o.optDoubleOrNull("lastOkAt"),
        lastError = o.str("lastError"),
    )

    private fun absSourcePath(id: String) = "/api/admin/abs-sources/${Uri.encode(id)}"

    suspend fun fetchAbsSources(): Result<List<AbsSource>> = withContext(Dispatchers.IO) {
        runCatching {
            val a = adminCall("/api/admin/abs-sources").optJSONArray("sources")
            if (a == null) emptyList() else List(a.length()) { parseAbsSource(a.getJSONObject(it)) }
        }
    }

    /** Adds a server. The key is sent once and not kept. */
    suspend fun addAbsSource(name: String, baseUrl: String, apiKey: String): Result<AbsSource> = withContext(Dispatchers.IO) {
        runCatching {
            parseAbsSource(adminCall("/api/admin/abs-sources", "POST", JSONObject().put("name", name.trim()).put("baseUrl", baseUrl.trim()).put("apiKey", apiKey.trim())))
        }
    }

    /** Edits a server. An empty [apiKey] keeps the stored key, which the server refuses when the address changed. */
    suspend fun editAbsSource(id: String, name: String, baseUrl: String, apiKey: String): Result<AbsSource> = withContext(Dispatchers.IO) {
        runCatching {
            parseAbsSource(adminCall(absSourcePath(id), "PATCH", JSONObject().put("name", name.trim()).put("baseUrl", baseUrl.trim()).put("apiKey", apiKey.trim())))
        }
    }

    suspend fun deleteAbsSource(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall(absSourcePath(id), "DELETE"); Unit }
    }

    /** Tries the connection. The server answers 200 for an unreachable Audiobookshelf, with `ok` false. */
    suspend fun testAbsSource(id: String): Result<AbsTestResult> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("${absSourcePath(id)}/test", "POST", readTimeoutSec = 60)
            AbsTestResult(o.optBoolean("ok"), o.str("username").orEmpty(), o.str("error").orEmpty())
        }
    }

    suspend fun fetchAbsLibraries(sourceId: String): Result<List<AbsLibrary>> = withContext(Dispatchers.IO) {
        runCatching {
            val a = adminCall("${absSourcePath(sourceId)}/libraries", readTimeoutSec = 60).optJSONArray("libraries")
            if (a == null) emptyList() else List(a.length()) { a.getJSONObject(it).let { l -> AbsLibrary(l.getString("id"), l.optString("name")) } }
        }
    }

    private fun parseNamed(a: org.json.JSONArray?): List<AbsNamed> =
        if (a == null) emptyList() else List(a.length()) { a.getJSONObject(it).let { n -> AbsNamed(n.optString("id"), n.optString("name")) } }

    suspend fun fetchAbsFilters(sourceId: String, libraryId: String): Result<AbsFilterOptions> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("${absSourcePath(sourceId)}/libraries/${Uri.encode(libraryId)}/filters", readTimeoutSec = 60)
            AbsFilterOptions(parseNamed(o.optJSONArray("authors")), parseNamed(o.optJSONArray("series")))
        }
    }

    private fun parseAbsItem(o: JSONObject) = AbsItem(
        id = o.getString("id"),
        title = o.optString("title"),
        author = o.optString("author"),
        series = o.optString("series"),
        duration = o.optDouble("duration", 0.0),
        added = o.optBoolean("added"),
        cardSlug = o.str("cardSlug"),
        coverUrl = absUrl(o.str("coverUrl")),
    )

    /** One page of books; [query] comes from [absItemsQuery]. */
    suspend fun fetchAbsItems(sourceId: String, libraryId: String, query: String): Result<AbsItemPage> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("${absSourcePath(sourceId)}/libraries/${Uri.encode(libraryId)}/items?$query", readTimeoutSec = 120)
            val a = o.optJSONArray("items")
            AbsItemPage(
                items = if (a == null) emptyList() else List(a.length()) { parseAbsItem(a.getJSONObject(it)) },
                total = o.optInt("total"), page = o.optInt("page", 1), limit = o.optInt("limit", ABS_PAGE_SIZE), truncated = o.optBoolean("truncated"),
            )
        }
    }

    suspend fun fetchAbsDetail(sourceId: String, itemId: String): Result<AbsDetail> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("${absSourcePath(sourceId)}/items/${Uri.encode(itemId)}", readTimeoutSec = 60)
            fun <T> objects(key: String, make: (JSONObject) -> T): List<T> =
                o.optJSONArray(key)?.let { a -> List(a.length()) { make(a.getJSONObject(it)) } }.orEmpty()
            AbsDetail(
                id = o.getString("id"), title = o.optString("title"), subtitle = o.optString("subtitle"),
                authors = o.strings("authors"), narrators = o.strings("narrators"),
                series = objects("series") { AbsSeriesRef(it.optString("name"), it.optString("sequence")) },
                genres = o.strings("genres"), description = o.optString("description"), year = o.optString("year"),
                duration = o.optDouble("duration", 0.0),
                chapters = objects("chapters") { AbsChapter(it.optString("title"), it.optDouble("start"), it.optDouble("end")) },
                tracks = objects("tracks") { AbsPart(it.optInt("index"), it.optString("title"), it.optDouble("duration")) },
                added = o.optBoolean("added"), coverUrl = absUrl(o.str("coverUrl")),
            )
        }
    }

    private fun parseCollectionRef(o: JSONObject?): CollectionRef? =
        if (o == null) null else CollectionRef(o.str("id"), o.str("name"), o.str("newName"))

    private fun parsePreviewTracks(a: org.json.JSONArray?): List<PreviewTrack> =
        if (a == null) emptyList() else List(a.length()) { a.getJSONObject(it).let { t -> PreviewTrack(t.optInt("num"), t.optString("title"), t.optDouble("duration", 0.0), absUrl(t.optString("iconUrl").takeIf { u -> u.isNotEmpty() && u != "null" })) } }

    /** Reads the picked books from Audiobookshelf and asks the AI (if it is on) for details. Can take a few minutes. */
    suspend fun suggestAbsImport(sourceId: String, itemIds: List<String>): Result<SuggestResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("sourceId", sourceId).put("itemIds", org.json.JSONArray(itemIds))
            val o = adminCall("/api/admin/abs-import/suggest", "POST", body, readTimeoutSec = 300)
            val arr = o.optJSONArray("items")
            SuggestResponse(
                aiReady = o.optBoolean("aiReady"),
                languages = o.strings("languages"), categories = o.strings("categories"), ageRanges = o.strings("ageRanges"),
                collections = parseNamed(o.optJSONArray("collections")),
                items = if (arr == null) emptyList() else List(arr.length()) { i ->
                    val e = arr.getJSONObject(i)
                    val m = e.optJSONObject("metadata")
                    val s = e.optJSONObject("suggestion")
                    val tt = e.optJSONObject("trackTitles")
                    SuggestEntry(
                        itemId = e.getString("itemId"), added = e.optBoolean("added"), cardSlug = e.str("cardSlug"),
                        metadata = m?.let { AbsMeta(it.optString("title"), it.optString("author"), it.str("description").orEmpty(), it.str("language").orEmpty()) },
                        error = e.str("error"),
                        suggestion = s?.let {
                            AbsSuggestion(
                                it.optString("title"), it.optString("author"), it.optString("category"), it.optString("age"),
                                it.str("description").orEmpty(), parseCollectionRef(it.optJSONObject("collection")), it.str("language").orEmpty(),
                            )
                        },
                        ai = e.optBoolean("ai"), aiError = e.str("aiError"),
                        tracks = parsePreviewTracks(e.optJSONArray("tracks")),
                        trackTitles = tt?.keys()?.asSequence()?.associateWith { k -> tt.optString(k) }.orEmpty(),
                        trackError = e.str("trackError"),
                    )
                },
            )
        }
    }

    /** The tracks a card made from this book would have, with [title] standing in for a one-file book's name. */
    suspend fun previewAbsTracks(sourceId: String, itemId: String, title: String): Result<List<PreviewTrack>> = withContext(Dispatchers.IO) {
        runCatching {
            val q = "source=${Uri.encode(sourceId)}&item=${Uri.encode(itemId)}&title=${Uri.encode(title)}"
            parsePreviewTracks(adminCall("/api/admin/abs-cards/preview-tracks?$q", readTimeoutSec = 60).optJSONArray("tracks"))
        }
    }

    private fun collectionJson(c: CollectionRef): JSONObject = JSONObject().also {
        if (!c.id.isNullOrEmpty()) it.put("id", c.id) else it.put("newName", c.newName.orEmpty())
    }

    private fun jobItemJson(i: JobItemBody): JSONObject = JSONObject().put("itemId", i.itemId)
        .put("overrides", JSONObject().also { o -> i.overrides.forEach { (k, v) -> o.put(k, v) } })
        .put("collection", i.collection?.let { collectionJson(it) } ?: JSONObject.NULL)

    private fun parseImportJob(o: JSONObject): ImportJob {
        val c = o.optJSONObject("counts")
        val results = o.optJSONArray("results")
        val items = o.optJSONArray("items")
        return ImportJob(
            id = o.getString("id"), sourceId = o.optString("sourceId"), status = o.optString("status"),
            total = o.optInt("total"), done = o.optInt("done"),
            counts = JobCounts(c?.optInt("created") ?: 0, c?.optInt("exists") ?: 0, c?.optInt("error") ?: 0),
            results = if (results == null) emptyList() else List(results.length()) { i ->
                val r = results.getJSONObject(i)
                JobResult(
                    r.optString("itemId"), r.optString("title"), r.optString("status"), r.str("slug"), r.str("cardId"), r.str("message"),
                    draftId = r.str("draftId"),
                    prefill = r.optJSONObject("prefill")?.let { p ->
                        parsePrefill(p)
                    },
                    failed = r.optJSONArray("failed").mapObjects { FailedFile(it.str("title").orEmpty(), it.str("message").orEmpty()) },
                    canRetry = r.optBoolean("canRetry") || o.optBoolean("canRetry"),
                    added = r.int("added") ?: 0,
                )
            },
            items = if (items == null) emptyList() else List(items.length()) { i ->
                val row = items.getJSONObject(i)
                val ov = row.optJSONObject("overrides")
                JobItemBody(row.optString("itemId"), ov?.keys()?.asSequence()?.associateWith { k -> ov.optString(k) }.orEmpty(), parseCollectionRef(row.optJSONObject("collection")))
            },
            batchCollection = parseCollectionRef(o.optJSONObject("batchCollection")),
            households = o.strings("households"),
            kind = o.optString("kind", "import").ifBlank { "import" },
            createdAt = o.optDouble("createdAt", 0.0),
            updatedAt = o.optDoubleOrNull("updatedAt"),
            finishedAt = o.optDoubleOrNull("finishedAt"),
            note = o.str("note"),
        )
    }

    /** Starts the background import. The server allows one at a time and answers 409 while another runs. */
    suspend fun startAbsImport(sourceId: String, items: List<JobItemBody>, batch: CollectionRef?, households: List<String>): Result<ImportJob> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("sourceId", sourceId)
                .put("items", org.json.JSONArray().also { a -> items.forEach { a.put(jobItemJson(it)) } })
                .put("households", org.json.JSONArray(households))
            if (batch != null) body.put("batchCollection", collectionJson(batch))
            parseImportJob(adminCall("/api/admin/abs-import/jobs", "POST", body))
        }
    }

    suspend fun retryAbsImport(r: RetryBody): Result<ImportJob> = startAbsImport(r.sourceId, r.items, r.batchCollection, r.households)

    suspend fun fetchAbsJob(id: String): Result<ImportJob> = withContext(Dispatchers.IO) {
        runCatching { parseImportJob(adminCall("/api/admin/abs-import/jobs/${Uri.encode(id)}")) }
    }

    /** Recent jobs, newest first, without their results. */
    suspend fun fetchAbsJobs(): Result<List<ImportJob>> = withContext(Dispatchers.IO) {
        runCatching {
            val a = adminCall("/api/admin/abs-import/jobs").optJSONArray("jobs")
            if (a == null) emptyList() else List(a.length()) { parseImportJob(a.getJSONObject(it)) }
        }
    }

    suspend fun cancelAbsJob(id: String): Result<ImportJob> = withContext(Dispatchers.IO) {
        runCatching { parseImportJob(adminCall("/api/admin/abs-import/jobs/${Uri.encode(id)}/cancel", "POST")) }
    }

    // ---- Server admin: make a card from uploaded audio (drafts) ----

    private val draftClient: OkHttpClient by lazy {
        // Big files take a while to send, and the server reads each one with ffprobe before it answers.
        client.newBuilder().writeTimeout(120, TimeUnit.SECONDS).readTimeout(600, TimeUnit.SECONDS).build()
    }

    /** A picked file sent as it is read, so a 2 GB file never sits in memory; [onProgress] gets the bytes sent so far. */
    private class UriBody(
        private val context: Context,
        private val uri: Uri,
        private val mime: String,
        private val size: Long?,
        private val onProgress: (Long) -> Unit,
    ) : RequestBody() {
        override fun contentType() = mime.toMediaType()
        override fun contentLength(): Long = size ?: -1L
        override fun writeTo(sink: BufferedSink) {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Couldn't read the file")
            input.use {
                val buffer = ByteArray(64 * 1024)
                var sent = 0L
                while (true) {
                    val n = it.read(buffer)
                    if (n < 0) break
                    sink.write(buffer, 0, n)
                    sent += n
                    onProgress(sent)
                }
            }
        }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) { cont.resume(response) { response.close() } }
        })
    }

    private fun draftPath(id: String) = "/api/admin/cards/drafts/${Uri.encode(id)}"

    /** The draft's cover picture, which the image loader fetches with the sign-in; [version] busts its cache after a new upload. */
    fun draftCoverUrl(draftId: String, version: Int, which: String? = null): String =
        "$serverUrl${draftPath(draftId)}/cover?v=$version" + which?.let { "&which=$it" }.orEmpty()

    /** An AI picture for a new card, from what the form says about it. */
    suspend fun generateDraftCover(draftId: String, form: CardForm, extra: String): Result<ArtPreview> = withContext(Dispatchers.IO) {
        runCatching {
            val f = tidyForm(form)
            val body = artExtraBody(extra).put("title", f.title).put("author", f.author).put("description", f.description)
                .put("category", f.category).put("language", f.language)
            val o = adminCall("${draftPath(draftId)}/cover/generate", "POST", body, readTimeoutSec = 600)
            ArtPreview(o.getString("previewId"), absUrl(o.getString("url")) ?: o.getString("url"))
        }
    }

    suspend fun applyDraftCover(draftId: String, previewId: String): Result<DraftCover> = withContext(Dispatchers.IO) {
        runCatching { parseDraftCover(adminCall("${draftPath(draftId)}/cover/ai", "POST", JSONObject().put("previewId", previewId)).optJSONObject("cover")) }
    }

    private fun parseDraftCover(c: JSONObject?) = DraftCover(
        c?.optBoolean("available") ?: false, c?.str("source"), c?.str("from"),
        ai = c?.optBoolean("ai") ?: false, embedded = c?.optBoolean("embedded") ?: false, upload = c?.optBoolean("upload") ?: false,
    )

    private fun parsePrefill(p: JSONObject): DraftPrefill {
        fun icons(key: String, pieces: Boolean) = p.optJSONArray(key).mapObjects {
            PrefillIcon(
                it.str("trackId").orEmpty(), it.str("iconId").orEmpty(), absUrl(it.str("iconUrl")),
                if (pieces) pieceKeyOf(it) else null,
            )
        }
        return DraftPrefill(
            p.str("title").orEmpty(), p.str("author").orEmpty(), p.str("description").orEmpty(), p.str("language").orEmpty(),
            p.str("coverUrl"), p.optBoolean("autoIcons"), p.str("category").orEmpty(), p.str("age").orEmpty(),
            duplicate = p.optBoolean("duplicate"),
            splitTracks = p.optJSONArray("splitTracks")?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty(),
            trackIcons = icons("trackIcons", pieces = false),
            pieceIcons = icons("pieceIcons", pieces = true),
            order = p.optJSONArray("order")?.mapObjects { TrackRef(it.str("trackId").orEmpty(), pieceKeyOf(it)) },
        )
    }

    private fun pieceKeyOf(o: JSONObject) = PieceKey(Math.round((o.dbl("start") ?: 0.0) * 1000), Math.round((o.dbl("end") ?: 0.0) * 1000))

    private fun parseMarks(a: org.json.JSONArray?): List<Mark> =
        a.mapObjects { Mark(it.str("title").orEmpty(), it.dbl("start") ?: 0.0, it.dbl("end") ?: 0.0) }

    private fun parseDraftReply(o: JSONObject): DraftReply {
        return DraftReply(
            draftId = o.getString("draftId"),
            tracks = o.optJSONArray("tracks").mapObjects { t ->
                val chapters = parseMarks(t.optJSONArray("chapters"))
                DraftTrack(
                    id = t.getString("id"), name = t.str("name").orEmpty(), duration = t.dbl("duration") ?: 0.0,
                    title = t.str("title").orEmpty(), hasChapters = t.optBoolean("hasChapters"), chapterCount = chapters.size,
                    chapters = chapters, splitMarks = t.optBoolean("splitMarks"),
                )
            },
            cover = parseDraftCover(o.optJSONObject("cover")),
            podcast = o.optBoolean("podcast"),
            prefill = o.optJSONObject("prefill")?.let(::parsePrefill),
        )
    }

    private fun trackPath(draftId: String, trackId: String) = "${draftPath(draftId)}/tracks/${Uri.encode(trackId)}"

    /** A draft track's uploaded file, for listening to it; the player sends the sign-in. */
    fun draftTrackUrl(draftId: String, trackId: String): String = "$serverUrl${trackPath(draftId, trackId)}/audio"

    /** The places a track could be cut at its pauses. [start] asks the server to look; false only asks how far it is. */
    suspend fun trackPauses(draftId: String, trackId: String, start: Boolean): Result<PauseSearch> = withContext(Dispatchers.IO) {
        runCatching {
            val o = adminCall("${trackPath(draftId, trackId)}/pauses", if (start) "POST" else "GET")
            val options = o.optJSONObject("options")
            PauseSearch(
                state = o.str("state") ?: "none", message = o.str("message").orEmpty(),
                options = PauseAmount.entries.associateWith { parseMarks(options?.optJSONArray(it.wire)) },
            )
        }
    }

    /** Sets where a track is cut; an empty list puts the file's own chapters back. */
    suspend fun setTrackMarks(draftId: String, trackId: String, marks: List<TimeMark>): Result<DraftReply> = withContext(Dispatchers.IO) {
        runCatching {
            val list = org.json.JSONArray().also { a -> marks.forEach { a.put(JSONObject().put("title", it.title).put("start", it.start)) } }
            parseDraftReply(adminCall("${trackPath(draftId, trackId)}/marks", "PUT", JSONObject().put("marks", list)))
        }
    }

    /** A file of the draft as `/plan` and `/make` take it. */
    private fun makeTrack(t: EditTrack): JSONObject = JSONObject()
        .put("id", t.id).put("title", t.title).put("iconNum", t.iconNum ?: JSONObject.NULL).put("iconId", t.iconId ?: JSONObject.NULL)
        .put("split", t.split ?: JSONObject.NULL)
        .put("pieces", org.json.JSONArray().also { a ->
            t.pieces.forEach { (k, e) ->
                a.put(JSONObject().put("start", k.startMs / 1000.0).put("end", k.endMs / 1000.0).put("title", e.title).put("iconNum", e.iconNum ?: JSONObject.NULL).put("iconId", e.iconId ?: JSONObject.NULL))
            }
        })

    private fun orderJson(order: List<TrackRef>?): Any = if (order == null) JSONObject.NULL else org.json.JSONArray().also { a ->
        order.forEach { a.put(JSONObject().put("trackId", it.trackId).put("start", it.cut.startMs / 1000.0).put("end", it.cut.endMs / 1000.0)) }
    }

    /** The tracks the card would get, from the server that makes it. */
    suspend fun planDraft(draftId: String, r: MakeRequest): Result<DraftPlan> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("tracks", org.json.JSONArray().also { a -> r.tracks.forEach { a.put(makeTrack(it)) } })
                .put("splitChapters", r.splitChapters)
                .put("autoIcons", r.autoIcons)
                .put("order", orderJson(r.order))
            val o = adminCall("${draftPath(draftId)}/plan", "POST", body)
            val tracks = o.optJSONArray("tracks").mapObjects {
                val title = it.str("title").orEmpty()
                PlanTrack(
                    it.str("trackId").orEmpty(), title, it.dbl("start") ?: 0.0, it.dbl("end") ?: 0.0,
                    guess = it.str("guess") ?: title, unnamed = it.optBoolean("unnamed", false),
                    icon = it.optJSONObject("icon")?.let { i -> trackIcon(i) }, iconKnown = it.has("icon"),
                )
            }
            DraftPlan(tracks, o.optBoolean("canName", false))
        }
    }

    /** A name for a part of a draft's audio from what is said in it, or "" (server admin). */
    suspend fun nameDraftTrack(draftId: String, trackId: String, start: Double, end: Double): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("start", start).put("end", end)
            adminCall("${trackPath(draftId, trackId)}/name", "POST", body, readTimeoutSec = 300).str("title").orEmpty()
        }
    }

    /** Makes one draft of each track (server admin). */
    suspend fun separateDraft(draftId: String, autoIcons: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { adminCall("${draftPath(draftId)}/separate", "POST", if (autoIcons) JSONObject().put("autoIcons", true) else null); Unit }
    }

    /**
     * Sends one picked file (audio, or a .zip of audio) into a new draft ([draftId] empty) or into [draftId].
     * A failure's message names the file (413, 415, 503 included).
     */
    suspend fun uploadDraftAudio(context: Context, draftId: String, uri: Uri, name: String, size: Long?, onProgress: (Long) -> Unit): Result<DraftReply> = withContext(Dispatchers.IO) {
        val tok = token ?: return@withContext Result.failure(IllegalStateException("Not logged in"))
        runCatching {
            val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("files", name, UriBody(context, uri, mime, size, onProgress))
                .build()
            val path = if (draftId.isEmpty()) "/api/admin/cards/drafts" else "${draftPath(draftId)}/files"
            val call = draftClient.newCall(Request.Builder().url("$serverUrl$path").header("Authorization", "Bearer $tok").post(body).build())
            val res = try {
                call.await()
            } catch (e: IOException) {
                throw IOException(uploadProblem(name, 0))
            }
            res.use {
                val text = it.body?.string().orEmpty()
                if (it.code == 401) throw SessionExpired()
                if (!it.isSuccessful) {
                    val detail = runCatching { JSONObject(text).optString("detail") }.getOrNull().orEmpty()
                    // Only a new draft answers 409: the family's unfinished cards are used up.
                    if (it.code == 409 && draftId.isEmpty() && detail.isNotBlank()) throw DraftLimitReached(detail)
                    error(uploadProblem(name, it.code, detail))
                }
                runCatching { parseDraftReply(JSONObject(text)) }.getOrElse { error(uploadProblem(name, 500)) }
            }
        }
    }

    /** Reloads a draft's tracks and cover. */
    suspend fun fetchDraft(draftId: String): Result<DraftReply> = withContext(Dispatchers.IO) {
        runCatching { parseDraftReply(adminCall(draftPath(draftId))) }
    }

    /** Throws the audio away. A draft that is already gone counts as removed. */
    suspend fun deleteDraft(draftId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            try {
                adminCall(draftPath(draftId), "DELETE")
            } catch (e: IllegalStateException) {
                if (e.message?.contains("not found", ignoreCase = true) != true && e.message?.contains("(404)") != true) throw e
            }
            Unit
        }
    }

    /** Puts a picture on the draft as its cover (PNG, JPEG or WebP, 10 MB at most). */
    suspend fun uploadDraftCover(context: Context, draftId: String, uri: Uri, mime: String): Result<Unit> = withContext(Dispatchers.IO) {
        val tok = token ?: return@withContext Result.failure(IllegalStateException("Not logged in"))
        runCatching {
            val (name, bytes) = readPicked(context, uri)
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("file", name, bytes.toRequestBody(mime.toMediaType()))
                .build()
            val req = Request.Builder().url("$serverUrl${draftPath(draftId)}/cover").header("Authorization", "Bearer $tok").post(body).build()
            draftClient.newCall(req).execute().use { res ->
                val text = res.body?.string().orEmpty()
                if (res.code == 401) throw SessionExpired()
                if (!res.isSuccessful) {
                    val detail = runCatching { JSONObject(text).optString("detail") }.getOrNull().orEmpty()
                    error(if (res.code == 413) "That picture is over 10 MB." else detail.ifBlank { "The picture could not be saved. Try again." })
                }
            }
        }
    }

    /** Starts the make job; answers its id, which the jobs routes follow. */
    suspend fun startMake(draftId: String, r: MakeRequest): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
                .put("title", r.form.title).put("author", r.form.author).put("category", r.form.category)
                .put("age", r.form.age).put("language", r.form.language).put("description", r.form.description)
                .put("tracks", org.json.JSONArray().also { a ->
                    r.tracks.forEach { a.put(makeTrack(it)) }
                })
                .put("autoIcons", r.autoIcons)
                .put("splitChapters", r.splitChapters).put("normalise", r.normalise)
                .put("coverDraft", r.cover.wire ?: JSONObject.NULL)
                .put("followPodcast", r.followPodcast).put("autoUpdate", r.autoUpdate)
                .put("order", orderJson(r.order))
            adminCall("${draftPath(draftId)}/make", "POST", body).getString("jobId")
        }
    }

    /** The unfinished "Create a card" drafts, newest first. */
    suspend fun fetchDrafts(): Result<List<DraftSummary>> = withContext(Dispatchers.IO) {
        runCatching {
            statusCall("/api/admin/cards/drafts").optJSONArray("drafts").mapObjects {
                DraftSummary(it.getString("draftId"), it.str("title").orEmpty(), it.optInt("tracks"), it.optDouble("seconds", 0.0))
            }
        }
    }

    // ---- Cards parents send for approval ----

    private fun parseSubmission(o: JSONObject) = CardSubmission(
        id = o.getString("id"), kind = o.optString("kind"), title = o.str("title").orEmpty(), author = o.str("author").orEmpty(),
        tracks = o.optInt("tracks"), seconds = o.optDouble("seconds", 0.0), status = o.optString("status"),
        reason = o.str("reason").orEmpty(), slug = o.str("slug")?.takeIf { it.isNotBlank() },
        household = o.optJSONObject("household")?.str("name").orEmpty(),
        sender = o.optJSONObject("submittedBy")?.str("name").orEmpty(),
        trackList = o.optJSONArray("trackList").mapObjects { ReviewTrack(it.optInt("n"), it.str("title").orEmpty(), it.optDouble("seconds", 0.0)) },
        coverPath = o.str("coverUrl")?.takeIf { it.isNotBlank() },
    )

    /** The family's own cards, newest first. */
    suspend fun fetchSentCards(): Result<List<CardSubmission>> = withContext(Dispatchers.IO) {
        runCatching { statusCall("/api/family/card-submissions").optJSONArray("submissions").mapObjects(::parseSubmission) }
    }

    suspend fun withdrawSentCard(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { statusCall("/api/family/card-submissions/${Uri.encode(id)}", "DELETE"); Unit }
    }

    /** The cards waiting for the server admin, oldest first. */
    suspend fun fetchWaitingCards(): Result<List<CardSubmission>> = withContext(Dispatchers.IO) {
        runCatching { statusCall("/api/admin/card-submissions").optJSONArray("submissions").mapObjects(::parseSubmission) }
    }

    /** One track of a waiting card. The sign-in goes in the header, like the app's other audio. */
    fun waitingTrackUrl(id: String, n: Int): String = "$serverUrl/api/admin/card-submissions/${Uri.encode(id)}/tracks/$n/audio"

    suspend fun approveWaitingCard(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { statusCall("/api/admin/card-submissions/${Uri.encode(id)}/approve", "POST"); Unit }
    }

    suspend fun declineWaitingCard(id: String, reason: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject()
            declineReason(reason).takeIf { it.isNotEmpty() }?.let { body.put("reason", it) }
            statusCall("/api/admin/card-submissions/${Uri.encode(id)}/decline", "POST", body); Unit
        }
    }

    // ---- Server admin: free audio sources and the print sheet ----

    /** Like [adminCall], but a failure carries the HTTP status (0 when the server never answered) and its `detail`. */
    private fun statusCall(path: String, method: String = "GET", body: JSONObject? = null): JSONObject {
        val tok = token ?: error("Not logged in")
        val b = Request.Builder().url("$serverUrl$path").header("Authorization", "Bearer $tok")
        if (method == "POST") b.post((body?.toString() ?: "{}").toRequestBody(jsonMediaType))
        if (method == "PUT") b.put((body?.toString() ?: "{}").toRequestBody(jsonMediaType))
        if (method == "DELETE") b.delete()
        val res = try {
            draftClient.newCall(b.build()).execute()
        } catch (e: IOException) {
            throw ApiStatusError(0, "", e.message ?: "No answer from the server")
        }
        res.use {
            val text = it.body?.string().orEmpty()
            if (it.code == 401) throw SessionExpired()
            val json = runCatching { JSONObject(text.ifBlank { "{}" }) }.getOrNull()
            val detail = json?.optString("detail").orEmpty()
            if (!it.isSuccessful || json == null) {
                val code = if (it.isSuccessful) 502 else it.code
                throw ApiStatusError(code, detail, detail.ifBlank { "Failed ($code)" })
            }
            return json
        }
    }

    suspend fun searchSources(source: String, query: String, page: Int): Result<SourcePage> = withContext(Dispatchers.IO) {
        runCatching {
            val path = "/api/admin/sources/search?source=${Uri.encode(source)}&q=${Uri.encode(query.trim())}&page=$page"
            val o = statusCall(path)
            val a = o.optJSONArray("results")
            SourcePage(
                results = if (a == null) emptyList() else List(a.length()) { i ->
                    val r = a.getJSONObject(i)
                    SourceResult(
                        id = r.optString("id"), source = r.optString("source", source), title = r.optString("title"), author = r.optString("author"),
                        description = r.optString("description"), language = r.optString("language"), duration = r.dbl("duration"),
                        coverUrl = r.str("coverUrl"), trackCount = r.int("trackCount"),
                    )
                },
                page = o.optInt("page", page), hasMore = o.optBoolean("hasMore"),
            )
        }
    }

    /** Starts the import of one result; answers the job's id. */
    suspend fun importSource(source: String, id: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching { statusCall("/api/admin/sources/import", "POST", JSONObject().put("source", source).put("id", id)).getString("jobId") }
    }

    // ---- Server admin: podcasts, and trying failed downloads again ----

    suspend fun searchPodcasts(query: String): Result<List<PodcastResult>> = withContext(Dispatchers.IO) {
        runCatching {
            statusCall("/api/admin/podcasts/search?q=${Uri.encode(query.trim())}").optJSONArray("results").mapObjects {
                PodcastResult(
                    id = it.str("id").orEmpty(), feedUrl = it.str("feedUrl").orEmpty(), title = it.str("title").orEmpty(),
                    author = it.str("author").orEmpty(), coverUrl = it.str("coverUrl"), episodeCount = it.int("episodeCount"),
                )
            }.filter { it.feedUrl.isNotEmpty() }
        }
    }

    /** POST, so an address with a private token in it stays out of access logs. */
    suspend fun podcastFeed(url: String): Result<PodcastFeed> = withContext(Dispatchers.IO) {
        runCatching {
            val o = statusCall("/api/admin/podcasts/feed", "POST", JSONObject().put("url", url))
            PodcastFeed(
                title = o.str("title").orEmpty(), author = o.str("author").orEmpty(), coverUrl = o.str("coverUrl"),
                episodes = o.optJSONArray("episodes").mapObjects {
                    PodcastEpisode(it.str("id").orEmpty(), it.str("title").orEmpty(), it.dbl("date"), it.dbl("duration"))
                },
                more = o.optBoolean("more"),
            )
        }
    }

    /** Starts downloading the picked episodes; answers the job's id. */
    suspend fun importPodcast(url: String, episodes: List<String>): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("url", url).put("episodes", org.json.JSONArray(episodes))
            statusCall("/api/admin/podcasts/import", "POST", body).getString("jobId")
        }
    }

    /** A new job for only the files that failed; answers its id. */
    suspend fun retrySourceJob(jobId: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching { statusCall("/api/admin/sources/jobs/${Uri.encode(jobId)}/retry", "POST").getString("jobId") }
    }

    private fun parseYoutubeStatus(o: JSONObject) = YoutubeStatus(
        configured = o.optBoolean("configured"), available = o.optBoolean("available"),
        version = o.str("version"), latest = o.str("latest"), checkedAt = o.dbl("checkedAt"),
        autoUpdate = o.optBoolean("autoUpdate"), previous = o.str("previous"), busy = o.str("busy"), problem = o.str("problem"),
    )

    suspend fun youtubeStatus(): Result<YoutubeStatus> = withContext(Dispatchers.IO) {
        runCatching { parseYoutubeStatus(statusCall("/api/admin/youtube/status")) }
    }

    suspend fun updateYoutube(): Result<YoutubeStatus> = withContext(Dispatchers.IO) {
        runCatching { parseYoutubeStatus(statusCall("/api/admin/youtube/update", "POST")) }
    }

    suspend fun rollbackYoutube(): Result<YoutubeStatus> = withContext(Dispatchers.IO) {
        runCatching { parseYoutubeStatus(statusCall("/api/admin/youtube/rollback", "POST")) }
    }

    suspend fun setYoutubeAutoUpdate(enabled: Boolean): Result<YoutubeStatus> = withContext(Dispatchers.IO) {
        runCatching { parseYoutubeStatus(statusCall("/api/admin/youtube/auto-update", "PUT", JSONObject().put("enabled", enabled))) }
    }

    suspend fun youtubeList(url: String): Result<YoutubeList> = withContext(Dispatchers.IO) {
        runCatching {
            val o = statusCall("/api/admin/youtube/list", "POST", JSONObject().put("url", url))
            YoutubeList(
                title = o.str("title").orEmpty(), author = o.str("author").orEmpty(), coverUrl = o.str("coverUrl"),
                videos = o.optJSONArray("videos").mapObjects {
                    YoutubeVideo(it.str("id").orEmpty(), it.str("title").orEmpty(), it.dbl("duration"), it.optBoolean("available", true), it.str("reason").orEmpty())
                },
                more = o.optBoolean("more"),
            )
        }
    }

    /** Starts getting the picked videos' audio; answers the job's id. */
    suspend fun importYoutube(url: String, videos: List<String>): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = JSONObject().put("url", url).put("videos", org.json.JSONArray(videos))
            statusCall("/api/admin/youtube/import", "POST", body).getString("jobId")
        }
    }

    suspend fun podcastFollow(slug: String): Result<PodcastFollow> = withContext(Dispatchers.IO) {
        runCatching {
            val o = statusCall("/api/admin/podcasts/cards/${Uri.encode(slug)}")
            PodcastFollow(o.optBoolean("follows"), o.int("keep") ?: 0, o.optBoolean("autoUpdate"))
        }
    }

    /** Turns updating a podcast card by itself on or off. */
    suspend fun setPodcastAutoUpdate(slug: String, on: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            statusCall("/api/admin/podcasts/cards/${Uri.encode(slug)}/auto", "PUT", JSONObject().put("autoUpdate", on))
            Unit
        }
    }

    suspend fun refreshPodcastCard(slug: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching { statusCall("/api/admin/podcasts/cards/${Uri.encode(slug)}/refresh", "POST").getString("jobId") }
    }

    suspend fun stopFollowingPodcast(slug: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { statusCall("/api/admin/podcasts/cards/${Uri.encode(slug)}/follow", "DELETE"); Unit }
    }

    suspend fun addOriginalCard(link: String): OriginalCardAnswer = withContext(Dispatchers.IO) {
        try {
            val o = statusCall("/api/admin/original-cards", "POST", JSONObject().put("link", link))
            parseOriginalCardAnswer(o.keys().asSequence().associateWith { o.opt(it) })
        } catch (e: SessionExpired) {
            OriginalCardAnswer.SignedOut
        } catch (e: ApiStatusError) {
            OriginalCardAnswer.Failed(originalCardFailure(e.status, e.detail))
        } catch (e: Exception) {
            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
            OriginalCardAnswer.Failed(ORIGINAL_CARD_ADD_FAILED)
        }
    }

    /** What a made sheet is: the saved file and the page count the server reported. */
    class SheetFile(val file: java.io.File, val pages: Int?)

    /** Makes the PDF of [slugs] and saves it under the app's cache, ready to share. */
    suspend fun makeSheet(context: Context, slugs: List<String>, paper: String, cropMarks: Boolean): Result<SheetFile> = withContext(Dispatchers.IO) {
        runCatching {
            val tok = token ?: error("Not logged in")
            val body = JSONObject().put("slugs", org.json.JSONArray(slugs)).put("paper", paper).put("cropMarks", cropMarks)
            val req = Request.Builder().url("$serverUrl/api/admin/print-sheet").header("Authorization", "Bearer $tok")
                .post(body.toString().toRequestBody(jsonMediaType)).build()
            val res = try {
                draftClient.newCall(req).execute()
            } catch (e: IOException) {
                throw ApiStatusError(0, "", sheetProblem(0))
            }
            res.use {
                if (it.code == 401) throw SessionExpired()
                if (!it.isSuccessful) {
                    val detail = runCatching { JSONObject(it.body?.string().orEmpty()).optString("detail") }.getOrNull().orEmpty()
                    throw ApiStatusError(it.code, detail, sheetProblem(it.code, detail))
                }
                val dir = java.io.File(context.cacheDir, SHEET_DIR).apply { mkdirs() }
                val file = java.io.File(dir, SHEET_FILE)
                val input = it.body?.byteStream() ?: error("The sheet could not be made. Try again.")
                input.use { src -> file.outputStream().use { out -> src.copyTo(out) } }
                SheetFile(file, pageCountHeader(it.header("X-Page-Count")))
            }
        }
    }

    private fun resolveFileName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                return cursor.getString(idx)
            }
        }
        return uri.lastPathSegment ?: "archive.7z"
    }
}

/** A refused or failed home-device call; [message] is ready to show. */
class FamilyException(val code: Int, message: String) : Exception(message)

/** The answer to a password sign-in. */
sealed class SignInResult {
    data class SignedIn(val user: LanternUser) : SignInResult()
    /** An adult in several households picks one with [LanternApi.chooseHousehold]. */
    data class ChooseHousehold(val households: List<HouseholdInfo>) : SignInResult()
}

data class MeInfo(
    val serverAdmin: Boolean,
    val households: List<HouseholdInfo>,
    val activeHouseholdId: String?,
    /** owner, parent or kid in the active household. */
    val householdRole: String? = null,
    /** Child rules (Child profiles only); null for adults. */
    val childRules: ChildLimits? = null,
    /** A parent's PIN is open on this Child session (More books). */
    val parentUnlocked: Boolean = false,
    /** Whether they have a PIN of their own; an older server doesn't say, and then the current one is asked for. */
    val hasPin: Boolean = true,
    /** The "Support Lantern" line is closed for this account. Also true while the server has not said. */
    val supportHidden: Boolean = true,
    /** Whose history and statistics their plays are added to; null for a child or an older server. */
    val listeningFor: ListeningFor? = null,
)

private const val FAMILY_HEADER = "X-Lantern-Family"
/** Wraps an answer built from stored data, so a null answer is still an answer. */
private class Fallback<T>(val value: T)

private const val FEATURES_HEADER = "X-Lantern-Features"

/** A JSON object as plain maps and lists, for the logic files that are tested without Android's JSON classes. */
private fun JSONObject.toPlain(): Map<String, Any?> = keys().asSequence().associateWith { plainOf(opt(it)) }

private fun plainOf(value: Any?): Any? = when (value) {
    null, JSONObject.NULL -> null
    is JSONObject -> value.toPlain()
    is org.json.JSONArray -> List(value.length()) { plainOf(value.opt(it)) }
    else -> value
}

private fun JSONObject.optDoubleOrNull(key: String): Double? = if (has(key) && !isNull(key)) optDouble(key) else null

data class PendingCard(val slug: String, val title: String, val author: String, val coverUrl: String?)
data class Approvals(val kids: Int, val cards: List<PendingCard>)
data class DigestCard(val title: String, val plays: Int)
data class KidDigest(
    val id: String,
    val username: String,
    val empty: Boolean,
    val plays: Int,
    val listenSec: Double,
    val topCards: List<DigestCard>,
    val newFavourites: List<DigestCard>,
    val usualHour: Int?,
    val avatar: String? = null,
    val color: String? = null,
    val avatarUrl: String? = null,
    /** Family names, for a server admin looking at everyone; empty for anyone else or an older server. */
    val families: List<String> = emptyList(),
)

/** The server no longer accepts the saved sign-in, so the app should ask again. */
class SessionExpired : Exception("Signed out")
