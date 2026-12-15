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

    const val QUALITY_AUDIO_MP3 = -1
    val ALL_QUALITIES: List<Int> = listOf(2160, 1440, 1080, 720, 480, 360, 240, QUALITY_AUDIO_MP3)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isAutoDownloadEnabled(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_AUTO_DOWNLOAD_SAVED, false)
    }

    fun setAutoDownloadEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_DOWNLOAD_SAVED, enabled).apply()
    }

    fun getDefaultQuality(context: Context): Int {
        return prefs(context).getInt(KEY_DEFAULT_QUALITY, 720)
    }

    fun setDefaultQuality(context: Context, quality: Int) {
        prefs(context).edit().putInt(KEY_DEFAULT_QUALITY, quality).apply()
    }

    fun labelFor(quality: Int): String {
        return when (quality) {
            2160 -> "4K (2160p)"
            1440 -> "2K (1440p)"
            1080 -> "1080p HD"
            720 -> "720p HD"
            480 -> "480p SD"
            360 -> "360p Fast"
            240 -> "240p Small"
            QUALITY_AUDIO_MP3 -> "Audio · MP3"
            else -> "720p HD"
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
            val h = if (quality in ALL_QUALITIES) quality else 720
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
