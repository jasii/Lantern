package app.lantern.player

import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** A saved library answer: the response text and the server's ETag for it, null from a server that sends none. */
data class SavedAnswer(val etag: String?, val body: String)

/** The parsed answer held in memory with its ETag, for the person and server of [key]. */
data class HeldLibrary<T>(val key: String, val etag: String, val value: T)

/** The held answer a request may ask "still the same?" about. Never for the whole-library view. */
fun <T> heldFor(held: HeldLibrary<T>?, key: String?, all: Boolean): HeldLibrary<T>? = held?.takeIf { !all && it.key == key }

/**
 * The last library answer on the device, so it can be shown at once on the next launch: the server's response text,
 * gzipped after a first line with the ETag, one file per person and server in [dir] (keyed like [nfcLinksKey]).
 */
class LibraryStore(private val dir: File) {
    companion object {
        /** Process wide: every [LanternApi] instance writes the same files. */
        private val lock = Any()
        private var forgotten = 0

        /** File path to the digest of what it holds; the text itself is several MB. */
        private val lastSaved = HashMap<String, String>()

        private fun digest(body: String): String =
            MessageDigest.getInstance("SHA-256").digest(body.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun file(key: String) = File(dir, "$key.json.gz")

    /** Taken when a request starts: [save] with it writes nothing once anything was forgotten since. */
    fun ticket(): Int = synchronized(lock) { forgotten }

    fun save(key: String, etag: String?, body: String, ticket: Int, stillWanted: () -> Boolean = { true }) {
        runCatching {
            synchronized(lock) {
                if (ticket != forgotten || !stillWanted()) return
                val target = file(key)
                val digest = digest(body) + etag.orEmpty()
                if (lastSaved[target.path] == digest && target.exists()) return
                dir.mkdirs()
                val tmp = File(dir, "$key.tmp")
                GZIPOutputStream(tmp.outputStream()).bufferedWriter().use {
                    it.write(etag.orEmpty())
                    it.write("\n")
                    it.write(body)
                }
                if (tmp.renameTo(target)) lastSaved[target.path] = digest else tmp.delete()
            }
        }
    }

    /** Null when there is no copy or it can't be read. */
    fun load(key: String): SavedAnswer? = runCatching {
        GZIPInputStream(file(key).inputStream()).bufferedReader().use {
            val text = it.readText()
            val end = text.indexOf('\n')
            if (end < 0) null else SavedAnswer(text.substring(0, end).ifEmpty { null }, text.substring(end + 1))
        }
    }.getOrNull()

    fun forget(key: String) {
        synchronized(lock) {
            forgotten++
            runCatching {
                val target = file(key)
                lastSaved.remove(target.path)
                target.delete()
                File(dir, "$key.tmp").delete()
            }
        }
    }
}
