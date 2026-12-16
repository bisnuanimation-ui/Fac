package com.localdownloader.app

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val versionCode: Long,
    val versionLabel: String,
    val apkUrl: String
)

object AppUpdateManager {

    private const val RELEASES_LATEST_API =
        "https://api.github.com/repos/bisnuanimation-ui/Fac/releases/latest"
    private const val RELEASES_LIST_API =
        "https://api.github.com/repos/bisnuanimation-ui/Fac/releases?per_page=1"
    private const val PREFS_NAME = "app_update_prefs"
    private const val KEY_LAST_NOTIFIED_VERSION = "last_notified_version_code"
    private const val UPDATE_PROMPT_NOTIF_ID = 5001

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun checkForUpdates(
        context: Context,
        onUpdateAvailable: ((UpdateInfo) -> Unit)? = null
    ) {
        try {
            val releaseJson = fetchLatestReleaseJson() ?: return

            val tagName = releaseJson.optString("tag_name", "").trim()
            val releaseBody = releaseJson.optString("body", "")
            val remoteVersion = parseVersionCode(releaseBody, tagName) ?: return
            val installedVersion = getInstalledVersionCode(context)

            if (remoteVersion <= installedVersion) return

            val apkUrl = findApkDownloadUrl(releaseJson) ?: return
            val label = tagName.ifBlank { "v$remoteVersion" }
            val info = UpdateInfo(
                versionCode = remoteVersion,
                versionLabel = label,
                apkUrl = apkUrl
            )

            // Always notify the active UI so an in-app update dialog can be shown
            onUpdateAvailable?.invoke(info)

            // Also send the silent notification once per version
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastNotified = prefs.getLong(KEY_LAST_NOTIFIED_VERSION, 0L)
            if (remoteVersion > lastNotified) {
                showUpdateNotification(context, remoteVersion, label, apkUrl)
                prefs.edit().putLong(KEY_LAST_NOTIFIED_VERSION, remoteVersion).apply()
            }
        } catch (e: Exception) {
            Log.w("AppUpdateManager", "Update check failed: ${e.message}")
        }
    }

    private fun fetchLatestReleaseJson(): JSONObject? {
        fetchJsonString(RELEASES_LATEST_API)?.let { body ->
            return JSONObject(body)
        }
        // Fallback if latest release flag is missing
        fetchJsonString(RELEASES_LIST_API)?.let { body ->
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (!obj.optBoolean("draft", false)) {
                    return obj
                }
            }
        }
        return null
    }

    private fun fetchJsonString(url: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "local-downloader-android")
            .build()

        httpClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return null
            return res.body?.string()
        }
    }

    fun startUpdateDownload(context: Context, info: UpdateInfo) {
        val downloadIntent = Intent(context, AppUpdateService::class.java).apply {
            action = AppUpdateService.ACTION_DOWNLOAD_UPDATE
            putExtra(AppUpdateService.EXTRA_APK_URL, info.apkUrl)
            putExtra(AppUpdateService.EXTRA_VERSION_LABEL, info.versionLabel)
        }
        try {
            androidx.core.content.ContextCompat.startForegroundService(context, downloadIntent)
        } catch (_: Exception) {
            // Fallback for background restrictions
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

        val downloadPendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                context,
                versionCode.toInt(),
                downloadIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                context,
                versionCode.toInt(),
                downloadIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val logo = try {
            BitmapFactory.decodeResource(context.resources, R.drawable.app_logo)
        } catch (_: Exception) {
            null
        }

        val notif = NotificationCompat.Builder(context, LocalDownloaderApp.UPDATES_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download_bubble)
            .setLargeIcon(logo)
            .setContentTitle("Update available ($versionLabel)")
            .setContentText("Tap Update Now to download and install the new version.")
            .setContentIntent(downloadPendingIntent)
            .addAction(R.drawable.ic_download_bubble, "Update Now", downloadPendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .build()

        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.notify(UPDATE_PROMPT_NOTIF_ID, notif)
        } catch (e: SecurityException) {
            Log.w("AppUpdateManager", "Notification permission missing: ${e.message}")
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
}
