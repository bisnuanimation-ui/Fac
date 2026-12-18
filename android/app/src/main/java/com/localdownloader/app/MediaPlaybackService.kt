package com.localdownloader.app

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/**
 * Foreground MediaPlayback service enabling real Screen-Off / Background audio playback
 * of any device video or extracted audio file, with lock-screen Play/Pause/Stop controls.
 */
class MediaPlaybackService : Service() {

    companion object {
        const val ACTION_PLAY = "com.localdownloader.app.MEDIA_PLAY"
        const val ACTION_TOGGLE = "com.localdownloader.app.MEDIA_TOGGLE"
        const val ACTION_PAUSE = "com.localdownloader.app.MEDIA_PAUSE"
        const val ACTION_STOP = "com.localdownloader.app.MEDIA_STOP"
        const val EXTRA_URI = "extra_uri"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_POSITION_MS = "extra_position_ms"

        private const val NOTIF_ID = 4101

        @Volatile
        var currentUriString: String? = null
            private set

        @Volatile
        var currentTitle: String = ""
            private set

        @Volatile
        var isServicePlaying: Boolean = false
            private set

        @Volatile
        var lastKnownPositionMs: Int = 0
            private set

        @Volatile
        var stateListener: (() -> Unit)? = null

        @Volatile
        var positionProvider: (() -> Pair<Int, Int>)? = null
    }

    private var mediaPlayer: MediaPlayer? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> {
                val uriStr = intent.getStringExtra(EXTRA_URI).orEmpty()
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Playing in background" }
                val seekMs = intent.getIntExtra(EXTRA_POSITION_MS, 0).coerceAtLeast(0)
                if (uriStr.isBlank()) {
                    stopPlayback()
                    return START_NOT_STICKY
                }
                startTrack(uriStr, title, seekMs)
            }
            ACTION_TOGGLE -> {
                val mp = mediaPlayer
                if (mp != null) {
                    try {
                        if (mp.isPlaying) {
                            mp.pause()
                            lastKnownPositionMs = mp.currentPosition
                            isServicePlaying = false
                        } else {
                            mp.start()
                            isServicePlaying = true
                        }
                        updateNotification()
                        stateListener?.invoke()
                    } catch (_: Exception) {
                    }
                }
            }
            ACTION_PAUSE -> {
                try {
                    mediaPlayer?.let {
                        if (it.isPlaying) it.pause()
                        lastKnownPositionMs = it.currentPosition
                    }
                } catch (_: Exception) {
                }
                isServicePlaying = false
                updateNotification()
                stateListener?.invoke()
            }
            ACTION_STOP -> {
                stopPlayback()
            }
        }
        return START_NOT_STICKY
    }

    private fun startTrack(uriStr: String, title: String, seekMs: Int) {
        releasePlayerOnly()
        acquireWakeLock()

        currentUriString = uriStr
        currentTitle = title
        lastKnownPositionMs = seekMs

        val notif = buildNotification(playing = true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val mp = MediaPlayer()
        mediaPlayer = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            )
            val uri = Uri.parse(uriStr)
            try {
                mp.setDataSource(applicationContext, uri)
            } catch (_: Exception) {
                val pfd = contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IllegalStateException("Cannot open audio file")
                pfd.use {
                    mp.setDataSource(it.fileDescriptor)
                }
            }
            mp.setOnPreparedListener { player ->
                try {
                    if (seekMs > 0 && seekMs < player.duration) {
                        player.seekTo(seekMs)
                    }
                    player.start()
                    isServicePlaying = true
                    positionProvider = {
                        try {
                            player.currentPosition to player.duration
                        } catch (_: Exception) {
                            0 to 0
                        }
                    }
                    updateNotification()
                    stateListener?.invoke()
                } catch (_: Exception) {
                    stopPlayback()
                }
            }
            mp.setOnCompletionListener {
                lastKnownPositionMs = 0
                isServicePlaying = false
                updateNotification()
                stateListener?.invoke()
            }
            mp.setOnErrorListener { _, _, _ ->
                stopPlayback()
                true
            }
            mp.prepareAsync()
        } catch (_: Exception) {
            stopPlayback()
        }
    }

    private fun buildNotification(playing: Boolean): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            10,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleIntent = Intent(this, MediaPlaybackService::class.java).apply { action = ACTION_TOGGLE }
        val togglePending = PendingIntent.getService(
            this,
            11,
            toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MediaPlaybackService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this,
            12,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val logo = try {
            BitmapFactory.decodeResource(resources, R.drawable.app_logo)
        } catch (_: Exception) {
            null
        }

        return NotificationCompat.Builder(this, LocalDownloaderApp.PLAYBACK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download_bubble)
            .setLargeIcon(logo)
            .setContentTitle(currentTitle.ifBlank { "Screen-off audio" })
            .setContentText(if (playing) "Playing with screen off · Tap to return" else "Paused")
            .setContentIntent(openPending)
            .addAction(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Pause" else "Play",
                togglePending
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
            .setOngoing(playing)
            .setSilent(true)
            .build()
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.notify(NOTIF_ID, buildNotification(isServicePlaying))
        } catch (_: Exception) {
        }
    }

    private fun stopPlayback() {
        try {
            mediaPlayer?.let {
                lastKnownPositionMs = it.currentPosition
            }
        } catch (_: Exception) {
        }
        isServicePlaying = false
        currentUriString = null
        releasePlayerOnly()
        releaseWakeLock()
        stateListener?.invoke()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releasePlayerOnly() {
        positionProvider = null
        try {
            mediaPlayer?.reset()
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "localdownloader:screen_off_playback"
                )?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(4L * 60L * 60L * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        releasePlayerOnly()
        releaseWakeLock()
        isServicePlaying = false
        super.onDestroy()
    }
}
