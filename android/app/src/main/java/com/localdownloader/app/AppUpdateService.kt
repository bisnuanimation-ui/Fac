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
        const val EXTRA_VERSION_CODE = "extra_version_code"

        private const val PROGRESS_NOTIF_ID = 5002
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_DOWNLOAD_UPDATE) {
            AppUpdateManager.setDownloadInProgress(applicationContext, false)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val apkUrl = intent.getStringExtra(EXTRA_APK_URL).orEmpty()
        val versionLabel = intent.getStringExtra(EXTRA_VERSION_LABEL).orEmpty().ifBlank { "latest" }
        val versionCode = intent.getLongExtra(EXTRA_VERSION_CODE, 0L)
        if (!apkUrl.startsWith("https://")) {
            AppUpdateManager.setDownloadInProgress(applicationContext, false)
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

        AppUpdateManager.setDownloadInProgress(applicationContext, true)
        AppUpdateManager.sendUpdateStateBroadcast(
            context = applicationContext,
            state = "downloading",
            progress = 0,
            versionCode = versionCode,
            versionLabel = versionLabel
        )

        serviceScope.launch {
            val updatesDir = AppUpdateManager.getUpdatesDir(applicationContext)
            val partFile = File(updatesDir, "local-downloader-update.apk.part")
            val apkFile = File(updatesDir, "local-downloader-update.apk")
            try {
                if (partFile.exists()) partFile.delete()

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
                        FileOutputStream(partFile).use { output ->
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
                                        safeNotify(manager, PROGRESS_NOTIF_ID, progressNotif)
                                        AppUpdateManager.sendUpdateStateBroadcast(
                                            context = applicationContext,
                                            state = "downloading",
                                            progress = pct,
                                            versionCode = versionCode,
                                            versionLabel = versionLabel
                                        )
                                    }
                                }
                            }
                            output.flush()
                            try { output.fd.sync() } catch (_: Exception) {}
                        }
                    }
                }

                if (apkFile.exists()) apkFile.delete()
                if (!partFile.renameTo(apkFile)) {
                    partFile.copyTo(apkFile, overwrite = true)
                    partFile.delete()
                }

                val validatedInfo = AppUpdateManager.validateUpdateApk(applicationContext, apkFile)
                    ?: run {
                        try { apkFile.delete() } catch (_: Exception) {}
                        throw IllegalStateException("Update package is invalid or incomplete.")
                    }

                val resolvedVerCode = if (versionCode > 0L) {
                    versionCode
                } else {
                    AppUpdateManager.getArchiveVersionCode(validatedInfo)
                }

                AppUpdateManager.markApkReady(
                    context = applicationContext,
                    versionCode = resolvedVerCode,
                    versionLabel = versionLabel,
                    apkPath = apkFile.absolutePath
                )

                // Always route through MainActivity so Android 10+ BAL rules and Unknown Apps permission prompt work smoothly
                val openInstallerUiIntent = Intent(applicationContext, MainActivity::class.java).apply {
                    action = "com.localdownloader.app.ACTION_INSTALL_UPDATE_$resolvedVerCode"
                    setFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
                    putExtra(AppUpdateManager.EXTRA_OPEN_INSTALL_FROM_NOTIF, true)
                    putExtra(AppUpdateManager.EXTRA_APK_PATH, apkFile.absolutePath)
                    putExtra(AppUpdateManager.EXTRA_VERSION_CODE, resolvedVerCode)
                    putExtra(AppUpdateManager.EXTRA_VERSION_LABEL, versionLabel)
                }

                val installPendingIntent = PendingIntent.getActivity(
                    applicationContext,
                    AppUpdateManager.INSTALL_READY_NOTIF_ID,
                    openInstallerUiIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                val readyText = "Update $versionLabel is ready. Tap Install to update local downloader now."
                val readyNotif = NotificationCompat.Builder(
                    this@AppUpdateService,
                    LocalDownloaderApp.UPDATES_CHANNEL_ID
                )
                    .setSmallIcon(R.drawable.ic_download_bubble)
                    .setLargeIcon(logo)
                    .setContentTitle("Update ready ($versionLabel)")
                    .setContentText(readyText)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(readyText))
                    .setContentIntent(installPendingIntent)
                    .addAction(R.drawable.ic_download_bubble, "Install", installPendingIntent)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .build()
                safeNotify(manager, AppUpdateManager.INSTALL_READY_NOTIF_ID, readyNotif)

                AppUpdateManager.sendUpdateStateBroadcast(
                    context = applicationContext,
                    state = "ready",
                    progress = 100,
                    versionCode = resolvedVerCode,
                    versionLabel = versionLabel,
                    apkPath = apkFile.absolutePath
                )
            } catch (e: Exception) {
                try { if (partFile.exists()) partFile.delete() } catch (_: Exception) {}
                AppUpdateManager.setDownloadInProgress(applicationContext, false)

                val errMsg = e.localizedMessage?.take(120) ?: "Please try again later."
                val errNotif = NotificationCompat.Builder(
                    this@AppUpdateService,
                    LocalDownloaderApp.UPDATES_CHANNEL_ID
                )
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setLargeIcon(logo)
                    .setContentTitle("Update download failed")
                    .setContentText(errMsg)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .build()
                safeNotify(manager, (System.currentTimeMillis() and 0xFFFF).toInt(), errNotif)

                AppUpdateManager.sendUpdateStateBroadcast(
                    context = applicationContext,
                    state = "error",
                    progress = 0,
                    versionCode = versionCode,
                    versionLabel = versionLabel,
                    errorMessage = errMsg
                )
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }

        return START_NOT_STICKY
    }

    private fun safeNotify(
        manager: NotificationManager?,
        id: Int,
        notification: android.app.Notification
    ) {
        if (manager == null || !AppUpdateManager.canPostNotifications(applicationContext)) return
        try {
            manager.notify(id, notification)
        } catch (_: SecurityException) {
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        AppUpdateManager.setDownloadInProgress(applicationContext, false)
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf(startId)
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }
}
