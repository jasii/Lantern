package app.lantern.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

const val NFC_CARD_NAME_MAX = 120

/** The most of a page that is read. */
private const val PAGE_MAX_BYTES = 1_000_000L

/** How many redirects are followed by hand, each checked as the first request is. */
private const val PAGE_MAX_REDIRECTS = 3

private const val PAGE_TIMEOUT_MS = 8_000L

/** Nested data deeper than this is junk. */
private const val JSON_MAX_DEPTH = 40

/**
 * A card name made safe to show and keep: control and format characters and line or paragraph separators become
 * spaces, runs of whitespace collapse, the ends are trimmed and it is cut to [NFC_CARD_NAME_MAX]. Blank gives null.
 */
fun cleanCardName(raw: String?): String? {
    if (raw.isNullOrEmpty()) return null
    val spaced = raw.map { c ->
        when (c.category) {
            CharCategory.CONTROL, CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR -> ' '
            else -> c
        }
    }.joinToString("")
    var name = spaced.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
    if (name.length > NFC_CARD_NAME_MAX) {
        name = name.substring(0, NFC_CARD_NAME_MAX)
        // Never end on half of a surrogate pair.
        if (name.last().isHighSurrogate()) name = name.dropLast(1)
        name = name.trimEnd()
    }
    return name.ifEmpty { null }
}

/** Whether [link] may be requested for [cardId]: https, one of the two card hosts, and a path for this very card. */
fun cardPageHostAllowed(link: String, cardId: String): Boolean = idFromCardLink(link) == cardId

/**
 * Where a redirect from [current] to [location] (absolute or relative) goes, or null when that is not the same card's
 * page on a card host, or the redirect is empty or malformed.
 */
fun nextCardPageHop(current: String, location: String?, cardId: String): String? {
    if (location.isNullOrBlank() || location.length > 2048) return null
    val next = runCatching { java.net.URI(current).resolve(location).toString() }.getOrNull() ?: return null
    return next.takeIf { cardPageHostAllowed(it, cardId) }
}

// ---- Reading the page ----

