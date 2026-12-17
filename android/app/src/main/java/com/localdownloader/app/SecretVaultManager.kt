package com.localdownloader.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

data class VaultMediaItem(
    val id: String,
    val fileName: String,
    val filePath: String,
    val isVideo: Boolean,
    val sizeBytes: Long,
    val addedAtMs: Long
)

object SecretVaultManager {

    private const val PREFS_NAME = "secret_vault_prefs"
    private const val KEY_PIN = "vault_pin"
    private const val KEY_INDEX = "vault_items_json"

    fun hasPin(context: Context): Boolean {
        return !context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PIN, null)
            .isNullOrBlank()
    }

    fun setPin(context: Context, pin: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PIN, pin.trim())
            .apply()
    }

    fun verifyPin(context: Context, pin: String): Boolean {
        val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PIN, null) ?: return false
        return saved == pin.trim()
    }

    private fun vaultDir(context: Context): File {
        val dir = File(context.filesDir, "secret_vault")
        if (!dir.exists()) dir.mkdirs()
        val nomedia = File(dir, ".nomedia")
        if (!nomedia.exists()) {
            try { nomedia.createNewFile() } catch (_: Exception) {}
        }
        return dir
    }

    fun listItems(context: Context): List<VaultMediaItem> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_INDEX, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<VaultMediaItem>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val path = o.optString("filePath")
                if (path.isNotBlank() && File(path).exists()) {
                    list.add(
                        VaultMediaItem(
                            id = o.optString("id"),
                            fileName = o.optString("fileName"),
                            filePath = path,
                            isVideo = o.optBoolean("isVideo", true),
                            sizeBytes = o.optLong("sizeBytes", 0L),
                            addedAtMs = o.optLong("addedAtMs", 0L)
                        )
                    )
                }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun hideUri(context: Context, sourceUri: Uri, fallbackName: String = "hidden_media", forceIsVideo: Boolean? = null): VaultMediaItem {
        val resolver = context.contentResolver
        val mime = resolver.getType(sourceUri).orEmpty().lowercase()
        var displayName = fallbackName
        try {
            resolver.query(sourceUri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    displayName = c.getString(0) ?: displayName
                }
            }
        } catch (_: Exception) {
        }
        val isVideo = forceIsVideo ?: (mime.startsWith("video/") ||
            displayName.lowercase().let { it.endsWith(".mp4") || it.endsWith(".mkv") || it.endsWith(".webm") || it.endsWith(".mov") })

        val id = "v_${System.currentTimeMillis()}_${(1000..9999).random()}"
        val destFile = File(vaultDir(context), "${id}.vault")
        resolver.openInputStream(sourceUri)?.use { input ->
            FileOutputStream(destFile).use { out ->
                input.copyTo(out, 128 * 1024)
            }
        } ?: throw IllegalStateException("Could not read selected file.")

        val item = VaultMediaItem(
            id = id,
            fileName = displayName,
            filePath = destFile.absolutePath,
            isVideo = isVideo,
            sizeBytes = destFile.length(),
            addedAtMs = System.currentTimeMillis()
        )
        val current = listItems(context).toMutableList()
        current.add(0, item)
        saveIndex(context, current)
        return item
    }

    fun unhideToGallery(context: Context, item: VaultMediaItem): Boolean {
        val src = File(item.filePath)
        if (!src.exists()) return false
        val mime = if (item.isVideo) "video/mp4" else "image/jpeg"
        val relDir = if (item.isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES

        val exported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val col = if (item.isVideo) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val vals = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, item.fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$relDir/local downloader")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(col, vals) ?: return false
            try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(src).use { input -> input.copyTo(out, 128 * 1024) }
                }
                vals.clear()
                vals.put(MediaStore.MediaColumns.IS_PENDING, 0)
                context.contentResolver.update(uri, vals, null, null)
                true
            } catch (_: Exception) {
                context.contentResolver.delete(uri, null, null)
                false
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(relDir), "local downloader")
            if (!dir.exists()) dir.mkdirs()
            val out = File(dir, item.fileName)
            FileInputStream(src).use { input -> FileOutputStream(out).use { os -> input.copyTo(os, 128 * 1024) } }
            MediaScannerConnection.scanFile(context, arrayOf(out.absolutePath), arrayOf(mime), null)
            true
        }

        if (exported) {
            deleteItem(context, item.id)
        }
        return exported
    }

    fun deleteItem(context: Context, id: String) {
        val current = listItems(context)
        current.find { it.id == id }?.let {
            try { File(it.filePath).delete() } catch (_: Exception) {}
        }
        saveIndex(context, current.filter { it.id != id })
    }

    private fun saveIndex(context: Context, items: List<VaultMediaItem>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(JSONObject().apply {
                put("id", item.id)
                put("fileName", item.fileName)
                put("filePath", item.filePath)
                put("isVideo", item.isVideo)
                put("sizeBytes", item.sizeBytes)
                put("addedAtMs", item.addedAtMs)
            })
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_INDEX, arr.toString())
            .apply()
    }
}
