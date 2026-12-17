package com.localdownloader.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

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
                putExtra(
                    EXTRA_FORMAT,
                    "best[height<=720][ext=mp4]/bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=720]+bestaudio/best"
                )
                putExtra(EXTRA_IS_AUDIO, false)
                putExtra(EXTRA_EXT, "mp4")
                putExtra(EXTRA_LABEL, "Video · HD (720p)")
            }

            // Use getForegroundService on Android 8+ so tapping Download works even when the app is closed
            val downloadPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(
                    context,
                    url.hashCode(),
                    downloadIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            } else {
                PendingIntent.getService(
                    context,
                    url.hashCode(),
                    downloadIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }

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
    private val activeDownloads = AtomicInteger(0)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START_DOWNLOAD) {
            if (activeDownloads.get() <= 0) {
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }

        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        if (url.isBlank()) {
            if (activeDownloads.get() <= 0) {
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }

        val isAudio = intent.getBooleanExtra(EXTRA_IS_AUDIO, false)
        val ext = intent.getStringExtra(EXTRA_EXT) ?: "mp4"
        val formatLabel = intent.getStringExtra(EXTRA_LABEL)
            ?: if (isAudio) "Audio (${ext.uppercase()})" else "Video (${ext.uppercase()})"

        val spec = VideoDownloadEngine.DownloadRequestSpec(
            url = url,
            formatSelector = intent.getStringExtra(EXTRA_FORMAT)
                ?: "best[height<=720][ext=mp4]/bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/best",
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
            .setContentText("Starting download in background...")
            .setProgress(100, 0, true)
            .setOngoing(true)
            .setSilent(true)
            .build()

        // Explicit dataSync foreground type for Android 14+ background reliability
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                PROGRESS_NOTIF_ID,
                initialNotif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(PROGRESS_NOTIF_ID, initialNotif)
        }

        val downloadId = "${System.currentTimeMillis()}_${url.hashCode()}"
        val displayTitle = url.substringAfter("://").take(45)

        acquireLocks()
        activeDownloads.incrementAndGet()
        DownloadHistoryManager.upsertActive(
            id = downloadId,
            title = displayTitle,
            formatLabel = formatLabel,
            isAudio = isAudio,
            percent = 0,
            statusMessage = "Starting download..."
        )

        serviceScope.launch {
            var lastNotifyAtMs = 0L
            try {
                val saved = VideoDownloadEngine.executeDownloadWithUri(
                    context = applicationContext,
                    spec = spec
                ) { pct, message ->
                    val now = System.currentTimeMillis()
                    if (pct != 0 && pct != 100 && (now - lastNotifyAtMs) < 350L) {
                        return@executeDownloadWithUri
                    }
                    lastNotifyAtMs = now

                    DownloadHistoryManager.upsertActive(
                        id = downloadId,
                        title = displayTitle,
                        formatLabel = formatLabel,
                        isAudio = isAudio,
                        percent = pct,
                        statusMessage = message
                    )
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

                // Persist to local device history with playable contentUri
                DownloadHistoryManager.addEntry(
                    context = applicationContext,
                    fileName = saved.displayName,
                    url = url,
                    formatLabel = formatLabel,
                    isAudio = isAudio,
                    contentUri = saved.contentUri
                )

                val doneNotif = NotificationCompat.Builder(
                    this@DownloadService,
                    LocalDownloaderApp.DOWNLOAD_CHANNEL_ID
                )
                    .setSmallIcon(R.drawable.ic_download_bubble)
                    .setLargeIcon(logo)
                    .setContentTitle("Saved to device")
                    .setContentText(saved.displayName)
                    .setAutoCancel(true)
                    .setSilent(true)
                    .build()
                manager?.notify(saved.displayName.hashCode(), doneNotif)
            } catch (e: Exception) {
                val errText = e.localizedMessage?.take(140) ?: "Try another link."
                val isYtBotBlock = errText.contains("verification", ignoreCase = true) ||
                    errText.contains("not a bot", ignoreCase = true) ||
                    errText.contains("warp", ignoreCase = true)

                val errBuilder = NotificationCompat.Builder(
                    this@DownloadService,
                    LocalDownloaderApp.DOWNLOAD_CHANNEL_ID
                )
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setLargeIcon(logo)
                    .setContentTitle("Download failed")
                    .setContentText(errText)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(errText))
                    .setAutoCancel(true)
                    .setSilent(true)

                if (isYtBotBlock) {
                    val signInIntent = Intent(this@DownloadService, YouTubeLoginActivity::class.java).apply {
                        setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    val signInPending = PendingIntent.getActivity(
                        this@DownloadService,
                        7701,
                        signInIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    errBuilder.setContentIntent(signInPending)
                    errBuilder.addAction(
                        R.drawable.ic_download_bubble,
                        "Sign in YouTube",
                        signInPending
                    )
                    val warpIntent = packageManager.getLaunchIntentForPackage("com.cloudflare.onedotoneonedotone")
                    if (warpIntent != null) {
                        warpIntent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        val warpPending = PendingIntent.getActivity(
                            this@DownloadService,
                            7702,
                            warpIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                        errBuilder.addAction(
                            R.drawable.ic_download_bubble,
                            "Open 1.1.1.1",
                            warpPending
                        )
                    }
                }

                manager?.notify((System.currentTimeMillis() and 0xFFFF).toInt(), errBuilder.build())
            } finally {
                DownloadHistoryManager.removeActive(downloadId)
                val remaining = activeDownloads.decrementAndGet()
                if (remaining <= 0) {
                    activeDownloads.set(0)
                    releaseLocks()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }

        // Redeliver intent if the OS kills the service mid-download
        return START_REDELIVER_INTENT
    }

    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "localdownloader:download_wake_lock"
                )?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) {
                // Max 30 minutes per active download session as a safety cap
                wakeLock?.acquire(30L * 60L * 1000L)
            }
        } catch (_: Exception) {
            // Ignore lock errors on restricted devices
        }

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "localdownloader:download_wifi_lock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld != true) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {
            // Ignore lock errors
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        releaseLocks()
        super.onDestroy()
        serviceScope.cancel()
    }
}
