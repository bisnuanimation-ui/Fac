package com.localdownloader.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class DownloadHistoryItem(
    val id: String,
    val fileName: String,
    val url: String,
    val formatLabel: String,
    val isAudio: Boolean,
    val timestampMs: Long,
    val contentUri: String = ""
)

data class ActiveDownloadItem(
    val id: String,
    val title: String,
    val formatLabel: String,
    val isAudio: Boolean,
    val percent: Int,
    val statusMessage: String,
    val startedAtMs: Long
)

data class PendingResumeJob(
    val jobKey: String,
    val url: String,
    val formatSelector: String,
    val isAudio: Boolean,
    val ext: String,
    val audioQuality: String?,
    val formatLabel: String,
    val title: String,
    val percent: Int,
    val statusMessage: String,
    val pausedOffline: Boolean,
    val updatedAtMs: Long
)

object DownloadHistoryManager {

    private const val PREFS_NAME = "local_downloader_history_prefs"
    private const val KEY_ITEMS = "history_items_json"
    private const val KEY_PENDING_RESUMES = "pending_resumes_json"
    private const val MAX_ITEMS = 100
    private const val MAX_PENDING = 20

    private val activeDownloads = ConcurrentHashMap<String, ActiveDownloadItem>()

    @Volatile
    private var progressListener: (() -> Unit)? = null

    fun setProgressListener(listener: (() -> Unit)?) {
        progressListener = listener
    }

    fun computeJobKey(
        url: String,
        formatSelector: String,
        isAudio: Boolean,
        ext: String
    ): String {
        val raw = "${url.trim()}|${formatSelector.trim()}|$isAudio|${ext.lowercase()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    fun upsertActive(
        id: String,
        title: String,
        formatLabel: String,
        isAudio: Boolean,
        percent: Int,
        statusMessage: String
    ) {
        val existing = activeDownloads[id]
        activeDownloads[id] = ActiveDownloadItem(
            id = id,
            title = title,
            formatLabel = formatLabel,
            isAudio = isAudio,
            percent = percent.coerceIn(0, 100),
            statusMessage = statusMessage,
            startedAtMs = existing?.startedAtMs ?: System.currentTimeMillis()
        )
        progressListener?.invoke()
    }

    fun removeActive(id: String) {
        activeDownloads.remove(id)
        progressListener?.invoke()
    }

    fun isJobActive(jobKey: String): Boolean = activeDownloads.containsKey(jobKey)

    fun getActiveList(): List<ActiveDownloadItem> {
        return activeDownloads.values.sortedByDescending { it.startedAtMs }
    }

    @Synchronized
    fun getPendingResumes(context: Context): List<PendingResumeJob> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PENDING_RESUMES, "[]") ?: "[]"
        val result = mutableListOf<PendingResumeJob>()
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val key = obj.optString("jobKey")
                val url = obj.optString("url")
                if (key.isBlank() || url.isBlank()) continue
                result.add(
                    PendingResumeJob(
                        jobKey = key,
                        url = url,
                        formatSelector = obj.optString("formatSelector"),
                        isAudio = obj.optBoolean("isAudio", false),
                        ext = obj.optString("ext", "mp4"),
                        audioQuality = obj.optString("audioQuality").takeIf { it.isNotBlank() },
                        formatLabel = obj.optString("formatLabel", "Video"),
                        title = obj.optString("title", url),
                        percent = obj.optInt("percent", 0).coerceIn(0, 99),
                        statusMessage = obj.optString("statusMessage", "Paused"),
                        pausedOffline = obj.optBoolean("pausedOffline", true),
                        updatedAtMs = obj.optLong("updatedAtMs", 0L)
                    )
                )
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return result.sortedByDescending { it.updatedAtMs }
    }

    @Synchronized
    fun savePendingResume(context: Context, job: PendingResumeJob) {
        val list = getPendingResumes(context).filter { it.jobKey != job.jobKey }.toMutableList()
        list.add(0, job)
        persistPendingResumes(context, list.take(MAX_PENDING))
        progressListener?.invoke()
    }

    @Synchronized
    fun removePendingResume(context: Context, jobKey: String) {
        val list = getPendingResumes(context).filter { it.jobKey != jobKey }
        persistPendingResumes(context, list)
        progressListener?.invoke()
    }

    private fun persistPendingResumes(context: Context, list: List<PendingResumeJob>) {
        val array = JSONArray()
        for (job in list) {
            array.put(
                JSONObject().apply {
                    put("jobKey", job.jobKey)
                    put("url", job.url)
                    put("formatSelector", job.formatSelector)
                    put("isAudio", job.isAudio)
                    put("ext", job.ext)
                    put("audioQuality", job.audioQuality ?: "")
                    put("formatLabel", job.formatLabel)
                    put("title", job.title)
                    put("percent", job.percent)
                    put("statusMessage", job.statusMessage)
                    put("pausedOffline", job.pausedOffline)
                    put("updatedAtMs", job.updatedAtMs)
                }
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PENDING_RESUMES, array.toString())
            .apply()
    }

    fun getAll(context: Context): List<DownloadHistoryItem> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ITEMS, "[]") ?: "[]"
        val result = mutableListOf<DownloadHistoryItem>()
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                result.add(
                    DownloadHistoryItem(
                        id = obj.optString("id"),
                        fileName = obj.optString("fileName"),
                        url = obj.optString("url"),
                        formatLabel = obj.optString("formatLabel"),
                        isAudio = obj.optBoolean("isAudio", false),
                        timestampMs = obj.optLong("timestampMs", 0L),
                        contentUri = obj.optString("contentUri", "")
                    )
                )
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return result
    }

    fun addEntry(
        context: Context,
        fileName: String,
        url: String,
        formatLabel: String,
        isAudio: Boolean,
        contentUri: String = ""
    ) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = getAll(context).toMutableList()
        val entry = DownloadHistoryItem(
            id = "${System.currentTimeMillis()}_${fileName.hashCode()}",
            fileName = fileName,
            url = url,
            formatLabel = formatLabel,
            isAudio = isAudio,
            timestampMs = System.currentTimeMillis(),
            contentUri = contentUri
        )
        current.add(0, entry)
        val trimmed = current.take(MAX_ITEMS)

        val array = JSONArray()
        for (item in trimmed) {
            array.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("fileName", item.fileName)
                    put("url", item.url)
                    put("formatLabel", item.formatLabel)
                    put("isAudio", item.isAudio)
                    put("timestampMs", item.timestampMs)
                    put("contentUri", item.contentUri)
                }
            )
        }

        prefs.edit().putString(KEY_ITEMS, array.toString()).apply()
        progressListener?.invoke()
    }

    fun clearAll(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_ITEMS)
            .apply()
        progressListener?.invoke()
    }
}
