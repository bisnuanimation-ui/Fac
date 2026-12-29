package com.localdownloader.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object VideoDownloadEngine {

    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    @Volatile
    private var ytdlpForceUpdated = false

    private val httpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply {
            maxRequests = 40
            maxRequestsPerHost = 16
        })
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    data class DownloadRequestSpec(
        val url: String,
        val formatSelector: String,
        val isAudio: Boolean,
        val ext: String,
        val audioQuality: String? = null,
        val jobKey: String? = null
    )

    data class SavedMediaResult(
        val displayName: String,
        val contentUri: String
    )

    private data class AttemptResult(
        val file: File?,
        val errorSummary: String? = null,
        val isNetworkError: Boolean = false
    )

    fun isNetworkConnected(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val active = cm.activeNetwork
                val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
                if (activeCaps != null && activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    return true
                }
                @Suppress("DEPRECATION")
                val anyNet = cm.allNetworks.any { net ->
                    val caps = cm.getNetworkCapabilities(net)
                    caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                }
                if (anyNet) return true
                false
            } else {
                @Suppress("DEPRECATION")
                cm.activeNetworkInfo?.isConnected == true
            }
        } catch (_: Exception) {
            true
        }
    }

    private fun hasUsableIpv6(): Boolean {
        return try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return false
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is java.net.Inet6Address &&
                        !addr.isLoopbackAddress &&
                        !addr.isLinkLocalAddress &&
                        !addr.isSiteLocalAddress &&
                        !addr.isMulticastAddress
                    ) {
                        val host = addr.hostAddress.orEmpty().lowercase()
                        // Skip ULA (fc00::/7) private addresses
                        if (!host.startsWith("fc") && !host.startsWith("fd")) {
                            return true
                        }
                    }
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun isIpv6OnlyUnreachableError(raw: String?): Boolean {
        val lower = raw.orEmpty().lowercase()
        return lower.contains("network is unreachable") ||
            lower.contains("cannot assign requested address") ||
            lower.contains("address family not supported")
    }

    fun isOfflineOrNetworkMessage(context: Context, errorMsg: String?): Boolean {
        if (!isNetworkConnected(context)) return true
        val lower = errorMsg.orEmpty().lowercase()
        if (lower.contains("offline")) return true
        if (lower.contains("429") || lower.contains("not a bot") ||
            lower.contains("format") || lower.contains("403") ||
            lower.contains("404") || lower.contains("private") ||
            lower.contains("login") || lower.contains("sign in")
        ) {
            return false
        }
        return lower.contains("unable to resolve host") ||
            lower.contains("unknownhostexception") ||
            lower.contains("temporary failure in name resolution") ||
            lower.contains("no address associated")
    }

    private fun getRemovableAppExternalBase(context: Context): File? {
        return try {
            val dirs = context.getExternalFilesDirs(null)
            // dirs[0] is primary emulated phone storage; dirs[1+] are removable SD cards
            dirs.drop(1).firstOrNull { dir ->
                dir != null && Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED
            }
        } catch (_: Exception) {
            null
        }
    }

    fun getJobDirectory(context: Context, jobKey: String): File {
        val safeKey = jobKey.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(32)
            .ifBlank { "job_${System.currentTimeMillis()}" }
        // Always stage temp downloads inside internal app storage so yt-dlp/ffmpeg never fail
        // on removable SD card restrictions; completed files move straight to the SD Card folder.
        return File(File(context.filesDir, "resumable_jobs"), safeKey).apply { mkdirs() }
    }

    fun deleteJobCache(context: Context, jobKey: String) {
        val safeKey = jobKey.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(32)
        try {
            val internalDir = File(File(context.filesDir, "resumable_jobs"), safeKey)
            if (internalDir.exists()) internalDir.deleteRecursively()
        } catch (_: Exception) {
        }
        try {
            val extBase = getRemovableAppExternalBase(context)
            if (extBase != null) {
                val extDir = File(File(extBase, "resumable_jobs"), safeKey)
                if (extDir.exists()) extDir.deleteRecursively()
            }
        } catch (_: Exception) {
        }
    }

    fun executeDownload(
        context: Context,
        spec: DownloadRequestSpec,
        onProgress: (percent: Int, message: String) -> Unit
    ): String = executeDownloadWithUri(context, spec, onProgress).displayName

    private val ALLOWED_VIDEO_EXTENSIONS = setOf(
        "mp4", "mkv", "webm", "mov", "m4v", "3gp", "avi", "ts", "flv"
    )
    private val ALLOWED_AUDIO_EXTENSIONS = setOf(
        "mp3", "m4a", "webm", "opus", "ogg", "wav", "flac", "aac"
    )
    private val BLOCKED_EXTENSIONS = setOf(
        "txt", "part", "aria2", "ytdl", "json", "html", "htm", "xml",
        "vtt", "srt", "ass", "info", "temp", "tmp", "log", "cookie"
    )

    private fun isValidMediaOutputFile(file: File, isAudio: Boolean): Boolean {
        if (!file.isFile || file.length() <= 8192L) return false
        val nameLower = file.name.lowercase()
        if (nameLower.startsWith("yt_cookies") ||
            nameLower.contains("session_work") ||
            nameLower.contains("cookies_work")
        ) {
            return false
        }
        val ext = file.extension.lowercase()
        if (ext.isBlank() || ext in BLOCKED_EXTENSIONS) return false
        val allowed = if (isAudio) ALLOWED_AUDIO_EXTENSIONS else ALLOWED_VIDEO_EXTENSIONS
        if (ext !in allowed) return false

        // Sniff first bytes to reject disguised text/cookie/HTML/JSON error files
        return try {
            val head = ByteArray(64)
            val read = FileInputStream(file).use { it.read(head) }
            if (read <= 0) return false
            val prefix = String(head, 0, read, Charsets.UTF_8).trimStart().lowercase()
            if (prefix.startsWith("# netscape") ||
                prefix.startsWith("<!doctype") ||
                prefix.startsWith("<html") ||
                prefix.startsWith("error:") ||
                prefix.startsWith("{\"error")
            ) {
                false
            } else {
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun mimeTypeForMedia(ext: String, isAudio: Boolean): String = when (ext.lowercase()) {
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "opus" -> "audio/opus"
        "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        "flac" -> "audio/flac"
        "aac" -> "audio/aac"
        "mkv" -> "video/x-matroska"
        "mov" -> "video/quicktime"
        "3gp" -> "video/3gpp"
        "avi" -> "video/x-msvideo"
        "webm" -> if (isAudio) "audio/webm" else "video/webm"
        else -> if (isAudio) "audio/mp4" else "video/mp4"
    }

    fun executeDownloadWithUri(
        context: Context,
        spec: DownloadRequestSpec,
        onProgress: (percent: Int, message: String) -> Unit
    ): SavedMediaResult {
        val jobKey = spec.jobKey ?: DownloadHistoryManager.computeJobKey(
            spec.url,
            spec.formatSelector,
            spec.isAudio,
            spec.ext
        )
        val tempDir = getJobDirectory(context, jobKey)
        var ytCookiesFile: File? = null
        var completedSuccessfully = false
        var keepPartialForResume = false

        try {
            // Remove any leftover cookie/text artifacts from older app versions inside resumable_jobs
            try {
                tempDir.listFiles()?.forEach { f ->
                    val n = f.name.lowercase()
                    if (f.isFile && (n.endsWith(".txt") || n.contains("yt_cookies"))) {
                        f.delete()
                    }
                }
            } catch (_: Exception) {
            }

            if (!isNetworkConnected(context)) {
                keepPartialForResume = true
                throw IOException("Offline: Waiting for internet connection to resume.")
            }

            onProgress(4, "Preparing fast download...")
            val canonicalInput = VideoFormatFetcher.canonicalizeYouTubeUrl(spec.url)
            val isInputYt = VideoFormatFetcher.isYouTubeUrl(canonicalInput)
            val needsRedirectResolve = !isInputYt && (
                canonicalInput.contains("/share/", ignoreCase = true) ||
                    canonicalInput.contains("fb.watch", ignoreCase = true) ||
                    canonicalInput.contains("vm.tiktok.com", ignoreCase = true) ||
                    canonicalInput.contains("vt.tiktok.com", ignoreCase = true) ||
                    canonicalInput.contains("pin.it", ignoreCase = true) ||
                    canonicalInput.contains("t.co/", ignoreCase = true) ||
                    canonicalInput.contains("redd.it", ignoreCase = true) ||
                    canonicalInput.contains("dai.ly", ignoreCase = true)
                )
            val resolvedUrl = if (needsRedirectResolve) {
                VideoFormatFetcher.resolveRedirectUrl(canonicalInput)
            } else {
                canonicalInput
            }

            if (resolvedUrl.contains("pinterest.com/signup", ignoreCase = true) ||
                resolvedUrl.contains("auth_gate=1", ignoreCase = true)
            ) {
                throw IllegalStateException("Paste a Pinterest video pin link (pin.it/... or pinterest.com/pin/...), not the signup page.")
            }
            val resolvedSpec = spec.copy(url = resolvedUrl, jobKey = jobKey)

            var downloadedFile: File? = null
            var lastError: String? = null
            var sawNetworkDrop = false

            val lowerUrl = resolvedUrl.lowercase()
            val isFb = lowerUrl.contains("facebook.com") || lowerUrl.contains("fb.watch")
            val isYt = VideoFormatFetcher.isYouTubeUrl(resolvedUrl)
            ytCookiesFile = if (isYt) YouTubeCookieStore.createWorkingCookieCopy(context, jobKey) else null

            // 1. Primary: embedded yt-dlp 0.18.1 engine (with QuickJS JS runtime) on device IP with --continue
            val qjsPath = try {
                java.io.File(context.applicationInfo.nativeLibraryDir, "libqjs.so")
                    .takeIf { it.exists() && it.canExecute() }
                    ?.absolutePath
            } catch (_: Exception) {
                null
            }
            if (LocalDownloaderApp.ensureEngineReady(context)) {
                val primarySelector = if (isYt) {
                    if (resolvedSpec.isAudio) {
                        "ba/b"
                    } else {
                        // Ensure flexible bv*+ba/b fallback is always present so YouTube never fails on missing ext/height
                        val s = resolvedSpec.formatSelector.trim()
                        if (s.contains("bv*+ba/b")) s else "$s/bv*+ba/b"
                    }
                } else {
                    resolvedSpec.formatSelector
                }
                // For YouTube without cookies, prefer android_vr,ios first (works on most carrier IPv4 phones
                // without triggering web bot-checks). Avoid forcing GitHub ejs fetch on the first pass for speed.
                val firstYtClient = when {
                    !isYt -> null
                    ytCookiesFile != null -> "mweb,web_safari"
                    else -> "android_vr,ios"
                }
                val first = tryYtDlp(
                    tempDir,
                    resolvedSpec,
                    primarySelector,
                    onProgress,
                    extraYouTubeClients = firstYtClient,
                    useAria2c = LocalDownloaderApp.isAria2cReady() && !isFb && !isYt,
                    cookiesFile = ytCookiesFile,
                    quickJsPath = qjsPath,
                    useEjsRemote = false
                )
                downloadedFile = first.file
                lastError = first.errorSummary
                if (first.isNetworkError) sawNetworkDrop = true

                if (downloadedFile == null && !isNetworkConnected(context)) {
                    keepPartialForResume = true
                    throw IOException("Internet disconnected. Partial download saved to resume.")
                }

                // Fallback preferring HD MP4 / best merged stream with native yt-dlp (--continue kept active!)
                if (downloadedFile == null && !resolvedSpec.isAudio && !isYt) {
                    onProgress(12, if (isFb) "Trying Facebook HD stream..." else "Trying turbo MP4 stream...")
                    val second = tryYtDlp(
                        tempDir,
                        resolvedSpec,
                        if (isFb) "hd/bestvideo[ext=mp4]+bestaudio[ext=m4a]/bestvideo+bestaudio/best[ext=mp4]/sd/best" else "best[ext=mp4]/bestvideo+bestaudio/best",
                        onProgress,
                        useAria2c = false,
                        forceIpMode = "auto"
                    )
                    downloadedFile = second.file
                    if (!second.errorSummary.isNullOrBlank()) lastError = second.errorSummary
                    if (second.isNetworkError) sawNetworkDrop = true
                } else if (downloadedFile == null && resolvedSpec.isAudio && !isYt) {
                    onProgress(12, "Retrying audio download...")
                    val second = tryYtDlp(
                        tempDir,
                        resolvedSpec,
                        "bestaudio/best",
                        onProgress,
                        useAria2c = false,
                        forceIpMode = "auto"
                    )
                    downloadedFile = second.file
                    if (!second.errorSummary.isNullOrBlank()) lastError = second.errorSummary
                    if (second.isNetworkError) sawNetworkDrop = true
                }

                // Fast native InnerTube rescue BEFORE hammering multiple yt-dlp clients (prevents IP rate-limit/bot escalation)
                if (downloadedFile == null && isYt && isNetworkConnected(context)) {
                    onProgress(14, "Trying direct YouTube stream...")
                    val requestedHeight = Regex("""height<=(\d+)""").find(resolvedSpec.formatSelector)
                        ?.groupValues?.get(1)?.toIntOrNull() ?: 720
                    val directEarly = YouTubeInnerTubeExtractor.extractBestDirectStream(
                        context = context,
                        videoUrlOrId = resolvedUrl,
                        isAudio = resolvedSpec.isAudio,
                        targetHeight = requestedHeight
                    )
                    if (directEarly != null) {
                        val directEarlyRes = downloadStreamResumableOrParallel(
                            mediaUrl = directEarly.url,
                            tempDir = tempDir,
                            title = directEarly.title,
                            onProgress = onProgress,
                            referer = "https://www.youtube.com/",
                            customUserAgent = directEarly.userAgent,
                            forcedExt = directEarly.ext,
                            knownTotalBytes = directEarly.contentLength
                        )
                        if (directEarlyRes.file != null) {
                            downloadedFile = directEarlyRes.file
                        } else if (lastError.isNullOrBlank()) {
                            lastError = directEarlyRes.errorSummary
                        }
                    }
                }

                // YouTube focused multi-client fallbacks (android_vr always tried on IPv4 too, no unnecessary hammering on bot/429)
                if (downloadedFile == null && isYt && isNetworkConnected(context)) {
                    val ytFallbackSelector = if (resolvedSpec.isAudio) "ba/b" else "bv*+ba/b"
                    val canUseIpv6 = hasUsableIpv6()
                    val clientOrder = if (ytCookiesFile != null) {
                        buildList {
                            add(Triple("web_safari", null, ytCookiesFile))
                            add(Triple("tv", null, ytCookiesFile))
                            add(Triple("android_vr", null, null))
                            if (canUseIpv6) {
                                add(Triple("ios", "ipv6", null))
                                add(Triple("android_vr", "ipv6", null))
                            }
                            add(Triple("ios", null, null))
                        }
                    } else {
                        buildList {
                            add(Triple("tv_simply", null, null))
                            add(Triple("ios,web_safari", null, null))
                            add(Triple("android_vr", null, null))
                            if (canUseIpv6) {
                                add(Triple("android_vr", "ipv6", null))
                                add(Triple("web_safari", "ipv6", null))
                            }
                            add(Triple("tv", null, null))
                        }
                    }
                    var consecutiveBlocks = if (isRateLimitError(lastError)) 1 else 0
                    for ((client, ipMode, cookieForAttempt) in clientOrder) {
                        if (downloadedFile != null || !isNetworkConnected(context)) break
                        if (consecutiveBlocks >= 2) break
                        try { Thread.sleep(650L) } catch (_: InterruptedException) { break }
                        val clientLabel = client ?: "default"
                        onProgress(16, "Fetching stream ($clientLabel)...")
                        val attempt = tryYtDlp(
                            tempDir,
                            resolvedSpec,
                            ytFallbackSelector,
                            onProgress,
                            extraYouTubeClients = client,
                            forceIpMode = ipMode,
                            cookiesFile = cookieForAttempt,
                            quickJsPath = qjsPath,
                            useEjsRemote = false
                        )
                        downloadedFile = attempt.file
                        val isIpv6Unreachable = ipMode == "ipv6" && isIpv6OnlyUnreachableError(attempt.errorSummary)
                        if (!attempt.errorSummary.isNullOrBlank() && !isIpv6Unreachable) {
                            lastError = attempt.errorSummary
                        }
                        if (attempt.isNetworkError && !isIpv6Unreachable) sawNetworkDrop = true
                        if (downloadedFile == null && isRateLimitError(attempt.errorSummary)) {
                            consecutiveBlocks++
                        } else if (downloadedFile == null && !isIpv6Unreachable) {
                            consecutiveBlocks = 0
                        }
                    }
                }

                // If extractor failed due to outdated yt-dlp (site changes, 403, 429, [generic], or format unavailable), update once and retry
                val shouldUpdateRetry = isNetworkConnected(context) && lastError?.let {
                    it.contains("cannot parse data", ignoreCase = true) ||
                        it.contains("403", ignoreCase = true) ||
                        it.contains("429", ignoreCase = true) ||
                        it.contains("too many requests", ignoreCase = true) ||
                        it.contains("[generic]", ignoreCase = true) ||
                        it.contains("unable to extract", ignoreCase = true) ||
                        it.contains("sign in", ignoreCase = true) ||
                        it.contains("format", ignoreCase = true)
                } == true

                if (downloadedFile == null && shouldUpdateRetry && !ytdlpForceUpdated) {
                    ytdlpForceUpdated = true
                    onProgress(18, "Updating platform extractor...")
                    try {
                        YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.NIGHTLY)
                    } catch (_: Exception) {
                        try {
                            YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)
                        } catch (_: Exception) {
                        }
                    }
                    try { Thread.sleep(600L) } catch (_: InterruptedException) { }
                    // Retry with freshly updated yt-dlp default client rotation + QuickJS runtime
                    val updatedRetry = tryYtDlp(
                        tempDir,
                        resolvedSpec,
                        if (resolvedSpec.isAudio) "ba/b" else "bv*+ba/b",
                        onProgress,
                        extraYouTubeClients = null,
                        cookiesFile = ytCookiesFile,
                        quickJsPath = qjsPath,
                        useEjsRemote = isYt && qjsPath != null
                    )
                    downloadedFile = updatedRetry.file
                    if (!updatedRetry.errorSummary.isNullOrBlank()) lastError = updatedRetry.errorSummary
                    if (updatedRetry.isNetworkError) sawNetworkDrop = true
                }

                // Final YouTube safety net: omit -f completely so yt-dlp picks any playable format automatically
                if (downloadedFile == null && isYt && isNetworkConnected(context) &&
                    lastError?.contains("format", ignoreCase = true) == true
                ) {
                    onProgress(19, "Trying best available format...")
                    val autoFormatAttempt = tryYtDlp(
                        tempDir,
                        resolvedSpec,
                        selector = null,
                        onProgress = onProgress,
                        extraYouTubeClients = if (ytCookiesFile != null) "web_safari,ios" else "ios,web_safari",
                        cookiesFile = ytCookiesFile,
                        quickJsPath = qjsPath,
                        useEjsRemote = qjsPath != null
                    )
                    downloadedFile = autoFormatAttempt.file
                    if (!autoFormatAttempt.errorSummary.isNullOrBlank()) lastError = autoFormatAttempt.errorSummary
                    if (autoFormatAttempt.isNetworkError) sawNetworkDrop = true
                }

                // Facebook mobile & embed plugin fallbacks
                if (downloadedFile == null && isFb && isNetworkConnected(context)) {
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
                    if (fbRetry.isNetworkError) sawNetworkDrop = true

                    if (downloadedFile == null && isNetworkConnected(context)) {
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
                        if (embedRetry.isNetworkError) sawNetworkDrop = true
                    }
                }
            } else {
                lastError = LocalDownloaderApp.lastInitError?.takeIf { it.isNotBlank() }
                    ?.let { "Engine init failed: $it" }
                    ?: "Download engine could not initialize."
            }

            // 2. Fast native Kotlin YouTube InnerTube fallback (0.3s API call + 6x parallel turbo download!)
            if (downloadedFile == null && isYt && isNetworkConnected(context)) {
                onProgress(20, "Using fast direct YouTube stream...")
                val requestedHeight = Regex("""height<=(\d+)""").find(resolvedSpec.formatSelector)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: 720
                val directYt = YouTubeInnerTubeExtractor.extractBestDirectStream(
                    context = context,
                    videoUrlOrId = resolvedUrl,
                    isAudio = resolvedSpec.isAudio,
                    targetHeight = requestedHeight
                )
                if (directYt != null) {
                    val directRes = downloadStreamResumableOrParallel(
                        mediaUrl = directYt.url,
                        tempDir = tempDir,
                        title = directYt.title,
                        onProgress = onProgress,
                        referer = "https://www.youtube.com/",
                        customUserAgent = directYt.userAgent,
                        forcedExt = directYt.ext,
                        knownTotalBytes = directYt.contentLength
                    )
                    if (directRes.file != null) {
                        downloadedFile = directRes.file
                    } else if (lastError.isNullOrBlank()) {
                        lastError = directRes.errorSummary
                    }
                }
            }

            // 3. Fallback: high-speed multi-connection / resumable HTTP direct extractor on device IP (non-YouTube)
            if (downloadedFile == null && !isYt && isNetworkConnected(context)) {
                onProgress(18, "Scanning direct stream...")
                val direct = tryDirectHttpFallback(tempDir, resolvedUrl, onProgress)
                downloadedFile = direct.file
                if (direct.isNetworkError) sawNetworkDrop = true
                if (downloadedFile == null && lastError.isNullOrBlank()) {
                    lastError = direct.errorSummary
                }
            }

            val finalTemp = downloadedFile?.takeIf { isValidMediaOutputFile(it, spec.isAudio) }
            if (finalTemp == null) {
                val isOnlineNow = isNetworkConnected(context)
                val hasPartialData = tempDir.listFiles()?.any {
                    it.isFile &&
                        it.length() > 8192L &&
                        !it.name.endsWith(".txt", ignoreCase = true) &&
                        !it.name.lowercase().contains("cookie") &&
                        (it.name.endsWith(".part", ignoreCase = true) || isValidMediaOutputFile(it, spec.isAudio))
                } == true
                if (!isOnlineNow || hasPartialData) {
                    keepPartialForResume = true
                }
                throw IllegalStateException(formatFriendlyError(lastError, isOnlineNow))
            }

            val ext = finalTemp.extension.lowercase().ifBlank { if (spec.isAudio) spec.ext else "mp4" }
            var savedToSd = false
            var sdFallbackReason: String? = null
            val savedResult = if (DownloadPrefs.isSdCardReady(context)) {
                val (sdSaved, err) = saveToSdCardTreeWithReason(context, finalTemp, spec.isAudio, ext)
                if (sdSaved != null) {
                    savedToSd = true
                    sdSaved
                } else {
                    sdFallbackReason = err
                    saveToPublicMediaStore(context, finalTemp, spec.isAudio, ext)
                }
            } else {
                saveToPublicMediaStore(context, finalTemp, spec.isAudio, ext)
            } ?: throw IllegalStateException("Could not save file to storage.")

            completedSuccessfully = true
            val savedLabel = when {
                savedToSd -> "Saved to ${DownloadPrefs.getStorageSummaryLabel(context)}"
                sdFallbackReason != null -> "Saved to Phone (SD error: $sdFallbackReason)"
                else -> "Saved to Phone Storage"
            }
            onProgress(100, savedLabel)
            return savedResult
        } finally {
            YouTubeCookieStore.cleanupWorkingCookieCopy(ytCookiesFile)
            // ONLY wipe temporary files when completed or when no partial/network resume state exists
            if (completedSuccessfully || (!keepPartialForResume && isNetworkConnected(context))) {
                tempDir.deleteRecursively()
            }
        }
    }

    private fun tryYtDlp(
        tempDir: File,
        spec: DownloadRequestSpec,
        selector: String?,
        onProgress: (Int, String) -> Unit,
        userAgent: String? = null,
        extraYouTubeClients: String? = null,
        useAria2c: Boolean = false,
        forceIpMode: String? = null,
        cookiesFile: File? = null,
        quickJsPath: String? = null,
        useEjsRemote: Boolean = false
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

            val isFacebook = lowerUrl.contains("facebook.com") || lowerUrl.contains("fb.watch")
            val request = YoutubeDLRequest(spec.url).apply {
                addOption("--no-playlist")
                addOption("--no-mtime")
                addOption("--no-warnings")
                addOption("--no-write-info-json")
                addOption("--no-write-description")
                addOption("--no-write-comments")
                addOption("--no-write-thumbnail")
                addOption("--no-check-certificates")
                addOption("--geo-bypass")
                // Resume any previously half-downloaded fragments or .part files automatically
                addOption("--continue")
                addOption("--concurrent-fragments", if (isYouTube) "6" else if (isFacebook) "8" else "12")
                if (!isYouTube) {
                    // Chunked range requests trigger YouTube bot/429 throttling on flagged IPs
                    addOption("--http-chunk-size", "16M")
                }
                addOption("--buffer-size", "512K")
                when (forceIpMode) {
                    "ipv4" -> addOption("--force-ipv4")
                    "ipv6" -> addOption("--force-ipv6")
                    else -> Unit
                }
                if (isYouTube && !quickJsPath.isNullOrBlank()) {
                    addOption("--js-runtimes", "quickjs:$quickJsPath")
                    if (useEjsRemote) {
                        addOption("--remote-components", "ejs:github")
                    }
                }
                addOption("--socket-timeout", "20")
                addOption("--retries", "5")
                addOption("--fragment-retries", "5")

                if (useAria2c && !isYouTube && !isFacebook && !isTikTok && !isInstagram) {
                    addOption("--downloader", "libaria2c.so")
                    addOption(
                        "--downloader-args",
                        "aria2c:-c -x 16 -s 16 -j 16 -k 512K --min-split-size=512K --file-allocation=none --max-connection-per-server=16 --auto-file-renaming=false --allow-overwrite=true --connect-timeout=12 --timeout=30 --max-tries=5 --retry-wait=1"
                    )
                }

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

                if (!selector.isNullOrBlank()) {
                    addOption("-f", selector)
                }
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
                onProgress(pct, "Fast downloading... $pct%")
            }

            // Strictly select only genuine completed video/audio files — never cookies, .txt, .part, or metadata
            val file = tempDir.listFiles()
                ?.filter { isValidMediaOutputFile(it, spec.isAudio) }
                ?.maxByOrNull { it.lastModified() }

            AttemptResult(file = file, errorSummary = if (file == null) "Output file missing." else null)
        } catch (e: Exception) {
            val msg = e.localizedMessage?.lineSequence()?.firstOrNull { it.isNotBlank() }?.take(160)
            val lower = msg.orEmpty().lowercase()
            // Gracefully retry without --js-runtimes / --remote-components if an older yt-dlp rejects those flags
            if ((quickJsPath != null || useEjsRemote) &&
                (lower.contains("no such option") && (lower.contains("js-runtimes") || lower.contains("remote-components")))
            ) {
                return tryYtDlp(
                    tempDir = tempDir,
                    spec = spec,
                    selector = selector,
                    onProgress = onProgress,
                    userAgent = userAgent,
                    extraYouTubeClients = extraYouTubeClients,
                    useAria2c = useAria2c,
                    forceIpMode = forceIpMode,
                    cookiesFile = cookiesFile,
                    quickJsPath = null,
                    useEjsRemote = false
                )
            }
            val netErr = e is IOException ||
                lower.contains("resolve host") ||
                lower.contains("timed out") ||
                lower.contains("timeout") ||
                lower.contains("connection") ||
                lower.contains("network") ||
                lower.contains("reset")
            AttemptResult(file = null, errorSummary = msg, isNetworkError = netErr)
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
            Regex("""(https?://video\.twimg\.com/[^"'\s\\]+\.mp4[^"'\s\\]*)""", RegexOption.IGNORE_CASE),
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
            return AttemptResult(null, "Could not open page.", isNetworkError = true)
        }

        val html = lastHtml
        val referer = try {
            val u = java.net.URI(url)
            if (u.scheme != null && u.host != null) "${u.scheme}://${u.host}/" else null
        } catch (_: Exception) {
            null
        }

        var sawNetErr = false
        for (mediaUrl in candidateUrls.take(8)) {
            val res = downloadStreamResumableOrParallel(mediaUrl, tempDir, pageTitle, onProgress, referer)
            if (res.file != null) return res
            if (res.isNetworkError) sawNetErr = true
        }

        val lowerHtml = html.lowercase()
        val reason = if (sawNetErr) {
            "Network interrupted while downloading."
        } else if (lowerHtml.contains("login") && lowerHtml.contains("password")) {
            "This video requires login."
        } else {
            "No downloadable video found at this link."
        }
        return AttemptResult(null, reason, isNetworkError = sawNetErr)
    }

    private fun downloadStreamResumableOrParallel(
        mediaUrl: String,
        tempDir: File,
        title: String,
        onProgress: (Int, String) -> Unit,
        referer: String? = null,
        customUserAgent: String? = null,
        forcedExt: String? = null,
        knownTotalBytes: Long = -1L
    ): AttemptResult {
        return try {
            val ua = customUserAgent?.takeIf { it.isNotBlank() } ?: MOBILE_UA
            val safeTitle = title.replace(Regex("[^a-zA-Z0-9\\s_-]"), "").trim().ifBlank {
                "video_${mediaUrl.hashCode().toUInt()}"
            }
            val headReq = Request.Builder()
                .url(mediaUrl)
                .head()
                .header("User-Agent", ua)
                .apply { if (!referer.isNullOrBlank()) header("Referer", referer) }
                .build()

            var totalLength = knownTotalBytes
            var acceptsRanges = knownTotalBytes >= 2L * 1024L * 1024L
            var headContentType = ""
            try {
                httpClient.newCall(headReq).execute().use { res ->
                    if (res.isSuccessful) {
                        val headerLen = res.header("Content-Length")?.toLongOrNull() ?: -1L
                        if (headerLen > 0L) totalLength = headerLen
                        val ar = res.header("Accept-Ranges").orEmpty()
                        if (ar.isNotBlank()) acceptsRanges = ar.contains("bytes", ignoreCase = true)
                        headContentType = res.header("Content-Type").orEmpty().lowercase()
                    }
                }
            } catch (_: Exception) {
            }

            if (headContentType.startsWith("text/") || headContentType.contains("json")) {
                return AttemptResult(null, "Not a media stream")
            }

            val ext = forcedExt?.takeIf { it.isNotBlank() }
                ?: if (headContentType.contains("webm")) "webm" else "mp4"
            val partFile = File(tempDir, "$safeTitle.$ext.part")
            val finalFile = File(tempDir, "$safeTitle.$ext")
            val existingBytes = if (partFile.exists()) partFile.length() else 0L

            // Multi-connection 6x parallel turbo download for fresh Range-capable files >= 2 MB
            if (existingBytes == 0L && acceptsRanges && totalLength >= 2L * 1024L * 1024L) {
                val parallelOk = downloadParallelChunks(mediaUrl, partFile, totalLength, referer, ua, onProgress)
                if (parallelOk && partFile.exists() && partFile.length() >= totalLength) {
                    if (finalFile.exists()) finalFile.delete()
                    partFile.renameTo(finalFile)
                    return AttemptResult(file = finalFile)
                }
                // Partial progress remains in partFile if network dropped!
                if (partFile.exists() && partFile.length() > 0L) {
                    if (partFile.length() >= totalLength) {
                        if (finalFile.exists()) finalFile.delete()
                        partFile.renameTo(finalFile)
                        return AttemptResult(file = finalFile)
                    }
                }
            }

            // Single-stream with HTTP Range resume from exact existingBytes!
            val reqBuilder = Request.Builder()
                .url(mediaUrl)
                .header("User-Agent", ua)
                .header("Accept", "*/*")
            if (!referer.isNullOrBlank()) reqBuilder.header("Referer", referer)
            val resumeOffset = if (partFile.exists()) partFile.length() else 0L
            if (resumeOffset > 0L) {
                reqBuilder.header("Range", "bytes=$resumeOffset-")
            }

            httpClient.newCall(reqBuilder.build()).execute().use { res ->
                if (res.code == 416 && resumeOffset > 4096L) {
                    if (finalFile.exists()) finalFile.delete()
                    partFile.renameTo(finalFile)
                    return AttemptResult(file = finalFile)
                }
                if (!res.isSuccessful) {
                    return AttemptResult(null, "HTTP ${res.code}", isNetworkError = res.code >= 500)
                }
                val contentType = res.header("Content-Type").orEmpty().lowercase()
                if (contentType.startsWith("text/") || contentType.contains("json")) {
                    return AttemptResult(null, "Not a video file")
                }

                val isPartial206 = res.code == 206 && resumeOffset > 0L
                val body = res.body ?: return AttemptResult(null, "Empty response", isNetworkError = true)
                val remainingBytes = body.contentLength()
                val fullBytes = if (isPartial206 && remainingBytes > 0L) resumeOffset + remainingBytes else remainingBytes
                var downloaded = if (isPartial206) resumeOffset else 0L

                body.byteStream().use { input ->
                    FileOutputStream(partFile, isPartial206).use { output ->
                        val buffer = ByteArray(512 * 1024)
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (fullBytes > 0) {
                                val pct = ((downloaded * 100) / fullBytes).toInt().coerceIn(0, 99)
                                onProgress(pct, if (isPartial206) "Resuming... $pct%" else "Fast downloading... $pct%")
                            }
                        }
                        output.flush()
                    }
                }

                if (partFile.exists() && partFile.length() > 4096L) {
                    if (finalFile.exists()) finalFile.delete()
                    partFile.renameTo(finalFile)
                    AttemptResult(file = finalFile)
                } else {
                    AttemptResult(null, "Incomplete stream", isNetworkError = true)
                }
            }
        } catch (e: UnknownHostException) {
            AttemptResult(null, e.localizedMessage, isNetworkError = true)
        } catch (e: SocketTimeoutException) {
            AttemptResult(null, e.localizedMessage, isNetworkError = true)
        } catch (e: IOException) {
            AttemptResult(null, e.localizedMessage, isNetworkError = true)
        } catch (e: Exception) {
            AttemptResult(null, e.localizedMessage, isNetworkError = false)
        }
    }

    private fun downloadParallelChunks(
        mediaUrl: String,
        destPartFile: File,
        totalLength: Long,
        referer: String?,
        userAgent: String,
        onProgress: (Int, String) -> Unit
    ): Boolean {
        val workers = when {
            totalLength >= 15L * 1024L * 1024L -> 10
            totalLength >= 5L * 1024L * 1024L -> 8
            else -> 6
        }
        val chunkSize = totalLength / workers
        val totalRead = AtomicLong(0L)
        val failed = AtomicBoolean(false)

        return try {
            RandomAccessFile(destPartFile, "rw").use { raf ->
                raf.setLength(totalLength)
            }
            val pool = Executors.newFixedThreadPool(workers)
            val futures = (0 until workers).map { idx ->
                val start = idx * chunkSize
                val end = if (idx == workers - 1) totalLength - 1L else ((idx + 1) * chunkSize) - 1L
                pool.submit {
                    var chunkOffset = start
                    var attempts = 0
                    var chunkDone = false
                    while (!chunkDone && attempts < 2 && !failed.get()) {
                        attempts++
                        try {
                            val req = Request.Builder()
                                .url(mediaUrl)
                                .header("User-Agent", userAgent)
                                .header("Accept", "*/*")
                                .header("Range", "bytes=$chunkOffset-$end")
                                .apply { if (!referer.isNullOrBlank()) header("Referer", referer) }
                                .build()
                            httpClient.newCall(req).execute().use { res ->
                                if (res.code != 206 && res.code != 200) {
                                    if (attempts >= 2) failed.set(true)
                                    return@use
                                }
                                val body = res.body ?: run {
                                    if (attempts >= 2) failed.set(true)
                                    return@use
                                }
                                body.byteStream().use { input ->
                                    RandomAccessFile(destPartFile, "rw").use { raf ->
                                        raf.seek(chunkOffset)
                                        val buf = ByteArray(512 * 1024)
                                        var r: Int
                                        while (input.read(buf).also { r = it } != -1) {
                                            if (failed.get()) break
                                            raf.write(buf, 0, r)
                                            chunkOffset += r.toLong()
                                            val done = totalRead.addAndGet(r.toLong())
                                            val pct = ((done * 100) / totalLength).toInt().coerceIn(0, 99)
                                            onProgress(pct, "Turbo ${workers}x... $pct%")
                                        }
                                    }
                                }
                                if (chunkOffset > end) chunkDone = true
                            }
                        } catch (_: Exception) {
                            if (attempts >= 2) failed.set(true)
                        }
                    }
                    if (!chunkDone) failed.set(true)
                }
            }
            futures.forEach { it.get() }
            pool.shutdown()
            !failed.get() && totalRead.get() >= totalLength
        } catch (_: Exception) {
            false
        }
    }

    private fun isRateLimitError(raw: String?): Boolean {
        val lower = raw.orEmpty().lowercase()
        return lower.contains("429") ||
            lower.contains("too many requests") ||
            lower.contains("not a bot") ||
            lower.contains("sign in to confirm")
    }

    private fun formatFriendlyError(raw: String?, isOnline: Boolean = true): String {
        val msg = raw.orEmpty().trim()
        val lower = msg.lowercase()
        return when {
            !isOnline || lower.contains("offline") ->
                "Offline — progress saved! Reconnect internet to resume."
            lower.contains("429") || lower.contains("too many requests") ->
                "YouTube temporarily limited this network (429). Wait 1–2 min, switch Wi-Fi/Data, or sign in to YouTube in ME tab."
            lower.contains("not a bot") || lower.contains("sign in to confirm") ->
                "YouTube asked for account check on this phone's network. Open ME → Sign in to YouTube once, or switch Wi-Fi/Data."
            lower.contains("private") -> "This video is private or restricted."
            lower.contains("login") || lower.contains("sign in") ->
                "This link requires login to access."
            lower.contains("requested format is not available") ->
                "YouTube restricted formats on this network. Open ME → Sign in to YouTube once, or switch Wi-Fi/Data."
            lower.contains("no video formats found") ->
                "No downloadable video formats found."
            lower.contains("http error 403") -> "Access blocked by site (HTTP 403)."
            lower.contains("http error 404") -> "Video not found or removed (404)."
            lower.contains("network is unreachable") || lower.contains("unable to resolve host") ->
                "Could not reach the video server. Check Wi-Fi/Mobile Data or try again."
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

    /**
     * Finds an existing subfolder inside the user's selected SAF tree URI, or creates it if missing.
     * Supports creating custom folders directly on removable SD cards (avoiding Android 11+ root write limits).
     */
    private fun findOrCreateChildFolder(
        context: Context,
        treeUri: Uri,
        parentDocUri: Uri,
        folderName: String
    ): Uri? {
        val clean = DownloadPrefs.sanitizeFolderName(folderName)
        if (clean.isBlank()) return parentDocUri
        val resolver = context.contentResolver
        try {
            val parentDocId = DocumentsContract.getDocumentId(parentDocUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2) ?: ""
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR && name.equals(clean, ignoreCase = true)) {
                        return DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return try {
            DocumentsContract.createDocument(
                resolver,
                parentDocUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                clean
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Creates a new custom folder directly inside the selected SD Card / external storage directory
     * and sets it as the active destination for downloads and photo/video transfers.
     * Returns Pair(displayPath, errorMessage).
     */
    fun createCustomSdFolder(context: Context, folderName: String): Pair<String?, String?> {
        val clean = DownloadPrefs.sanitizeFolderName(folderName)
        if (clean.isBlank()) return null to "Folder name cannot be empty."
        val treeUriStr = DownloadPrefs.getSdCardTreeUri(context)
            ?: return null to "Please select your SD Card first."
        if (!DownloadPrefs.hasPersistedSdPermission(context, treeUriStr)) {
            return null to "SD Card write permission missing. Re-select your SD Card folder."
        }
        val treeUri = try { Uri.parse(treeUriStr) } catch (_: Exception) {
            return null to "Invalid SD Card URI."
        }
        return try {
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri)
            )
            val created = findOrCreateChildFolder(context, treeUri, rootDocUri, clean)
                ?: return null to "Could not create folder here. Pick an open folder inside your SD Card (not Android/data)."
            DownloadPrefs.setSdCardSubfolderName(context, clean)
            DownloadPrefs.setStorageMode(context, DownloadPrefs.STORAGE_SD_CARD)
            val fullLabel = DownloadPrefs.getStorageSummaryLabel(context)
            if (created.toString().isNotBlank()) fullLabel to null else null to "Folder creation failed."
        } catch (e: Exception) {
            null to (e.localizedMessage?.take(100) ?: "Could not create folder on SD Card.")
        }
    }

    private fun resolveTargetSdFolderUri(context: Context, treeUri: Uri): Uri {
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )
        val configuredSub = DownloadPrefs.getSdCardSubfolderName(context)
        val effectiveSub = when {
            configuredSub.isNotBlank() -> configuredSub
            // Android 11+ frequently forbids creating loose files directly in bare SD root;
            // automatically route into a clean subfolder when root was selected.
            DownloadPrefs.isSdRootUri(treeUri) -> "LocalDownloader"
            else -> ""
        }
        if (effectiveSub.isBlank()) return rootDocUri
        return findOrCreateChildFolder(context, treeUri, rootDocUri, effectiveSub) ?: rootDocUri
    }

    private fun saveToSdCardTreeWithReason(
        context: Context,
        sourceFile: File,
        isAudio: Boolean,
        ext: String
    ): Pair<SavedMediaResult?, String?> {
        if (!isValidMediaOutputFile(sourceFile, isAudio)) return null to "Invalid media file"
        val treeUriStr = DownloadPrefs.getSdCardTreeUri(context) ?: return null to "No SD folder"
        if (!DownloadPrefs.hasPersistedSdPermission(context, treeUriStr)) {
            return null to "Permission expired"
        }
        val treeUri = try { Uri.parse(treeUriStr) } catch (_: Exception) { return null to "Bad URI" }
        val cleanBase = sourceFile.nameWithoutExtension
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\.$ext$", RegexOption.IGNORE_CASE), "")
            .trim()
            .take(80)
            .ifBlank { "local_downloader_${System.currentTimeMillis()}" }
        val finalDisplayName = "$cleanBase.$ext"
        val mimeType = mimeTypeForMedia(ext, isAudio)
        return try {
            val resolver = context.contentResolver
            val targetDirUri = resolveTargetSdFolderUri(context, treeUri)
            var createdUri = DocumentsContract.createDocument(
                resolver,
                targetDirUri,
                mimeType,
                finalDisplayName
            )
            if (createdUri == null) {
                // Retry once with unique timestamp name in case of provider collision
                val uniqueName = "${cleanBase}_${System.currentTimeMillis() % 10000}.$ext"
                createdUri = DocumentsContract.createDocument(
                    resolver,
                    targetDirUri,
                    mimeType,
                    uniqueName
                )
            }
            if (createdUri == null) return null to "Write blocked by folder"

            var written = 0L
            resolver.openOutputStream(createdUri)?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    written = input.copyTo(out, 256 * 1024)
                    out.flush()
                }
            } ?: run {
                try { DocumentsContract.deleteDocument(resolver, createdUri) } catch (_: Exception) {}
                return null to "Could not open stream"
            }
            if (written <= 0L) {
                try { DocumentsContract.deleteDocument(resolver, createdUri) } catch (_: Exception) {}
                return null to "Empty write"
            }
            SavedMediaResult(displayName = finalDisplayName, contentUri = createdUri.toString()) to null
        } catch (e: Exception) {
            null to (e.localizedMessage?.take(60) ?: "Write failed")
        }
    }

    /**
     * Copies an existing media Uri (Video, Photo, or Audio from Phone Storage) directly into
     * the user's selected/created SD Card folder.
     * Returns the created SD Card Document Uri string on success, or null if copy fails.
     */
    fun copyUriToSdCard(
        context: Context,
        sourceUri: Uri,
        displayName: String,
        mimeType: String = ""
    ): String? {
        val treeUriStr = DownloadPrefs.getSdCardTreeUri(context) ?: return null
        if (!DownloadPrefs.hasPersistedSdPermission(context, treeUriStr)) return null
        val treeUri = try { Uri.parse(treeUriStr) } catch (_: Exception) { return null }
        val resolver = context.contentResolver
        val resolvedMime = mimeType.ifBlank {
            resolver.getType(sourceUri).orEmpty()
        }.ifBlank { "application/octet-stream" }

        val guessedExt = android.webkit.MimeTypeMap.getSingleton()
            .getExtensionFromMimeType(resolvedMime)
            .orEmpty()
            .ifBlank {
                when {
                    resolvedMime.startsWith("image/") -> "jpg"
                    resolvedMime.startsWith("audio/") -> "mp3"
                    resolvedMime.startsWith("video/") -> "mp4"
                    else -> "bin"
                }
            }

        val cleanedRaw = displayName
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .take(86)
            .ifBlank { "media_${System.currentTimeMillis()}" }
        val safeName = if (cleanedRaw.contains('.')) cleanedRaw else "$cleanedRaw.$guessedExt"

        return try {
            val targetDirUri = resolveTargetSdFolderUri(context, treeUri)
            var createdUri = DocumentsContract.createDocument(
                resolver,
                targetDirUri,
                resolvedMime,
                safeName
            )
            if (createdUri == null) {
                val base = safeName.substringBeforeLast('.')
                val ext = safeName.substringAfterLast('.', guessedExt)
                createdUri = DocumentsContract.createDocument(
                    resolver,
                    targetDirUri,
                    resolvedMime,
                    "${base}_${System.currentTimeMillis() % 10000}.$ext"
                )
            }
            if (createdUri == null) return null

            var bytesWritten = 0L
            resolver.openInputStream(sourceUri)?.use { input ->
                resolver.openOutputStream(createdUri)?.use { out ->
                    bytesWritten = input.copyTo(out, 256 * 1024)
                    out.flush()
                }
            }
            if (bytesWritten <= 0L) {
                try { DocumentsContract.deleteDocument(resolver, createdUri) } catch (_: Exception) {}
                return null
            }
            createdUri.toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun saveToPublicMediaStore(
        context: Context,
        sourceFile: File,
        isAudio: Boolean,
        ext: String
    ): SavedMediaResult? {
        if (!isValidMediaOutputFile(sourceFile, isAudio)) return null
        val cleanName = sourceFile.nameWithoutExtension
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .take(80)
            .ifBlank { "local_downloader_${System.currentTimeMillis()}" }
        val finalDisplayName = "$cleanName.$ext"

        val mimeType = mimeTypeForMedia(ext, isAudio)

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
