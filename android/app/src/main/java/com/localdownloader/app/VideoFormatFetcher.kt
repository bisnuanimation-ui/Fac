package com.localdownloader.app

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class FormatOption(
    val id: String,
    val label: String,
    val formatSelector: String,
    val isAudio: Boolean,
    val ext: String,
    val sizeBytes: Long? = null,
    val audioQuality: String? = null
)

data class MediaMetadata(
    val resolvedUrl: String,
    val title: String,
    val options: List<FormatOption>,
    val note: String? = null
)

object VideoFormatFetcher {

    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val httpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    fun extractFirstUrl(raw: String): String {
        val regex = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
        return regex.find(raw.trim())?.value?.trimEnd(')', ',', '.', ';') ?: raw.trim()
    }

    fun isValidWebUrl(url: String): Boolean {
        return url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true)
    }

    fun resolveRedirectUrl(rawUrl: String): String {
        val shouldResolve = rawUrl.contains("/share/", ignoreCase = true) ||
            rawUrl.contains("fb.watch", ignoreCase = true) ||
            rawUrl.contains("vm.tiktok.com", ignoreCase = true) ||
            rawUrl.contains("vt.tiktok.com", ignoreCase = true) ||
            rawUrl.contains("youtu.be", ignoreCase = true)

        if (!shouldResolve) return rawUrl

        return try {
            val req = Request.Builder()
                .url(rawUrl)
                .header("User-Agent", DESKTOP_UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()
            httpClient.newCall(req).execute().use { res ->
                val finalUrl = res.request.url.toString()
                if (isValidWebUrl(finalUrl)) finalUrl else rawUrl
            }
        } catch (_: Exception) {
            rawUrl
        }
    }

    fun fetchFormats(context: Context, rawUrl: String): MediaMetadata {
        val cleanUrl = extractFirstUrl(rawUrl)
        val resolvedUrl = resolveRedirectUrl(cleanUrl)

        if (!LocalDownloaderApp.ensureEngineReady(context)) {
            return fallbackMetadata(resolvedUrl, "Using default formats")
        }

        return try {
            val info = YoutubeDL.getInstance().getInfo(resolvedUrl)
            val title = info.title?.takeIf { it.isNotBlank() } ?: resolvedUrl
            val formats = info.formats.orEmpty()

            val options = mutableListOf<FormatOption>()
            val seenHeights = mutableSetOf<Int>()

            // Dynamically extract unique video resolutions sorted highest -> lowest
            val videoHeights = formats
                .filter { (it.height ?: 0) >= 144 && (it.vcodec ?: "none") != "none" }
                .groupBy { it.height ?: 0 }
                .keys
                .sortedDescending()

            for (height in videoHeights) {
                if (!seenHeights.add(height)) continue
                val tier = when {
                    height >= 2160 -> "4K (${height}p)"
                    height >= 1440 -> "2K (${height}p)"
                    height >= 1080 -> "Full HD (${height}p)"
                    height >= 720 -> "HD (${height}p)"
                    height >= 480 -> "SD (${height}p)"
                    else -> "Fast (${height}p)"
                }

                val sample = formats
                    .filter { it.height == height }
                    .maxByOrNull { it.fileSizeApproximate }
                val approxSize = sample?.fileSizeApproximate?.takeIf { it > 0L }

                options.add(
                    FormatOption(
                        id = "v_$height",
                        label = "Video · $tier",
                        formatSelector = "bestvideo[height<=$height][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=$height]+bestaudio/best[height<=$height]/best",
                        isAudio = false,
                        ext = "mp4",
                        sizeBytes = approxSize
                    )
                )
            }

            // If no explicit heights returned (common on some Reels), add Best Video
            if (options.isEmpty()) {
                options.add(
                    FormatOption(
                        id = "v_best",
                        label = "Video · Best available (MP4)",
                        formatSelector = "best",
                        isAudio = false,
                        ext = "mp4"
                    )
                )
            }

            // Add Audio extraction options
            options.add(
                FormatOption(
                    id = "a_mp3_320",
                    label = "Audio · MP3 320 kbps",
                    formatSelector = "bestaudio/best",
                    isAudio = true,
                    ext = "mp3",
                    audioQuality = "320K"
                )
            )
            options.add(
                FormatOption(
                    id = "a_mp3_192",
                    label = "Audio · MP3 192 kbps",
                    formatSelector = "bestaudio/best",
                    isAudio = true,
                    ext = "mp3",
                    audioQuality = "192K"
                )
            )
            options.add(
                FormatOption(
                    id = "a_m4a",
                    label = "Audio · M4A Original",
                    formatSelector = "bestaudio[ext=m4a]/bestaudio/best",
                    isAudio = true,
                    ext = "m4a",
                    audioQuality = "0"
                )
            )

            MediaMetadata(
                resolvedUrl = resolvedUrl,
                title = title,
                options = options
            )
        } catch (_: Exception) {
            fallbackMetadata(resolvedUrl, "Could not read exact format list — fallback ready")
        }
    }

    private fun fallbackMetadata(resolvedUrl: String, note: String): MediaMetadata {
        return MediaMetadata(
            resolvedUrl = resolvedUrl,
            title = resolvedUrl,
            note = note,
            options = listOf(
                FormatOption(
                    id = "f_1080",
                    label = "Video · Full HD (1080p)",
                    formatSelector = "bestvideo[height<=1080][ext=mp4]+bestaudio[ext=m4a]/best[height<=1080]/best",
                    isAudio = false,
                    ext = "mp4"
                ),
                FormatOption(
                    id = "f_720",
                    label = "Video · HD (720p)",
                    formatSelector = "bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/best[height<=720]/best",
                    isAudio = false,
                    ext = "mp4"
                ),
                FormatOption(
                    id = "f_480",
                    label = "Video · SD (480p)",
                    formatSelector = "bestvideo[height<=480][ext=mp4]+bestaudio[ext=m4a]/best[height<=480]/best",
                    isAudio = false,
                    ext = "mp4"
                ),
                FormatOption(
                    id = "f_best",
                    label = "Video · Best available (MP4)",
                    formatSelector = "best",
                    isAudio = false,
                    ext = "mp4"
                ),
                FormatOption(
                    id = "f_mp3",
                    label = "Audio · MP3 192 kbps",
                    formatSelector = "bestaudio/best",
                    isAudio = true,
                    ext = "mp3",
                    audioQuality = "192K"
                )
            )
        )
    }

    fun formatBytes(bytes: Long?): String? {
        if (bytes == null || bytes <= 0L) return null
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format("%.1f MB", mb) else String.format("%d KB", bytes / 1024)
    }
}
