package com.localdownloader.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.localdownloader.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

class AppUpdateService : Service() {

    companion object {
        const val ACTION_DOWNLOAD_UPDATE = "com.localdownloader.app.ACTION_DOWNLOAD_UPDATE"
        const val EXTRA_APK_URL = "extra_apk_url"
        const val EXTRA_VERSION_LABEL = "extra_version_label"

        private const val PROGRESS_NOTIF_ID = 5002
        private const val INSTALL_READY_NOTIF_ID = 5003
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_DOWNLOAD_UPDATE) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val apkUrl = intent.getStringExtra(EXTRA_APK_URL).orEmpty()
        val versionLabel = intent.getStringExtra(EXTRA_VERSION_LABEL).orEmpty().ifBlank { "latest" }
        if (!apkUrl.startsWith("https://")) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val logo = try {
            BitmapFactory.decodeResource(resources, R.drawable.app_logo)
        } catch (_: Exception) {
            null
        }

        val startNotif = NotificationCompat.Builder(this, LocalDownloaderApp.DOWNLOAD_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download_bubble)
            .setLargeIcon(logo)
            .setContentTitle("Downloading update ($versionLabel)")
            .setContentText("Preparing package...")
            .setProgress(100, 0, true)
            .setOngoing(true)
            .setSilent(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                PROGRESS_NOTIF_ID,
                startNotif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(PROGRESS_NOTIF_ID, startNotif)
        }

        serviceScope.launch {
            try {
                val updatesDir = File(cacheDir, "updates").apply { mkdirs() }
                val apkFile = File(updatesDir, "local-downloader-update.apk")

                val req = Request.Builder()
                    .url(apkUrl)
                    .header("User-Agent", "local-downloader-android")
                    .build()

                httpClient.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) {
                        throw IllegalStateException("Download failed (HTTP ${res.code})")
                    }
                    val body = res.body ?: throw IllegalStateException("Empty update file.")
                    val total = body.contentLength()

                    body.byteStream().use { input ->
                        FileOutputStream(apkFile).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var read: Int
                            var downloaded = 0L
                            var lastPct = -1

                            while (input.read(buffer).also { read = it } != -1) {
                                output.write(buffer, 0, read)
                                downloaded += read
                                if (total > 0) {
                                    val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 99)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        val progressNotif = NotificationCompat.Builder(
                                            this@AppUpdateService,
                                            LocalDownloaderApp.DOWNLOAD_CHANNEL_ID
                                        )
                                            .setSmallIcon(R.drawable.ic_download_bubble)
                                            .setLargeIcon(logo)
                                            .setContentTitle("Downloading update ($pct%)")
                                            .setContentText(versionLabel)
                                            .setProgress(100, pct, false)
                                            .setOngoing(true)
                                            .setSilent(true)
                                            .build()
                                        manager?.notify(PROGRESS_NOTIF_ID, progressNotif)
                                    }
                                }
                            }
                        }
                    }
                }

                if (!apkFile.exists() || apkFile.length() < 512 * 1024L) {
                    throw IllegalStateException("Update package is incomplete.")
                }

                val apkUri = FileProvider.getUriForFile(
                    applicationContext,
                    "$packageName.fileprovider",
                    apkFile
                )

                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }

                // Always post a tap-to-install notification (handles Android 10+ background restrictions)
                val installPendingIntent = PendingIntent.getActivity(
                    applicationContext,
                    INSTALL_READY_NOTIF_ID,
                    installIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                val readyNotif = NotificationCompat.Builder(
                    this@AppUpdateService,
                    LocalDownloaderApp.DOWNLOAD_CHANNEL_ID
                )
                    .setSmallIcon(R.drawable.ic_download_bubble)
                    .setLargeIcon(logo)
                    .setContentTitle("Update ready ($versionLabel)")
                    .setContentText("Tap here to install the new version.")
                    .setContentIntent(installPendingIntent)
                    .addAction(R.drawable.ic_download_bubble, "Install", installPendingIntent)
                    .setAutoCancel(true)
                    .setSilent(true)
                    .build()
                manager?.notify(INSTALL_READY_NOTIF_ID, readyNotif)

                // Best-effort launch installer immediately
                try {
                    startActivity(installIntent)
                } catch (_: Exception) {
                    // User can tap the ready notification above
                }
            } catch (e: Exception) {
                val errNotif = NotificationCompat.Builder(
                    this@AppUpdateService,
                    LocalDownloaderApp.DOWNLOAD_CHANNEL_ID
                )
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setLargeIcon(logo)
                    .setContentTitle("Update failed")
                    .setContentText(e.localizedMessage?.take(120) ?: "Please try again later.")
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
