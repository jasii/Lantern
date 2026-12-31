package app.lantern.player

import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import androidx.media3.cast.Cast
import androidx.media3.cast.CastParams
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability

/**
 * What the playback service needs to hear about from the Cast framework, apart from the player itself. Set by the
 * service while it runs; null otherwise.
 */
interface CastHost {
    /** A cast session started or came back (also after the app was killed): check it is allowed before any audio. */
    fun onSessionBegan(device: CastDeviceInfo)

    /** The cast session is over, whoever ended it. */
    fun onSessionEnded()
}

/**
 * Casting for the whole process. It says whether casting is available at all (a phone with working Google Play
 * services, never the TV), and which device is being played to. A phone without them, or with an old version,
 * runs exactly as it did before casting existed: [available] stays false and nothing else here is touched.
 */
object Casting {
    private val main = Handler(Looper.getMainLooper())
    private var initialised = false

    /** True once the Cast framework is up on this phone. The cast button and the cast player depend on it. */
    var available by mutableStateOf(false)
        private set

    /** The device playback is going to, or null when it is not casting. */
    var device by mutableStateOf<CastDeviceInfo?>(null)
        private set

    /** A session is being set up or taken up again. */
    var connecting by mutableStateOf(false)
        private set

    val isCasting: Boolean get() = device != null

    @Volatile var host: CastHost? = null

    private val listener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) { connecting = true }
        override fun onSessionStarted(session: CastSession, sessionId: String) = began(session)
        override fun onSessionStartFailed(session: CastSession, error: Int) { connecting = false }
        override fun onSessionEnding(session: CastSession) {}
        override fun onSessionEnded(session: CastSession, error: Int) = ended()
        override fun onSessionResuming(session: CastSession, sessionId: String) { connecting = true }
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = began(session)
        override fun onSessionResumeFailed(session: CastSession, error: Int) { connecting = false }
        // A short drop of the network: the session may come back, so the device stays shown.
        override fun onSessionSuspended(session: CastSession, reason: Int) {}
    }

    private fun began(session: CastSession) {
        connecting = false
        val info = deviceOf(session) ?: return
        device = info
        host?.onSessionBegan(info)
    }

    private fun ended() {
        connecting = false
        device = null
        host?.onSessionEnded()
    }

    /** The device of a Cast session, by its ID; the name is only for showing. */
    fun deviceOf(session: CastSession?): CastDeviceInfo? {
        val d = session?.castDevice ?: return null
        val id = d.deviceId?.takeIf { it.isNotBlank() } ?: return null
        return CastDeviceInfo(id, d.friendlyName?.takeIf { it.isNotBlank() } ?: "your device")
    }

    /** The device of the session that is running right now, or null. Main thread. */
    fun currentDevice(context: Context): CastDeviceInfo? =
        if (!available) null else runCatching { deviceOf(Cast.getSingletonInstance(context).currentCastSession) }.getOrNull()

    /** The receiver app Lantern plays on: Media3's default (the standard media receiver). */
    val receiverId: String
        get() = CastParams.DEFAULT.receiverApplicationId ?: CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID

    /**
     * Starts the Cast framework. Call from [Application.onCreate]. Phones only, and only with Google Play services
     * that work; every failure leaves [available] false.
     */
    fun init(app: Application) {
        if (initialised || isTelevision(app)) return
        initialised = true
        runCatching {
            if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(app) != ConnectionResult.SUCCESS) return
            val cast = Cast.getSingletonInstance(app)
            cast.initialize()
            cast.addSessionManagerListener(listener)
            available = true
            // The framework loads on its own thread: if it cannot (old services), say so a little later.
            for (afterMs in longArrayOf(3_000L, 15_000L)) main.postDelayed({ recheck(app) }, afterMs)
        }.onFailure { available = false }
    }

    private fun recheck(app: Application) {
        if (available && runCatching { Cast.getSingletonInstance(app).castContextLoadFailure != null }.getOrDefault(true)) available = false
    }

    /** Ends the running cast session and stops the receiver. The phone stays paused where it was. Main thread. */
    fun stopCasting(context: Context) {
        runCatching { Cast.getSingletonInstance(context).endCurrentSession(true) }
    }

    private fun isTelevision(context: Context): Boolean =
        (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
}

/**
 * The cast devices on this Wi-Fi, found while a screen asks for them. Main thread only. Each is a Cast route whose
 * device ID comes from the framework, so the family's list and a child's choice match by ID, never by name.
 */
class NearbyCastDevices(context: Context) {
    private val router: MediaRouter? = if (Casting.available) runCatching { MediaRouter.getInstance(context.applicationContext) }.getOrNull() else null
    private val selector: MediaRouteSelector? = router?.let {
        runCatching { MediaRouteSelector.Builder().addControlCategory(CastMediaControlIntent.categoryForCast(Casting.receiverId)).build() }.getOrNull()
    }

    var devices by mutableStateOf<List<CastDeviceInfo>>(emptyList())
        private set

    private val callback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
    }

    private fun routes(): List<MediaRouter.RouteInfo> {
        val r = router ?: return emptyList()
        val s = selector ?: return emptyList()
        return r.routes.filter { it.isEnabled && !it.isDefaultOrBluetooth && it.matchesSelector(s) }
    }

    private fun refresh() {
        devices = routes().mapNotNull { route ->
            val d = CastDevice.getFromBundle(route.extras) ?: return@mapNotNull null
            val id = d.deviceId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            CastDeviceInfo(id, d.friendlyName?.takeIf { it.isNotBlank() } ?: route.name)
        }.distinctBy { it.deviceId }
    }

    fun start() {
        val r = router ?: return
        val s = selector ?: return
        runCatching { r.addCallback(s, callback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY) }
        refresh()
    }

    fun stop() {
        runCatching { router?.removeCallback(callback) }
    }

    /** Starts playing to the device with this ID, if it is still around. The cast framework does the rest. */
    fun connect(deviceId: String): Boolean {
        val r = router ?: return false
        val route = routes().firstOrNull { CastDevice.getFromBundle(it.extras)?.deviceId == deviceId } ?: return false
        return runCatching { r.selectRoute(route) }.isSuccess
    }
}

/** A [NearbyCastDevices] that looks around while the screen using it is in front; searching stops in the background. */
@Composable
fun rememberNearbyCastDevices(active: Boolean = true): NearbyCastDevices {
    val context = LocalContext.current
    val nearby = remember { NearbyCastDevices(context) }
    LifecycleStartEffect(nearby, active) {
        if (active) nearby.start()
        onStopOrDispose { nearby.stop() }
    }
    return nearby
}
