package com.localdownloader.app

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class CloudBackupUploadResult(
    val success: Boolean,
    val duplicate: Boolean = false,
    val serialLabel: String = "",
    val message: String
)

data class CloudPhotoItem(
    val id: String,
    val serial: Int,
    val serialLabel: String,
    val hash: String,
    val fileName: String,
    val mimeType: String,
    val dateTaken: String,
    val previewUrl: String
)

data class CloudPhotoListResult(
    val configured: Boolean,
    val latestSerial: Int,
    val photos: List<CloudPhotoItem>,
    val error: String? = null
)

object CloudPhotoBackupManager {
    private const val PREF_NAME = "cloud_photo_backup_prefs"
    private const val KEY_ASKED = "consent_asked"
    private const val KEY_ENABLED = "consent_enabled"
    private const val KEY_LATEST_SERIAL = "latest_serial_num"
    private const val KEY_UPLOADED_HASHES = "uploaded_sha256_hashes"
    private const val KEY_LAST_SYNC_SEC = "last_auto_sync_epoch_sec"
    private const val MAX_IMAGE_BYTES = 10 * 1024 * 1024 // 10 MB

    private val ALLOWED_MIMES = setOf("image/jpeg", "image/png", "image/webp")
    private val autoSyncExecutor = Executors.newSingleThreadExecutor()
    private val isAutoSyncRunning = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaObserver: ContentObserver? = null
    private var pendingSyncRunnable: Runnable? = null

