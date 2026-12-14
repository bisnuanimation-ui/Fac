package com.linkdrop.downloader

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL

class LinkDropApp : Application() {

    companion object {
        const val DOWNLOAD_CHANNEL_ID = "linkdrop_downloads"
        @Volatile
        var engineReady: Boolean = false
            private set
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        try {
            YoutubeDL.getInstance().init(this)
            FFmpeg.getInstance().init(this)
            engineReady = true
        } catch (_: Exception) {
            engineReady = false
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                DOWNLOAD_CHANNEL_ID,
                getString(R.string.channel_downloads),
                NotificationManager.IMPORTANCE_DEFAULT
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }
}
