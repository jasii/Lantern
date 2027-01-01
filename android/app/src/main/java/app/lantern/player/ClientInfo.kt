package app.lantern.player

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build

/** Names this app and device to the server, so plays show where they came from. */
object ClientInfo {
    fun appName(context: Context): String {
        val uiMode = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        val isTv = uiMode.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        return if (isTv) "Lantern TV" else "Lantern Android"
    }

    fun userAgent(context: Context): String {
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
        val model = Build.MODEL
        val maker = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        val device = if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model"
        // HTTP headers only allow plain ASCII.
        return "${appName(context)}/$version ($device)".filter { it in ' '..'~' }
    }
}
