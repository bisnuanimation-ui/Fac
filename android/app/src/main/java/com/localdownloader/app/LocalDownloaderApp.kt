package com.localdownloader.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL

class LocalDownloaderApp : Application() {

    companion object {
        const val DOWNLOAD_CHANNEL_ID = "local_downloader_channel"

        @Volatile
        private var ytdlInitialized = false

        @Volatile
        private var ffmpegInitialized = false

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
                    // Continue with yt-dlp even if FFmpeg fails to initialize on this device
                }
            }

            return ytdlInitialized
        }

        fun isFfmpegReady(): Boolean = ffmpegInitialized
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        // Warm up engine off the main thread so app startup is instant and never ANRs
        Thread {
            ensureEngineReady(applicationContext)
        }.start()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                DOWNLOAD_CHANNEL_ID,
                getString(R.string.channel_downloads),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }
}
