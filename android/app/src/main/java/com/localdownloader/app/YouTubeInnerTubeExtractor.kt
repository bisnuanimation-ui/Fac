package com.localdownloader.app

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Direct native Kotlin YouTube InnerTube player API extractor.
 *
 * Queries https://www.youtube.com/youtubei/v1/player directly from the user's own
 * device IP (no proxy, no Python startup delay, no external JS runtime required)
 * across mobile/VR/TV clients to retrieve direct playable MP4 / M4A stream URLs
 * for instant multi-connection parallel downloads when yt-dlp formats are restricted.
 */
object YouTubeInnerTubeExtractor {

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val httpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    data class DirectStream(
        val url: String,
        val title: String,
        val ext: String,
        val isAudio: Boolean,
        val height: Int,
        val contentLength: Long,
        val userAgent: String
    )

    private data class ClientProfile(
        val name: String,
        val version: String,
        val userAgent: String,
        val clientIdHeader: String,
        val osName: String? = null,
        val osVersion: String? = null,
        val deviceModel: String? = null,
        val thirdPartyEmbed: Boolean = false,
        val includeCookies: Boolean = false
    )

    private val PROFILES = listOf(
        ClientProfile(
            name = "ANDROID_VR",
            version = "1.60.19",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; en_US; Quest 3) gzip",
            clientIdHeader = "28",
            osName = "Android",
            osVersion = "12L",
            deviceModel = "Quest 3"
        ),
        ClientProfile(
            name = "IOS",
            version = "20.10.4",
            userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            clientIdHeader = "5",
            osName = "iPhone",
            osVersion = "18.3.2.22D82",
            deviceModel = "iPhone16,2"
        ),
        ClientProfile(
            name = "ANDROID",
            version = "20.10.38",
            userAgent = "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip",
            clientIdHeader = "3",
            osName = "Android",
            osVersion = "14"
        ),
        ClientProfile(
            name = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
            version = "2.0",
            userAgent = VideoFormatFetcher.DESKTOP_UA,
            clientIdHeader = "85",
            thirdPartyEmbed = true
        ),
        ClientProfile(
            name = "MWEB",
            version = "2.20250213.01.00",
            userAgent = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
            clientIdHeader = "2",
            includeCookies = true
        )
    )

    fun extractBestDirectStream(
        context: Context,
        videoUrlOrId: String,
        isAudio: Boolean,
        targetHeight: Int = 720
    ): DirectStream? {
        val videoId = VideoFormatFetcher.extractYouTubeVideoId(videoUrlOrId)
            ?: if (Regex("^[a-zA-Z0-9_-]{11}$").matches(videoUrlOrId.trim())) videoUrlOrId.trim() else return null

        val cookieHeader = buildYouTubeCookieHeader(context)
        val visitorData = fetchOrGetVisitorData()
        var bestFallback: DirectStream? = null

        for (profile in PROFILES) {
            try {
                val payload = fetchPlayerJson(videoId, profile, cookieHeader, visitorData) ?: continue
                val status = payload.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
                if (status != "OK" && payload.optJSONObject("streamingData") == null) continue

                val title = payload.optJSONObject("videoDetails")
                    ?.optString("title")
                    ?.takeIf { it.isNotBlank() }
                    ?: "youtube_$videoId"

                val streamingData = payload.optJSONObject("streamingData") ?: continue
                val stream = if (isAudio) {
                    pickBestAudioStream(streamingData, title, profile.userAgent)
                } else {
                    pickBestMuxedVideoStream(streamingData, title, targetHeight, profile.userAgent)
                } ?: continue

                // Prefer direct MP4/M4A matching requested quality right away
                if (isAudio || stream.height >= minOf(targetHeight, 720)) {
                    return stream
                }
                if (bestFallback == null || stream.height > bestFallback.height) {
                    bestFallback = stream
                }
            } catch (_: Exception) {
            }
        }
        return bestFallback
    }

    fun fetchTitleOnly(context: Context, videoUrl: String): String? {
        val videoId = VideoFormatFetcher.extractYouTubeVideoId(videoUrl) ?: return null
        val cookieHeader = buildYouTubeCookieHeader(context)
        val visitorData = fetchOrGetVisitorData()
        for (profile in PROFILES.take(3)) {
            val payload = fetchPlayerJson(videoId, profile, cookieHeader, visitorData) ?: continue
            val title = payload.optJSONObject("videoDetails")?.optString("title")?.takeIf { it.isNotBlank() }
            if (title != null) return title
        }
        return null
    }

    @Volatile
    private var cachedVisitorData: String? = null
    @Volatile
    private var cachedVisitorDataAtMs: Long = 0L

    private fun deviceRegion(): Pair<String, String> {
        val loc = java.util.Locale.getDefault()
        val hl = loc.language?.takeIf { it.length == 2 }?.lowercase(java.util.Locale.ROOT) ?: "en"
        val gl = loc.country?.takeIf { it.length == 2 }?.uppercase(java.util.Locale.ROOT) ?: "US"
        return hl to gl
    }

    private fun fetchOrGetVisitorData(): String? {
        val now = System.currentTimeMillis()
        val existing = cachedVisitorData
        if (!existing.isNullOrBlank() && now - cachedVisitorDataAtMs < 30 * 60 * 1000L) {
            return existing
        }
        return try {
            val req = Request.Builder()
                .url("https://www.youtube.com/sw.js_data")
                .header("User-Agent", VideoFormatFetcher.DESKTOP_UA)
                .header("Accept", "*/*")
                .build()
            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val raw = res.body?.string().orEmpty()
                val match = Regex("\"(Cgt[A-Za-z0-9_=%-]{12,})\"").find(raw)
                val token = match?.groupValues?.get(1)
                if (!token.isNullOrBlank()) {
                    cachedVisitorData = token
                    cachedVisitorDataAtMs = now
                }
                token
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchPlayerJson(
        videoId: String,
        profile: ClientProfile,
        cookieHeader: String?,
        visitorData: String?
    ): JSONObject? {
        val (hl, gl) = deviceRegion()
        val clientObj = JSONObject().apply {
            put("clientName", profile.name)
            put("clientVersion", profile.version)
            put("hl", hl)
            put("gl", gl)
            if (!visitorData.isNullOrBlank()) {
                put("visitorData", visitorData)
            }
            profile.osName?.let { put("osName", it) }
            profile.osVersion?.let { put("osVersion", it) }
            profile.deviceModel?.let { put("deviceModel", it) }
        }
        val contextObj = JSONObject().apply {
            put("client", clientObj)
            if (profile.thirdPartyEmbed) {
                put("thirdParty", JSONObject().put("embedUrl", "https://www.youtube.com/"))
            }
        }
        val bodyJson = JSONObject().apply {
            put("videoId", videoId)
            put("context", contextObj)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }.toString()

        val reqBuilder = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("Content-Type", "application/json")
            .header("User-Agent", profile.userAgent)
            .header("Origin", "https://www.youtube.com")
            .header("X-YouTube-Client-Name", profile.clientIdHeader)
            .header("X-YouTube-Client-Version", profile.version)
            .header("Accept", "application/json")
            .header("Accept-Language", "$hl-$gl,$hl;q=0.9,en;q=0.8")

        if (!visitorData.isNullOrBlank()) {
            reqBuilder.header("X-Goog-Visitor-Id", visitorData)
        }
        if (profile.includeCookies && !cookieHeader.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookieHeader)
        }

        return httpClient.newCall(reqBuilder.build()).execute().use { res ->
            if (!res.isSuccessful) return@use null
            val raw = res.body?.string().orEmpty()
            if (raw.isBlank()) return@use null
            JSONObject(raw)
        }
    }

    private fun pickBestMuxedVideoStream(
        streamingData: JSONObject,
        title: String,
        targetHeight: Int,
        userAgent: String
    ): DirectStream? {
        val formats: JSONArray = streamingData.optJSONArray("formats") ?: return null
        val candidates = mutableListOf<DirectStream>()
        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val directUrl = f.optString("url").takeIf { it.startsWith("http") } ?: continue
            val mime = f.optString("mimeType").lowercase()
            if (!mime.contains("video/")) continue
            val ext = if (mime.contains("webm")) "webm" else "mp4"
            val height = f.optInt("height", 0)
            val len = f.optString("contentLength").toLongOrNull() ?: -1L
            candidates.add(
                DirectStream(
                    url = directUrl,
                    title = title,
                    ext = ext,
                    isAudio = false,
                    height = height,
                    contentLength = len,
                    userAgent = userAgent
                )
            )
        }
        if (candidates.isEmpty()) return null
        // Prefer MP4 closest to (and <=) requested height, else highest MP4, else any format
        val mp4s = candidates.filter { it.ext == "mp4" }.ifEmpty { candidates }
        val fitting = mp4s.filter { it.height <= targetHeight && it.height > 0 }
        return fitting.maxByOrNull { it.height } ?: mp4s.maxByOrNull { it.height } ?: mp4s.first()
    }

    private fun pickBestAudioStream(
        streamingData: JSONObject,
        title: String,
        userAgent: String
    ): DirectStream? {
        val adaptive = streamingData.optJSONArray("adaptiveFormats") ?: return null
        val candidates = mutableListOf<Pair<Int, DirectStream>>()
        for (i in 0 until adaptive.length()) {
            val f = adaptive.optJSONObject(i) ?: continue
            val directUrl = f.optString("url").takeIf { it.startsWith("http") } ?: continue
            val mime = f.optString("mimeType").lowercase()
            if (!mime.startsWith("audio/")) continue
            val bitrate = f.optInt("bitrate", 0)
            val ext = when {
                mime.contains("mp4") || mime.contains("m4a") -> "m4a"
                mime.contains("webm") -> "webm"
                else -> "m4a"
            }
            val len = f.optString("contentLength").toLongOrNull() ?: -1L
            // Slightly prefer m4a/mp4 for universal phone media player compatibility
            val score = bitrate + if (ext == "m4a") 25_000 else 0
            candidates.add(
                score to DirectStream(
                    url = directUrl,
                    title = title,
                    ext = ext,
                    isAudio = true,
                    height = 0,
                    contentLength = len,
                    userAgent = userAgent
                )
            )
        }
        return candidates.maxByOrNull { it.first }?.second
    }

    private fun buildYouTubeCookieHeader(context: Context): String? {
        val f = YouTubeCookieStore.getCookiesFileIfValid(context) ?: return null
        return try {
            val pairs = mutableListOf<String>()
            f.forEachLine { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachLine
                val parts = trimmed.split('\t')
                if (parts.size >= 7 && parts[0].contains("youtube", ignoreCase = true)) {
                    pairs.add("${parts[5]}=${parts[6]}")
                }
            }
            pairs.takeIf { it.isNotEmpty() }?.joinToString("; ")
        } catch (_: Exception) {
            null
        }
    }
}
