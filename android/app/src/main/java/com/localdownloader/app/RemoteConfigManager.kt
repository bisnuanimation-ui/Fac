package com.localdownloader.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.google.firebase.remoteconfig.remoteConfigSettings
import com.localdownloader.app.R

data class RemoteSettings(
    val defaultVideoQuality: Int = 720,
    val enableAudioTab: Boolean = true,
    val showCommunitySection: Boolean = true,
    val autoFetchOnShare: Boolean = true,
    val maintenanceMode: Boolean = false,
    val appNoticeMessage: String = "",
    val facebookUrl: String = "https://www.facebook.com/share/1975P8FMhF/",
    val telegramUrl: String = "https://t.me/vBnCZb49IpVlYTJl",
    val latestVersionCode: Long = 1L,
    val updateUrl: String = "https://t.me/vBnCZb49IpVlYTJl",
    val notificationId: String = "",
    val notificationTitle: String = "",
    val notificationMessage: String = "",
    val notificationActionUrl: String = ""
)

object RemoteConfigManager {

    private const val PREFS_NAME = "remote_notify_prefs"
    private const val KEY_LAST_NOTIF_ID = "last_shown_notification_id"
    private const val KEY_LAST_UPDATE_VERSION = "last_shown_update_version"

    private const val REMOTE_NOTIF_ID = 4001
    private const val UPDATE_NOTIF_ID = 4002

    @Volatile
    private var cached: RemoteSettings = RemoteSettings()

    private var remoteConfig: FirebaseRemoteConfig? = null

    fun current(): RemoteSettings = cached

    fun fetchAndActivate(context: Context, onComplete: ((RemoteSettings) -> Unit)? = null) {
        try {
            val app = FirebaseApp.getApps(context).firstOrNull()
                ?: FirebaseApp.initializeApp(context)

            if (app == null) {
                onComplete?.invoke(cached)
                return
            }

            val rc = remoteConfig ?: FirebaseRemoteConfig.getInstance(app).also { instance ->
                val settings = remoteConfigSettings {
                    // Check every 5 minutes so remote edits reach installed apps quickly
                    minimumFetchIntervalInSeconds = 300L
                }
                instance.setConfigSettingsAsync(settings)
                instance.setDefaultsAsync(R.xml.remote_config_defaults)
                remoteConfig = instance
            }

            rc.fetchAndActivate().addOnCompleteListener {
                val updated = readSettings(rc)
                cached = updated
                dispatchRemoteNotificationsIfNeeded(context.applicationContext, updated)
                onComplete?.invoke(updated)
            }
        } catch (_: Exception) {
            onComplete?.invoke(cached)
        }
    }

    private fun dispatchRemoteNotificationsIfNeeded(context: Context, settings: RemoteSettings) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // 1. Custom remote announcement / link notification (fires once per unique notification_id)
        if (settings.notificationId.isNotBlank() && settings.notificationMessage.isNotBlank()) {
            val lastId = prefs.getString(KEY_LAST_NOTIF_ID, "") ?: ""
            if (settings.notificationId != lastId) {
                val posted = showNotification(
                    context = context,
                    notifId = REMOTE_NOTIF_ID,
                    title = settings.notificationTitle.ifBlank { "local downloader" },
                    message = settings.notificationMessage,
                    actionUrl = settings.notificationActionUrl
                )
                if (posted) {
                    prefs.edit().putString(KEY_LAST_NOTIF_ID, settings.notificationId).apply()
                }
            }
        }

        // 2. New version available notification (prefer real GitHub APK updater over default Telegram fallback)
        val installedVersion = getInstalledVersionCode(context)
        if (settings.latestVersionCode > installedVersion) {
            val hasCustomDirectUrl = settings.updateUrl.isNotBlank() &&
                !settings.updateUrl.contains("t.me/", ignoreCase = true)
            if (hasCustomDirectUrl) {
                val lastPromptedVersion = prefs.getLong(KEY_LAST_UPDATE_VERSION, 0L)
                if (settings.latestVersionCode > lastPromptedVersion) {
                    val posted = showNotification(
                        context = context,
                        notifId = UPDATE_NOTIF_ID,
                        title = "Update available",
                        message = "A newer version of local downloader is ready. Tap to get it.",
                        actionUrl = settings.updateUrl
                    )
                    if (posted) {
                        prefs.edit().putLong(KEY_LAST_UPDATE_VERSION, settings.latestVersionCode).apply()
                    }
                }
            } else {
                Thread {
                    AppUpdateManager.checkForUpdates(context.applicationContext)
                }.start()
            }
        }
    }

    private fun showNotification(
        context: Context,
        notifId: Int,
        title: String,
        message: String,
        actionUrl: String
    ): Boolean {
        if (!AppUpdateManager.canPostNotifications(context)) {
            return false
        }

        val intent = if (actionUrl.startsWith("http://") || actionUrl.startsWith("https://")) {
            Intent(Intent.ACTION_VIEW, Uri.parse(actionUrl)).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
        } else {
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        }

        val pendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val logo = try {
            BitmapFactory.decodeResource(context.resources, R.drawable.app_logo)
        } catch (_: Exception) {
            null
        }

        val notif = NotificationCompat.Builder(context, LocalDownloaderApp.UPDATES_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download_bubble)
            .setLargeIcon(logo)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        return try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return false
            manager.notify(notifId, notif)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private fun getInstalledVersionCode(context: Context): Long {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        } catch (_: Exception) {
            1L
        }
    }

    private fun readSettings(rc: FirebaseRemoteConfig): RemoteSettings {
        val defaults = RemoteSettings()
        val quality = rc.getLong("default_video_quality").toInt()
        val fb = rc.getString("facebook_url").trim()
        val tg = rc.getString("telegram_url").trim()
        val updateUrl = rc.getString("update_url").trim()
        val actionUrl = rc.getString("notification_action_url").trim()

        return RemoteSettings(
            defaultVideoQuality = if (quality in listOf(0, 2160, 1440, 1080, 720, 480)) quality else defaults.defaultVideoQuality,
            enableAudioTab = rc.getBoolean("enable_audio_tab"),
            showCommunitySection = rc.getBoolean("show_community_section"),
            autoFetchOnShare = rc.getBoolean("auto_fetch_on_share"),
            maintenanceMode = rc.getBoolean("maintenance_mode"),
            appNoticeMessage = rc.getString("app_notice_message").trim(),
            facebookUrl = if (fb.startsWith("http")) fb else defaults.facebookUrl,
            telegramUrl = if (tg.startsWith("http")) tg else defaults.telegramUrl,
            latestVersionCode = rc.getLong("latest_version_code").coerceAtLeast(1L),
            updateUrl = if (updateUrl.startsWith("http")) updateUrl else defaults.updateUrl,
            notificationId = rc.getString("notification_id").trim(),
            notificationTitle = rc.getString("notification_title").trim(),
            notificationMessage = rc.getString("notification_message").trim(),
            notificationActionUrl = if (actionUrl.startsWith("http")) actionUrl else ""
        )
    }
}
