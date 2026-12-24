package com.localdownloader.app

import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import java.util.concurrent.atomic.AtomicInteger

class LocalDownloaderApp : Application() {

    companion object {
        const val DOWNLOAD_CHANNEL_ID = "local_downloader_channel"
        const val UPDATES_CHANNEL_ID = "local_downloader_updates_channel"
        const val PLAYBACK_CHANNEL_ID = "local_downloader_playback_channel"

        @Volatile
        private var ytdlInitialized = false

        @Volatile
        private var ffmpegInitialized = false

        @Volatile
        private var aria2cInitialized = false

        @Volatile
        var lastInitError: String? = null
            private set

        @Synchronized
        fun ensureEngineReady(context: Context): Boolean {
            val appCtx = context.applicationContext

            if (!ytdlInitialized) {
                try {
                    YoutubeDL.getInstance().init(appCtx)
                    ytdlInitialized = true
                    lastInitError = null
                } catch (t: Throwable) {
                    val msg = t.localizedMessage?.lineSequence()?.firstOrNull()?.take(160)
                        ?: t.javaClass.simpleName
                    lastInitError = msg
                    return false
                }
            }

            // Initialize FFmpeg separately so a failure here does NOT block progressive MP4 downloads
            if (!ffmpegInitialized) {
                try {
                    FFmpeg.getInstance().init(appCtx)
                    ffmpegInitialized = true
                } catch (_: Throwable) {
                }
            }

            // Initialize Aria2c separately for faster multi-connection downloads
            if (!aria2cInitialized) {
                try {
                    Aria2c.getInstance().init(appCtx)
                    aria2cInitialized = true
                } catch (_: Throwable) {
                }
            }

            return ytdlInitialized
        }

        fun isFfmpegReady(): Boolean = ffmpegInitialized
        fun isAria2cReady(): Boolean = aria2cInitialized
    }

    private val foregroundActivities = AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        UpdateCheckWorker.schedule(applicationContext)
        registerForegroundReconnectResume()
        // Warm up engine off the main thread so app startup is instant and never ANRs
        Thread {
            if (ensureEngineReady(applicationContext)) {
                try {
                    val prefs = getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                    val lastUpdate = prefs.getLong("last_ytdlp_update_ms", 0L)
                    val now = System.currentTimeMillis()
                    if (now - lastUpdate > 24L * 60L * 60L * 1000L) {
                        prefs.edit().putLong("last_ytdlp_update_ms", now).apply()
                        try {
                            YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.NIGHTLY)
                        } catch (_: Throwable) {
                            YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.STABLE)
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }.start()
    }

    private fun registerForegroundReconnectResume() {
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                foregroundActivities.incrementAndGet()
            }

            override fun onActivityStopped(activity: Activity) {
                val cur = foregroundActivities.decrementAndGet()
                if (cur < 0) foregroundActivities.set(0)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
                cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (foregroundActivities.get() > 0) {
                            DownloadService.resumeAllPendingIfOnline(applicationContext)
                        }
                    }
                })
            } catch (_: Exception) {
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return

            val downloadChannel = NotificationChannel(
                DOWNLOAD_CHANNEL_ID,
                getString(R.string.channel_downloads),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }
            manager.createNotificationChannel(downloadChannel)

            val updatesChannel = NotificationChannel(
                UPDATES_CHANNEL_ID,
                "App Updates",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts when a new version of local downloader is available"
                enableVibration(true)
                enableLights(true)
            }
            manager.createNotificationChannel(updatesChannel)

            val playbackChannel = NotificationChannel(
                PLAYBACK_CHANNEL_ID,
                "Background Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Controls for background and screen-off audio playback"
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }
            manager.createNotificationChannel(playbackChannel)
        }
    }
}
