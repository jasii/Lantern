package app.lantern.player

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.ParcelFileDescriptor
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Precision
import coil.size.Scale
import coil.size.Size
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest

/** The longest side of a cover given to the car. */
const val CAR_COVER_MAX_PX = 512

/**
 * Covers for the car and for the system's media controls. A car cannot send our sign-in, so it never gets a web
 * address: it gets `content://<app>.covers/cover/<slug>`, and this provider answers it from inside the app, through
 * the app's own authenticated image loading and cache.
 *
 * The provider is not exported. Only a package that was explicitly granted read access to an address (see
 * [CoverGrants]) can open it, plus this app itself. It is read only, serves nothing but the covers of books in the
 * signed-in person's own library, validates the slug strictly (no path, no dots) and hands out pictures of at most
 * [CAR_COVER_MAX_PX] on a side.
 */
class CoverProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? = if (slugOf(uri) != null) "image/jpeg" else null

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        // Read only, and only plain read mode.
        if (mode != "r") throw FileNotFoundException("Read only")
        val ctx = context ?: throw FileNotFoundException()
        val slug = slugOf(uri) ?: throw FileNotFoundException("Not a cover")
        val source = CarSource.shared(ctx)
        // Same gate as the browse tree: signed in, picker done, and the book is in this person's library.
        val state = runBlocking { source.state() }
        val card = (state as? CarState.Ready)?.let { carVisibleCards(it.view, it.cards) }?.firstOrNull { it.slug == slug }
            ?: throw FileNotFoundException("No such cover")
        val url = card.displayCoverUrl() ?: throw FileNotFoundException("No cover")
        val file = coverFile(ctx, slug, url) ?: throw FileNotFoundException("Couldn't load the cover")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun slugOf(uri: Uri): String? {
        val ctx = context ?: return null
        return parseCarCoverUri(uri.toString(), coverAuthority(ctx))
    }

    /** A scaled copy of the cover on disk, made through the app's image loader (which adds the sign-in itself). */
    private fun coverFile(ctx: android.content.Context, slug: String, url: String): File? {
        val dir = File(ctx.cacheDir, "car_covers").apply { mkdirs() }
        val file = File(dir, "$slug-${shortHash(url)}.jpg")
        if (file.isFile && file.length() > 0) return file
        val bitmap = runBlocking {
            val request = ImageRequest.Builder(ctx)
                .data(url)
                .size(Size(CAR_COVER_MAX_PX, CAR_COVER_MAX_PX))
                .scale(Scale.FIT)
                .precision(Precision.INEXACT)
                .allowHardware(false)
                .memoryCachePolicy(CachePolicy.ENABLED)
                .diskCachePolicy(CachePolicy.ENABLED)
                .build()
            (ctx.imageLoader.execute(request).drawable as? BitmapDrawable)?.bitmap
        } ?: return null
        val scaled = scaleDown(bitmap)
        val tmp = File.createTempFile("cover", ".tmp", dir)
        val ok = runCatching { tmp.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) } }.getOrDefault(false)
        if (!ok || !tmp.renameTo(file)) {
            tmp.delete()
            return null
        }
        trim(dir)
        return file
    }

    private fun scaleDown(src: Bitmap): Bitmap {
        val longest = maxOf(src.width, src.height)
        if (longest <= CAR_COVER_MAX_PX) return src
        val factor = CAR_COVER_MAX_PX.toFloat() / longest
        return Bitmap.createScaledBitmap(src, (src.width * factor).toInt().coerceAtLeast(1), (src.height * factor).toInt().coerceAtLeast(1), true)
    }

    /** Keeps the folder small: the oldest files go once there are many. */
    private fun trim(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        if (files.size <= 300) return
        files.sortedBy { it.lastModified() }.take(files.size - 200).forEach { it.delete() }
    }

    private fun shortHash(text: String): String =
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).take(4).joinToString("") { "%02x".format(it) }

    // Nothing else: no listing, no writing.
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
