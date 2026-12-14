package com.localdownloader.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.app.NotificationCompat
import com.localdownloader.app.R
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object AppUpdateManager {

    private const val RELEASES_LATEST_API =
        "https://api.github.com/repos/bisnuanimation-ui/Fac/releases/latest"
    private const val PREFS_NAME = "app_update_prefs"
    private const val KEY_LAST_NOTIFIED_VERSION = "last_notified_version_code"
    private const val UPDATE_PROMPT_NOTIF_ID = 5001

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun checkForUpdates(context: Context) {
        try {
            val req = Request.Builder()
                .url(RELEASES_LATEST_API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "local-downloader-android")
                .build()

            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return
                val body = res.body?.string() ?: return
                val json = JSONObject(body)

                val tagName = json.optString("tag_name", "").trim()
                val releaseBody = json.optString("body", "")
                val remoteVersion = parseVersionCode(releaseBody, tagName) ?: return
                val installedVersion = getInstalledVersionCode(context)

                if (remoteVersion <= installedVersion) return

                val apkUrl = findApkDownloadUrl(json) ?: return

                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val lastNotified = prefs.getLong(KEY_LAST_NOTIFIED_VERSION, 0L)
                if (remoteVersion <= lastNotified) return

                val label = tagName.ifBlank { "v$remoteVersion" }
                showUpdateNotification(context, remoteVersion, label, apkUrl)
                prefs.edit().putLong(KEY_LAST_NOTIFIED_VERSION, remoteVersion).apply()
            }
        } catch (_: Exception) {
            // Offline or no public release yet — fail silently
        }
    }

    private fun parseVersionCode(body: String, tagName: String): Long? {
        Regex("""VERSION_CODE\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)
            .find(body)?.groupValues?.get(1)?.toLongOrNull()?.let { return it }
        Regex("""build-(\d+)""", RegexOption.IGNORE_CASE)
            .find(tagName)?.groupValues?.get(1)?.toLongOrNull()?.let { return it }
        return Regex("""(\d+)""").findAll(tagName).lastOrNull()?.value?.toLongOrNull()
    }

    private fun findApkDownloadUrl(releaseJson: JSONObject): String? {
        val assets = releaseJson.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name", "").lowercase()
            val url = asset.optString("browser_download_url", "")
            if (name.endsWith(".apk") && url.startsWith("https://")) {
                return url
            }
        }
        return null
    }

    private fun showUpdateNotification(
        context: Context,
        versionCode: Long,
        versionLabel: String,
        apkUrl: String
    ) {
        val downloadIntent = Intent(context, AppUpdateService::class.java).apply {
            action = AppUpdateService.ACTION_DOWNLOAD_UPDATE
            putExtra(AppUpdateService.EXTRA_APK_URL, apkUrl)
            putExtra(AppUpdateService.EXTRA_VERSION_LABEL, versionLabel)
        }

        val downloadPendingIntent = PendingIntent.getService(
            context,
            versionCode.toInt(),
            downloadIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val logo = try {
            BitmapFactory.decodeResource(context.resources, R.drawable.app_logo)
        } catch (_: Exception) {
            null
        }

        val notif = NotificationCompat.Builder(context, LocalDownloaderApp.DOWNLOAD_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download_bubble)
            .setLargeIcon(logo)
            .setContentTitle("Update available ($versionLabel)")
            .setContentText("Tap Update Now to download and install the new version.")
            .setContentIntent(downloadPendingIntent)
            .addAction(R.drawable.ic_download_bubble, "Update Now", downloadPendingIntent)
            .setAutoCancel(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.notify(UPDATE_PROMPT_NOTIF_ID, notif)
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
}
