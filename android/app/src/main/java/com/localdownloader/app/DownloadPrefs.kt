package com.localdownloader.app

import android.content.Context

/**
 * Persists the user's preferred download resolution and one-tap auto-download mode
 * so users don't have to pick the same resolution on every single video.
 */
object DownloadPrefs {

    private const val PREFS_NAME = "download_prefs"
    private const val KEY_DEFAULT_QUALITY = "default_quality_height" // -1 means Audio MP3
    private const val KEY_AUTO_DOWNLOAD_SAVED = "auto_download_saved_quality"
    private const val KEY_STORAGE_MODE = "download_storage_mode"
    private const val KEY_SD_CARD_TREE_URI = "sd_card_tree_uri"
    private const val KEY_SD_CARD_LABEL = "sd_card_label"
    private const val KEY_SD_SUBFOLDER_NAME = "sd_card_subfolder_name"

    const val STORAGE_PHONE = "phone"
    const val STORAGE_SD_CARD = "sd_card"

    const val QUALITY_AUTO = 0
    const val QUALITY_AUDIO_MP3 = -1
    val ALL_QUALITIES: List<Int> = listOf(QUALITY_AUTO, 2160, 1440, 1080, 720, 480, 360, 240, QUALITY_AUDIO_MP3)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getStorageMode(context: Context): String {
        val raw = prefs(context).getString(KEY_STORAGE_MODE, STORAGE_PHONE)
        return if (raw == STORAGE_SD_CARD) STORAGE_SD_CARD else STORAGE_PHONE
    }

    fun setStorageMode(context: Context, mode: String) {
        val normalized = if (mode == STORAGE_SD_CARD) STORAGE_SD_CARD else STORAGE_PHONE
        prefs(context).edit().putString(KEY_STORAGE_MODE, normalized).apply()
    }

    fun getSdCardTreeUri(context: Context): String? {
        return prefs(context).getString(KEY_SD_CARD_TREE_URI, null)?.takeIf { it.isNotBlank() }
    }

    fun setSdCardTreeUri(context: Context, uriString: String?) {
        prefs(context).edit().putString(KEY_SD_CARD_TREE_URI, uriString.orEmpty()).apply()
    }

    fun getSdCardLabel(context: Context): String {
        return prefs(context).getString(KEY_SD_CARD_LABEL, null)?.takeIf { it.isNotBlank() }
            ?: "SD Card"
    }

    fun setSdCardLabel(context: Context, label: String) {
        prefs(context).edit().putString(KEY_SD_CARD_LABEL, label.ifBlank { "SD Card" }).apply()
    }

    fun getSdCardSubfolderName(context: Context): String {
        return prefs(context).getString(KEY_SD_SUBFOLDER_NAME, "").orEmpty().trim()
    }

    fun setSdCardSubfolderName(context: Context, folderName: String) {
        val cleaned = sanitizeFolderName(folderName)
        prefs(context).edit().putString(KEY_SD_SUBFOLDER_NAME, cleaned).apply()
    }

    fun sanitizeFolderName(raw: String): String {
        return raw.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .trim('.')
            .take(50)
    }

