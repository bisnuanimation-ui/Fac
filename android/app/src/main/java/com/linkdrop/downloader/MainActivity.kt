package com.linkdrop.downloader

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.linkdrop.downloader.databinding.ActivityMainBinding
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FROM_BUBBLE = "extra_from_bubble"
    }

    private lateinit var binding: ActivityMainBinding

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* Permissions handled gracefully */ }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (canDrawOverlays()) {
            startBubbleService()
            binding.switchBubble.isChecked = true
        } else {
            binding.switchBubble.isChecked = false
            showStatus("ফ্লোটিং বাবল চালু করতে Overlay পারমিশন দিন।", isError = true)
        }
    }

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

        // Quietly keep embedded yt-dlp engine updated in background
        lifecycleScope.launch(Dispatchers.IO) {
            LinkDropApp.ensureEngineReady(applicationContext)
            try {
                YoutubeDL.getInstance().updateYoutubeDL(applicationContext)
            } catch (_: Exception) {
                // Offline or already latest
            }
        }
    }

    override fun onResume() {
        super.onResume()
        binding.switchBubble.setOnCheckedChangeListener(null)
        binding.switchBubble.isChecked = FloatingBubbleService.isRunning && canDrawOverlays()
        attachBubbleSwitchListener()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun canDrawOverlays(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(this)
        } else {
            true
        }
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
            val cleaned = readClipboardUrl()
            if (cleaned.isNotEmpty()) {
                binding.etUrl.setText(cleaned)
                binding.etUrl.setSelection(cleaned.length)
                binding.tvStatus.visibility = View.GONE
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

        attachBubbleSwitchListener()
    }

    private fun attachBubbleSwitchListener() {
        binding.switchBubble.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                if (canDrawOverlays()) {
                    startBubbleService()
                } else {
                    guideOverlayPermission()
                }
            } else {
                stopService(Intent(this, FloatingBubbleService::class.java))
            }
        }
    }

    private fun guideOverlayPermission() {
        AlertDialog.Builder(this)
            .setTitle("ফ্লোটিং বাবল পারমিশন")
            .setMessage("অন্য অ্যাপের ওপরে দ্রুত ডাউনলোড বাবল দেখাতে 'Display over other apps' অনুমতি চালু করুন।")
            .setPositiveButton("সেটিংস খুলুন") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    overlayPermissionLauncher.launch(intent)
                }
            }
            .setNegativeButton("এখন না") { _, _ ->
                binding.switchBubble.isChecked = false
            }
            .show()
    }

    private fun startBubbleService() {
        val intent = Intent(this, FloatingBubbleService::class.java)
        ContextCompat.startForegroundService(this, intent)
        showStatus("ফ্লোটিং বাবল চালু হয়েছে।", isError = false)
    }

    private fun readClipboardUrl(): String {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        return VideoDownloadEngine.extractFirstUrl(text)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val cleaned = VideoDownloadEngine.extractFirstUrl(sharedText)
            if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
                binding.etUrl.setText(cleaned)
                binding.etUrl.setSelection(cleaned.length)
                DownloadService.showQuickDownloadNotification(this, cleaned)
                showFormatSheet(cleaned)
            }
            return
        }

        if (intent?.getBooleanExtra(EXTRA_FROM_BUBBLE, false) == true) {
            val clipUrl = readClipboardUrl()
            if (clipUrl.startsWith("http://") || clipUrl.startsWith("https://")) {
                binding.etUrl.setText(clipUrl)
                binding.etUrl.setSelection(clipUrl.length)
                DownloadService.showQuickDownloadNotification(this, clipUrl)
                showFormatSheet(clipUrl)
            }
        }
    }

    private fun onSubmitUrl() {
        val url = VideoDownloadEngine.extractFirstUrl(binding.etUrl.text.toString())
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            showStatus("সঠিক একটি ভিডিও লিংক পেস্ট করুন।", isError = true)
            return
        }
        DownloadService.showQuickDownloadNotification(this, url)
        showFormatSheet(url)
    }

    private fun showFormatSheet(url: String) {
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
            startBackgroundDownload(url, selectedPreset)
        }

        dialog.show()
    }

    private fun startBackgroundDownload(url: String, preset: FormatPreset) {
        val serviceIntent = Intent(this, DownloadService::class.java).apply {
            action = DownloadService.ACTION_START_DOWNLOAD
            putExtra(DownloadService.EXTRA_URL, url)
            putExtra(DownloadService.EXTRA_FORMAT, preset.formatSelector)
            putExtra(DownloadService.EXTRA_IS_AUDIO, preset.isAudio)
            putExtra(DownloadService.EXTRA_EXT, preset.ext)
            putExtra(DownloadService.EXTRA_AUDIO_QUALITY, preset.audioQuality)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        showStatus("ব্যাকগ্রাউন্ডে ডাউনলোড শুরু হয়েছে — নোটিফিকেশন বারে অগ্রগতি দেখুন।", isError = false)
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
}
