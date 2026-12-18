package com.localdownloader.app

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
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
    private const val RELEASES_LATEST_WEB =
        "https://github.com/bisnuanimation-ui/Fac/releases/latest"
    private const val RELEASE_DOWNLOAD_BASE =
        "https://github.com/bisnuanimation-ui/Fac/releases/download"
    private const val RELEASE_APK_ASSET_NAME = "local-downloader.apk"
    private const val PREFS_NAME = "app_update_prefs"
    private const val KEY_LAST_NOTIFIED_VERSION = "last_notified_version_code"
    private const val KEY_READY_APK_VERSION = "ready_apk_version_code"
    private const val KEY_READY_APK_LABEL = "ready_apk_version_label"
    private const val KEY_READY_APK_PATH = "ready_apk_path"
    private const val KEY_IS_DOWNLOADING = "is_update_downloading"
    private const val KEY_DOWNLOADING_SINCE = "is_update_downloading_since"

    const val UPDATE_PROMPT_NOTIF_ID = 5001
    const val INSTALL_READY_NOTIF_ID = 5003

    const val ACTION_UPDATE_STATE_CHANGED = "com.localdownloader.app.ACTION_UPDATE_STATE_CHANGED"
    const val EXTRA_STATE = "extra_state"
    const val EXTRA_PROGRESS = "extra_progress"
    const val EXTRA_VERSION_CODE = "extra_version_code"
    private val noRedirectHttpClient by lazy {
        httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    const val EXTRA_VERSION_LABEL = "extra_version_label"
    const val EXTRA_APK_PATH = "extra_apk_path"
    const val EXTRA_ERROR_MESSAGE = "extra_error_message"

    const val EXTRA_OPEN_INSTALL_FROM_NOTIF = "extra_open_install_from_notif"
    const val EXTRA_START_UPDATE_FROM_NOTIF = "extra_start_update_from_notif"
    const val EXTRA_START_UPDATE_URL = "extra_start_update_url"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun getUpdatesDir(context: Context): File {
        return File(context.filesDir, "updates").apply { mkdirs() }
    }

    fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return try {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        } catch (_: Exception) {
            true
        }
    }

    fun checkForUpdates(
        context: Context,
        onUpdateAvailable: ((UpdateInfo) -> Unit)? = null
    ): Boolean {
        return try {
            val installedVersion = getInstalledVersionCode(context)
            var reachedServer = false
            var updateInfo: UpdateInfo? = null

            val releaseJson = fetchLatestReleaseJson()
            if (releaseJson != null) {
                reachedServer = true
                val tagName = releaseJson.optString("tag_name", "").trim()
                val releaseBody = releaseJson.optString("body", "")
                val remoteVersion = parseVersionCode(releaseBody, tagName)
                if (remoteVersion != null) {
                    if (remoteVersion <= installedVersion) {
                        clearReadyApkIfInstalled(context, installedVersion)
                        return true
                    }
                    val apkUrl = findApkDownloadUrl(releaseJson)
                    if (apkUrl != null) {
                        updateInfo = UpdateInfo(
                            versionCode = remoteVersion,
                            versionLabel = tagName.ifBlank { "v$remoteVersion" },
                            apkUrl = apkUrl
                        )
                    }
                }
            } else {
                // Zero-API-quota fallback when shared carrier IPs hit GitHub REST rate limits (403/429)
                val (webOk, webInfo) = fetchLatestViaWebRedirect(context, installedVersion)
                reachedServer = webOk
                updateInfo = webInfo
            }

            val info = updateInfo ?: return reachedServer

            // Always notify the active UI so an in-app update banner/dialog can be shown
            onUpdateAvailable?.invoke(info)

            // Send notification once per version ONLY if actually delivered to notification shade
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastNotified = prefs.getLong(KEY_LAST_NOTIFIED_VERSION, 0L)
            if (info.versionCode > lastNotified && getReadyApkFile(context, info.versionCode) == null) {
                val posted = showUpdateNotification(context, info.versionCode, info.versionLabel, info.apkUrl)
                if (posted) {
                    prefs.edit().putLong(KEY_LAST_NOTIFIED_VERSION, info.versionCode).apply()
                }
            }
            true
        } catch (e: Exception) {
            Log.w("AppUpdateManager", "Update check failed: ${e.message}")
            false
        }
    }

    private fun fetchLatestViaWebRedirect(
        context: Context,
        installedVersion: Long
    ): Pair<Boolean, UpdateInfo?> {
        return try {
            val req = Request.Builder()
                .url(RELEASES_LATEST_WEB)
                .header("Accept", "text/html,application/xhtml+xml")
                .header("User-Agent", "local-downloader-android")
                .build()

            noRedirectHttpClient.newCall(req).execute().use { res ->
                val location = res.header("Location").orEmpty()
                if (!location.contains("/releases/tag/")) {
                    return Pair(res.isSuccessful, null)
                }
                val tagName = Uri.parse(location).lastPathSegment?.trim().orEmpty()
                if (tagName.isBlank()) return Pair(true, null)

                val remoteVersion = parseVersionCode("", tagName) ?: return Pair(true, null)
                if (remoteVersion <= installedVersion) {
                    clearReadyApkIfInstalled(context, installedVersion)
                    return Pair(true, null)
                }

                val apkUrl = "$RELEASE_DOWNLOAD_BASE/$tagName/$RELEASE_APK_ASSET_NAME"
                if (!verifyDownloadAssetAvailable(apkUrl)) {
                    return Pair(true, null)
                }
                Pair(true, UpdateInfo(remoteVersion, tagName, apkUrl))
            }
        } catch (e: Exception) {
            Log.w("AppUpdateManager", "Web redirect update check failed: ${e.message}")
            Pair(false, null)
        }
    }

    private fun verifyDownloadAssetAvailable(url: String): Boolean {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-0")
                .header("User-Agent", "local-downloader-android")
                .build()
            httpClient.newCall(req).execute().use { res ->
                res.isSuccessful || res.code == 206
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun fetchLatestReleaseJson(): JSONObject? {
        fetchJsonString(RELEASES_LATEST_API)?.let { body ->
            return JSONObject(body)
        }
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
        return try {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "local-downloader-android")
                .build()

            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                res.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun isDownloadInProgress(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val active = prefs.getBoolean(KEY_IS_DOWNLOADING, false)
        val since = prefs.getLong(KEY_DOWNLOADING_SINCE, 0L)
        if (active && System.currentTimeMillis() - since > 5 * 60 * 1000L) {
            prefs.edit().putBoolean(KEY_IS_DOWNLOADING, false).apply()
            return false
        }
        return active
    }

    fun setDownloadInProgress(context: Context, inProgress: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_IS_DOWNLOADING, inProgress)
            .putLong(KEY_DOWNLOADING_SINCE, if (inProgress) System.currentTimeMillis() else 0L)
            .apply()
    }

    fun markApkReady(context: Context, versionCode: Long, versionLabel: String, apkPath: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_IS_DOWNLOADING, false)
            .putLong(KEY_READY_APK_VERSION, versionCode)
            .putString(KEY_READY_APK_LABEL, versionLabel)
            .putString(KEY_READY_APK_PATH, apkPath)
            .apply()
    }

    fun getReadyApkLabel(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_READY_APK_LABEL, "")
            .orEmpty()
    }

    fun getReadyApkVersionCode(context: Context): Long {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_READY_APK_VERSION, 0L)
    }

    fun clearReadyApk(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_READY_APK_VERSION)
            .remove(KEY_READY_APK_LABEL)
            .remove(KEY_READY_APK_PATH)
            .putBoolean(KEY_IS_DOWNLOADING, false)
            .apply()
    }

    private fun clearReadyApkIfInstalled(context: Context, installedVersion: Long) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val readyVer = prefs.getLong(KEY_READY_APK_VERSION, 0L)
        if (readyVer in 1L..installedVersion) {
            val path = prefs.getString(KEY_READY_APK_PATH, null)
            if (!path.isNullOrBlank()) {
                try { File(path).delete() } catch (_: Exception) {}
            }
            clearReadyApk(context)
            dismissUpdateNotifications(context)
        }
    }

    fun getReadyApkFile(context: Context, minVersionCode: Long? = null): File? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val readyVer = prefs.getLong(KEY_READY_APK_VERSION, 0L)
        val path = prefs.getString(KEY_READY_APK_PATH, null).orEmpty()
        val file = when {
            path.isNotBlank() -> File(path)
            else -> {
                val persistent = File(getUpdatesDir(context), "local-downloader-update.apk")
                if (persistent.exists()) persistent else File(File(context.cacheDir, "updates"), "local-downloader-update.apk")
            }
        }
        if (!file.exists() || file.length() < 512 * 1024L) return null

        val installedVer = getInstalledVersionCode(context)
        val archiveInfo = validateUpdateApk(context, file) ?: return null
        val archiveVer = getArchiveVersionCode(archiveInfo)
        val effectiveVer = if (archiveVer > 0L) archiveVer else readyVer

        if (effectiveVer in 1L..installedVer) {
            try { file.delete() } catch (_: Exception) {}
            clearReadyApk(context)
            return null
        }
        if (minVersionCode != null && effectiveVer > 0L && effectiveVer < minVersionCode) {
            return null
        }
        return file
    }

    @Suppress("DEPRECATION")
    fun validateUpdateApk(context: Context, apkFile: File): PackageInfo? {
        return try {
            if (!apkFile.exists() || apkFile.length() < 512 * 1024L) return null
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(flags.toLong())
                )
            } else {
                pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            } ?: return null
            if (info.packageName != context.packageName) return null
            info
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    fun getArchiveVersionCode(info: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
    }

    @Suppress("DEPRECATION")
    fun doSigningCertificatesMatch(context: Context, apkFile: File): Boolean {
        return try {
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val installedInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(flags.toLong())
                )
            } else {
                pm.getPackageInfo(context.packageName, flags)
            }
            val archiveInfo = validateUpdateApk(context, apkFile) ?: return true

            val installedDigests = extractCertDigests(installedInfo)
            val archiveDigests = extractCertDigests(archiveInfo)
            if (installedDigests.isEmpty() || archiveDigests.isEmpty()) {
                true
            } else {
                installedDigests.intersect(archiveDigests).isNotEmpty()
            }
        } catch (_: Exception) {
            true
        }
    }

    @Suppress("DEPRECATION")
    private fun extractCertDigests(pkgInfo: PackageInfo): Set<String> {
        val result = mutableSetOf<String>()
        val md = MessageDigest.getInstance("SHA-256")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = pkgInfo.signingInfo
            val sigs = signingInfo?.apkContentsSigners ?: signingInfo?.signingCertificateHistory
            sigs?.forEach { sig ->
                result.add(md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) })
            }
        }
        if (result.isEmpty()) {
            pkgInfo.signatures?.forEach { sig ->
                result.add(md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) })
            }
        }
        return result
    }

    fun exportApkToDownloads(context: Context, apkFile: File, versionLabel: String): Uri? {
        return try {
            val safeLabel = versionLabel.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val fileName = "local-downloader-$safeLabel.apk"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                resolver.openOutputStream(itemUri)?.use { out ->
                    FileInputStream(apkFile).use { input ->
                        input.copyTo(out)
                    }
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(itemUri, values, null, null)
                itemUri
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                val outFile = File(dir, fileName)
                FileInputStream(apkFile).use { input ->
                    FileOutputStream(outFile).use { out ->
                        input.copyTo(out)
                    }
                }
                Uri.fromFile(outFile)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun dismissUpdateNotifications(context: Context) {
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.cancel(UPDATE_PROMPT_NOTIF_ID)
            manager?.cancel(INSTALL_READY_NOTIF_ID)
        } catch (_: Exception) {
        }
    }

    fun sendUpdateStateBroadcast(
        context: Context,
        state: String,
        progress: Int = 0,
        versionCode: Long = 0L,
        versionLabel: String = "",
        apkPath: String = "",
        errorMessage: String = ""
    ) {
        val intent = Intent(ACTION_UPDATE_STATE_CHANGED).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_STATE, state)
            putExtra(EXTRA_PROGRESS, progress)
            putExtra(EXTRA_VERSION_CODE, versionCode)
            putExtra(EXTRA_VERSION_LABEL, versionLabel)
            putExtra(EXTRA_APK_PATH, apkPath)
            putExtra(EXTRA_ERROR_MESSAGE, errorMessage)
        }
        context.sendBroadcast(intent)
    }

    fun startUpdateDownload(context: Context, info: UpdateInfo) {
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.cancel(UPDATE_PROMPT_NOTIF_ID)
        } catch (_: Exception) {
        }

        // If valid APK for this version is already downloaded, notify UI immediately to install!
        val ready = getReadyApkFile(context, info.versionCode)
        if (ready != null) {
            sendUpdateStateBroadcast(
                context = context,
                state = "ready",
                progress = 100,
                versionCode = info.versionCode,
                versionLabel = info.versionLabel,
                apkPath = ready.absolutePath
            )
            return
        }

        if (isDownloadInProgress(context)) return
        setDownloadInProgress(context, true)

        val downloadIntent = Intent(context, AppUpdateService::class.java).apply {
            action = AppUpdateService.ACTION_DOWNLOAD_UPDATE
            putExtra(AppUpdateService.EXTRA_APK_URL, info.apkUrl)
            putExtra(AppUpdateService.EXTRA_VERSION_LABEL, info.versionLabel)
            putExtra(AppUpdateService.EXTRA_VERSION_CODE, info.versionCode)
        }
        try {
            ContextCompat.startForegroundService(context, downloadIntent)
        } catch (e: Exception) {
            setDownloadInProgress(context, false)
            sendUpdateStateBroadcast(
                context = context,
                state = "error",
                versionCode = info.versionCode,
                versionLabel = info.versionLabel,
                errorMessage = e.localizedMessage ?: "Could not start update service."
            )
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
    ): Boolean {
        if (!canPostNotifications(context)) {
            return false
        }

        // Route notification tap through MainActivity so download + install permission + APK installer run cleanly in foreground!
        val openAppAndDownloadIntent = Intent(context, MainActivity::class.java).apply {
            action = "com.localdownloader.app.ACTION_START_UPDATE_$versionCode"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_START_UPDATE_FROM_NOTIF, true)
            putExtra(EXTRA_START_UPDATE_URL, apkUrl)
            putExtra(EXTRA_VERSION_LABEL, versionLabel)
            putExtra(EXTRA_VERSION_CODE, versionCode)
        }

        val pendingIntent = PendingIntent.getActivity(
            context,
            versionCode.toInt(),
            openAppAndDownloadIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val logo = try {
            BitmapFactory.decodeResource(context.resources, R.drawable.app_logo)
        } catch (_: Exception) {
            null
        }

        val messageText = "New version $versionLabel is ready. Tap Update Now to download and install."
        val notif = NotificationCompat.Builder(context, LocalDownloaderApp.UPDATES_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download_bubble)
            .setLargeIcon(logo)
            .setContentTitle("Update available ($versionLabel)")
            .setContentText(messageText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(messageText))
            .setContentIntent(pendingIntent)
            .addAction(R.drawable.ic_download_bubble, "Update Now", pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .build()

        return try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return false
            manager.notify(UPDATE_PROMPT_NOTIF_ID, notif)
            true
        } catch (e: SecurityException) {
            Log.w("AppUpdateManager", "Notification permission missing: ${e.message}")
            false
        }
    }

    @Suppress("DEPRECATION")
    fun getInstalledVersionCode(context: Context): Long {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                info.versionCode.toLong()
            }
        } catch (_: Exception) {
            1L
        }
    }
}
