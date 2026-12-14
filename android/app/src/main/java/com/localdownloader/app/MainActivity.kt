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
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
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
    }

    private lateinit var binding: ActivityMainBinding
    private var isFetching = false
    private var remoteSettings: RemoteSettings = RemoteSettings()
    private var activeBottomSheet: BottomSheetDialog? = null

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
        loadRemoteConfig()
        handleIncomingIntent(intent)

        // Quietly check for app updates and keep embedded yt-dlp engine updated
        lifecycleScope.launch(Dispatchers.IO) {
            AppUpdateManager.checkForUpdates(applicationContext)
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
        updateHistoryButtonLabel()
    }

    private fun updateHistoryButtonLabel() {
        val count = DownloadHistoryManager.getAll(this).size
        binding.btnHistory.text = "History ($count)"
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun loadRemoteConfig() {
        RemoteConfigManager.fetchAndActivate(applicationContext) { settings ->
            remoteSettings = settings
            runOnUiThread {
                binding.topSocialBar.visibility =
                    if (settings.showCommunitySection) View.VISIBLE else View.GONE
                if (settings.appNoticeMessage.isNotBlank()) {
                    showStatus(settings.appNoticeMessage, isError = false)
                }
            }
        }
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
            openExternalUrl(remoteSettings.facebookUrl)
        }

        binding.btnTelegram.setOnClickListener {
            openExternalUrl(remoteSettings.telegramUrl)
        }

        binding.btnHistory.setOnClickListener {
            showHistorySheet()
        }

        attachBubbleSwitchListener()
    }

    private fun showHistorySheet() {
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_history, null)
        dialog.setContentView(view)

        val tvHeader = view.findViewById<TextView>(R.id.tvHistoryHeader)
        val btnClear = view.findViewById<MaterialButton>(R.id.btnClearHistory)
        val tvEmpty = view.findViewById<TextView>(R.id.tvHistoryEmpty)
        val scrollHistory = view.findViewById<ScrollView>(R.id.scrollHistory)
        val container = view.findViewById<LinearLayout>(R.id.layoutHistoryItems)

        fun render() {
            val items = DownloadHistoryManager.getAll(this)
            tvHeader.text = "Local History (${items.size})"
            binding.btnHistory.text = "History (${items.size})"
            container.removeAllViews()

            if (items.isEmpty()) {
                tvEmpty.visibility = View.VISIBLE
                scrollHistory.visibility = View.GONE
                btnClear.visibility = View.GONE
                return
            }

            tvEmpty.visibility = View.GONE
            scrollHistory.visibility = View.VISIBLE
            btnClear.visibility = View.VISIBLE

            val dateFmt = java.text.SimpleDateFormat("dd MMM, hh:mm a", java.util.Locale.getDefault())
            for (item in items) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, 18, 0, 18)
                }
                val titleView = TextView(this).apply {
                    text = item.fileName
                    textSize = 14f
                    setTextColor(ContextCompat.getColor(context, R.color.ink_primary))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                val metaView = TextView(this).apply {
                    val whenStr = if (item.timestampMs > 0L) {
                        dateFmt.format(java.util.Date(item.timestampMs))
                    } else {
                        ""
                    }
                    text = listOfNotNull(
                        item.formatLabel.takeIf { it.isNotBlank() },
                        whenStr.takeIf { it.isNotBlank() }
                    ).joinToString(" · ")
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(context, R.color.ink_secondary))
                }
                val divider = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        1
                    ).apply { topMargin = 14 }
                    setBackgroundColor(ContextCompat.getColor(context, R.color.border_subtle))
                }
                row.addView(titleView)
                row.addView(metaView)
                container.addView(row)
                container.addView(divider)
            }
        }

        btnClear.setOnClickListener {
            DownloadHistoryManager.clearAll(this)
            render()
        }

        render()
        val maxScrollPx = (resources.displayMetrics.heightPixels * 0.5f).toInt()
        scrollHistory.post {
            if (scrollHistory.height > maxScrollPx) {
                scrollHistory.layoutParams = scrollHistory.layoutParams.apply {
                    height = maxScrollPx
                }
            }
        }
        dialog.show()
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
                if (remoteSettings.autoFetchOnShare) {
                    openQuickSheetAndFetch(cleaned, openedFromShare = true)
                }
            }
            return
        }

        if (intent?.getBooleanExtra(EXTRA_FROM_BUBBLE, false) == true) {
            val clipUrl = readClipboardUrl()
            if (VideoFormatFetcher.isValidWebUrl(clipUrl)) {
                binding.etUrl.setText(clipUrl)
                binding.etUrl.setSelection(clipUrl.length)
                DownloadService.showQuickDownloadNotification(this, clipUrl)
                openQuickSheetAndFetch(clipUrl, openedFromShare = false)
            }
        }
    }

    private fun onFetchClick() {
        if (remoteSettings.maintenanceMode) {
            showStatus(
                remoteSettings.appNoticeMessage.ifBlank { "Service is temporarily paused." },
                isError = true
            )
            return
        }
        val url = VideoFormatFetcher.extractFirstUrl(binding.etUrl.text.toString())
        if (!VideoFormatFetcher.isValidWebUrl(url)) {
            showStatus("Please paste a valid http/https video link.", isError = true)
            return
        }
        DownloadService.showQuickDownloadNotification(this, url)
        openQuickSheetAndFetch(url, openedFromShare = false)
    }

    /**
     * Snaptube-style fast flow:
     * Open the compact bottom sheet immediately, show inline loading while fetching formats,
     * populate resolutions right in place, and allow returning cleanly to the previous app.
     */
    private fun openQuickSheetAndFetch(url: String, openedFromShare: Boolean) {
        if (isFetching) return
        isFetching = true
        binding.btnFetch.isEnabled = false
        binding.progressBar.visibility = View.GONE

        activeBottomSheet?.dismiss()
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_formats, null)
        dialog.setContentView(view)
        activeBottomSheet = dialog

        val tvTitle = view.findViewById<TextView>(R.id.tvVideoTitle)
        val layoutLoading = view.findViewById<LinearLayout>(R.id.layoutSheetLoading)
        val scrollFormats = view.findViewById<ScrollView>(R.id.scrollFormats)
        val rgFormats = view.findViewById<RadioGroup>(R.id.rgFormats)
        val btnCancel = view.findViewById<MaterialButton>(R.id.btnSheetCancel)
        val btnStart = view.findViewById<MaterialButton>(R.id.btnStartDownload)

        tvTitle.text = url
        layoutLoading.visibility = View.VISIBLE
        scrollFormats.visibility = View.GONE
        btnStart.isEnabled = false
        btnCancel.text = if (openedFromShare) "Back" else "Cancel"

        btnCancel.setOnClickListener {
            dialog.dismiss()
            if (openedFromShare) {
                moveTaskToBack(true)
            }
        }

        dialog.setOnDismissListener {
            if (activeBottomSheet == dialog) {
                activeBottomSheet = null
            }
        }

        dialog.show()

        lifecycleScope.launch {
            try {
                val metadata = withContext(Dispatchers.IO) {
                    VideoFormatFetcher.fetchFormats(applicationContext, url)
                }

                if (!dialog.isShowing) return@launch

                val filteredOptions = if (remoteSettings.enableAudioTab) {
                    metadata.options
                } else {
                    metadata.options.filter { !it.isAudio }.ifEmpty { metadata.options }
                }

                tvTitle.text = if (metadata.note != null) {
                    "${metadata.title}\n${metadata.note}"
                } else {
                    metadata.title
                }

                layoutLoading.visibility = View.GONE
                scrollFormats.visibility = View.VISIBLE
                rgFormats.removeAllViews()

                val defaultQualityTag = "${remoteSettings.defaultVideoQuality}p"
                val defaultIndex = filteredOptions
                    .indexOfFirst { !it.isAudio && it.label.contains(defaultQualityTag) }
                    .let { if (it >= 0) it else 0 }

                var selectedOption = filteredOptions[defaultIndex]

                val maxScrollPx = (resources.displayMetrics.heightPixels * 0.45f).toInt()
                scrollFormats.post {
                    if (scrollFormats.height > maxScrollPx) {
                        scrollFormats.layoutParams = scrollFormats.layoutParams.apply {
                            height = maxScrollPx
                        }
                    }
                }

                filteredOptions.forEachIndexed { index, option ->
                    val sizeLabel = VideoFormatFetcher.formatBytes(option.sizeBytes)
                    val fullLabel = if (sizeLabel != null) "${option.label} · $sizeLabel" else option.label
                    val rb = RadioButton(this@MainActivity).apply {
                        id = View.generateViewId()
                        text = fullLabel
                        textSize = 15f
                        setPadding(12, 18, 12, 18)
                        setTextColor(ContextCompat.getColor(context, R.color.ink_primary))
                        isChecked = index == defaultIndex
                        tag = index
                    }
                    rgFormats.addView(rb)
                }

                rgFormats.setOnCheckedChangeListener { group: RadioGroup, checkedId: Int ->
                    val checked = group.findViewById<RadioButton>(checkedId)
                    val idx = checked?.tag as? Int ?: 0
                    selectedOption = filteredOptions.getOrElse(idx) { selectedOption }
                }

                btnStart.isEnabled = true
                btnStart.setOnClickListener {
                    dialog.dismiss()
                    startBackgroundDownload(metadata.resolvedUrl, selectedOption, openedFromShare)
                }
            } catch (e: Exception) {
                if (dialog.isShowing) {
                    dialog.dismiss()
                }
                showStatus(e.localizedMessage ?: "Could not fetch video formats.", isError = true)
            } finally {
                isFetching = false
                binding.btnFetch.isEnabled = true
            }
        }
    }

    private fun startBackgroundDownload(
        url: String,
        option: FormatOption,
        openedFromShare: Boolean
    ) {
        val serviceIntent = Intent(this, DownloadService::class.java).apply {
            action = DownloadService.ACTION_START_DOWNLOAD
            putExtra(DownloadService.EXTRA_URL, url)
            putExtra(DownloadService.EXTRA_FORMAT, option.formatSelector)
            putExtra(DownloadService.EXTRA_IS_AUDIO, option.isAudio)
            putExtra(DownloadService.EXTRA_EXT, option.ext)
            putExtra(DownloadService.EXTRA_AUDIO_QUALITY, option.audioQuality)
            putExtra(DownloadService.EXTRA_LABEL, option.label)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        val confirmMsg = "Download started silently in background."
        showStatus(confirmMsg, isError = false)
        Toast.makeText(this, confirmMsg, Toast.LENGTH_SHORT).show()

        if (openedFromShare) {
            moveTaskToBack(true)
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
}
