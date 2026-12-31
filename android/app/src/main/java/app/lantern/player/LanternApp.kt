package app.lantern.player

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import okhttp3.OkHttpClient

class LanternApp : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        // Casting starts only on a phone with working Google Play services; anywhere else nothing changes.
        Casting.init(this)
        OfflineSyncWorker.schedule(this)
        // The home screen widget follows the player, the person signed in and the picker; phones only.
        WidgetSync.init(this)
        // Open the media caches off the main thread before the first play needs them.
        Thread { runCatching { MediaCaches.warm(this) } }.start()
    }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient {
            OkHttpClient.Builder()
                // A network interceptor runs again after a redirect, so the header stays on our server.
                .addNetworkInterceptor { chain ->
                    val request = chain.request()
                    val auth = ServerAuth.headerFor(this, request.url.toString())
                    val family = ServerAuth.familyHeaderFor(this, request.url.toString())
                    val builder = request.newBuilder()
                    if (auth != null) builder.header("Authorization", auth)
                    if (family != null) builder.header("X-Lantern-Family", family)
                    chain.proceed(builder.build())
                }
                .build()
        }
        .build()
}
