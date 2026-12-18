package com.localdownloader.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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

        fun resumePendingJob(context: Context, job: PendingResumeJob) {
            if (DownloadHistoryManager.isJobActive(job.jobKey)) return
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_START_DOWNLOAD
                putExtra(EXTRA_URL, job.url)
                putExtra(EXTRA_FORMAT, job.formatSelector)
                putExtra(EXTRA_IS_AUDIO, job.isAudio)
                putExtra(EXTRA_EXT, job.ext)
                job.audioQuality?.let { putExtra(EXTRA_AUDIO_QUALITY, it) }
                putExtra(EXTRA_LABEL, job.formatLabel)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
            }
        }

        fun resumeAllPendingIfOnline(context: Context) {
            if (!VideoDownloadEngine.isNetworkConnected(context)) return
            val pending = DownloadHistoryManager.getPendingResumes(context)
            for (job in pending) {
                if (job.pausedOffline && !DownloadHistoryManager.isJobActive(job.jobKey)) {
                    resumePendingJob(context, job)
                }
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
                setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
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
        val audioQuality = intent.getStringExtra(EXTRA_AUDIO_QUALITY)
        val formatSelector = intent.getStringExtra(EXTRA_FORMAT)
            ?: "best[height<=720][ext=mp4]/bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/best"
        val formatLabel = intent.getStringExtra(EXTRA_LABEL)
            ?: if (isAudio) "Audio (${ext.uppercase()})" else "Video (${ext.uppercase()})"

        val jobKey = DownloadHistoryManager.computeJobKey(url, formatSelector, isAudio, ext)
        if (DownloadHistoryManager.isJobActive(jobKey)) {
            return START_REDELIVER_INTENT
        }

        val spec = VideoDownloadEngine.DownloadRequestSpec(
            url = url,
            formatSelector = formatSelector,
            isAudio = isAudio,
            ext = ext,
            audioQuality = audioQuality,
            jobKey = jobKey
        )

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.cancel(QUICK_ACTION_NOTIF_ID)

        val logo = loadLogoBitmap(this)

        val initialNotif = NotificationCompat.Builder(this, LocalDownloaderApp.DOWNLOAD_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download_bubble)
            .setLargeIcon(logo)
            .setContentTitle("local downloader")
            .setContentText("Starting fast download...")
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

        val displayTitle = url.substringAfter("://").take(45)
        val prevPct = DownloadHistoryManager.getPendingResumes(applicationContext)
            .firstOrNull { it.jobKey == jobKey }?.percent ?: 0

        acquireLocks()
        activeDownloads.incrementAndGet()
        DownloadHistoryManager.upsertActive(
            id = jobKey,
            title = displayTitle,
            formatLabel = formatLabel,
            isAudio = isAudio,
            percent = prevPct,
            statusMessage = if (prevPct > 0) "Resuming from $prevPct%..." else "Starting fast download..."
        )

        serviceScope.launch {
            var lastNotifyAtMs = 0L
            var highestPct = prevPct
            try {
                var saved: VideoDownloadEngine.SavedMediaResult? = null
                var offlineRetriesLeft = 1

                while (saved == null) {
                    try {
                        saved = VideoDownloadEngine.executeDownloadWithUri(
                            context = applicationContext,
                            spec = spec
                        ) { pct, message ->
                            if (pct > highestPct) highestPct = pct
                            val effectivePct = maxOf(pct, highestPct).coerceIn(0, 99)
                            val now = System.currentTimeMillis()
                            if (pct != 0 && pct != 100 && (now - lastNotifyAtMs) < 350L) {
                                return@executeDownloadWithUri
                            }
                            lastNotifyAtMs = now

                            DownloadHistoryManager.upsertActive(
                                id = jobKey,
                                title = displayTitle,
                                formatLabel = formatLabel,
                                isAudio = isAudio,
                                percent = effectivePct,
                                statusMessage = message
                            )
                            DownloadHistoryManager.savePendingResume(
                                applicationContext,
                                PendingResumeJob(
                                    jobKey = jobKey,
                                    url = url,
                                    formatSelector = formatSelector,
                                    isAudio = isAudio,
                                    ext = ext,
                                    audioQuality = audioQuality,
                                    formatLabel = formatLabel,
                                    title = displayTitle,
                                    percent = effectivePct,
                                    statusMessage = message,
                                    pausedOffline = false,
                                    updatedAtMs = now
                                )
                            )
                            val progressNotif = NotificationCompat.Builder(
                                this@DownloadService,
                                LocalDownloaderApp.DOWNLOAD_CHANNEL_ID
                            )
                                .setSmallIcon(R.drawable.ic_download_bubble)
                                .setLargeIcon(logo)
                                .setContentTitle("Downloading ($effectivePct%)")
                                .setContentText(message)
                                .setProgress(100, effectivePct, effectivePct == 0)
                                .setOngoing(true)
                                .setSilent(true)
                                .build()
                            manager?.notify(PROGRESS_NOTIF_ID, progressNotif)
                        }
                    } catch (e: Exception) {
                        val isOffline = VideoDownloadEngine.isOfflineOrNetworkMessage(applicationContext, e.message)
                        if (isOffline && offlineRetriesLeft > 0) {
                            offlineRetriesLeft--
                            DownloadHistoryManager.upsertActive(
                                id = jobKey,
                                title = displayTitle,
                                formatLabel = formatLabel,
                                isAudio = isAudio,
                                percent = highestPct,
                                statusMessage = "Paused at $highestPct% · Waiting for internet..."
                            )
                            val waitNotif = NotificationCompat.Builder(
                                this@DownloadService,
                                LocalDownloaderApp.DOWNLOAD_CHANNEL_ID
                            )
                                .setSmallIcon(R.drawable.ic_download_bubble)
                                .setLargeIcon(logo)
                                .setContentTitle("Paused at $highestPct% (Offline)")
                                .setContentText("Waiting for internet to continue automatically...")
                                .setProgress(100, highestPct, true)
                                .setOngoing(true)
                                .setSilent(true)
                                .build()
                            manager?.notify(PROGRESS_NOTIF_ID, waitNotif)

                            val onlineAgain = awaitInternetReconnect(timeoutMs = 180_000L)
                            if (onlineAgain) {
                                DownloadHistoryManager.upsertActive(
                                    id = jobKey,
                                    title = displayTitle,
                                    formatLabel = formatLabel,
                                    isAudio = isAudio,
                                    percent = highestPct,
                                    statusMessage = "Internet restored! Resuming from $highestPct%..."
                                )
                                continue
                            }
                        }
                        throw e
                    }
                }

                DownloadHistoryManager.removePendingResume(applicationContext, jobKey)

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
                val isOffline = VideoDownloadEngine.isOfflineOrNetworkMessage(applicationContext, errText)

                if (isOffline) {
                    DownloadHistoryManager.savePendingResume(
                        applicationContext,
                        PendingResumeJob(
                            jobKey = jobKey,
                            url = url,
                            formatSelector = formatSelector,
                            isAudio = isAudio,
                            ext = ext,
                            audioQuality = audioQuality,
                            formatLabel = formatLabel,
                            title = displayTitle,
                            percent = highestPct,
                            statusMessage = "Paused at $highestPct% · Reconnect to resume",
                            pausedOffline = true,
                            updatedAtMs = System.currentTimeMillis()
                        )
                    )
                } else {
                    DownloadHistoryManager.removePendingResume(applicationContext, jobKey)
                }

                val isYtBotBlock = errText.contains("verification", ignoreCase = true) ||
                    errText.contains("not a bot", ignoreCase = true) ||
                    errText.contains("warp", ignoreCase = true)

                val errTitle = if (isOffline) {
                    "Download paused at $highestPct% (Offline)"
                } else {
                    "Download failed"
                }
                val errBody = if (isOffline) {
                    "Progress saved ($highestPct%). Reconnect internet and tap Resume in app."
                } else {
                    errText
                }

                val errBuilder = NotificationCompat.Builder(
                    this@DownloadService,
                    LocalDownloaderApp.DOWNLOAD_CHANNEL_ID
                )
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setLargeIcon(logo)
                    .setContentTitle(errTitle)
                    .setContentText(errBody)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(errBody))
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
                        warpIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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
                DownloadHistoryManager.removeActive(jobKey)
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

    private suspend fun awaitInternetReconnect(timeoutMs: Long): Boolean {
        if (VideoDownloadEngine.isNetworkConnected(applicationContext)) return true
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val deferred = CompletableDeferred<Boolean>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!deferred.isCompleted) {
                    deferred.complete(true)
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !deferred.isCompleted) {
                    deferred.complete(true)
                }
            }
        }
        return try {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, callback)
            if (VideoDownloadEngine.isNetworkConnected(applicationContext) && !deferred.isCompleted) {
                deferred.complete(true)
            }
            withTimeoutOrNull(timeoutMs) { deferred.await() } == true
        } catch (_: Exception) {
            false
        } finally {
            try { cm.unregisterNetworkCallback(callback) } catch (_: Exception) {}
        }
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
                wakeLock?.acquire(30L * 60L * 1000L)
            }
        } catch (_: Exception) {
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

    override fun onTimeout(startId: Int, fgsType: Int) {
        releaseLocks()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf(startId)
    }

    override fun onDestroy() {
        releaseLocks()
        super.onDestroy()
        serviceScope.cancel()
    }
}
