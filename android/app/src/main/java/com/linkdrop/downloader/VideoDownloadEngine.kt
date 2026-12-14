package com.linkdrop.downloader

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
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val httpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    data class DownloadRequestSpec(
        val url: String,
        val formatSelector: String,
        val isAudio: Boolean,
        val ext: String,
        val audioQuality: String? = null
    )

    private data class AttemptResult(
        val file: File?,
        val errorSummary: String? = null
    )

    fun extractFirstUrl(raw: String): String {
        val regex = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
        return regex.find(raw.trim())?.value?.trimEnd(')', ',', '.', ';') ?: raw.trim()
    }

    fun executeDownload(
        context: Context,
        spec: DownloadRequestSpec,
        onProgress: (percent: Int, message: String) -> Unit
    ): String {
        val tempDir = File(context.cacheDir, "linkdrop_tmp_${System.currentTimeMillis()}").apply {
            mkdirs()
        }

        try {
            onProgress(4, "লিংক যাচাই হচ্ছে...")
            val resolvedUrl = resolveRedirectUrl(spec.url)
            val resolvedSpec = spec.copy(url = resolvedUrl)

            var downloadedFile: File? = null
            var lastError: String? = null

            // 1. Primary: embedded yt-dlp engine on device IP
            if (LinkDropApp.ensureEngineReady(context)) {
                val first = tryYtDlp(tempDir, resolvedSpec, resolvedSpec.formatSelector, onProgress)
                downloadedFile = first.file
                lastError = first.errorSummary

                // Retry with simple 'best' selector (essential for single-stream Facebook Reels / TikTok)
                if (downloadedFile == null && !resolvedSpec.isAudio) {
                    onProgress(12, "বিকল্প ফরম্যাটে চেষ্টা হচ্ছে...")
                    val second = tryYtDlp(tempDir, resolvedSpec, "best", onProgress)
                    downloadedFile = second.file
                    if (!second.errorSummary.isNullOrBlank()) {
                        lastError = second.errorSummary
                    }
                }

                // If URL is a Facebook share/mobile link and original differed, try canonical www URL too
                if (downloadedFile == null && resolvedUrl.contains("facebook.com", ignoreCase = true)) {
                    val canonicalFb = resolvedUrl
                        .replace("://m.facebook.com", "://www.facebook.com")
                        .replace("://mbasic.facebook.com", "://www.facebook.com")
                        .replace("://web.facebook.com", "://www.facebook.com")
                    if (canonicalFb != resolvedUrl) {
                        val third = tryYtDlp(tempDir, resolvedSpec.copy(url = canonicalFb), "best", onProgress)
                        downloadedFile = third.file
                        if (!third.errorSummary.isNullOrBlank()) {
                            lastError = third.errorSummary
                        }
                    }
                }
            } else {
                lastError = "ডাউনলোড ইঞ্জিন চালু করা যায়নি।"
            }

            // 2. Fallback: native OkHttp direct extractor on device IP
            if (downloadedFile == null) {
                onProgress(18, "ডাইরেক্ট লিংক খোঁজা হচ্ছে...")
                val direct = tryDirectHttpFallback(tempDir, resolvedUrl, onProgress)
                downloadedFile = direct.file
                if (downloadedFile == null && lastError.isNullOrBlank()) {
                    lastError = direct.errorSummary
                }
            }

            val finalTemp = downloadedFile
                ?: throw IllegalStateException(formatFriendlyError(lastError))

            val ext = finalTemp.extension.ifBlank { if (spec.isAudio) spec.ext else "mp4" }
            val savedName = saveToPublicMediaStore(context, finalTemp, spec.isAudio, ext)
                ?: throw IllegalStateException("গ্যালারিতে সেভ করা যায়নি।")

            onProgress(100, "সেভ সম্পন্ন")
            return savedName
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun resolveRedirectUrl(rawUrl: String): String {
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
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()

            httpClient.newCall(req).execute().use { res ->
                val finalUrl = res.request.url.toString()
                if (finalUrl.startsWith("http://") || finalUrl.startsWith("https://")) {
                    finalUrl
                } else {
                    rawUrl
                }
            }
        } catch (_: Exception) {
            rawUrl
        }
    }

    private fun tryYtDlp(
        tempDir: File,
        spec: DownloadRequestSpec,
        selector: String,
        onProgress: (Int, String) -> Unit
    ): AttemptResult {
        return try {
            val request = YoutubeDLRequest(spec.url).apply {
                addOption("--no-playlist")
                addOption("--no-mtime")
                addOption("--no-warnings")
                addOption("--geo-bypass")
                addOption("--user-agent", DESKTOP_UA)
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
                onProgress(pct, "ডাউনলোড হচ্ছে... $pct%")
            }

            val file = tempDir.listFiles()
                ?.filter { it.isFile && it.length() > 1024 }
                ?.maxByOrNull { it.lastModified() }

            AttemptResult(file = file, errorSummary = if (file == null) "ফাইল তৈরি হয়নি।" else null)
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
        var pageTitle = "LinkDrop_${System.currentTimeMillis()}"

        val html = fetchPageHtml(url, DESKTOP_UA) ?: fetchPageHtml(url, MOBILE_UA)
            ?: return AttemptResult(null, "পেজটি খোলা যায়নি।")

        Regex("""property=["']og:title["'][^>]*content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.let {
                pageTitle = decodeEntities(it).take(60)
            }

        if (url.substringBefore('?').endsWith(".mp4", ignoreCase = true) ||
            url.substringBefore('?').endsWith(".webm", ignoreCase = true)
        ) {
            candidateUrls.add(url)
        }

        val patterns = listOf(
            Regex(""""browser_native_hd_url"\s*:\s*"([^"]+)""""),
            Regex(""""playable_url_quality_hd"\s*:\s*"([^"]+)""""),
            Regex(""""hd_src_no_ratelimit"\s*:\s*"([^"]+)""""),
            Regex(""""hd_src"\s*:\s*"([^"]+)""""),
            Regex(""""browser_native_sd_url"\s*:\s*"([^"]+)""""),
            Regex(""""playable_url"\s*:\s*"([^"]+)""""),
            Regex(""""sd_src_no_ratelimit"\s*:\s*"([^"]+)""""),
            Regex(""""sd_src"\s*:\s*"([^"]+)""""),
            Regex(""""downloadAddr"\s*:\s*"([^"]+)""""),
            Regex(""""playAddr"\s*:\s*"([^"]+)""""),
            Regex(""""video_url"\s*:\s*"([^"]+)""""),
            Regex("""property=["']og:video:secure_url["'][^>]*content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""property=["']og:video["'][^>]*content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""<video[^>]*src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        )

        for (pattern in patterns) {
            pattern.findAll(html).forEach { match ->
                val cleaned = unescapeUrl(match.groupValues[1])
                if (cleaned.startsWith("http") && !cleaned.contains(".m3u8") && !candidateUrls.contains(cleaned)) {
                    candidateUrls.add(cleaned)
                }
            }
        }

        // Also check Instagram video_versions blocks
        Regex(""""video_versions"\s*:\s*\[([^\]]+)\]""").findAll(html).forEach { blockMatch ->
            Regex(""""url"\s*:\s*"([^"]+)"""").find(blockMatch.groupValues[1])?.let { urlMatch ->
                val cleaned = unescapeUrl(urlMatch.groupValues[1])
                if (cleaned.startsWith("http") && !cleaned.contains(".m3u8") && !candidateUrls.contains(cleaned)) {
                    candidateUrls.add(cleaned)
                }
            }
        }

        for (mediaUrl in candidateUrls.take(6)) {
            val file = downloadStreamToFile(mediaUrl, tempDir, pageTitle, onProgress)
            if (file != null) return AttemptResult(file = file)
        }

        val lowerHtml = html.lowercase()
        val reason = if (lowerHtml.contains("login") && lowerHtml.contains("password")) {
            "লগইন ছাড়া এই ভিডিওটি খোলা যাচ্ছে না।"
        } else {
            "এই লিংকটি থেকে ভিডিও ফাইল পাওয়া যায়নি।"
        }
        return AttemptResult(null, reason)
    }

    private fun formatFriendlyError(raw: String?): String {
        val msg = raw.orEmpty().trim()
        val lower = msg.lowercase()
        return when {
            lower.contains("private") -> "এই ভিডিওটি প্রাইভেট—ডাউনলোড করা যাবে না।"
            lower.contains("login") || lower.contains("sign in") || lower.contains("not a bot") ->
                "এই ভিডিওটি দেখতে লগইন প্রয়োজন।"
            lower.contains("no video formats found") ->
                "এই লিংকটিতে কোনো সরাসরি ভিডিও ফরম্যাট পাওয়া যায়নি।"
            lower.contains("http error 403") ->
                "সাইটটি ভিডিও ডাউনলোড ব্লক করেছে (HTTP 403)।"
            lower.contains("http error 404") ->
                "ভিডিওটি পাওয়া যায়নি বা মুছে ফেলা হয়েছে (404)।"
            msg.isNotBlank() -> msg.take(140)
            else -> "এই লিংকটি থেকে ভিডিও ফাইল পাওয়া যায়নি।"
        }
    }

    private fun fetchPageHtml(url: String, userAgent: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9,bn;q=0.8")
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
        onProgress: (Int, String) -> Unit
    ): File? {
        return try {
            val req = Request.Builder()
                .url(mediaUrl)
                .header("User-Agent", MOBILE_UA)
                .header("Accept", "video/mp4,video/*,*/*;q=0.5")
                .build()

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
                        val buffer = ByteArray(16 * 1024)
                        var read: Int
                        var downloaded = 0L
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0) {
                                val pct = ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 99)
                                onProgress(pct, "ডাউনলোড হচ্ছে... $pct%")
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
    ): String? {
        val cleanName = sourceFile.nameWithoutExtension
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .take(80)
            .ifBlank { "LinkDrop_${System.currentTimeMillis()}" }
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
                "${Environment.DIRECTORY_MUSIC}/LinkDrop"
            } else {
                "${Environment.DIRECTORY_MOVIES}/LinkDrop"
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
                        input.copyTo(out)
                    }
                } ?: return null

                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(itemUri, values, null, null)
                finalDisplayName
            } catch (_: Exception) {
                resolver.delete(itemUri, null, null)
                null
            }
        } else {
            val publicDir = File(
                Environment.getExternalStoragePublicDirectory(
                    if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
                ),
                "LinkDrop"
            )
            if (!publicDir.exists()) publicDir.mkdirs()
            val destFile = File(publicDir, finalDisplayName)
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(destFile).use { out ->
                    input.copyTo(out)
                }
            }
            MediaScannerConnection.scanFile(
                context,
                arrayOf(destFile.absolutePath),
                arrayOf(mimeType),
                null
            )
            return destFile.name
        }
    }
}
