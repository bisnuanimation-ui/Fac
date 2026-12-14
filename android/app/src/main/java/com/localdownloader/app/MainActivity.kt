package com.localdownloader.app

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
import com.localdownloader.app.R
import com.localdownloader.app.databinding.ActivityMainBinding
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FROM_BUBBLE = "extra_from_bubble"
        private const val FACEBOOK_URL = "https://www.facebook.com/share/1A3LRdQkkb/"
        private const val TELEGRAM_URL = "https://t.me/vBnCZb49IpVlYTJl"
    }

    private lateinit var binding: ActivityMainBinding
    private var isFetching = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* Handled gracefully */ }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (canDrawOverlays()) {
            startBubbleService()
            binding.switchBubble.isChecked = true
        } else {
            binding.switchBubble.isChecked = false
            showStatus("Enable 'Display over other apps' to use the floating bubble.", isError = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        requestInitialPermissions()
        setupUi()
        handleIncomingIntent(intent)

        // Quietly keep embedded yt-dlp engine updated in background
        lifecycleScope.launch(Dispatchers.IO) {
            LocalDownloaderApp.ensureEngineReady(applicationContext)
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
            ) needed.add(Manifest.permission.POST_NOTIFICATIONS)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO)
                != PackageManager.PERMISSION_GRANTED
            ) needed.add(Manifest.permission.READ_MEDIA_VIDEO)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) needed.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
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
                onFetchClick()
                true
            } else {
                false
            }
        }

        binding.btnFetch.setOnClickListener {
            onFetchClick()
        }

        binding.btnFacebook.setOnClickListener {
            openExternalUrl(FACEBOOK_URL)
        }

        binding.btnTelegram.setOnClickListener {
            openExternalUrl(TELEGRAM_URL)
        }

        attachBubbleSwitchListener()
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            showStatus("Could not open link.", isError = true)
        }
    }

    private fun attachBubbleSwitchListener() {
        binding.switchBubble.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                if (canDrawOverlays()) startBubbleService() else guideOverlayPermission()
            } else {
                stopService(Intent(this, FloatingBubbleService::class.java))
            }
        }
    }

    private fun guideOverlayPermission() {
        AlertDialog.Builder(this)
            .setTitle("Floating bubble permission")
            .setMessage("Enable 'Display over other apps' so you can trigger downloads from anywhere.")
            .setPositiveButton("Open settings") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    overlayPermissionLauncher.launch(intent)
                }
            }
            .setNegativeButton("Not now") { _, _ ->
                binding.switchBubble.isChecked = false
            }
            .show()
    }

    private fun startBubbleService() {
        val intent = Intent(this, FloatingBubbleService::class.java)
        ContextCompat.startForegroundService(this, intent)
        showStatus("Floating bubble enabled.", isError = false)
    }

    private fun readClipboardUrl(): String {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        return VideoFormatFetcher.extractFirstUrl(text)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val cleaned = VideoFormatFetcher.extractFirstUrl(sharedText)
            if (VideoFormatFetcher.isValidWebUrl(cleaned)) {
                binding.etUrl.setText(cleaned)
                binding.etUrl.setSelection(cleaned.length)
                DownloadService.showQuickDownloadNotification(this, cleaned)
                fetchAndShowFormats(cleaned)
            }
            return
        }

        if (intent?.getBooleanExtra(EXTRA_FROM_BUBBLE, false) == true) {
            val clipUrl = readClipboardUrl()
            if (VideoFormatFetcher.isValidWebUrl(clipUrl)) {
                binding.etUrl.setText(clipUrl)
                binding.etUrl.setSelection(clipUrl.length)
                DownloadService.showQuickDownloadNotification(this, clipUrl)
                fetchAndShowFormats(clipUrl)
            }
        }
    }

    private fun onFetchClick() {
        val url = VideoFormatFetcher.extractFirstUrl(binding.etUrl.text.toString())
        if (!VideoFormatFetcher.isValidWebUrl(url)) {
            showStatus("Please paste a valid http/https video link.", isError = true)
            return
        }
        DownloadService.showQuickDownloadNotification(this, url)
        fetchAndShowFormats(url)
    }

    private fun fetchAndShowFormats(url: String) {
        if (isFetching) return
        isFetching = true
        binding.btnFetch.isEnabled = false
        binding.progressBar.visibility = View.VISIBLE
        showStatus("Fetching available formats...", isError = false)

        lifecycleScope.launch {
            try {
                val metadata = withContext(Dispatchers.IO) {
                    VideoFormatFetcher.fetchFormats(applicationContext, url)
                }
                binding.tvStatus.visibility = View.GONE
                showFormatSheet(metadata)
            } catch (e: Exception) {
                showStatus(e.localizedMessage ?: "Could not fetch video formats.", isError = true)
            } finally {
                isFetching = false
                binding.btnFetch.isEnabled = true
                binding.progressBar.visibility = View.GONE
            }
        }
    }

    private fun showFormatSheet(metadata: MediaMetadata) {
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_formats, null)
        dialog.setContentView(view)

        val tvTitle = view.findViewById<TextView>(R.id.tvVideoTitle)
        val rgFormats = view.findViewById<RadioGroup>(R.id.rgFormats)
        val btnStart = view.findViewById<MaterialButton>(R.id.btnStartDownload)
        val scrollFormats = view.findViewById<android.widget.ScrollView>(R.id.scrollFormats)

        tvTitle.text = if (metadata.note != null) {
            "${metadata.title}\n${metadata.note}"
        } else {
            metadata.title
        }

        val options = metadata.options
        var selectedOption = options.first()

        // Cap format list height cleanly at ~45% of screen height (avoids invalid XML maxHeight on ScrollView)
        val maxScrollPx = (resources.displayMetrics.heightPixels * 0.45f).toInt()
        scrollFormats.post {
            if (scrollFormats.height > maxScrollPx) {
                scrollFormats.layoutParams = scrollFormats.layoutParams.apply {
                    height = maxScrollPx
                }
            }
        }

        options.forEachIndexed { index, option ->
            val sizeLabel = VideoFormatFetcher.formatBytes(option.sizeBytes)
            val fullLabel = if (sizeLabel != null) "${option.label} · $sizeLabel" else option.label
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                text = fullLabel
                textSize = 15f
                setPadding(12, 20, 12, 20)
                setTextColor(ContextCompat.getColor(context, R.color.ink_primary))
                isChecked = index == 0
                tag = index
            }
            rgFormats.addView(rb)
        }

        rgFormats.setOnCheckedChangeListener { group: RadioGroup, checkedId: Int ->
            val checked = group.findViewById<RadioButton>(checkedId)
            val idx = checked?.tag as? Int ?: 0
            selectedOption = options.getOrElse(idx) { selectedOption }
        }

        btnStart.setOnClickListener {
            dialog.dismiss()
            startBackgroundDownload(metadata.resolvedUrl, selectedOption)
        }

        dialog.show()
    }

    private fun startBackgroundDownload(url: String, option: FormatOption) {
        val serviceIntent = Intent(this, DownloadService::class.java).apply {
            action = DownloadService.ACTION_START_DOWNLOAD
            putExtra(DownloadService.EXTRA_URL, url)
            putExtra(DownloadService.EXTRA_FORMAT, option.formatSelector)
            putExtra(DownloadService.EXTRA_IS_AUDIO, option.isAudio)
            putExtra(DownloadService.EXTRA_EXT, option.ext)
            putExtra(DownloadService.EXTRA_AUDIO_QUALITY, option.audioQuality)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        showStatus("Downloading in background — check notifications for progress.", isError = false)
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