    fun isRemovableSdCardUri(treeUri: android.net.Uri): Boolean {
        return try {
            val docId = android.provider.DocumentsContract.getTreeDocumentId(treeUri)
            val vol = docId.substringBefore(":", missingDelimiterValue = "").trim()
            vol.isNotBlank() && !vol.equals("primary", ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    fun isSdRootUri(treeUri: android.net.Uri): Boolean {
        return try {
            val docId = android.provider.DocumentsContract.getTreeDocumentId(treeUri)
            val path = docId.substringAfter(":", missingDelimiterValue = "").trim('/').trim()
            path.isEmpty()
        } catch (_: Exception) {
            false
        }
    }

    fun hasPersistedSdPermission(context: Context, uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        return try {
            val target = android.net.Uri.parse(uriString)
            val targetDocId = try {
                android.provider.DocumentsContract.getTreeDocumentId(target)
            } catch (_: Exception) {
                null
            }
            context.contentResolver.persistedUriPermissions.any { perm ->
                if (!perm.isWritePermission) return@any false
                if (perm.uri == target || perm.uri.toString() == uriString) return@any true
                if (targetDocId != null && perm.uri.authority == target.authority) {
                    val permDocId = try {
                        android.provider.DocumentsContract.getTreeDocumentId(perm.uri)
                    } catch (_: Exception) {
                        null
                    }
                    permDocId == targetDocId
                } else {
                    false
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    fun isSdCardReady(context: Context): Boolean {
        if (getStorageMode(context) != STORAGE_SD_CARD) return false
        return hasPersistedSdPermission(context, getSdCardTreeUri(context))
    }

    fun getStorageSummaryLabel(context: Context): String {
        return if (isSdCardReady(context)) {
            val base = getSdCardLabel(context)
            val sub = getSdCardSubfolderName(context)
            if (sub.isNotBlank() && !base.endsWith("/$sub", ignoreCase = true)) {
                "$base/$sub"
            } else {
                base
            }
        } else if (getStorageMode(context) == STORAGE_SD_CARD) {
            "SD Card (Folder needed)"
        } else {
            "Phone Storage"
        }
    }

    fun buildSdCardDisplayLabel(treeUri: android.net.Uri): String {
        return try {
            val docId = android.provider.DocumentsContract.getTreeDocumentId(treeUri)
            val vol = docId.substringBefore(":", missingDelimiterValue = "").trim()
            val path = docId.substringAfter(":", missingDelimiterValue = "").trim('/').ifBlank { "Root" }
            when {
                vol.equals("primary", ignoreCase = true) -> "Phone/$path"
                vol.isNotBlank() -> "SD Card/$path"
                else -> "External/$path"
            }
        } catch (_: Exception) {
            "SD Card"
        }
    }

    fun isAutoDownloadEnabled(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_AUTO_DOWNLOAD_SAVED, false)
    }

    fun setAutoDownloadEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_DOWNLOAD_SAVED, enabled).apply()
    }

    fun getDefaultQuality(context: Context): Int {
        return prefs(context).getInt(KEY_DEFAULT_QUALITY, QUALITY_AUTO)
    }

    fun setDefaultQuality(context: Context, quality: Int) {
        prefs(context).edit().putInt(KEY_DEFAULT_QUALITY, quality).apply()
    }

    /**
     * Picks the best video height matching this phone's screen resolution
     * so downloads look sharp without wasting storage/data.
     */
    fun resolveAutoQuality(context: Context): Int {
        val dm = context.resources.displayMetrics
        val shortSide = minOf(dm.widthPixels, dm.heightPixels)
        return when {
            shortSide >= 1440 -> 1440
            shortSide >= 1080 -> 1080
            shortSide >= 720 -> 720
            shortSide >= 480 -> 480
            else -> 360
        }
    }

    fun resolveHeight(context: Context, quality: Int): Int {
        return when (quality) {
            QUALITY_AUTO -> resolveAutoQuality(context)
            QUALITY_AUDIO_MP3 -> QUALITY_AUDIO_MP3
            in ALL_QUALITIES -> quality
            else -> resolveAutoQuality(context)
        }
    }

    fun labelFor(quality: Int): String {
        return when (quality) {
            QUALITY_AUTO -> "Auto (Best for phone)"
            2160 -> "4K (2160p)"
            1440 -> "2K (1440p)"
            1080 -> "1080p HD"
            720 -> "720p HD"
            480 -> "480p SD"
            360 -> "360p Fast"
            240 -> "240p Small"
            QUALITY_AUDIO_MP3 -> "Audio · MP3"
            else -> "Auto (Best for phone)"
        }
    }

    fun formatOptionFor(context: Context, quality: Int): FormatOption {
        val resolved = resolveHeight(context, quality)
        val option = formatOptionFor(resolved)
        return if (quality == QUALITY_AUTO && !option.isAudio) {
            option.copy(label = "Auto · ${labelFor(resolved)}")
        } else {
            option
        }
    }

    fun formatOptionFor(quality: Int): FormatOption {
        return if (quality == QUALITY_AUDIO_MP3) {
            FormatOption(
                id = "audio_mp3_192",
                label = "Audio · MP3",
                formatSelector = "ba/b",
                isAudio = true,
                ext = "mp3",
                audioQuality = "192K"
            )
        } else {
            val h = if (quality in ALL_QUALITIES && quality > 0) quality else 720
            FormatOption(
                id = "video_${h}p",
                label = labelFor(h),
                formatSelector = "bv*[height<=$h][ext=mp4]+ba[ext=m4a]/bv*[height<=$h]+ba/b[height<=$h]/bv*+ba/b",
                isAudio = false,
                ext = "mp4"
            )
        }
    }
}
