package com.localdownloader.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

object VideoDownloadEngine {

    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    @Volatile
    private var ytdlpForceUpdated = false

    private val httpClient = OkHttpClient.Builder()
        .connectionPool(okhttp3.ConnectionPool(8, 5, TimeUnit.MINUTES))
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    data class DownloadRequestSpec(
        val url: String,
        val formatSelector: String,
        val isAudio: Boolean,
        val ext: String,
        val audioQuality: String? = null
    )

    data class SavedMediaResult(
        val displayName: String,
        val contentUri: String
    )

    private data class AttemptResult(
        val file: File?,
        val errorSummary: String? = null
    )

    fun executeDownload(
        context: Context,
        spec: DownloadRequestSpec,
        onProgress: (percent: Int, message: String) -> Unit
    ): String = executeDownloadWithUri(context, spec, onProgress).displayName

    fun executeDownloadWithUri(
        context: Context,
        spec: DownloadRequestSpec,
        onProgress: (percent: Int, message: String) -> Unit
    ): SavedMediaResult {
        val tempDir = File(context.cacheDir, "ld_tmp_${System.currentTimeMillis()}").apply {
            mkdirs()
        }

        try {
            onProgress(4, "Preparing link...")
            val needsRedirectResolve = spec.url.contains("/share/", ignoreCase = true) ||
                spec.url.contains("fb.watch", ignoreCase = true) ||
                spec.url.contains("youtu.be", ignoreCase = true) ||
                spec.url.contains("vm.tiktok.com", ignoreCase = true) ||
                spec.url.contains("vt.tiktok.com", ignoreCase = true) ||
                spec.url.contains("pin.it", ignoreCase = true)
            val resolvedUrl = if (needsRedirectResolve) {
                VideoFormatFetcher.resolveRedirectUrl(spec.url)
            } else {
                spec.url
            }

            if (resolvedUrl.contains("pinterest.com/signup", ignoreCase = true) ||
                resolvedUrl.contains("auth_gate=1", ignoreCase = true)
            ) {
                throw IllegalStateException("Paste a Pinterest video pin link (pin.it/... or pinterest.com/pin/...), not the signup page.")
            }
            val resolvedSpec = spec.copy(url = resolvedUrl)

            var downloadedFile: File? = null
            var lastError: String? = null
            val isFb = resolvedUrl.contains("facebook.com", ignoreCase = true) ||
                resolvedUrl.contains("fb.watch", ignoreCase = true)
            val isYt = resolvedUrl.contains("youtube.com", ignoreCase = true) ||
                resolvedUrl.contains("youtu.be", ignoreCase = true)
            val ytCookiesFile = if (isYt) YouTubeCookieStore.getCookiesFileIfValid(context) else null

            // 1. Primary: embedded yt-dlp engine on device IP (turbo aria2c when available)
            if (LocalDownloaderApp.ensureEngineReady(context)) {
                val first = tryYtDlp(
                    tempDir,
                    resolvedSpec,
                    resolvedSpec.formatSelector,
                    onProgress,
                    useAria2c = LocalDownloaderApp.isAria2cReady(),
                    cookiesFile = ytCookiesFile
                )
                downloadedFile = first.file
                lastError = first.errorSummary

                // Single smart fallback preferring progressive MP4 with native yt-dlp (no aria2c)
                if (downloadedFile == null && !resolvedSpec.isAudio && !isYt) {
                    onProgress(12, "Trying faster MP4 format...")
                    val second = tryYtDlp(
                        tempDir,
                        resolvedSpec,
                        "best[ext=mp4]/bestvideo+bestaudio/best",
                        onProgress,
                        useAria2c = false
                    )
                    downloadedFile = second.file
                    if (!second.errorSummary.isNullOrBlank()) lastError = second.errorSummary
                } else if (downloadedFile == null && resolvedSpec.isAudio && LocalDownloaderApp.isAria2cReady() && !isYt) {
                    onProgress(12, "Retrying audio download...")
                    val second = tryYtDlp(
                        tempDir,
                        resolvedSpec,
                        resolvedSpec.formatSelector,
                        onProgress,
                        useAria2c = false
                    )
                    downloadedFile = second.file
                    if (!second.errorSummary.isNullOrBlank()) lastError = second.errorSummary
                }

                // YouTube alternate client retries (uses local cookies if signed in + multi-client + dual-stack IPv4/IPv6)
                if (downloadedFile == null && isYt) {
                    val ytFallbackSelector = if (resolvedSpec.isAudio) {
                        "bestaudio/best"
                    } else {
                        "best[ext=mp4]/bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best"
                    }
                    val clientOrder = if (ytCookiesFile != null) {
                        listOf(
                            Triple("mweb,web_safari", null, ytCookiesFile),
                            Triple("tv,web_embedded", null, ytCookiesFile),
                            Triple("tv_simply", null, ytCookiesFile),
                            Triple("android_vr", null, null),
                            Triple("tv", null, null),
                            Triple("android_sdkless", null, null),
                            Triple("android_vr", "ipv6", null)
                        )
                    } else {
                        listOf(
                            Triple("android_vr", null, null),
                            Triple("tv_simply", null, null),
                            Triple("tv", null, null),
                            Triple("android_sdkless", null, null),
                            Triple("tv_embedded,mweb", null, null),
                            Triple("ios", null, null),
                            Triple("android_vr", "ipv6", null),
                            Triple("android_vr", "ipv4", null),
                            Triple("web_safari", null, null),
                            Triple("android", null, null)
                        )
                    }
                    for ((client, ipMode, cookieForAttempt) in clientOrder) {
                        if (downloadedFile != null) break
                        onProgress(16, "Trying YouTube ($client)...")
                        val attempt = tryYtDlp(
                            tempDir,
                            resolvedSpec,
                            ytFallbackSelector,
                            onProgress,
                            extraYouTubeClients = client,
                            forceIpMode = ipMode,
                            cookiesFile = cookieForAttempt
                        )
                        downloadedFile = attempt.file
                        if (!attempt.errorSummary.isNullOrBlank()) lastError = attempt.errorSummary
                    }
                    // Final ultra-compatible progressive MP4 fallback (no FFmpeg merge needed)
                    if (downloadedFile == null && !resolvedSpec.isAudio) {
                        val prog = tryYtDlp(
                            tempDir,
                            resolvedSpec,
                            "best[ext=mp4]/best",
                            onProgress,
                            extraYouTubeClients = if (ytCookiesFile != null) "mweb" else "android_vr",
                            cookiesFile = ytCookiesFile
                        )
                        downloadedFile = prog.file
                        if (!prog.errorSummary.isNullOrBlank()) lastError = prog.errorSummary
                    }
                }

                // If extractor still failed, update yt-dlp to NIGHTLY once and retry
                val shouldUpdateRetry = lastError?.let {
                    it.contains("cannot parse data", ignoreCase = true) ||
                        it.contains("403", ignoreCase = true) ||
                        it.contains("unable to extract", ignoreCase = true) ||
                        it.contains("sign in", ignoreCase = true) ||
                        it.contains("format", ignoreCase = true)
                } == true

                if (downloadedFile == null && shouldUpdateRetry && !ytdlpForceUpdated) {
                    ytdlpForceUpdated = true
                    onProgress(18, "Updating extractor...")
                    try {
                        YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.NIGHTLY)
                    } catch (_: Exception) {
                        try {
                            YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)
                        } catch (_: Exception) {
                        }
                    }
                    val updatedRetry = tryYtDlp(
                        tempDir,
                        resolvedSpec,
                        if (resolvedSpec.isAudio) "bestaudio/best" else "best[ext=mp4]/bestvideo+bestaudio/best",
                        onProgress,
                        extraYouTubeClients = if (isYt) (if (ytCookiesFile != null) "mweb" else "android_vr") else null,
                        cookiesFile = ytCookiesFile
                    )
                    downloadedFile = updatedRetry.file
                    if (!updatedRetry.errorSummary.isNullOrBlank()) lastError = updatedRetry.errorSummary
                }

                // Facebook mobile & embed plugin fallbacks
                if (downloadedFile == null && isFb) {
                    val mobileFb = resolvedUrl
                        .replace("://www.facebook.com", "://m.facebook.com")
                        .replace("://web.facebook.com", "://m.facebook.com")
                        .replace("://mbasic.facebook.com", "://m.facebook.com")
                    val fbRetry = tryYtDlp(
                        tempDir,
                        resolvedSpec.copy(url = mobileFb),
                        "best",
                        onProgress,
                        userAgent = MOBILE_UA
                    )
                    downloadedFile = fbRetry.file
                    if (!fbRetry.errorSummary.isNullOrBlank()) lastError = fbRetry.errorSummary

                    if (downloadedFile == null) {
                        val encoded = java.net.URLEncoder.encode(resolvedUrl, "UTF-8")
                        val embedUrl = "https://www.facebook.com/plugins/video.php?href=$encoded&show_text=false"
                        val embedRetry = tryYtDlp(
                            tempDir,
                            resolvedSpec.copy(url = embedUrl),
                            "best",
                            onProgress,
                            userAgent = VideoFormatFetcher.DESKTOP_UA
                        )
                        downloadedFile = embedRetry.file
                        if (!embedRetry.errorSummary.isNullOrBlank()) lastError = embedRetry.errorSummary
                    }
                }
            } else {
                lastError = LocalDownloaderApp.lastInitError?.takeIf { it.isNotBlank() }
                    ?.let { "Engine init failed: $it" }
                    ?: "Download engine could not initialize."
            }