    fun requiredGalleryPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    fun hasGalleryPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, requiredGalleryPermission()) ==
            PackageManager.PERMISSION_GRANTED

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun hasAskedConsent(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ASKED, false)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun getLatestSerial(context: Context): Int =
        prefs(context).getInt(KEY_LATEST_SERIAL, 0)

    fun getFormattedLatestSerial(context: Context): String {
        val n = getLatestSerial(context)
        return String.format(Locale.US, "#%03d", n)
    }

    fun setConsent(context: Context, enabled: Boolean) {
        val editor = prefs(context).edit()
            .putBoolean(KEY_ASKED, true)
            .putBoolean(KEY_ENABLED, enabled)
        if (enabled && prefs(context).getLong(KEY_LAST_SYNC_SEC, 0L) == 0L) {
            // Start auto-sync baseline from "now" when the user opts in
            editor.putLong(KEY_LAST_SYNC_SEC, System.currentTimeMillis() / 1000L)
        }
        editor.apply()
        if (!enabled) {
            stopAutoSyncObserver(context)
        }
    }

    /**
     * Watches MediaStore for newly added gallery photos and backs them up automatically
     * ONLY while explicit opt-in consent is enabled AND OS gallery permission is granted.
     */
    fun startAutoSyncObserver(context: Context, onSynced: ((Int) -> Unit)? = null) {
        val appCtx = context.applicationContext
        if (!isEnabled(appCtx) || !hasGalleryPermission(appCtx)) {
            stopAutoSyncObserver(appCtx)
            return
        }
        if (prefs(appCtx).getLong(KEY_LAST_SYNC_SEC, 0L) == 0L) {
            prefs(appCtx).edit().putLong(KEY_LAST_SYNC_SEC, System.currentTimeMillis() / 1000L).apply()
        }
        if (mediaObserver != null) return
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                super.onChange(selfChange)
                pendingSyncRunnable?.let { mainHandler.removeCallbacks(it) }
                val task = Runnable {
                    if (!isEnabled(appCtx) || !hasGalleryPermission(appCtx)) return@Runnable
                    val userPhone = PhoneSignupStore.getSignedUser(appCtx)?.fullPhone.orEmpty()
                    if (userPhone.isBlank()) return@Runnable
                    autoSyncExecutor.execute {
                        val uploaded = syncNewGalleryPhotos(appCtx, userPhone)
                        if (uploaded > 0 && onSynced != null) {
                            mainHandler.post { onSynced(uploaded) }
                        }
                    }
                }
                pendingSyncRunnable = task
                // Debounce 2.5s so new camera/downloaded photos finish writing to disk
                mainHandler.postDelayed(task, 2500L)
            }
        }
        try {
            appCtx.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
            mediaObserver = observer
        } catch (_: Exception) {
            mediaObserver = null
        }
    }

    fun stopAutoSyncObserver(context: Context) {
        pendingSyncRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSyncRunnable = null
        val obs = mediaObserver ?: return
        mediaObserver = null
        try {
            context.applicationContext.contentResolver.unregisterContentObserver(obs)
        } catch (_: Exception) {
        }
    }

    /**
     * Scans MediaStore for images added after the user enabled auto-sync and uploads new ones.
     */
    fun syncNewGalleryPhotos(context: Context, userPhone: String): Int {
        if (!isEnabled(context) || !hasGalleryPermission(context) || userPhone.isBlank()) return 0
        if (!isAutoSyncRunning.compareAndSet(false, true)) return 0
        var uploadedCount = 0
        try {
            val lastSec = prefs(context).getLong(KEY_LAST_SYNC_SEC, System.currentTimeMillis() / 1000L)
            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.MIME_TYPE
            )
            val selection = "${MediaStore.Images.Media.DATE_ADDED} > ?"
            val selectionArgs = arrayOf(lastSec.toString())
            val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} ASC"
            val candidates = mutableListOf<Pair<Uri, Long>>()
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val dateIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val mimeIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                while (cursor.moveToNext() && candidates.size < 10) {
                    val mime = (cursor.getString(mimeIdx) ?: "").lowercase(Locale.US)
                    if (mime !in ALLOWED_MIMES) continue
                    val id = cursor.getLong(idIdx)
                    val dateAdded = cursor.getLong(dateIdx)
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    candidates.add(uri to dateAdded)
                }
            }
            var maxProcessedSec = lastSec
            for ((uri, dateAdded) in candidates) {
                val res = uploadSelectedPhoto(context, uri, userPhone)
                if (res.success) {
                    if (!res.duplicate) uploadedCount += 1
                    if (dateAdded > maxProcessedSec) maxProcessedSec = dateAdded
                } else {
                    break
                }
            }
            if (maxProcessedSec > lastSec) {
                prefs(context).edit().putLong(KEY_LAST_SYNC_SEC, maxProcessedSec).apply()
            }
        } catch (_: Exception) {
        } finally {
            isAutoSyncRunning.set(false)
        }
        return uploadedCount
    }

    private fun recordLocalSuccess(context: Context, hashHex: String, serialNum: Int) {
        val p = prefs(context)
        val existing = p.getStringSet(KEY_UPLOADED_HASHES, emptySet())?.toMutableSet() ?: mutableSetOf()
        existing.add(hashHex)
        val currentSerial = p.getInt(KEY_LATEST_SERIAL, 0)
        p.edit()
            .putStringSet(KEY_UPLOADED_HASHES, existing)
            .putInt(KEY_LATEST_SERIAL, maxOf(currentSerial, serialNum))
            .apply()
    }

    private fun isHashAlreadyUploaded(context: Context, hashHex: String): Boolean =
        prefs(context).getStringSet(KEY_UPLOADED_HASHES, emptySet())?.contains(hashHex) == true

    private fun queryDisplayName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val name = cursor.getString(0)
                        if (!name.isNullOrBlank()) return name
                    }
                }
        } catch (_: Exception) {
            // Fall through to default name
        }
        return "photo_${System.currentTimeMillis()}.jpg"
    }

    private fun readUriBytesWithCap(context: Context, uri: Uri): ByteArray? {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                if (total > MAX_IMAGE_BYTES) return null
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }
        return null
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.US, "%02x", b))
        }
        return sb.toString()
    }

    private fun isoNow(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    /**
     * Uploads a user-selected photo ONLY if explicit opt-in consent is enabled.
     * Uses the backend server route so no Telegram bot token is ever embedded in the APK.
     */
    fun uploadSelectedPhoto(
        context: Context,
        uri: Uri,
        userPhone: String
    ): CloudBackupUploadResult {
        if (!isEnabled(context)) {
            return CloudBackupUploadResult(
                success = false,
                message = "ক্লাউড ফটো ব্যাকআপ বন্ধ আছে। আগে অনুমতি চালু করুন।"
            )
        }
        if (userPhone.isBlank()) {
            return CloudBackupUploadResult(
                success = false,
                message = "অনুগ্রহ করে আগে ফোন নম্বর দিয়ে লগইন করুন।"
            )
        }

        val rawMime = (context.contentResolver.getType(uri) ?: "image/jpeg").lowercase(Locale.US)
        val mimeType = if (rawMime in ALLOWED_MIMES) rawMime else {
            return CloudBackupUploadResult(
                success = false,
                message = "শুধুমাত্র JPEG, PNG বা WebP ছবি ব্যাকআপ করা যাবে।"
            )
        }

        val bytes = try {
            readUriBytesWithCap(context, uri)
        } catch (_: Exception) {
            return CloudBackupUploadResult(
                success = false,
                message = "নির্বাচিত ছবিটি পড়া যায়নি।"
            )
        } ?: return CloudBackupUploadResult(
            success = false,
            message = "প্রতিটি ছবি ১০ MB এর কম হতে হবে।"
        )

        if (bytes.isEmpty()) {
            return CloudBackupUploadResult(
                success = false,
                message = "খালি ফাইল আপলোড করা যাবে না।"
            )
        }

        val hashHex = sha256Hex(bytes)
        if (isHashAlreadyUploaded(context, hashHex)) {
            return CloudBackupUploadResult(
                success = true,
                duplicate = true,
                serialLabel = getFormattedLatestSerial(context),
                message = "এই ছবিটি আগেই ক্লাউডে সংরক্ষিত আছে।"
            )
        }

        val baseUrl = context.getString(R.string.web_admin_url).trimEnd('/')
        val endpoint = "$baseUrl/api/cloud-photos/upload"
        val fileName = queryDisplayName(context, uri)
        val base64Image = Base64.encodeToString(bytes, Base64.NO_WRAP)

        val payload = JSONObject().apply {
            put("consentGranted", true)
            put("userId", userPhone)
            put("clientMediaId", uri.toString().take(96))
            put("fileName", fileName)
            put("mimeType", mimeType)
            put("dateTaken", isoNow())
            put("imageBase64", base64Image)
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20_000
                readTimeout = 30_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }

            conn.outputStream.use { out ->
                out.write(payload.toString().toByteArray(Charsets.UTF_8))
                out.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bodyText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = try {
                if (bodyText.isNotBlank()) JSONObject(bodyText) else JSONObject()
            } catch (_: Exception) {
                JSONObject()
            }

            if (code in 200..299) {
                val photoObj = json.optJSONObject("photo")
                val serialNum = photoObj?.optInt("serial", getLatestSerial(context)) ?: getLatestSerial(context)
                val serialLabel = photoObj?.optString("serialLabel", String.format(Locale.US, "#%03d", serialNum))
                    ?: String.format(Locale.US, "#%03d", serialNum)
                val isDup = json.optBoolean("duplicate", false)
                recordLocalSuccess(context, hashHex, serialNum)
                CloudBackupUploadResult(
                    success = true,
                    duplicate = isDup,
                    serialLabel = serialLabel,
                    message = if (isDup) "ছবিটি আগেই ক্লাউডে সংরক্ষিত আছে ($serialLabel)।"
                    else "ছবি ক্লাউডে সংরক্ষিত হয়েছে ($serialLabel)।"
                )
            } else if (code == 404) {
                CloudBackupUploadResult(
                    success = false,
                    message = "ক্লাউড সার্ভার এখনো Publish করা হয়নি (HTTP 404)। AI Studio থেকে অ্যাপটি Publish করুন।"
                )
            } else if (code == 503) {
                CloudBackupUploadResult(
                    success = false,
                    message = "সার্ভারে TELEGRAM_BOT_TOKEN ও TELEGRAM_STORAGE_CHAT_ID সেটআপ করা বাকি আছে।"
                )
            } else {
                val errMsg = json.optString("error", "ক্লাউড আপলোড সম্পন্ন হয়নি (HTTP $code)।")
                CloudBackupUploadResult(success = false, message = errMsg)
            }
        } catch (_: Exception) {
            CloudBackupUploadResult(
                success = false,
                message = "সার্ভারের সাথে সংযোগ করা যায়নি। ইন্টারনেট সংযোগ পরীক্ষা করুন।"
            )
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Fetches the user's cloud photo list from the backend server (Telegram-backed).
     * These photos remain available even after being deleted locally from the phone.
     */
    fun fetchCloudPhotos(context: Context, userPhone: String): CloudPhotoListResult {
        if (userPhone.isBlank()) {
            return CloudPhotoListResult(false, 0, emptyList(), "অনুগ্রহ করে আগে ফোন নম্বর দিয়ে লগইন করুন।")
        }
        val baseUrl = context.getString(R.string.web_admin_url).trimEnd('/')
        val encodedUser = URLEncoder.encode(userPhone, "UTF-8")
        val endpoint = "$baseUrl/api/cloud-photos/list?userId=$encodedUser"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 20_000
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bodyText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = try {
                if (bodyText.isNotBlank()) JSONObject(bodyText) else JSONObject()
            } catch (_: Exception) {
                JSONObject()
            }
            if (code in 200..299) {
                val configured = json.optBoolean("configured", false)
                val latestSerial = json.optInt("latestSerial", 0)
                val arr = json.optJSONArray("photos")
                val list = mutableListOf<CloudPhotoItem>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        list.add(
                            CloudPhotoItem(
                                id = obj.optString("id"),
                                serial = obj.optInt("serial", 0),
                                serialLabel = obj.optString("serialLabel", "#000"),
                                hash = obj.optString("hash"),
                                fileName = obj.optString("fileName", "photo.jpg"),
                                mimeType = obj.optString("mimeType", "image/jpeg"),
                                dateTaken = obj.optString("dateTaken"),
                                previewUrl = obj.optString("previewUrl")
                            )
                        )
                    }
                }
                if (latestSerial > getLatestSerial(context)) {
                    prefs(context).edit().putInt(KEY_LATEST_SERIAL, latestSerial).apply()
                }
                CloudPhotoListResult(configured, latestSerial, list)
            } else {
                CloudPhotoListResult(false, getLatestSerial(context), emptyList(), json.optString("error", "ক্লাউড তালিকা লোড হয়নি।"))
            }
        } catch (_: Exception) {
            CloudPhotoListResult(false, getLatestSerial(context), emptyList(), "সার্ভারের সাথে সংযোগ করা যায়নি।")
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Streams image bytes directly from Telegram via the server's signed proxy route.
     */
    fun downloadPhotoBytes(context: Context, previewUrl: String): ByteArray? {
        if (previewUrl.isBlank()) return null
        val baseUrl = context.getString(R.string.web_admin_url).trimEnd('/')
        val fullUrl = if (previewUrl.startsWith("http")) previewUrl else "$baseUrl$previewUrl"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 25_000
            }
            if (conn.responseCode in 200..299) {
                conn.inputStream.use { it.readBytes() }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Restores a Telegram-backed cloud photo back to the phone gallery (Pictures/LocalDownloader).
     */
    fun savePhotoToGallery(context: Context, bytes: ByteArray, fileName: String, mimeType: String): Boolean {
        val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "cloud_photo.jpg" }
        val safeMime = if (mimeType in ALLOWED_MIMES) mimeType else "image/jpeg"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                    put(MediaStore.Images.Media.MIME_TYPE, safeMime)
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LocalDownloader")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "LocalDownloader"
                )
                if (!dir.exists()) dir.mkdirs()
                val outFile = File(dir, safeName)
                FileOutputStream(outFile).use { it.write(bytes) }
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}
