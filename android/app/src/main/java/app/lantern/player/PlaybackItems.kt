package app.lantern.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata

/**
 * The player queue of a card. An ordinary card has one item per audio file. A card with chapter tracks has
 * one item per chapter, all over the same URL, each clipped to its start and end so next, previous and the
 * track list work per chapter and the position is the time inside the chapter. [artwork] puts a cover on every item.
 */
fun lanternMediaItems(card: LanternCard, artwork: Uri? = null): List<MediaItem> = card.tracks.map { trk ->
    val builder = MediaItem.Builder()
        .setUri(trk.audioUrl)
        .setMediaId("${card.slug}:${trk.num}")
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(trk.title)
                .setArtist(card.author)
                .setAlbumTitle(card.title)
                // The car's own cover address (never a web address); set only for a book started from the car.
                .apply { artwork?.let { setArtworkUri(it) } }
                // Every track of a book shares its gain; the player's even-volume processor reads it from the item in play.
                .setExtras(android.os.Bundle().apply { putDouble(EXTRA_GAIN_DB, card.gainDb) })
                .build()
        )
    chapterClip(trk.startSec, trk.endSec)?.let { clip ->
        val config = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(clip.startMs)
        clip.endMs?.let { config.setEndPositionMs(it) }
        builder.setClippingConfiguration(config.build())
    }
    builder.build()
}