            // 2. Fallback: native OkHttp direct extractor on device IP
            if (downloadedFile == null) {
                onProgress(18, "Scanning direct stream...")
                val direct = tryDirectHttpFallback(tempDir, resolvedUrl, onProgress)
                downloadedFile = direct.file
                if (downloadedFile == null && lastError.isNullOrBlank()) {
                    lastError = direct.errorSummary
                }
            }

            val finalTemp = downloadedFile
                ?: throw IllegalStateException(formatFriendlyError(lastError))

            val ext = finalTemp.extension.ifBlank { if (spec.isAudio) spec.ext else "mp4" }
            val savedResult = saveToPublicMediaStore(context, finalTemp, spec.isAudio, ext)
                ?: throw IllegalStateException("Could not save file to Gallery.")

            onProgress(100, "Saved")
            return savedResult
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun tryYtDlp(
        tempDir: File,
        spec: DownloadRequestSpec,
        selector: String,
        onProgress: (Int, String) -> Unit,
        userAgent: String? = null,
        extraYouTubeClients: String? = null,
        useAria2c: Boolean = false,
        forceIpMode: String? = null,
        cookiesFile: File? = null
    ): AttemptResult {
        return try {
            val lowerUrl = spec.url.lowercase()
            val isYouTube = lowerUrl.contains("youtube.com") || lowerUrl.contains("youtu.be")
            val isTikTok = lowerUrl.contains("tiktok.com")
            val isInstagram = lowerUrl.contains("instagram.com")
            val isPinterest = lowerUrl.contains("pinterest.") || lowerUrl.contains("pin.it")

            val referer = try {
                val u = java.net.URI(spec.url)
                if (u.scheme != null && u.host != null) "${u.scheme}://${u.host}/" else null
            } catch (_: Exception) {
                null
            }

            val request = YoutubeDLRequest(spec.url).apply {
                addOption("--no-playlist")
                addOption("--no-mtime")
                addOption("--no-warnings")
                addOption("--no-check-certificates")
                addOption("--geo-bypass")
                addOption("--concurrent-fragments", if (isYouTube) "6" else "10")
                addOption("--http-chunk-size", "10M")
                addOption("--buffer-size", "64K")
                when (forceIpMode) {
                    "ipv4" -> addOption("--force-ipv4")
                    "ipv6" -> addOption("--force-ipv6")
                    else -> if (!isYouTube) addOption("--force-ipv4")
                }
                addOption("--socket-timeout", "12")
                addOption("--retries", "2")
                addOption("--fragment-retries", "2")

                if (useAria2c && !isYouTube && !isTikTok && !isInstagram) {
                    addOption("--downloader", "libaria2c.so")
                    addOption(
                        "--downloader-args",
                        "aria2c:-x 16 -s 16 -k 1M --file-allocation=none --max-connection-per-server=16"
                    )
                }

                // Let yt-dlp use its native default client headers for YouTube, TikTok, Instagram, and Pinterest.
                // Pass --cookies when user optionally signed into YouTube to bypass carrier IP bot blocks.
                if (isYouTube) {
                    if (cookiesFile != null && cookiesFile.exists()) {
                        addOption("--cookies", cookiesFile.absolutePath)
                    }
                    if (!extraYouTubeClients.isNullOrBlank()) {
                        addOption("--extractor-args", "youtube:player_client=$extraYouTubeClients")
                    }
                } else if (!isTikTok && !isInstagram && !isPinterest) {
                    addOption("--user-agent", userAgent ?: VideoFormatFetcher.DESKTOP_UA)
                    referer?.let { addOption("--add-header", "Referer:$it") }
                }

                addOption("-f", selector)
                addOption("-o", "${tempDir.absolutePath}/%(title).70s.%(ext)s")
                if (spec.isAudio) {
                    addOption("-x")
                    addOption("--audio-format", spec.ext)
                    spec.audioQuality?.let { addOption("--audio-quality", it) }
                } else {
                    addOption("--merge-output-format", "mp4")
                }
            }

            YoutubeDL.getInstance().execute(request) { progress, _, _ ->
                val pct = progress.toInt().coerceIn(0, 99)
                onProgress(pct, "Downloading... $pct%")
            }

            val file = tempDir.listFiles()
                ?.filter { it.isFile && it.length() > 1024 }
                ?.maxByOrNull { it.lastModified() }

            AttemptResult(file = file, errorSummary = if (file == null) "Output file missing." else null)
        } catch (e: Exception) {
            val msg = e.localizedMessage?.lineSequence()?.firstOrNull { it.isNotBlank() }?.take(160)
            AttemptResult(file = null, errorSummary = msg)
        }
    }

