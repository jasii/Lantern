package app.lantern.player

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Sign-in page served by the TV itself, so the server address, username and password can be
 * typed on a phone on the same network. It runs only while the sign-in screen is showing, and
 * only answers on the random path encoded in the QR code.
 */
private class PairingServer(
    private val initialUrl: String,
    private val signIn: suspend (String, String, String, String?) -> Result<SignInResult>,
    private val onSignedIn: (SignInResult) -> Unit,
) {
    private val path = "/" + ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val server = ServerSocket(0)
    val address: String? = localAddress()?.let { "http://$it:${server.localPort}$path" }

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { socket.use(::handle) } }
            }
        }
    }

    fun close() {
        runCatching { server.close() }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 10_000
        val input = BufferedInputStream(socket.getInputStream())
        val request = readLine(input).split(" ")
        var length = 0
        for (i in 0 until 100) {
            val header = readLine(input)
            if (header.isEmpty()) break
            if (header.startsWith("content-length:", ignoreCase = true)) {
                length = header.substringAfter(':').trim().toIntOrNull() ?: 0
            }
        }
        if (request.getOrNull(1) != path) return respond(socket, "404 Not Found", page("<p>Not found.</p>"))
        if (request[0] != "POST") return respond(socket, "200 OK", form(initialUrl, "", null, null))
        if (length !in 1..4096) return respond(socket, "400 Bad Request", page("<p>Bad request.</p>"))

        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) return
            read += n
        }
        val fields = String(body).split("&").associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
        var url = fields["url"].orEmpty().trim()
        if (url.isNotEmpty() && "://" !in url) url = "http://$url"
        val username = fields["username"].orEmpty()
        val family = fields["family"]?.trim()?.takeIf { it.isNotEmpty() }
        runBlocking { signIn(url, username, fields["password"].orEmpty(), family) }
            .onSuccess {
                val next = if (it is SignInResult.ChooseHousehold) "Choose the family on the TV." else "You can close this page and go back to the TV."
                respond(socket, "200 OK", page("<p>Signed in. $next</p>"))
                onSignedIn(it)
            }
            .onFailure {
                // The family box appears only once two accounts turn out to share the name; it keeps what was typed.
                val ask = if (it is FamilyNameNeeded || family != null) family.orEmpty() else null
                respond(socket, "200 OK", form(url, username, friendlyError(it, "Sign in failed"), ask, focusFamily = it is FamilyNameNeeded, password = fields["password"].orEmpty().takeIf { _ -> ask != null }))
            }
    }

    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (line.length < 2048) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) line.append(c.toChar())
        }
        return line.toString()
    }

    private fun respond(socket: Socket, status: String, html: String) {
        val bytes = html.toByteArray()
        val head = "HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(head.toByteArray())
            write(bytes)
            flush()
        }
    }

    private fun escape(text: String) =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun form(url: String, username: String, error: String?, family: String?, focusFamily: Boolean = false, password: String? = null) = page(
        (error?.let { "<p class=e>${escape(it)}</p>" } ?: "") +
            "<form method=post>" +
            "<label>Server address<input name=url value=\"${escape(url.takeIf { it != "http://" }.orEmpty())}\" " +
            "placeholder=\"192.168.1.10:8329\" inputmode=url autocapitalize=none required></label>" +
            "<label>Username<input name=username value=\"${escape(username)}\" autocomplete=username autocapitalize=none required></label>" +
            "<label>Password<input name=password type=password autocomplete=current-password${if (password != null) " value=\"${escape(password)}\"" else ""} required></label>" +
            (if (family != null) "<label>Family name<input name=family value=\"${escape(family)}\" maxlength=60 autocapitalize=none${if (focusFamily) " autofocus" else ""}></label>" else "") +
            "<button>Sign in on TV</button></form>"
    )

    private fun page(content: String) =
        "<!DOCTYPE html><meta charset=utf-8><meta name=viewport content=\"width=device-width,initial-scale=1\">" +
            "<title>Lantern</title><style>body{font-family:system-ui,sans-serif;max-width:360px;margin:32px auto;padding:0 20px}" +
            "label{display:block;margin:14px 0;font-weight:600}input,button{display:block;box-sizing:border-box;width:100%;" +
            "margin-top:6px;padding:12px;font-size:16px;border-radius:10px;border:1px solid #999}" +
            "button{background:#2B3A67;color:#fff;border:0;font-weight:700}.e{color:#c0392b}</style>" +
            "<h1>Lantern</h1>$content"

    private fun localAddress(): String? = NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { it.isUp && !it.isLoopback }
        .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
        .flatMap { it.inetAddresses.asSequence() }
        .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
        ?.hostAddress
}

private fun qrCode(text: String): Bitmap {
    val bits = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0)
    val pixels = IntArray(bits.width * bits.height) {
        if (bits[it % bits.width, it / bits.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(pixels, bits.width, bits.height, Bitmap.Config.ARGB_8888)
}

@Composable
fun TvLoginScreen(api: LanternApi, palette: LanternPalette, onSignedIn: (SignInResult) -> Unit) {
    val server = remember { runCatching { PairingServer(api.serverUrl, { url, name, pass, family -> api.login(url, name, pass, "TV", family) }, onSignedIn) }.getOrNull() }
    DisposableEffect(server) { onDispose { server?.close() } }
    val address = server?.address
    var typing by remember { mutableStateOf(address == null) }

    if (typing) {
        val scope = rememberCoroutineScope()
        LoginScreen(
            initialUrl = api.serverUrl,
            palette = palette,
            onLogin = { url, username, password, family, onError ->
                scope.launch {
                    api.login(url, username, password, "TV", family)
                        .onSuccess(onSignedIn)
                        .onFailure { onError(friendlyError(it, "Login failed"), it is FamilyNameNeeded) }
                }
            },
        )
        return
    }

    val code = remember(address) { qrCode(address!!).asImageBitmap() }
    Row(
        modifier = Modifier.fillMaxSize().background(palette.bg).padding(48.dp),
        horizontalArrangement = Arrangement.spacedBy(48.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            bitmap = code,
            contentDescription = "Sign-in QR code",
            filterQuality = FilterQuality.None,
            modifier = Modifier
                .size(280.dp)
                .border(1.dp, palette.border, RoundedCornerShape(20.dp))
                .background(Color.White, RoundedCornerShape(20.dp))
                .padding(12.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.width(380.dp)) {
            Text("Sign in with your phone", color = palette.ink, fontSize = 28.sp, fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold)
            Text("Connect your phone to the same Wi-Fi as this TV, then scan the code.", color = palette.ink, fontSize = 18.sp)
            Text("Or open $address", color = palette.muted, fontSize = 14.sp)
            var btnFocused by remember { mutableStateOf(false) }
            Button(
                onClick = { typing = true },
                colors = ButtonDefaults.buttonColors(containerColor = palette.accentFill, contentColor = palette.onAccent),
                modifier = Modifier
                    .onFocusChanged { btnFocused = it.isFocused }
                    .tvFocusRing(btnFocused, palette, RoundedCornerShape(999.dp), palette.ink),
            ) { Text("Type on the TV instead", fontFamily = HeadingFont, fontWeight = FontWeight.ExtraBold) }
        }
    }
}
