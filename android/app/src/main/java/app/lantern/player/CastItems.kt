package app.lantern.player

import android.net.Uri
import androidx.media3.cast.MediaItemConverter
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaQueueItem
import com.google.android.gms.common.images.WebImage
import org.json.JSONObject

private const val KEY_MEDIA_ID = "lanternMediaId"

/** A queue item for the phone's player from one cast link; the link is already a checked cast address. */
fun CastItemSpec.toMediaItem(): MediaItem = MediaItem.Builder()
    .setUri(url)
    .setMediaId(mediaId)
    .setMimeType(contentType)
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album)
            .apply { coverUrl?.let { setArtworkUri(Uri.parse(it)) } }
            .build(),
    )
    .build()

/**
 * Turns player items into what the cast device is sent, and back.
 *
 * Going out, it refuses any item whose address is not a cast link ([isCastLink]): a cast device cannot send our
 * sign-in, so a normal Lantern address, a file path or anything with a token header must never reach it. The
 * player's own queue is checked before anything is sent; this is the last line of defence.
 *
 * It keeps our media id ("slug:track") and the title, author and picture on the receiver, and reads the same id
 * back from whatever the receiver reports, so listening reports and limits keep working after the app was killed
 * and reconnects to a cast that is still playing.
 */
class LanternCastConverter : MediaItemConverter {
    override fun toMediaQueueItem(item: MediaItem): MediaQueueItem {
        val uri = item.localConfiguration?.uri?.toString()
        require(isCastLink(uri)) { "Only cast links go to a cast device" }
        val meta = com.google.android.gms.cast.MediaMetadata(com.google.android.gms.cast.MediaMetadata.MEDIA_TYPE_MUSIC_TRACK)
        item.mediaMetadata.title?.let { meta.putString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE, it.toString()) }
        item.mediaMetadata.artist?.let { meta.putString(com.google.android.gms.cast.MediaMetadata.KEY_ARTIST, it.toString()) }
        item.mediaMetadata.albumTitle?.let { meta.putString(com.google.android.gms.cast.MediaMetadata.KEY_ALBUM_TITLE, it.toString()) }
        item.mediaMetadata.artworkUri?.toString()?.takeIf { isCastLink(it) }?.let { meta.addImage(WebImage(Uri.parse(it))) }
        val info = MediaInfo.Builder(uri!!)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(item.localConfiguration?.mimeType ?: "audio/mp4")
            .setMetadata(meta)
            .setCustomData(JSONObject().put(KEY_MEDIA_ID, item.mediaId))
            .build()
        return MediaQueueItem.Builder(info).build()
    }

    override fun toMediaItem(queueItem: MediaQueueItem): MediaItem {
        val info = queueItem.media
        val meta = info?.metadata
        val builder = MediaItem.Builder()
        // The receiver's own content is not ours: without our id nothing is reported or limited for it.
        builder.setMediaId(info?.customData?.optString(KEY_MEDIA_ID).orEmpty())
        info?.contentId?.takeIf { isCastLink(it) }?.let { builder.setUri(it) }
        info?.contentType?.let { builder.setMimeType(it) }
        builder.setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(meta?.getString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE))
                .setArtist(meta?.getString(com.google.android.gms.cast.MediaMetadata.KEY_ARTIST))
                .setAlbumTitle(meta?.getString(com.google.android.gms.cast.MediaMetadata.KEY_ALBUM_TITLE))
                .apply { meta?.images?.firstOrNull()?.url?.let { setArtworkUri(it) } }
                .build(),
        )
        return builder.build()
    }
}