    private fun tryDirectHttpFallback(
        tempDir: File,
        url: String,
        onProgress: (Int, String) -> Unit
    ): AttemptResult {
        val candidateUrls = mutableListOf<String>()
        var pageTitle = "local_downloader_${System.currentTimeMillis()}"

        val patterns = listOf(
            Regex("""\\?"browser_native_hd_url\\?"\s*:\s*\\?"([^"\\]+(?:\\.[^"\\]+)*)\\?""""),
            Regex("""\\?"playable_url_quality_hd\\?"\s*:\s*\\?"([^"\\]+(?:\\.[^"\\]+)*)\\?""""),
            Regex("""\\?"hd_src_no_ratelimit\\?"\s*:\s*\\?"([^"\\]+(?:\\.[^"\\]+)*)\\?""""),
            Regex("""\\?"hd_src\\?"\s*:\s*\\?"([^"\\]+(?:\\.[^"\\]+)*)\\?""""),
            Regex("""\\?"browser_native_sd_url\\?"\s*:\s*\\?"([^"\\]+(?:\\.[^"\\]+)*)\\?""""),
            Regex("""\\?"playable_url\\?"\s*:\s*\\?"([^"\\]+(?:\\.[^"\\]+)*)\\?""""),
            Regex("""\\?"sd_src_no_ratelimit\\?"\s*:\s*\\?"([^"\\]+(?:\\.[^"\\]+)*)\\?""""),
            Regex("""\\?"sd_src\\?"\s*:\s*\\?"([^"\\]+(?:\\.[^"\\]+)*)\\?""""),
            Regex("""\\?"progressive_url\\?"\s*:\s*\\?"([^"\\]+(?:\\.[^"\\]+)*)\\?""""),
            Regex("""\\?"downloadAddr\\?"\s*:\s*\\?"([^"\\]+(?:\\.[^"\\]+)*)\\?""""),
            Regex("""\\?"playAddr\\?"\s*:\s*\\?"([^"\\]+(?:\\.[^"\\]+)*)\\?""""),
            Regex("""\\?"video_url\\?"\s*:\s*\\?"([^"\\]+(?:\\.[^"\\]+)*)\\?""""),
            Regex("""\\?"contentUrl\\?"\s*:\s*\\?"(https?:[^"\\]+\.mp4[^"\\]*)\\?"""", RegexOption.IGNORE_CASE),
            Regex("""(https?://v[0-9]*\.pinimg\.com/videos/[^"'\s\\]+\.mp4)""", RegexOption.IGNORE_CASE),
            Regex("""<BaseURL>([^<]+\.mp4[^<]*)</BaseURL>""", RegexOption.IGNORE_CASE),
            Regex("""property=["']og:video:secure_url["'][^>]*content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""property=["']og:video["'][^>]*content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<video[^>]*src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        )

        var lastHtml = ""
        var fetchedAnyHtml = false

        if (url.substringBefore('?').endsWith(".mp4", ignoreCase = true) ||
            url.substringBefore('?').endsWith(".webm", ignoreCase = true)
        ) {
            candidateUrls.add(url)
        }

        fun extractFromHtml(rawHtml: String) {
            fetchedAnyHtml = true
            lastHtml = rawHtml
            val normalizedHtml = rawHtml
                .replace("\\u003C", "<", ignoreCase = true)
                .replace("\\u003E", ">", ignoreCase = true)

            Regex("""property=["']og:title["'][^>]*content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(rawHtml)?.groupValues?.get(1)?.let {
                    if (pageTitle.startsWith("local_downloader_")) {
                        pageTitle = decodeEntities(it).take(60)
                    }
                }

            for (pattern in patterns) {
                pattern.findAll(normalizedHtml).forEach { match ->
                    val cleaned = unescapeUrl(match.groupValues[1])
                    if (cleaned.startsWith("http") && !cleaned.contains(".m3u8") && !candidateUrls.contains(cleaned)) {
                        candidateUrls.add(cleaned)
                    }
                }
            }

            Regex(""""video_versions"\s*:\s*\[([^\]]+)\]""").findAll(normalizedHtml).forEach { blockMatch ->
                Regex(""""url"\s*:\s*"([^"]+)"""").find(blockMatch.groupValues[1])?.let { urlMatch ->
                    val cleaned = unescapeUrl(urlMatch.groupValues[1])
                    if (cleaned.startsWith("http") && !cleaned.contains(".m3u8") && !candidateUrls.contains(cleaned)) {
                        candidateUrls.add(cleaned)
                    }
                }
            }
        }

        if (candidateUrls.isEmpty()) {
            fetchPageHtml(url, VideoFormatFetcher.DESKTOP_UA)?.let { extractFromHtml(it) }
        }
        if (candidateUrls.isEmpty()) {
            fetchPageHtml(url, MOBILE_UA)?.let { extractFromHtml(it) }
        }
        if (candidateUrls.isEmpty() &&
            (url.contains("facebook.com", ignoreCase = true) || url.contains("fb.watch", ignoreCase = true))
        ) {
            val mobileUrl = url
                .replace("://www.facebook.com", "://m.facebook.com")
                .replace("://web.facebook.com", "://m.facebook.com")
            if (mobileUrl != url) {
                fetchPageHtml(mobileUrl, MOBILE_UA)?.let { extractFromHtml(it) }
            }
            if (candidateUrls.isEmpty()) {
                val encoded = try { java.net.URLEncoder.encode(url, "UTF-8") } catch (_: Exception) { "" }
                if (encoded.isNotBlank()) {
                    fetchPageHtml(
                        "https://www.facebook.com/plugins/video.php?href=$encoded&show_text=false",
                        VideoFormatFetcher.DESKTOP_UA
                    )?.let { extractFromHtml(it) }
                }
            }
        }

        if (!fetchedAnyHtml && candidateUrls.isEmpty()) {
            return AttemptResult(null, "Could not open page.")
        }

        val html = lastHtml

        val referer = try {
            val u = java.net.URI(url)
            if (u.scheme != null && u.host != null) "${u.scheme}://${u.host}/" else null
        } catch (_: Exception) {
            null
        }

        for (mediaUrl in candidateUrls.take(8)) {
            val file = downloadStreamToFile(mediaUrl, tempDir, pageTitle, onProgress, referer)
            if (file != null) return AttemptResult(file = file)
        }

        val lowerHtml = html.lowercase()
        val reason = if (lowerHtml.contains("login") && lowerHtml.contains("password")) {
            "This video requires login."
        } else {
            "No downloadable video found at this link."
        }
        return AttemptResult(null, reason)
    }

    private fun formatFriendlyError(raw: String?): String {
        val msg = raw.orEmpty().trim()
        val lower = msg.lowercase()
        return when {
            lower.contains("not a bot") ->
                "YouTube needs verification on this IP. Tap Sign in YouTube or turn on WARP (1.1.1.1)."
            lower.contains("private") -> "This video is private or restricted."
            lower.contains("login") || lower.contains("sign in") ->
                "This link requires login to access."
            lower.contains("no video formats found") ->
                "No downloadable video formats found."
            lower.contains("http error 403") -> "Access blocked by site (HTTP 403)."
            lower.contains("http error 404") -> "Video not found or removed (404)."
            msg.isNotBlank() -> msg.take(140)
            else -> "No downloadable video found at this link."
        }
    }

    private fun fetchPageHtml(url: String, userAgent: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "none")
                .header("Upgrade-Insecure-Requests", "1")
                .build()
            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                res.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun downloadStreamToFile(
        mediaUrl: String,
        tempDir: File,
        title: String,
        onProgress: (Int, String) -> Unit,
        referer: String? = null
    ): File? {
        return try {
            val reqBuilder = Request.Builder()
                .url(mediaUrl)
                .header("User-Agent", MOBILE_UA)
                .header("Accept", "video/mp4,video/*,*/*;q=0.5")
            if (!referer.isNullOrBlank()) {
                reqBuilder.header("Referer", referer)
            }
            val req = reqBuilder.build()

            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return null
                val contentType = res.header("Content-Type").orEmpty().lowercase()
                if (contentType.startsWith("text/") || contentType.contains("json")) return null

                val body = res.body ?: return null
                val totalBytes = body.contentLength()
                val safeTitle = title.replace(Regex("[^a-zA-Z0-9\\s_-]"), "").trim().ifBlank {
                    "video_${System.currentTimeMillis()}"
                }
                val ext = if (contentType.contains("webm")) "webm" else "mp4"
                val outFile = File(tempDir, "$safeTitle.$ext")

                body.byteStream().use { input ->
                    FileOutputStream(outFile).use { output ->
                        val buffer = ByteArray(128 * 1024)
                        var read: Int
                        var downloaded = 0L
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0) {
                                val pct = ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 99)
                                onProgress(pct, "Downloading... $pct%")
                            }
                        }
                    }
                }

                if (outFile.exists() && outFile.length() > 4096) outFile else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun unescapeUrl(raw: String): String {
        return decodeEntities(
            raw.replace("\\/", "/")
                .replace("\\u0026", "&")
                .replace("\\u003d", "=")
                .replace("\\u0025", "%")
                .replace("\\u002f", "/")
        ).trim()
    }

    private fun decodeEntities(input: String): String {
        return input.replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
    }

    private fun saveToPublicMediaStore(
        context: Context,
        sourceFile: File,
        isAudio: Boolean,
        ext: String
    ): SavedMediaResult? {
        val cleanName = sourceFile.nameWithoutExtension
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .take(80)
            .ifBlank { "local_downloader_${System.currentTimeMillis()}" }
        val finalDisplayName = "$cleanName.$ext"

        val mimeType = when (ext.lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "webm" -> if (isAudio) "audio/webm" else "video/webm"
            else -> "video/mp4"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = if (isAudio) {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }

            val relativeDir = if (isAudio) {
                "${Environment.DIRECTORY_MUSIC}/local downloader"
            } else {
                "${Environment.DIRECTORY_MOVIES}/local downloader"
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, finalDisplayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val resolver = context.contentResolver
            val itemUri = resolver.insert(collection, values) ?: return null

            return try {
                resolver.openOutputStream(itemUri)?.use { out ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(out, 128 * 1024)
                    }
                } ?: return null

                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(itemUri, values, null, null)
                SavedMediaResult(displayName = finalDisplayName, contentUri = itemUri.toString())
            } catch (_: Exception) {
                resolver.delete(itemUri, null, null)
                null
            }
        } else {
            val publicDir = File(
                Environment.getExternalStoragePublicDirectory(
                    if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
                ),
                "local downloader"
            )
            if (!publicDir.exists()) publicDir.mkdirs()
            val destFile = File(publicDir, finalDisplayName)
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(destFile).use { out ->
                    input.copyTo(out, 128 * 1024)
                }
            }
            MediaScannerConnection.scanFile(
                context,
                arrayOf(destFile.absolutePath),
                arrayOf(mimeType),
                null
            )
            val fileUri = try {
                androidx.core.content.FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    destFile
                ).toString()
            } catch (_: Exception) {
                android.net.Uri.fromFile(destFile).toString()
            }
            return SavedMediaResult(displayName = destFile.name, contentUri = fileUri)
        }
    }
}
