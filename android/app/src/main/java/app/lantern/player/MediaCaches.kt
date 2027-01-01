package app.lantern.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.SimpleCache
import java.io.File
import java.util.TreeSet

/**
 * An LRU evictor like media3's `LeastRecentlyUsedCacheEvictor`, but the limit can change while the app runs
 * (Settings > Streaming cache). Call [trim] after lowering it.
 */
@OptIn(UnstableApi::class)
class ResizableLruEvictor(@Volatile var maxBytes: Long) : CacheEvictor {
    private val leastRecentlyUsed = TreeSet<CacheSpan> { a, b ->
        val diff = a.lastTouchTimestamp - b.lastTouchTimestamp
        if (diff == 0L) a.compareTo(b) else if (diff < 0) -1 else 1
    }
    private var currentSize = 0L

    override fun requiresCacheSpanTouches() = true

    override fun onCacheInitialized() = Unit

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        if (length != C.LENGTH_UNSET.toLong()) evict(cache, length)
    }

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        leastRecentlyUsed.add(span)
        currentSize += span.length
        evict(cache, 0)
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        leastRecentlyUsed.remove(span)
        currentSize -= span.length
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        onSpanRemoved(cache, oldSpan)
        onSpanAdded(cache, newSpan)
    }

    fun trim(cache: Cache) = evict(cache, 0)

    private fun evict(cache: Cache, requiredSpace: Long) {
        while (currentSize + requiredSpace > maxBytes && leastRecentlyUsed.isNotEmpty()) {
            cache.removeSpan(leastRecentlyUsed.first())
        }
    }
}

/**
 * The two on-disk media caches and the data sources built on them.
 * - Streaming cache: audio played recently, evicted least-recently-used above the size chosen in Settings.
 * - Download cache: books the person downloaded; nothing evicts it.
 * Both key an entry by the file URL without its query, so a token in a URL never splits the cache.
 */
@OptIn(UnstableApi::class)
object MediaCaches {
    private var database: DatabaseProvider? = null
    private var stream: SimpleCache? = null
    private var downloads: SimpleCache? = null
    private var evictor: ResizableLruEvictor? = null

    val keyFactory = CacheKeyFactory { spec -> stableCacheKey(spec.key ?: spec.uri.toString()) }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("lantern_prefs", Context.MODE_PRIVATE)

    fun streamLimitMb(context: Context): Int = cacheChoiceOrDefault(prefs(context).getInt("stream_cache_mb", DEFAULT_CACHE_MB))

    fun setStreamLimitMb(context: Context, mb: Int) {
        prefs(context).edit().putInt("stream_cache_mb", mb).apply()
        val cache = stream
        evictor?.let {
            it.maxBytes = cacheLimitBytes(mb)
            // The evictor's list is guarded by the cache's own lock (its callbacks run inside it).
            if (cache != null) synchronized(cache) { it.trim(cache) }
        }
    }

    @Synchronized
    fun databaseProvider(context: Context): DatabaseProvider =
        database ?: StandaloneDatabaseProvider(context.applicationContext).also { database = it }

    @Synchronized
    fun streamCache(context: Context): SimpleCache {
        stream?.let { return it }
        val app = context.applicationContext
        val ev = ResizableLruEvictor(cacheLimitBytes(streamLimitMb(app)))
        evictor = ev
        return SimpleCache(File(app.cacheDir, "media_stream"), ev, databaseProvider(app)).also { stream = it }
    }

    @Synchronized
    fun downloadCache(context: Context): SimpleCache {
        downloads?.let { return it }
        val app = context.applicationContext
        return SimpleCache(File(app.filesDir, "media_downloads"), androidx.media3.datasource.cache.NoOpCacheEvictor(), databaseProvider(app))
            .also { downloads = it }
    }

    /** Bytes held by the streaming cache. */
    fun streamUsedBytes(context: Context): Long = streamCache(context).cacheSpace

    fun downloadUsedBytes(context: Context): Long = downloadCache(context).cacheSpace

    fun clearStream(context: Context) {
        val cache = streamCache(context)
        cache.keys.toList().forEach { runCatching { cache.removeResource(it) } }
    }

    /** The HTTP data source with the sign-in header for our own server (the header never goes to other hosts). */
    fun upstream(context: Context, readTimeoutMs: Int = DefaultHttpDataSource.DEFAULT_READ_TIMEOUT_MILLIS): DataSource.Factory {
        val app = context.applicationContext
        val http = DefaultHttpDataSource.Factory().setUserAgent(ClientInfo.userAgent(app)).setReadTimeoutMs(readTimeoutMs)
        return ResolvingDataSource.Factory(DefaultDataSource.Factory(app, http)) { spec ->
            val auth = ServerAuth.headerFor(app, spec.uri.toString())
            if (auth == null) spec else spec.withAdditionalHeaders(mapOf("Authorization" to auth))
        }
    }

    /** Opens both caches. Call off the main thread at app start so the first play does not wait for it. */
    fun warm(context: Context) {
        streamCache(context)
        downloadCache(context)
    }

    /** What the downloader uses: it writes into the download cache. */
    fun downloadFactory(context: Context): CacheDataSource.Factory =
        CacheDataSource.Factory()
            .setCache(downloadCache(context))
            .setCacheKeyFactory(keyFactory)
            .setUpstreamDataSourceFactory(upstream(context))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    /**
     * What the player uses: downloaded audio first (read only), then the streaming cache, then the network.
     * With no connection, anything in either cache still plays.
     */
    fun playbackFactory(context: Context): DataSource.Factory {
        // Built on first use, which is the player's loading thread, not the main thread that creates the service.
        val factory by lazy { buildPlaybackFactory(context) }
        return DataSource.Factory { factory.createDataSource() }
    }

    private fun buildPlaybackFactory(context: Context): DataSource.Factory {
        val streaming = CacheDataSource.Factory()
            .setCache(streamCache(context))
            .setCacheKeyFactory(keyFactory)
            .setUpstreamDataSourceFactory(upstream(context))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        return CacheDataSource.Factory()
            .setCache(downloadCache(context))
            .setCacheKeyFactory(keyFactory)
            .setUpstreamDataSourceFactory(streaming)
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }
}