private val NEXT_DATA = Regex(
    """<script\b[^>]*\bid\s*=\s*(?:"__NEXT_DATA__"|'__NEXT_DATA__')[^>]*>(.*?)</script\s*>""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)
private val META_TAG = Regex("""<meta\b(?:[^>"']|"[^"]*"|'[^']*')*>""", RegexOption.IGNORE_CASE)
private val ATTRIBUTE = Regex("""([A-Za-z_:][-A-Za-z0-9_:.]*)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
private val ENTITY = Regex("""&(#[xX][0-9a-fA-F]{1,6}|#[0-9]{1,7}|[A-Za-z]{2,6});""")

fun cardNameFromPage(html: String, cardId: String): String? = runCatching {
    val data = NEXT_DATA.find(html)?.groupValues?.get(1)?.let(::readJson)
    val props = (((data as? Map<*, *>)?.get("props")) as? Map<*, *>)?.get("pageProps") as? Map<*, *>
    if (props != null) {
        val contentId = props["contentId"]
        if (contentId != null && contentId != cardId) return@runCatching null
        if (props.containsKey("card")) {
            val card = props["card"] ?: return@runCatching null
            if (card is Map<*, *>) {
                val title = (card["title"] as? String) ?: ((card["card"] as? Map<*, *>)?.get("title") as? String)
                    ?: ((card["metadata"] as? Map<*, *>)?.get("title") as? String)
                cleanCardName(title)?.let { return@runCatching it }
            }
        }
    }
    ogTitle(html)
}.getOrNull()

private fun ogTitle(html: String): String? {
    for (tag in META_TAG.findAll(html)) {
        val attrs = ATTRIBUTE.findAll(tag.value).associate { m ->
            m.groupValues[1].lowercase() to (m.groups[2]?.value ?: m.groups[3]?.value ?: "")
        }
        val key = attrs["property"] ?: attrs["name"]
        if (key.equals("og:title", ignoreCase = true)) {
            cleanCardName(attrs["content"]?.let(::unescapeHtml))?.let { return it }
        }
    }
    return null
}

/** The basic named entities and numeric ones; anything else is left as written. */
private fun unescapeHtml(text: String): String = ENTITY.replace(text) { m ->
    val body = m.groupValues[1]
    when {
        body[0] == '#' -> {
            val code = if (body.length > 1 && (body[1] == 'x' || body[1] == 'X')) body.substring(2).toIntOrNull(16) else body.substring(1).toIntOrNull()
            if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else m.value
        }
        else -> when (body.lowercase()) {
            "amp" -> "&"
            "lt" -> "<"
            "gt" -> ">"
            "quot" -> "\""
            "apos" -> "'"
            "nbsp" -> " "
            else -> m.value
        }
    }
}

/** Plain data out of JSON text (maps, lists, strings, numbers, booleans, null), or null for anything that is not valid. */
private fun readJson(text: String): Any? = runCatching { MiniJson(text).read() }.getOrNull()

/** A small strict JSON reader. It throws on any junk; [readJson] turns that into null. */
private class MiniJson(private val s: String) {
    private var i = 0

    fun read(): Any? {
        skip()
        val v = value(0)
        skip()
        check(i == s.length)
        return v
    }

    private fun skip() { while (i < s.length && (s[i] == ' ' || s[i] == '\n' || s[i] == '\r' || s[i] == '\t')) i++ }

    private fun value(depth: Int): Any? {
        check(depth <= JSON_MAX_DEPTH && i < s.length)
        return when (s[i]) {
            '{' -> obj(depth)
            '[' -> list(depth)
            '"' -> string()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else -> number()
        }
    }

    private fun literal(word: String, v: Any?): Any? {
        check(s.startsWith(word, i))
        i += word.length
        return v
    }

    private fun number(): Any {
        val start = i
        while (i < s.length && (s[i] in '0'..'9' || s[i] == '-' || s[i] == '+' || s[i] == '.' || s[i] == 'e' || s[i] == 'E')) i++
        return checkNotNull(s.substring(start, i).toDoubleOrNull())
    }

    private fun obj(depth: Int): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        i++
        skip()
        if (s.getOrNull(i) == '}') { i++; return out }
        while (true) {
            skip()
            check(s.getOrNull(i) == '"')
            val key = string()
            skip()
            check(s.getOrNull(i++) == ':')
            skip()
            out[key] = value(depth + 1)
            skip()
            when (s.getOrNull(i++)) {
                ',' -> continue
                '}' -> return out
                else -> error("junk")
            }
        }
    }

    private fun list(depth: Int): List<Any?> {
        val out = ArrayList<Any?>()
        i++
        skip()
        if (s.getOrNull(i) == ']') { i++; return out }
        while (true) {
            skip()
            out += value(depth + 1)
            skip()
            when (s.getOrNull(i++)) {
                ',' -> continue
                ']' -> return out
                else -> error("junk")
            }
        }
    }

    private fun string(): String {
        i++
        val out = StringBuilder()
        while (true) {
            check(i < s.length)
            val c = s[i++]
            when {
                c == '"' -> return out.toString()
                c < ' ' -> error("junk")
                c != '\\' -> out.append(c)
                else -> {
                    check(i < s.length)
                    when (val e = s[i++]) {
                        '"', '\\', '/' -> out.append(e)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            check(i + 4 <= s.length)
                            out.append(checkNotNull(s.substring(i, i + 4).toIntOrNull(16)).toChar())
                            i += 4
                        }
                        else -> error("junk")
                    }
                }
            }
        }
    }
}

// ---- Fetching the page ----

/**
 * The client for the card's page, built from scratch: not derived from the app's own client, so it carries no sign-in
 * token, cookies, interceptors or cache. Redirects are followed by hand so each target can be checked.
 */
private val cardPageClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(PAGE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(PAGE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(PAGE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()
}

private sealed interface PageHop {
    data class Redirect(val location: String?) : PageHop
    data class Page(val html: String) : PageHop
    data object Failed : PageHop
}

/**
 * The HTML of the card's page (at most 1 MB), or null on any failure. [link] and every redirect target must be the page
 * of [cardId] on a card host; at most three redirects are followed and the whole lookup takes 8 seconds at most. A GET
 * with a plain browser-like User-Agent and no Referer. Blocking: call it off the main thread.
 */
internal fun fetchCardPage(link: String, cardId: String, client: OkHttpClient = cardPageClient): String? {
    try {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PAGE_TIMEOUT_MS)
        var url = link
        repeat(PAGE_MAX_REDIRECTS + 1) {
            if (!cardPageHostAllowed(url, cardId)) return null
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (left <= 0) return null
            val request = Request.Builder().url(url).get()
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "text/html")
                .build()
            val call = client.newCall(request)
            call.timeout().timeout(left, TimeUnit.MILLISECONDS)
            val hop = call.execute().use { res ->
                when {
                    res.isRedirect -> PageHop.Redirect(res.header("Location"))
                    res.isSuccessful -> PageHop.Page(res.peekBody(PAGE_MAX_BYTES).string())
                    else -> PageHop.Failed
                }
            }
            when (hop) {
                is PageHop.Page -> return hop.html
                is PageHop.Redirect -> url = nextCardPageHop(url, hop.location, cardId) ?: return null
                PageHop.Failed -> return null
            }
        }
    } catch (e: Exception) {
        // The message of a failed request can hold the link: it is dropped, never logged.
    }
    return null
}

/** The original card's name from its own page, or null for any failure (offline, not found, junk). Off the main thread. */
suspend fun lookUpCardName(link: String, cardId: String): String? = withContext(Dispatchers.IO) {
    fetchCardPage(link, cardId)?.let { cardNameFromPage(it, cardId) }
}

/**
 * One scope for work that must outlive a dialog (a name lookup that ends after the parent saved), on the main thread. It
 * lives as long as the process; nothing started here holds a link longer than its own request.
 */
object NfcLookupScope {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
}

/** Cards already tried for a name since the app started: each card is looked up at most once a run. */
class NfcNameAttempts {
    private val tried = HashSet<String>()

    /** True the first time a card is asked about, false after. */
    @Synchronized fun first(cardId: String): Boolean = tried.add(cardId)
}
