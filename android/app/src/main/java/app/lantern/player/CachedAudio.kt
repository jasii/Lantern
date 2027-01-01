package app.lantern.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.ContentMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

const val CACHED_AUDIO_REFRESH_MS = 15_000L

/** What the streaming cache holds of the library on screen. The cache is shared by everybody on the device. */
object CachedAudio {
    /** Cached books of the current library by slug, in library order. */
    var books by mutableStateOf<Map<String, CachedBook>>(emptyMap())
        private set

    @Volatile private var library: List<LanternCard> = emptyList()

    /** Sets whose books to look for; the old person's list goes at once. */
    fun show(cards: List<LanternCard>) {
        library = cards
        val slugs = cards.mapTo(HashSet()) { it.slug }
        if (books.keys.any { it !in slugs }) books = books.filterKeys { it in slugs }
    }

    suspend fun refresh(context: Context) {
        val cards = library
        val found = withContext(Dispatchers.IO) { runCatching { read(context, cards) }.getOrNull() } ?: return
        // The library changed while this read: the next refresh has the right list.
        if (cards === library) books = found
    }

    @OptIn(UnstableApi::class)
    private fun read(context: Context, cards: List<LanternCard>): Map<String, CachedBook> {
        val cache = MediaCaches.streamCache(context)
        val keys = cache.keys.toSet()
        if (keys.isEmpty()) return emptyMap()
        return cards.mapNotNull { card ->
            cachedBook(card) { key ->
                if (key !in keys) return@cachedBook null
                CachedFile(
                    length = ContentMetadata.getContentLength(cache.getContentMetadata(key)).coerceAtLeast(0L),
                    spans = cache.getCachedSpans(key).map { ByteSpan(it.position, it.length) },
                )
            }
        }.associateBy { it.slug }
    }
}

/** The badge on a cover for a book that is on this device; nothing otherwise. */
@Composable
fun SavedCoverBadge(slug: String, modifier: Modifier = Modifier) {
    val download = LocalDownloads.current?.stateOf(slug)?.status ?: DownloadStatus.NONE
    val badge = savedBadge(download, CachedAudio.books[slug]) ?: return
    Surface(color = Color(0xCC151419), shape = CircleShape, modifier = modifier) {
        Icon(
            imageVector = when (badge) {
                SavedBadge.DOWNLOADED -> Icons.Default.DownloadDone
                SavedBadge.CACHED -> Icons.Default.CloudDone
                SavedBadge.PARTLY_CACHED -> Icons.Default.CloudQueue
            },
            contentDescription = badge.label,
            tint = Color.White,
            modifier = Modifier.padding(5.dp).size(16.dp),
        )
    }
}
