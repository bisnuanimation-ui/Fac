package com.linkdrop.downloader

import android.Manifest
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.linkdrop.downloader.databinding.ActivityMainBinding
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var isBusy = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* Permissions handled gracefully */ }

    private data class FormatPreset(
        val id: String,
        val label: String,
        val isAudio: Boolean,
        val formatSelector: String,
        val ext: String,
        val audioQuality: String? = null
    )

    private val presets = listOf(
        FormatPreset("mp3_320", "Audio · MP3 320 kbps", true, "bestaudio/best", "mp3", "320K"),
        FormatPreset("mp3_192", "Audio · MP3 192 kbps", true, "bestaudio/best", "mp3", "192K"),
        FormatPreset("m4a", "Audio · M4A Original", true, "bestaudio[ext=m4a]/bestaudio/best", "m4a", "0"),
        FormatPreset("4k", "Video · 4K Ultra HD (2160p)", false, "bestvideo[height<=2160][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=2160]+bestaudio/best[height<=2160]/best", "mp4"),
        FormatPreset("2k", "Video · 2K Quad HD (1440p)", false, "bestvideo[height<=1440][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=1440]+bestaudio/best[height<=1440]/best", "mp4"),
        FormatPreset("1080p", "Video · Full HD (1080p)", false, "bestvideo[height<=1080][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=1080]+bestaudio/best[height<=1080]/best", "mp4"),
        FormatPreset("720p", "Video · HD (720p)", false, "bestvideo[height<=720][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=720]+bestaudio/best[height<=720]/best", "mp4"),
        FormatPreset("480p", "Video · SD (480p)", false, "bestvideo[height<=480][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=480]+bestaudio/best[height<=480]/best", "mp4"),
        FormatPreset("360p", "Video · Fast (360p)", false, "bestvideo[height<=360][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=360]+bestaudio/best[height<=360]/best", "mp4")
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        requestInitialPermissions()
        setupUi()
        handleIncomingIntent(intent)

        // Quietly keep on-device yt-dlp engine initialized & up to date
        lifecycleScope.launch(Dispatchers.IO) {
            LinkDropApp.ensureEngineReady(applicationContext)
            try {
                YoutubeDL.getInstance().updateYoutubeDL(applicationContext)
            } catch (_: Exception) {
                // Offline or already up to date
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun requestInitialPermissions() {
        val needed = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_MEDIA_VIDEO)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun setupUi() {
        binding.btnPaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val text = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            val cleaned = extractUrl(text)
            if (cleaned.isNotEmpty()) {
                binding.etUrl.setText(cleaned)
                binding.etUrl.setSelection(cleaned.length)
            }
        }

        binding.etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                onSubmitUrl()
                true
            } else {
                false
            }
        }

        binding.btnDownload.setOnClickListener {
            onSubmitUrl()
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val cleaned = extractUrl(sharedText)
            if (cleaned.isNotEmpty()) {
                binding.etUrl.setText(cleaned)
                binding.etUrl.setSelection(cleaned.length)
                showFormatSheet(cleaned)
            }
        }
    }

    private fun extractUrl(raw: String): String {
        val regex = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
        return regex.find(raw.trim())?.value?.trimEnd(')', ',', '.', ';') ?: raw.trim()
    }

    private fun onSubmitUrl() {
        val url = extractUrl(binding.etUrl.text.toString())
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            showStatus("সঠিক একটি ভিডিও লিংক পেস্ট করুন।", isError = true)
            return
        }
        showFormatSheet(url)
    }

    private fun showFormatSheet(url: String) {
        if (isBusy) return
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_formats, null)
        dialog.setContentView(view)

        val tvTitle = view.findViewById<TextView>(R.id.tvVideoTitle)
        val rgFormats = view.findViewById<RadioGroup>(R.id.rgFormats)
        val btnStart = view.findViewById<MaterialButton>(R.id.btnStartDownload)

        tvTitle.text = url

        var selectedPreset = presets.first { it.id == "720p" }
        presets.forEachIndexed { index, preset ->
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                text = preset.label
                textSize = 15f
                setPadding(12, 22, 12, 22)
                setTextColor(ContextCompat.getColor(context, R.color.ink_primary))
                isChecked = preset.id == selectedPreset.id
                tag = index
            }
            rgFormats.addView(rb)
        }

        rgFormats.setOnCheckedChangeListener { group, checkedId ->
            val checked = group.findViewById<RadioButton>(checkedId)
            val idx = checked?.tag as? Int ?: 0
            selectedPreset = presets.getOrElse(idx) { selectedPreset }
        }

        btnStart.setOnClickListener {
            dialog.dismiss()
            startNativeDownload(url, selectedPreset)
        }

        dialog.show()
    }

    private fun saveToPublicMediaStore(sourceFile: File, isAudio: Boolean, ext: String): String? {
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

            val resolver = contentResolver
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
                this,
                arrayOf(destFile.absolutePath),
                arrayOf(mimeType),
                null
            )
            return destFile.name
        }
    }

    private fun startNativeDownload(url: String, preset: FormatPreset) {
        isBusy = true
        binding.btnDownload.isEnabled = false
        binding.progressBar.visibility = View.VISIBLE
        binding.progressBar.progress = 0
        showStatus("অ্যাপের ভেতরে ডাউনলোড হচ্ছে...", isError = false)

        lifecycleScope.launch {
            // Download inside app private cache first (never fails with Scoped Storage errors)
            val tempDir = File(cacheDir, "linkdrop_tmp_${System.currentTimeMillis()}").apply {
                mkdirs()
            }

            try {
                val savedDisplayName = withContext(Dispatchers.IO) {
                    val ready = LinkDropApp.ensureEngineReady(applicationContext)
                    if (!ready) {
                        throw IllegalStateException("Engine initialization failed")
                    }

                    val request = YoutubeDLRequest(url).apply {
                        addOption("--no-playlist")
                        addOption("--no-mtime")
                        addOption("-f", preset.formatSelector)
                        addOption("-o", "${tempDir.absolutePath}/%(title).80s.%(ext)s")
                        if (preset.isAudio) {
                            addOption("-x")
                            addOption("--audio-format", preset.ext)
                            preset.audioQuality?.let { addOption("--audio-quality", it) }
                        } else {
                            addOption("--merge-output-format", "mp4")
                        }
                    }

                    YoutubeDL.getInstance().execute(request) { progress, _, _ ->
                        runOnUiThread {
                            binding.progressBar.progress = progress.toInt().coerceIn(0, 100)
                            showStatus("ডাউনলোড হচ্ছে... ${progress.toInt()}%", isError = false)
                        }
                    }

                    val tempFile = tempDir.listFiles()
                        ?.filter { it.isFile && it.length() > 1024 }
                        ?.maxByOrNull { it.lastModified() }
                        ?: throw IllegalStateException("ফাইল তৈরি হয়নি।")

                    val ext = tempFile.extension.ifBlank { preset.ext }
                    saveToPublicMediaStore(tempFile, preset.isAudio, ext)
                        ?: throw IllegalStateException("গ্যালারিতে সেভ করা যায়নি।")
                }

                sendNotification(savedDisplayName)
                showStatus("সেভ সম্পন্ন: $savedDisplayName", isError = false)
                showCompletionDialog(savedDisplayName)
            } catch (e: Exception) {
                val detail = e.localizedMessage?.take(140) ?: "অজানা সমস্যা"
                showStatus("ডাউনলোড করা যায়নি: $detail", isError = true)
            } finally {
                tempDir.deleteRecursively()
                isBusy = false
                binding.btnDownload.isEnabled = true
                binding.progressBar.visibility = View.GONE
            }
        }
    }

    private fun showStatus(message: String, isError: Boolean) {
        binding.tvStatus.visibility = View.VISIBLE
        binding.tvStatus.text = message
        binding.tvStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (isError) R.color.error_red else R.color.ink_secondary
            )
        )
    }

    private fun showCompletionDialog(fileName: String) {
        AlertDialog.Builder(this)
            .setTitle("ডাউনলোড সম্পন্ন!")
            .setMessage("ফাইলটি আপনার ফোনের গ্যালারি/মিডিয়া ফোল্ডারে সেভ হয়েছে:\n$fileName")
            .setPositiveButton("ঠিক আছে", null)
            .show()
    }

    private fun sendNotification(fileName: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val notification = NotificationCompat.Builder(this, LinkDropApp.DOWNLOAD_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("ডাউনলোড সম্পন্ন")
            .setContentText(fileName)
            .setAutoCancel(true)
            .build()
        manager.notify(fileName.hashCode(), notification)
    }
}
