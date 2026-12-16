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

    const val QUALITY_AUTO = 0
    const val QUALITY_AUDIO_MP3 = -1
    val ALL_QUALITIES: List<Int> = listOf(QUALITY_AUTO, 2160, 1440, 1080, 720, 480, 360, 240, QUALITY_AUDIO_MP3)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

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
                formatSelector = "bestaudio/best",
                isAudio = true,
                ext = "mp3",
                audioQuality = "192K"
            )
        } else {
            val h = if (quality in ALL_QUALITIES && quality > 0) quality else 720
            FormatOption(
                id = "video_${h}p",
                label = labelFor(h),
                formatSelector = "best[height<=$h][ext=mp4]/bestvideo[height<=$h][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=$h]+bestaudio/best[height<=$h]/best",
                isAudio = false,
                ext = "mp4"
            )
        }
    }
}
