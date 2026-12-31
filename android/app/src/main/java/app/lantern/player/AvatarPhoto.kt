package app.lantern.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import java.io.ByteArrayOutputStream

/** Longest side of an uploaded profile photo; the server crops and shrinks it further. */
const val AVATAR_MAX_SIDE = 1024

/** JPEG quality of an uploaded profile photo. */
const val AVATAR_JPEG_QUALITY = 85

/** [path] ("/api/avatars/<id>?v=<mtime>") joined to the server address; null when there is no photo. Absolute paths pass through. */
fun joinServerUrl(base: String, path: String?): String? {
    if (path.isNullOrBlank()) return null
    if (path.startsWith("http://") || path.startsWith("https://")) return path
    return base.trimEnd('/') + (if (path.startsWith("/")) path else "/$path")
}

/** Width and height that fit inside [max] on the longest side, same shape, never bigger than the original. */
fun scaledSize(width: Int, height: Int, max: Int = AVATAR_MAX_SIDE): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 1 to 1
    val longest = maxOf(width, height)
    if (longest <= max) return width to height
    val f = max.toDouble() / longest
    return maxOf(1, Math.round(width * f).toInt()) to maxOf(1, Math.round(height * f).toInt())
}

/** Power-of-two decode sample so the decoded bitmap is not much bigger than the target (at least [max] on the longest side). */
fun sampleSizeFor(width: Int, height: Int, max: Int = AVATAR_MAX_SIDE): Int {
    var sample = 1
    var longest = maxOf(width, height)
    while (longest / 2 >= max) {
        longest /= 2
        sample *= 2
    }
    return sample
}

/** Clockwise degrees an EXIF orientation tag asks for (0 when unknown). */
fun exifDegrees(orientation: Int): Int = when (orientation) {
    3 -> 180
    6 -> 90
    8 -> 270
    else -> 0
}

/** Longest side of the picture kept for the crop screen: sharp enough to zoom in, small enough to hold in memory. */
const val AVATAR_CROP_SIDE = 2048

/**
 * Reads a picked picture for the crop screen: upright (EXIF turn applied) and sampled down to roughly
 * [AVATAR_CROP_SIDE] on the longest side. Throws with a message ready to show when it can't be read.
 */
fun loadUprightBitmap(context: Context, uri: Uri): Bitmap {
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    // With inJustDecodeBounds decodeStream returns null by design: only a missing stream means we can't read it.
    val opened = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds); true } ?: false
    if (!opened) error("Couldn't read that picture.")
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("That doesn't look like a picture.")
    val opts = BitmapFactory.Options().apply { inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, AVATAR_CROP_SIDE) }
    val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: error("Couldn't read that picture.")
    val degrees = runCatching {
        resolver.openInputStream(uri)?.use {
            exifDegrees(android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1))
        }
    }.getOrNull() ?: 0
    if (degrees == 0) return decoded
    val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
    val turned = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
    if (turned !== decoded) decoded.recycle()
    return turned
}

/** The square [rect] of [source], shrunk to [AVATAR_MAX_SIDE] at most, as JPEG on white (a transparent PNG would turn black). */
fun cropAvatarJpeg(source: Bitmap, rect: SquareRect): ByteArray {
    val side = scaledSize(rect.side, rect.side).first
    val flat = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(flat)
    canvas.drawColor(android.graphics.Color.WHITE)
    val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.ANTI_ALIAS_FLAG)
    canvas.drawBitmap(
        source,
        android.graphics.Rect(rect.left, rect.top, rect.left + rect.side, rect.top + rect.side),
        android.graphics.Rect(0, 0, side, side),
        paint,
    )
    return ByteArrayOutputStream().also { flat.compress(Bitmap.CompressFormat.JPEG, AVATAR_JPEG_QUALITY, it) }.toByteArray().also { flat.recycle() }
}

/**
 * One profile circle everywhere: the photo when there is one, else the emoji, else the first letter, on the
 * profile's colour. [photoUrl] is the full address; the image loader adds the sign-in header for our server.
 * A photo that can't load (not signed in yet, offline) leaves the emoji or letter showing.
 */
@Composable
fun AvatarView(
    name: String,
    avatar: String?,
    color: String?,
    photoUrl: String?,
    size: Dp,
    modifier: Modifier = Modifier,
    description: String? = name,
) {
    val profile = Profile(id = "", username = name.ifBlank { "?" }, avatar = avatar, color = color)
    var failed by remember(photoUrl) { mutableStateOf(false) }
    val label = description?.let { "$it, profile picture" }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(profileColorArgb(profile)))
            .then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        val glyph = profileGlyph(profile)
        Text(glyph, color = Color.White, fontSize = (size.value * glyphShare(glyph)).sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
        if (photoUrl != null && !failed) {
            AsyncImage(
                model = photoUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                onError = { failed = true },
                modifier = Modifier.size(size).clip(CircleShape),
            )
        }
    }
}

/** [AvatarView] for a [Profile]. */
@Composable
fun AvatarView(profile: Profile, size: Dp, modifier: Modifier = Modifier) =
    AvatarView(profile.username, profile.avatar, profile.color, profile.avatarUrl, size, modifier)
