package com.diriktv.sidekick

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.diriktv.sidekick.data.Follows
import com.diriktv.sidekick.data.KickApi
import com.diriktv.sidekick.data.Updater
import com.diriktv.sidekick.tv.TvHome
import com.diriktv.sidekick.ui.LiveAlerts

class SidekickApp : Application(), SingletonImageLoader.Factory, android.content.ComponentCallbacks2 {
    companion object {
        @android.annotation.SuppressLint("StaticFieldLeak") // built with the application context
        private var meter: DefaultBandwidthMeter? = null

        /**
         * One bandwidth estimate for the whole app, so each new stream starts at the quality
         * the connection actually supports instead of re-learning it (and stalling) every time.
         */
        /** Card images kept on disk. TVs have little storage, so this is kept modest. */
        const val IMAGE_CACHE_BYTES = 80L * 1024 * 1024

        fun bandwidthMeter(context: Context): DefaultBandwidthMeter =
            meter ?: DefaultBandwidthMeter.Builder(context.applicationContext)
                .setInitialBitrateEstimate(5_000_000)
                .build()
                .also { meter = it }
    }

    override fun onCreate() {
        super.onCreate()
        com.diriktv.sidekick.data.CrashReports.install(this)
        com.diriktv.sidekick.data.ProblemReports.init(this)
        com.diriktv.sidekick.ui.Motion.reduced = com.diriktv.sidekick.data.Prefs(this).reduceMotion
        val am = getSystemService(android.app.ActivityManager::class.java)
        com.diriktv.sidekick.ui.Img.lowMemory = am.isLowRamDevice || am.memoryClass < 192
        // Claim the same Chrome version as the TV's WebView (reading the package doesn't start it).
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            runCatching { KickApi.useChromeVersion(android.webkit.WebView.getCurrentWebViewPackage()?.versionName) }
        }
        // Before anything below makes a request.
        com.diriktv.sidekick.data.AppDns.use(com.diriktv.sidekick.data.Prefs(this).dnsServer)
        com.diriktv.sidekick.data.Network.init(this)
        Follows.init(this)
        LiveAlerts.init(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: Activity) {
                // Coming to the foreground (not just moving between our own screens).
                if (started++ == 0) Updater.openedPending = true
            }
            override fun onActivityStopped(activity: Activity) { started-- }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        TvHome.schedule(this)
        // Housekeeping that can wait: an installed update's APK, and resume points for videos
        // that have left the watch history.
        Thread({
            Updater.cleanUp(this)
            com.diriktv.sidekick.data.Prefs(this).pruneVodPositions()
        }, "housekeeping").apply { priority = Thread.MIN_PRIORITY }.start()
    }

    /**
     * Gives memory back when Android asks: images are cheap to reload, and a TV that runs short
     * closes the app in the background instead.
     */
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            com.diriktv.sidekick.ui.FocusPreview.release()
            SingletonImageLoader.get(this).memoryCache?.let { cache ->
                if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) cache.clear()
                else cache.trimToSize(cache.maxSize / 2)
            }
        }
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { KickApi.http })) }
            .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.3).build() }
            .diskCache {
                coil3.disk.DiskCache.Builder()
                    .directory(okio.Path.Companion.run { context.cacheDir.resolve("image_cache").absolutePath.toPath() })
                    .maxSizeBytes(IMAGE_CACHE_BYTES)
                    .build()
            }
            .crossfade(120)
            .build()
}
