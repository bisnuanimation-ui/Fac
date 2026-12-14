package com.localdownloader.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.localdownloader.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class DownloadService : Service() {

    companion object {
        const val ACTION_START_DOWNLOAD = "com.localdownloader.app.ACTION_START_DOWNLOAD"
        const val EXTRA_URL = "extra_url"
        const val EXTRA_FORMAT = "extra_format"
        const val EXTRA_IS_AUDIO = "extra_is_audio"
        const val EXTRA_EXT = "extra_ext"
        const val EXTRA_AUDIO_QUALITY = "extra_audio_quality"
        const val EXTRA_LABEL = "extra_label"

        private const val PROGRESS_NOTIF_ID = 2001
        private const val QUICK_ACTION_NOTIF_ID = 2002

        private fun loadLogoBitmap(context: Context): Bitmap? {
            return try {
                BitmapFactory.decodeResource(context.resources, R.drawable.app_logo)
            } catch (_: Exception) {
                null
            }
        }

        fun showQuickDownloadNotification(context: Context, url: String) {
            val downloadIntent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START_DOWNLOAD
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_FORMAT, "bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=720]+bestaudio/best")
                putExtra(EXTRA_IS_AUDIO, false)
                putExtra(EXTRA_EXT, "mp4")
                putExtra(EXTRA_LABEL, "Video · HD (720p)")
            }

            val downloadPendingIntent = PendingIntent.getService(
                context,
                url.hashCode(),
                downloadIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            // Open transparent ShareOverlayActivity directly instead of full MainActivity
            val openIntent = Intent(context, ShareOverlayActivity::class.java).apply {
                action = Intent.ACTION_SEND
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, url)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPendingIntent = PendingIntent.getActivity(
                context,
                url.hashCode() + 1,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val logo = loadLogoBitmap(context)
            val notif = NotificationCompat.Builder(context, LocalDownloaderApp.DOWNLOAD_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_download_bubble)
                .setLargeIcon(logo)
                .setContentTitle("Video link ready")
                .setContentText(url)
                .setContentIntent(openPendingIntent)
                .addAction(R.drawable.ic_download_bubble, "Download", downloadPendingIntent)
                .setAutoCancel(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()

            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.notify(QUICK_ACTION_NOTIF_ID, notif)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START_DOWNLOAD) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        if (url.isBlank()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val isAudio = intent.getBooleanExtra(EXTRA_IS_AUDIO, false)
        val ext = intent.getStringExtra(EXTRA_EXT) ?: "mp4"
        val formatLabel = intent.getStringExtra(EXTRA_LABEL)
            ?: if (isAudio) "Audio (${ext.uppercase()})" else "Video (${ext.uppercase()})"

        val spec = VideoDownloadEngine.DownloadRequestSpec(
            url = url,
            formatSelector = intent.getStringExtra(EXTRA_FORMAT)
                ?: "bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/best",
            isAudio = isAudio,
            ext = ext,
            audioQuality = intent.getStringExtra(EXTRA_AUDIO_QUALITY)
        )

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.cancel(QUICK_ACTION_NOTIF_ID)

        val logo = loadLogoBitmap(this)

        val initialNotif = NotificationCompat.Builder(this, LocalDownloaderApp.DOWNLOAD_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download_bubble)
            .setLargeIcon(logo)
            .setContentTitle("local downloader")
            .setContentText("Starting download...")
            .setProgress(100, 0, true)
            .setOngoing(true)
            .setSilent(true)
            .build()

        startForeground(PROGRESS_NOTIF_ID, initialNotif)

        serviceScope.launch {
            try {
                val savedName = VideoDownloadEngine.executeDownload(
                    context = applicationContext,
                    spec = spec
                ) { pct, message ->
                    val progressNotif = NotificationCompat.Builder(
                        this@DownloadService,
                        LocalDownloaderApp.DOWNLOAD_CHANNEL_ID
                    )
                        .setSmallIcon(R.drawable.ic_download_bubble)
                        .setLargeIcon(logo)
                        .setContentTitle("Downloading ($pct%)")
                        .setContentText(message)
                        .setProgress(100, pct, pct == 0)
                        .setOngoing(true)
                        .setSilent(true)
                        .build()
                    manager?.notify(PROGRESS_NOTIF_ID, progressNotif)
                }

                // Persist to local device history
                DownloadHistoryManager.addEntry(
                    context = applicationContext,
                    fileName = savedName,
                    url = url,
                    formatLabel = formatLabel,
                    isAudio = isAudio
                )

                val doneNotif = NotificationCompat.Builder(
                    this@DownloadService,
                    LocalDownloaderApp.DOWNLOAD_CHANNEL_ID
                )
                    .setSmallIcon(R.drawable.ic_download_bubble)
                    .setLargeIcon(logo)
                    .setContentTitle("Saved to device")
                    .setContentText(savedName)
                    .setAutoCancel(true)
                    .setSilent(true)
                    .build()
                manager?.notify(savedName.hashCode(), doneNotif)
            } catch (e: Exception) {
                val errNotif = NotificationCompat.Builder(
                    this@DownloadService,
                    LocalDownloaderApp.DOWNLOAD_CHANNEL_ID
                )
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setLargeIcon(logo)
                    .setContentTitle("Download failed")
                    .setContentText(e.localizedMessage?.take(120) ?: "Try another link.")
                    .setAutoCancel(true)
                    .setSilent(true)
                    .build()
                manager?.notify((System.currentTimeMillis() and 0xFFFF).toInt(), errNotif)
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }
}
