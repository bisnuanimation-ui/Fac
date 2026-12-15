package com.localdownloader.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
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

object DownloadHistoryManager {

    private const val PREFS_NAME = "local_downloader_history_prefs"
    private const val KEY_ITEMS = "history_items_json"
    private const val MAX_ITEMS = 100

    private val activeDownloads = ConcurrentHashMap<String, ActiveDownloadItem>()

    @Volatile
    private var progressListener: (() -> Unit)? = null

    fun setProgressListener(listener: (() -> Unit)?) {
        progressListener = listener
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

    fun getActiveList(): List<ActiveDownloadItem> {
        return activeDownloads.values.sortedByDescending { it.startedAtMs }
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
