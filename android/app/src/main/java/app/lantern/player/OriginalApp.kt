package app.lantern.player

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.verify.domain.DomainVerificationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * The app the original cards came with. Lantern only ever shows its own label from the phone, and only opens it
 * with an explicit intent for [ORIGINAL_APP_PACKAGE], so the link can never come back to Lantern.
 */
object OriginalApp {
    /** The installed app's label, or null when it is not installed (or hidden from Lantern). */
    fun label(context: Context): String? = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= 33) {
            pm.getApplicationInfo(ORIGINAL_APP_PACKAGE, PackageManager.ApplicationInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(ORIGINAL_APP_PACKAGE, 0)
        }
        pm.getApplicationLabel(info).toString().trim().takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * Opens [link] in the original app. The link is checked again with [idFromCardLink] here, so only a card link
     * ever leaves Lantern. False when it can't be opened.
     */
    fun open(context: Context, link: String): Boolean {
        if (idFromCardLink(link) == null) return false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link))
            .setPackage(ORIGINAL_APP_PACKAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }

    /** Whether Android hands the card links to Lantern: allowed, and the person chose Lantern for both main hosts. */
    fun lanternHandlesCards(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        return runCatching {
            val state = context.getSystemService(DomainVerificationManager::class.java)
                ?.getDomainVerificationUserState(context.packageName) ?: return false
            lanternHandlesCardLinks(state.isLinkHandlingAllowed, state.hostToStateMap)
        }.getOrDefault(false)
    }

    /** Opens "Open by default" for [packageName], or its app info page when this phone has no such page. */
    fun openLinkSettings(context: Context, packageName: String) {
        val uri = Uri.parse("package:$packageName")
        val tries = buildList {
            if (Build.VERSION.SDK_INT >= 31) add(Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, uri))
            add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
        }
        for (intent in tries) {
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (e: ActivityNotFoundException) {
            } catch (e: SecurityException) {
            }
        }
    }
}
