package app.lantern.player

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.security.MessageDigest

/**
 * What the home screen widget remembers, in the app's private storage only: the book, who it belongs to, the last
 * refusal, and one small cover picture. Every write checks, under the same lock that [clear] takes, that the person is
 * still the one signed in, so a write that was slow can never put one person's book back after a sign-out, a switch of
 * profile or a change of server.
 */
class WidgetStore private constructor(context: Context) {
    companion object {
        @Volatile private var shared: WidgetStore? = null

        fun get(context: Context): WidgetStore =
            shared ?: synchronized(this) { shared ?: WidgetStore(context.applicationContext).also { shared = it } }

        private val COVER_NAME = Regex("[A-Za-z0-9_-]{1,100}-[0-9a-f]{8}\\.jpg")

        /** The file name of a book's cover: the slug and a short hash of the picture's address. */
        fun coverName(slug: String, url: String): String {
            val hash = MessageDigest.getInstance("SHA-1").digest(url.toByteArray()).take(4).joinToString("") { "%02x".format(it) }
            return "$slug-$hash.jpg"
        }

        fun validCoverName(name: String?): Boolean = name != null && COVER_NAME.matches(name)
    }

    private val app = context
    private val lock = Any()
    private val prefs: SharedPreferences = app.getSharedPreferences("lantern_widget", Context.MODE_PRIVATE)
    private val dir get() = File(app.filesDir, "widget")

    fun read(): WidgetStored? = synchronized(lock) {
        val person = prefs.getString("person", null)
        val slug = prefs.getString("slug", null)
        val book = if (slug == null) null else WidgetBook(
            slug = slug,
            title = prefs.getString("title", "").orEmpty(),
            subtitle = prefs.getString("subtitle", "").orEmpty(),
            fraction = prefs.getFloat("fraction", 0f),
            playing = prefs.getBoolean("playing", false),
            cover = prefs.getString("cover", null),
        )
        if (person == null && book == null && prefs.getString("message", null) == null) null
        else WidgetStored(person, book, prefs.getString("message", null), prefs.getLong("message_at", 0L))
    }

    /** The cover file of a stored name, or null when the name is not one of ours or the file is gone. */
    fun coverFile(name: String?): File? {
        if (!validCoverName(name)) return null
        return File(dir, name!!).takeIf { it.isFile }
    }

    /**
     * Stores [stored] (and [cover], a JPEG under [WidgetBook.cover]'s name) when [valid] still holds, under the lock
     * that [clear] takes. Covers of other books are deleted. Returns false when nothing was written.
     */
    fun commit(stored: WidgetStored, cover: ByteArray?, valid: () -> Boolean): Boolean = synchronized(lock) {
        if (!valid()) return false
        val name = stored.book?.cover
        if (cover != null && validCoverName(name)) {
            dir.mkdirs()
            val tmp = File.createTempFile("cover", ".tmp", dir)
            val ok = runCatching { tmp.writeBytes(cover) }.isSuccess && tmp.renameTo(File(dir, name!!))
            if (!ok) tmp.delete()
        }
        dir.listFiles()?.forEach { if (it.name != name) it.delete() }
        val edit = prefs.edit().clear().putString("person", stored.personId)
        stored.book?.let {
            edit.putString("slug", it.slug).putString("title", it.title).putString("subtitle", it.subtitle)
                .putFloat("fraction", it.fraction).putBoolean("playing", it.playing)
            if (it.cover != null) edit.putString("cover", it.cover)
        }
        stored.message?.let { edit.putString("message", it).putLong("message_at", stored.messageAt) }
        edit.commit()
        true
    }

    /** Sets or clears the refusal text, when [valid] still holds. */
    fun setMessage(message: String?, atMs: Long, valid: () -> Boolean): Boolean = synchronized(lock) {
        if (!valid()) return false
        val edit = prefs.edit()
        if (message == null) edit.remove("message").remove("message_at") else edit.putString("message", message).putLong("message_at", atMs)
        edit.commit()
        true
    }

    /** Forgets everything now: the stored state and every cover file. */
    fun clear() = synchronized(lock) {
        prefs.edit().clear().commit()
        dir.listFiles()?.forEach { it.delete() }
    }
}
