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
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 12
        })
        .connectionPool(okhttp3.ConnectionPool(12, 5, TimeUnit.MINUTES))
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun extractYouTubeVideoId(rawUrl: String): String? {
        val cleaned = rawUrl.trim()
        val uri = try { java.net.URI(cleaned) } catch (_: Exception) { null }
        val host = uri?.host?.lowercase()?.removePrefix("www.")?.removePrefix("m.")?.removePrefix("music.") ?: ""
        val path = uri?.path.orEmpty()
        val query = uri?.rawQuery.orEmpty()

        val idRegex = Regex("^[a-zA-Z0-9_-]{11}$")
        if (host == "youtu.be") {
            val seg = path.trim('/').substringBefore('/').substringBefore('?')
            if (idRegex.matches(seg)) return seg
        }
        if (host == "youtube.com" || host == "youtube-nocookie.com" || host.endsWith(".youtube.com")) {
            val vParam = query.split('&')
                .firstOrNull { it.startsWith("v=") }
                ?.substringAfter("v=")
                ?.substringBefore('#')
                ?.let { try { java.net.URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it } }
            if (vParam != null && idRegex.matches(vParam)) return vParam

            Regex("""^/(?:shorts|embed|live|v)/([a-zA-Z0-9_-]{11})""")
                .find(path)?.groupValues?.get(1)?.let { return it }
        }
        // Fallback regex if the pasted/redirected URL had malformed query chars
        Regex("""(?:youtu\.be/|youtube(?:-nocookie)?\.com/(?:shorts/|embed/|live/|v/|watch\?[^"'\s]*[?&]?v=))([a-zA-Z0-9_-]{11})""", RegexOption.IGNORE_CASE)
            .find(cleaned)?.groupValues?.get(1)?.let { return it }
        return null
    }

    fun isYouTubeUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("youtube.com") || lower.contains("youtu.be") || lower.contains("youtube-nocookie.com")
    }

    fun canonicalizeYouTubeUrl(rawUrl: String): String {
        if (!isYouTubeUrl(rawUrl)) return rawUrl
        val videoId = extractYouTubeVideoId(rawUrl) ?: return rawUrl
        return "https://www.youtube.com/watch?v=$videoId"
    }

    fun extractFirstUrl(raw: String): String {
        val regex = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
        val first = regex.find(raw.trim())?.value?.trimEnd(')', ',', '.', ';') ?: raw.trim()
        return canonicalizeYouTubeUrl(first)
    }

    fun isValidWebUrl(url: String): Boolean {
        return url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true)
    }

    fun resolveRedirectUrl(rawUrl: String): String {
        // Never send a bare OkHttp GET to YouTube — canonicalize locally to avoid HTTP 429 & consent/sorry redirects
        if (isYouTubeUrl(rawUrl)) {
            return canonicalizeYouTubeUrl(rawUrl)
        }
        val lower = rawUrl.lowercase()
        val isShortOrShare = lower.contains("/share/") ||
            lower.contains("fb.watch") ||
            lower.contains("vm.tiktok.com") ||
            lower.contains("vt.tiktok.com") ||
            lower.contains("pin.it") ||
            lower.contains("t.co/") ||
            lower.contains("redd.it") ||
            lower.contains("dai.ly") ||
            lower.contains("snapchat.com/t/") ||
            lower.contains("bit.ly") ||
            lower.contains("tinyurl.com")

        if (!isShortOrShare) return rawUrl

        return try {
            val req = Request.Builder()
                .url(rawUrl)
                .header("User-Agent", DESKTOP_UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "none")
                .header("Upgrade-Insecure-Requests", "1")
                .build()
            httpClient.newCall(req).execute().use { res ->
                val finalUrl = res.request.url.toString()
                if (isYouTubeUrl(finalUrl)) {
                    return canonicalizeYouTubeUrl(finalUrl)
                }
                if (finalUrl.contains("/reel/") ||
                    finalUrl.contains("/watch") ||
                    finalUrl.contains("/videos/") ||
                    finalUrl.contains("/p/") ||
                    finalUrl.contains("/status/")
                ) {
                    return finalUrl
                }
                val needsCanonicalParse = finalUrl.contains("/share/", ignoreCase = true) ||
                    finalUrl.contains("fb.watch", ignoreCase = true)
                if (!needsCanonicalParse) {
                    return if (isValidWebUrl(finalUrl)) finalUrl else rawUrl
                }
                val html = res.body?.string().orEmpty()
                // Check og:url or canonical link when /share/ returns 200 OK instead of 302
                val ogUrl = Regex(
                    """property=["']og:url["'][^>]*content=["']([^"']+)["']""",
                    RegexOption.IGNORE_CASE
                ).find(html)?.groupValues?.get(1)
                val canonical = Regex(
                    """rel=["']canonical["'][^>]*href=["']([^"']+)["']""",
                    RegexOption.IGNORE_CASE
                ).find(html)?.groupValues?.get(1)
                val candidate = listOfNotNull(ogUrl, canonical)
                    .map { it.replace("&amp;", "&").trim() }
                    .firstOrNull { isValidWebUrl(it) && !it.contains("/login") && !it.contains("/share/") }
                when {
                    candidate != null -> canonicalizeYouTubeUrl(candidate)
                    isValidWebUrl(finalUrl) -> canonicalizeYouTubeUrl(finalUrl)
                    else -> rawUrl
                }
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

        val isYt = isYouTubeUrl(resolvedUrl)
        val ytCookiesTempCopy = if (isYt) {
            YouTubeCookieStore.createWorkingCookieCopy(context, "info_${System.currentTimeMillis()}")
        } else {
            null
        }
        val qjsPath = try {
            java.io.File(context.applicationInfo.nativeLibraryDir, "libqjs.so")
                .takeIf { it.exists() && it.canExecute() }
                ?.absolutePath
        } catch (_: Exception) {
            null
        }

        return try {
            val infoReq = com.yausername.youtubedl_android.YoutubeDLRequest(resolvedUrl).apply {
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--no-check-certificates")
                addOption("--geo-bypass")
                addOption("--socket-timeout", "15")
                if (isYt) {
                    if (!qjsPath.isNullOrBlank()) {
                        addOption("--js-runtimes", "quickjs:$qjsPath")
                    }
                    // Use modern mobile/VR clients so unauthenticated phones avoid web bot checks
                    if (ytCookiesTempCopy != null && ytCookiesTempCopy.exists()) {
                        addOption("--cookies", ytCookiesTempCopy.absolutePath)
                        addOption("--extractor-args", "youtube:player_client=mweb,web_safari")
                    } else {
                        addOption("--extractor-args", "youtube:player_client=android_vr,ios")
                    }
                } else {
                    addOption("--user-agent", DESKTOP_UA)
                }
            }
            val info = YoutubeDL.getInstance().getInfo(infoReq)
            val title = info.title?.takeIf { it.isNotBlank() } ?: resolvedUrl
            val formats = info.formats.orEmpty()

            val options = mutableListOf<FormatOption>()
            val seenHeights = mutableSetOf<Int>()

            // High Resolution section (4K, 2K, 1080p)
            val highTargets = listOf(2160, 1440, 1080)
            // Low / Standard Resolution section (720p, 480p, 360p, 240p)
            val lowTargets = listOf(720, 480, 360, 240)

            val availableHeights = formats
                .filter { (it.height ?: 0) >= 144 && (it.vcodec ?: "none") != "none" }
                .mapNotNull { it.height }
                .toSet()

            fun addResolutionOption(height: Int, section: String, labelText: String) {
                if (!seenHeights.add(height)) return
                val sample = formats
                    .filter { it.height != null && kotlin.math.abs(it.height!! - height) <= 40 }
                    .maxByOrNull { it.fileSizeApproximate }
                val approxSize = sample?.fileSizeApproximate?.takeIf { it > 0L }

                options.add(
                    FormatOption(
                        id = "v_$height",
                        label = "$section · $labelText",
                        formatSelector = "bv*[height<=$height][ext=mp4]+ba[ext=m4a]/bv*[height<=$height]+ba/b[height<=$height]/bv*+ba/b",
                        isAudio = false,
                        ext = "mp4",
                        sizeBytes = approxSize
                    )
                )
            }

            // Add High Resolution options (only real ones if available, else clean standard choices)
            val highList = if (availableHeights.isNotEmpty()) {
                highTargets.filter { target -> availableHeights.any { it >= target - 40 } }
            } else {
                highTargets
            }
            for (h in highList) {
                val name = when (h) {
                    2160 -> "4K (2160p)"
                    1440 -> "2K (1440p)"
                    else -> "Full HD (1080p)"
                }
                addResolutionOption(h, "High Res", name)
            }

            // Always include Low / Standard Resolution options (safe for every phone)
            for (h in lowTargets) {
                val name = when (h) {
                    720 -> "720p HD"
                    480 -> "480p SD"
                    360 -> "360p Fast"
                    else -> "240p Small"
                }
                addResolutionOption(h, "Low Res", name)
            }

            // Single Audio option only
            options.add(
                FormatOption(
                    id = "a_mp3",
                    label = "Audio · MP3",
                    formatSelector = "bestaudio/best",
                    isAudio = true,
                    ext = "mp3",
                    audioQuality = "192K"
                )
            )

            MediaMetadata(
                resolvedUrl = resolvedUrl,
                title = title,
                options = options
            )
        } catch (_: Exception) {
            val fastTitle = if (isYt) {
                try { YouTubeInnerTubeExtractor.fetchTitleOnly(context, resolvedUrl) } catch (_: Exception) { null }
            } else {
                null
            }
            fallbackMetadata(resolvedUrl, "Choose High or Low resolution").let { meta ->
                if (!fastTitle.isNullOrBlank()) meta.copy(title = fastTitle) else meta
            }
        } finally {
            YouTubeCookieStore.cleanupWorkingCookieCopy(ytCookiesTempCopy)
        }
    }

    private fun fallbackMetadata(resolvedUrl: String, note: String): MediaMetadata {
        return MediaMetadata(
            resolvedUrl = resolvedUrl,
            title = resolvedUrl,
            note = note,
            options = listOf(
                FormatOption(
                    id = "f_2160",
                    label = "High Res · 4K (2160p)",
                    formatSelector = "bv*[height<=2160][ext=mp4]+ba[ext=m4a]/bv*[height<=2160]+ba/b[height<=2160]/bv*+ba/b",
                    isAudio = false,
                    ext = "mp4"
                ),
                FormatOption(
                    id = "f_1440",
                    label = "High Res · 2K (1440p)",
                    formatSelector = "bv*[height<=1440][ext=mp4]+ba[ext=m4a]/bv*[height<=1440]+ba/b[height<=1440]/bv*+ba/b",
                    isAudio = false,
                    ext = "mp4"
                ),
                FormatOption(
                    id = "f_1080",
                    label = "High Res · Full HD (1080p)",
                    formatSelector = "bv*[height<=1080][ext=mp4]+ba[ext=m4a]/bv*[height<=1080]+ba/b[height<=1080]/bv*+ba/b",
                    isAudio = false,
                    ext = "mp4"
                ),
                FormatOption(
                    id = "f_720",
                    label = "Low Res · 720p HD",
                    formatSelector = "bv*[height<=720][ext=mp4]+ba[ext=m4a]/bv*[height<=720]+ba/b[height<=720]/bv*+ba/b",
                    isAudio = false,
                    ext = "mp4"
                ),
                FormatOption(
                    id = "f_480",
                    label = "Low Res · 480p SD",
                    formatSelector = "bv*[height<=480][ext=mp4]+ba[ext=m4a]/bv*[height<=480]+ba/b[height<=480]/bv*+ba/b",
                    isAudio = false,
                    ext = "mp4"
                ),
                FormatOption(
                    id = "f_360",
                    label = "Low Res · 360p Fast",
                    formatSelector = "bv*[height<=360][ext=mp4]+ba[ext=m4a]/bv*[height<=360]+ba/b[height<=360]/bv*+ba/b",
                    isAudio = false,
                    ext = "mp4"
                ),
                FormatOption(
                    id = "f_240",
                    label = "Low Res · 240p Small",
                    formatSelector = "bv*[height<=240][ext=mp4]+ba[ext=m4a]/bv*[height<=240]+ba/b[height<=240]/bv*+ba/b",
                    isAudio = false,
                    ext = "mp4"
                ),
                FormatOption(
                    id = "f_mp3",
                    label = "Audio · MP3",
                    formatSelector = "ba/b",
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
