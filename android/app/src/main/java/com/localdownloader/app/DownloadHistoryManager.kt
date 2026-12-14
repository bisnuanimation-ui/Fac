package com.localdownloader.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class DownloadHistoryItem(
    val id: String,
    val fileName: String,
    val url: String,
    val formatLabel: String,
    val isAudio: Boolean,
    val timestampMs: Long
)

object DownloadHistoryManager {

    private const val PREFS_NAME = "local_downloader_history_prefs"
    private const val KEY_ITEMS = "history_items_json"
    private const val MAX_ITEMS = 100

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
                        timestampMs = obj.optLong("timestampMs", 0L)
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
        isAudio: Boolean
    ) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = getAll(context).toMutableList()
        val entry = DownloadHistoryItem(
            id = "${System.currentTimeMillis()}_${fileName.hashCode()}",
            fileName = fileName,
            url = url,
            formatLabel = formatLabel,
            isAudio = isAudio,
            timestampMs = System.currentTimeMillis()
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
                }
            )
        }

        prefs.edit().putString(KEY_ITEMS, array.toString()).apply()
    }

    fun clearAll(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_ITEMS)
            .apply()
    }
}
