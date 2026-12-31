package app.lantern.player

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The sign-in header for requests to our own server, so the token never has to go in a URL. */
object ServerAuth {
    fun headerFor(context: Context, url: String): String? {
        val prefs = context.getSharedPreferences("lantern_prefs", Context.MODE_PRIVATE)
        val token = prefs.getString("auth_token", null) ?: return null
        val server = prefs.getString("server_url", null)?.toHttpUrlOrNull() ?: return null
        val target = url.toHttpUrlOrNull() ?: return null
        val ours = target.scheme == server.scheme && target.host == server.host && target.port == server.port
        return if (ours) "Bearer $token" else null
    }

    /** The home-device token, only for the Who's listening photos on our own server (that screen has no sign-in yet). */
    fun familyHeaderFor(context: Context, url: String): String? {
        val prefs = context.getSharedPreferences("lantern_prefs", Context.MODE_PRIVATE)
        val token = prefs.getString("family_token", null) ?: return null
        val server = prefs.getString("server_url", null)?.toHttpUrlOrNull() ?: return null
        val target = url.toHttpUrlOrNull() ?: return null
        val ours = target.scheme == server.scheme && target.host == server.host && target.port == server.port
        return if (ours && target.encodedPath.startsWith("/api/auth/family-device/avatars/")) token else null
    }

    /** Plain http sends the password readably, so it is only allowed on a home network or VPN. */
    fun isSafeAddress(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        if (parsed.isHttps) return true
        val host = parsed.host
        if ('.' !in host && ':' !in host) return true
        if (listOf(".local", ".lan", ".home", ".home.arpa", ".internal").any { host.endsWith(it) }) return true
        if (':' in host) return host == "::1" || host.startsWith("fe80:") || host.startsWith("fd") || host.startsWith("fc")
        val parts = host.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || host.split(".").size != 4) return false
        val (a, b) = parts
        return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31) ||
            (a == 169 && b == 254) || (a == 100 && b in 64..127)
    }
}
