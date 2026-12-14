package com.localdownloader.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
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
import com.localdownloader.app.databinding.ActivityMainBinding
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FROM_BUBBLE = "extra_from_bubble"
    }

    private enum class SectionTab {
        DOWNLOADER, HISTORY, COMMUNITY
    }

    private lateinit var binding: ActivityMainBinding
    private var isFetching = false
    private var remoteSettings: RemoteSettings = RemoteSettings()
    private var activeBottomSheet: BottomSheetDialog? = null
    private var currentTab: SectionTab = SectionTab.DOWNLOADER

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
        selectTab(SectionTab.DOWNLOADER)
        loadRemoteConfig()
        handleIncomingIntent(intent)

        // Check for app updates and keep embedded yt-dlp engine updated
        lifecycleScope.launch(Dispatchers.IO) {
            AppUpdateManager.checkForUpdates(applicationContext) { info ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Update available (${info.versionLabel})")
                            .setMessage("A new version of local downloader is ready. Download and install it now?")
                            .setPositiveButton("Update Now") { _, _ ->
                                AppUpdateManager.startUpdateDownload(applicationContext, info)
                                Toast.makeText(
                                    this@MainActivity,
                                    "Downloading update...",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            .setNegativeButton("Later", null)
                            .show()
                    }
                }
            }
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
        renderInlineHistory()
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
                val showCommunity = settings.showCommunitySection
                binding.topSocialBar.visibility = if (showCommunity) View.VISIBLE else View.GONE
                binding.tabCommunity.visibility = if (showCommunity) View.VISIBLE else View.GONE
                if (!showCommunity && currentTab == SectionTab.COMMUNITY) {
                    selectTab(SectionTab.DOWNLOADER)
                }
                if (settings.appNoticeMessage.isNotBlank()) {
                    binding.tvSubtitle.text = settings.appNoticeMessage
                } else {
                    binding.tvSubtitle.setText(R.string.subtitle_main)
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
        binding.btnBrandHome.setOnClickListener { selectTab(SectionTab.DOWNLOADER) }
        binding.tabDownloader.setOnClickListener { selectTab(SectionTab.DOWNLOADER) }
        binding.tabHistory.setOnClickListener {
            renderInlineHistory()
            selectTab(SectionTab.HISTORY)
        }
        binding.tabCommunity.setOnClickListener { selectTab(SectionTab.COMMUNITY) }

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

        binding.btnFetch.setOnClickListener { onFetchClick() }

        val openFb = View.OnClickListener { openExternalUrl(remoteSettings.facebookUrl) }
        val openTg = View.OnClickListener { openExternalUrl(remoteSettings.telegramUrl) }

        binding.btnFacebook.setOnClickListener(openFb)
        binding.btnCommunityFbIcon.setOnClickListener(openFb)
        binding.rowCommunityFacebook.setOnClickListener(openFb)

        binding.btnTelegram.setOnClickListener(openTg)
        binding.btnCommunityTgIcon.setOnClickListener(openTg)
        binding.rowCommunityTelegram.setOnClickListener(openTg)

        binding.btnInlineClearHistory.setOnClickListener {
            DownloadHistoryManager.clearAll(this)
            renderInlineHistory()
        }

        attachBubbleSwitchListener()
    }

    private fun selectTab(tab: SectionTab) {
        currentTab = tab

        binding.layoutDownloaderSection.visibility =
            if (tab == SectionTab.DOWNLOADER) View.VISIBLE else View.GONE
        binding.layoutHistorySection.visibility =
            if (tab == SectionTab.HISTORY) View.VISIBLE else View.GONE
        binding.layoutCommunitySection.visibility =
            if (tab == SectionTab.COMMUNITY) View.VISIBLE else View.GONE

        styleTab(binding.tabDownloader, tab == SectionTab.DOWNLOADER)
        styleTab(binding.tabHistory, tab == SectionTab.HISTORY)
        styleTab(binding.tabCommunity, tab == SectionTab.COMMUNITY)
    }

    private fun styleTab(tabView: TextView, active: Boolean) {
        if (active) {
            tabView.setBackgroundResource(R.drawable.bg_tab_active)
            tabView.setTextColor(ContextCompat.getColor(this, R.color.ink_primary))
            tabView.setTypeface(null, Typeface.BOLD)
        } else {
            tabView.background = null
            tabView.setTextColor(ContextCompat.getColor(this, R.color.ink_tab_inactive))
            tabView.setTypeface(null, Typeface.NORMAL)
        }
    }

    private fun renderInlineHistory() {
        val items = DownloadHistoryManager.getAll(this)
        val count = items.size
        binding.tabHistory.text = "History ($count)"
        binding.tvInlineHistoryCount.text =
            "$count ${if (count == 1) "download" else "downloads"} saved on this device"

        val container = binding.layoutInlineHistoryItems
        container.removeAllViews()

        if (items.isEmpty()) {
            binding.cardHistoryEmpty.visibility = View.VISIBLE
            binding.cardHistoryList.visibility = View.GONE
            binding.btnInlineClearHistory.visibility = View.GONE
            return
        }

        binding.cardHistoryEmpty.visibility = View.GONE
        binding.cardHistoryList.visibility = View.VISIBLE
        binding.btnInlineClearHistory.visibility = View.VISIBLE

        val density = resources.displayMetrics.density
        val padV = (14 * density).toInt()
        val dateFmt = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())

        items.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, padV, 0, padV)
            }
            val titleView = TextView(this).apply {
                text = item.fileName
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(context, R.color.ink_primary))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val metaView = TextView(this).apply {
                val whenStr = if (item.timestampMs > 0L) {
                    dateFmt.format(Date(item.timestampMs))
                } else {
                    ""
                }
                text = listOfNotNull(
                    item.formatLabel.takeIf { it.isNotBlank() },
                    whenStr.takeIf { it.isNotBlank() }
                ).joinToString(" · ")
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.ink_secondary))
                setPadding(0, (2 * density).toInt(), 0, 0)
            }
            row.addView(titleView)
            row.addView(metaView)
            container.addView(row)

            if (index < items.lastIndex) {
                val divider = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        1
                    )
                    setBackgroundColor(ContextCompat.getColor(context, R.color.divider_subtle))
                }
                container.addView(divider)
            }
        }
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
                selectTab(SectionTab.DOWNLOADER)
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
                selectTab(SectionTab.DOWNLOADER)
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
            showStatus("Paste a valid http/https video link first.", isError = true)
            return
        }
        DownloadService.showQuickDownloadNotification(this, url)
        openQuickSheetAndFetch(url, openedFromShare = false)
    }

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
