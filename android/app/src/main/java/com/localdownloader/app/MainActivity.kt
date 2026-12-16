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
    private var pendingUpdateInfo: UpdateInfo? = null
    private var lastUpdateCheckMs: Long = 0L
    private var shownUpdateDialogVersion: Long = 0L
    private var refreshConnectedAppsPermissions: (() -> Unit)? = null
    private var testOverlayManager: FloatingButtonOverlayManager? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* Handled gracefully */ }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (canDrawOverlays()) {
            Toast.makeText(this, "Overlay permission granted.", Toast.LENGTH_SHORT).show()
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
        checkAppUpdates(throttled = false)
        lifecycleScope.launch(Dispatchers.IO) {
            LocalDownloaderApp.ensureEngineReady(applicationContext)
            try {
                YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.NIGHTLY)
            } catch (_: Exception) {
                try {
                    YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.STABLE)
                } catch (_: Exception) {
                    // Offline or already latest
                }
            }
        }
    }

    private fun checkAppUpdates(throttled: Boolean) {
        val now = System.currentTimeMillis()
        if (throttled && now - lastUpdateCheckMs < 10 * 60 * 1000L) return
        lastUpdateCheckMs = now
        lifecycleScope.launch(Dispatchers.IO) {
            AppUpdateManager.checkForUpdates(applicationContext) { info ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        showUpdatePrompt(info)
                    }
                }
            }
        }
    }

    private fun showUpdatePrompt(info: UpdateInfo) {
        pendingUpdateInfo = info
        binding.tvUpdateBannerTitle.text = "New version (${info.versionLabel})"
        binding.cardUpdateBanner.visibility = View.VISIBLE
        binding.btnBannerUpdate.setOnClickListener {
            pendingUpdateInfo?.let { target ->
                AppUpdateManager.startUpdateDownload(applicationContext, target)
                Toast.makeText(this@MainActivity, "Downloading update...", Toast.LENGTH_SHORT).show()
            }
        }

        if (shownUpdateDialogVersion != info.versionCode) {
            shownUpdateDialogVersion = info.versionCode
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Update available (${info.versionLabel})")
                .setMessage("A new version of local downloader is ready. Download and install it now?")
                .setPositiveButton("Update Now") { _, _ ->
                    AppUpdateManager.startUpdateDownload(applicationContext, info)
                    Toast.makeText(this@MainActivity, "Downloading update...", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Later", null)
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        // Stop legacy FloatingBubbleService if an older install left it running
        stopService(Intent(this, FloatingBubbleService::class.java))
        DownloadHistoryManager.setProgressListener {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    renderInlineHistory()
                }
            }
        }
        renderInlineHistory()
        refreshConnectedAppsPermissions?.invoke()
        if (pendingUpdateInfo == null) {
            checkAppUpdates(throttled = true)
        }
    }

    override fun onPause() {
        DownloadHistoryManager.setProgressListener(null)
        super.onPause()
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

    private fun isAccessibilityServiceEnabled(): Boolean {
        return try {
            val expected = "$packageName/${SmartVideoAccessibilityService::class.java.name}"
            val expectedShort = "$packageName/.${SmartVideoAccessibilityService::class.java.simpleName}"
            val enabled = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            enabled.contains(expected, ignoreCase = true) ||
                enabled.contains(expectedShort, ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            pm?.isIgnoringBatteryOptimizations(packageName) == true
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

        binding.btnConnectedApps.setOnClickListener {
            showConnectedAppsSheet()
        }
    }

    private fun showConnectedAppsSheet() {
        val dialog = BottomSheetDialog(this)
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val inkPrimary = ContextCompat.getColor(this, R.color.ink_primary)
        val inkSecondary = ContextCompat.getColor(this, R.color.ink_secondary)
        val dividerColor = ContextCompat.getColor(this, R.color.divider_subtle)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bg_surface))
            setPadding(pad, pad, pad, (24 * density).toInt())
        }

        val title = TextView(this).apply {
            text = "Connected Apps"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(inkPrimary)
        }
        val subtitle = TextView(this).apply {
            text = "Show a small floating download button only while a video is playing in enabled apps."
            textSize = 13f
            setTextColor(inkSecondary)
            setPadding(0, (4 * density).toInt(), 0, (14 * density).toInt())
        }
        root.addView(title)
        root.addView(subtitle)

        val masterSwitch = com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = "Enable video-only floating button"
            textSize = 14f
            setTextColor(inkPrimary)
            isChecked = ConnectedAppsPrefs.isFeatureEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, isChecked ->
                ConnectedAppsPrefs.setFeatureEnabled(this@MainActivity, isChecked)
            }
        }
        root.addView(masterSwitch)

        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                1
            ).apply {
                topMargin = (8 * density).toInt()
                bottomMargin = (8 * density).toInt()
            }
            setBackgroundColor(dividerColor)
        })

        for (app in ConnectedAppsPrefs.SUPPORTED_APPS) {
            val sw = com.google.android.material.materialswitch.MaterialSwitch(this).apply {
                text = app.displayName
                textSize = 14f
                setTextColor(inkPrimary)
                isChecked = ConnectedAppsPrefs.isPackageEnabled(this@MainActivity, app.packageName)
                setOnCheckedChangeListener { _, isChecked ->
                    ConnectedAppsPrefs.setPackageEnabled(this@MainActivity, app.packageName, isChecked)
                }
            }
            root.addView(sw)
        }

        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                1
            ).apply {
                topMargin = (14 * density).toInt()
                bottomMargin = (10 * density).toInt()
            }
            setBackgroundColor(dividerColor)
        })

        val qualityHeader = TextView(this).apply {
            text = "Default Download Quality"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(inkPrimary)
            setPadding(0, 0, 0, (4 * density).toInt())
        }
        root.addView(qualityHeader)

        val autoQualitySwitch = com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = "Auto-download using saved quality"
            textSize = 13f
            setTextColor(inkPrimary)
            isChecked = DownloadPrefs.isAutoDownloadEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, isChecked ->
                DownloadPrefs.setAutoDownloadEnabled(this@MainActivity, isChecked)
            }
        }
        root.addView(autoQualitySwitch)

        val defaultQualityRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, (6 * density).toInt(), 0, (4 * density).toInt())
            isClickable = true
            isFocusable = true
        }
        val defaultQualityLabel = TextView(this).apply {
            text = "Saved quality"
            textSize = 13f
            setTextColor(inkPrimary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val defaultQualityValue = TextView(this).apply {
            text = "${DownloadPrefs.labelFor(DownloadPrefs.getDefaultQuality(this@MainActivity))} ▾"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(inkPrimary)
        }
        defaultQualityRow.addView(defaultQualityLabel)
        defaultQualityRow.addView(defaultQualityValue)
        defaultQualityRow.setOnClickListener {
            val qualities = DownloadPrefs.ALL_QUALITIES
            val labels = qualities.map { DownloadPrefs.labelFor(it) }.toTypedArray()
            val currentIdx = qualities.indexOf(DownloadPrefs.getDefaultQuality(this@MainActivity))
                .coerceAtLeast(0)
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Choose default quality")
                .setSingleChoiceItems(labels, currentIdx) { picker, which ->
                    val chosen = qualities[which]
                    DownloadPrefs.setDefaultQuality(this@MainActivity, chosen)
                    defaultQualityValue.text = "${DownloadPrefs.labelFor(chosen)} ▾"
                    picker.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        root.addView(defaultQualityRow)

        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                1
            ).apply {
                topMargin = (14 * density).toInt()
                bottomMargin = (10 * density).toInt()
            }
            setBackgroundColor(dividerColor)
        })

        val permHeader = TextView(this).apply {
            text = "Required Permissions"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(inkPrimary)
            setPadding(0, 0, 0, (6 * density).toInt())
        }
        root.addView(permHeader)

        fun buildPermissionRow(
            label: String,
            onClick: () -> Unit
        ): Pair<LinearLayout, TextView> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
            val labelView = TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(inkPrimary)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val statusView = TextView(this).apply {
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
            }
            row.addView(labelView)
            row.addView(statusView)
            return row to statusView
        }

        val (overlayRow, overlayStatus) = buildPermissionRow("Display over other apps (Floating button)") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                overlayPermissionLauncher.launch(intent)
            }
        }
        val (accRow, accStatus) = buildPermissionRow("Accessibility service (Detect video)") {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Toast.makeText(
                    this@MainActivity,
                    "Enable 'local downloader' in Accessibility settings.",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {
                Toast.makeText(this@MainActivity, "Could not open Accessibility settings.", Toast.LENGTH_SHORT).show()
            }
        }
        val (batteryRow, batteryStatus) = buildPermissionRow("Battery unrestricted (Keep running)") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    val intent = Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {
                        Toast.makeText(this@MainActivity, "Open Battery settings manually.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        root.addView(overlayRow)
        root.addView(accRow)
        root.addView(batteryRow)

        val updateStatuses = {
            val okColor = android.graphics.Color.parseColor("#16A34A")
            val offColor = ContextCompat.getColor(this, R.color.error_red)

            val overlayOk = canDrawOverlays()
            overlayStatus.text = if (overlayOk) "ON" else "Tap to allow"
            overlayStatus.setTextColor(if (overlayOk) okColor else offColor)

            val accOk = isAccessibilityServiceEnabled()
            accStatus.text = if (accOk) "ON" else "Tap to enable"
            accStatus.setTextColor(if (accOk) okColor else offColor)

            val batOk = isIgnoringBatteryOptimizations()
            batteryStatus.text = if (batOk) "ON" else "Tap to allow"
            batteryStatus.setTextColor(if (batOk) okColor else offColor)
        }
        updateStatuses()
        refreshConnectedAppsPermissions = updateStatuses

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (14 * density).toInt()
            }
        }

        val btnTest = MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = "Test button"
            isAllCaps = false
            textSize = 12f
            setTextColor(inkPrimary)
            cornerRadius = (10 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(0, (44 * density).toInt(), 1f).apply {
                marginEnd = (6 * density).toInt()
            }
            setOnClickListener {
                if (!canDrawOverlays()) {
                    Toast.makeText(
                        this@MainActivity,
                        "Allow 'Display over other apps' first.",
                        Toast.LENGTH_SHORT
                    ).show()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        overlayPermissionLauncher.launch(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    }
                    return@setOnClickListener
                }
                testOverlayManager?.destroy()
                val mgr = FloatingButtonOverlayManager(applicationContext)
                testOverlayManager = mgr
                mgr.show(packageName)
                Toast.makeText(
                    this@MainActivity,
                    "Floating button preview shown for 5 seconds.",
                    Toast.LENGTH_SHORT
                ).show()
                window.decorView.postDelayed({
                    mgr.destroy()
                    if (testOverlayManager === mgr) {
                        testOverlayManager = null
                    }
                }, 5000L)
            }
        }

        val btnAccessibility = MaterialButton(this).apply {
            text = "Accessibility"
            isAllCaps = false
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.bg_surface))
            backgroundTintList = android.content.res.ColorStateList.valueOf(inkPrimary)
            cornerRadius = (10 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(0, (44 * density).toInt(), 1f).apply {
                marginStart = (6 * density).toInt()
            }
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    Toast.makeText(
                        this@MainActivity,
                        "Enable 'local downloader' in Accessibility settings.",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Could not open Accessibility settings.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnRow.addView(btnTest)
        btnRow.addView(btnAccessibility)
        root.addView(btnRow)

        val scroll = ScrollView(this).apply { addView(root) }
        dialog.setOnDismissListener {
            refreshConnectedAppsPermissions = null
        }
        dialog.setContentView(scroll)
        dialog.show()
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
        val activeItems = DownloadHistoryManager.getActiveList()
        val items = DownloadHistoryManager.getAll(this)
        val totalBadge = items.size + activeItems.size
        binding.tabHistory.text = "History ($totalBadge)"
        binding.tvInlineHistoryCount.text = if (activeItems.isNotEmpty()) {
            "${activeItems.size} downloading · ${items.size} saved"
        } else {
            "${items.size} ${if (items.size == 1) "download" else "downloads"} saved on this device"
        }

        val container = binding.layoutInlineHistoryItems
        container.removeAllViews()

        if (activeItems.isEmpty() && items.isEmpty()) {
            binding.cardHistoryEmpty.visibility = View.VISIBLE
            binding.cardHistoryList.visibility = View.GONE
            binding.btnInlineClearHistory.visibility = View.GONE
            return
        }

        binding.cardHistoryEmpty.visibility = View.GONE
        binding.cardHistoryList.visibility = View.VISIBLE
        binding.btnInlineClearHistory.visibility = if (items.isNotEmpty()) View.VISIBLE else View.GONE

        val density = resources.displayMetrics.density
        val padV = (14 * density).toInt()
        val dateFmt = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())
        val inkPrimary = ContextCompat.getColor(this, R.color.ink_primary)
        val inkSecondary = ContextCompat.getColor(this, R.color.ink_secondary)
        val dividerColor = ContextCompat.getColor(this, R.color.divider_subtle)

        // 1. Live active downloads (shows % done and % remaining in real time)
        activeItems.forEachIndexed { idx, active ->
            val pct = active.percent.coerceIn(0, 100)
            val remaining = (100 - pct).coerceAtLeast(0)

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, padV, 0, padV)
            }
            val titleView = TextView(this).apply {
                text = active.title
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(inkPrimary)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val metaView = TextView(this).apply {
                text = "$pct% done · $remaining% left · ${active.formatLabel}"
                textSize = 12f
                setTextColor(inkSecondary)
                setPadding(0, (3 * density).toInt(), 0, (6 * density).toInt())
            }
            val bar = android.widget.ProgressBar(
                this,
                null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (6 * density).toInt()
                )
                max = 100
                progress = pct
                isIndeterminate = pct == 0
                progressTintList = android.content.res.ColorStateList.valueOf(inkPrimary)
            }

            row.addView(titleView)
            row.addView(metaView)
            row.addView(bar)
            container.addView(row)

            if (idx < activeItems.lastIndex || items.isNotEmpty()) {
                val divider = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        1
                    )
                    setBackgroundColor(dividerColor)
                }
                container.addView(divider)
            }
        }

        // 2. Completed downloads with direct Play button
        items.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, padV, 0, padV)
                isClickable = true
                isFocusable = true
                setOnClickListener { playHistoryItem(item) }
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (10 * density).toInt()
                }
            }
            val titleView = TextView(this).apply {
                text = item.fileName
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(inkPrimary)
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
                setTextColor(inkSecondary)
                setPadding(0, (2 * density).toInt(), 0, 0)
            }
            textCol.addView(titleView)
            textCol.addView(metaView)

            val playBtn = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = "Play"
                isAllCaps = false
                textSize = 12f
                setTextColor(inkPrimary)
                strokeColor = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(context, R.color.border_subtle)
                )
                cornerRadius = (10 * density).toInt()
                minimumWidth = 0
                minWidth = 0
                minHeight = 0
                insetTop = 0
                insetBottom = 0
                setPadding((14 * density).toInt(), (7 * density).toInt(), (14 * density).toInt(), (7 * density).toInt())
                setOnClickListener { playHistoryItem(item) }
            }

            row.addView(textCol)
            row.addView(playBtn)
            container.addView(row)

            if (index < items.lastIndex) {
                val divider = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        1
                    )
                    setBackgroundColor(dividerColor)
                }
                container.addView(divider)
            }
        }
    }

    private fun playHistoryItem(item: DownloadHistoryItem) {
        val mimeType = if (item.isAudio) "audio/*" else "video/*"
        var playUri: Uri? = item.contentUri.takeIf { it.isNotBlank() }?.let {
            try { Uri.parse(it) } catch (_: Exception) { null }
        }

        // Fallback lookup in MediaStore for older entries saved before contentUri tracking
        if (playUri == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            playUri = findMediaStoreUri(item.fileName, item.isAudio)
        }

        if (playUri == null) {
            Toast.makeText(this, "File not found on device.", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(playUri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(viewIntent, "Play with"))
        } catch (_: Exception) {
            Toast.makeText(this, "No player app found to open this file.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun findMediaStoreUri(fileName: String, isAudio: Boolean): Uri? {
        return try {
            val collection = if (isAudio) {
                android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            } else {
                android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
            val projection = arrayOf(android.provider.MediaStore.MediaColumns._ID)
            val selection = "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} = ?"
            val args = arrayOf(fileName)
            contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    android.content.ContentUris.withAppendedId(collection, id)
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            showStatus("Could not open link.", isError = true)
        }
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
        val layoutContent = view.findViewById<LinearLayout>(R.id.layoutSheetContent)
        val btnCancel = view.findViewById<MaterialButton>(R.id.btnSheetCancel)
        val btnStart = view.findViewById<MaterialButton>(R.id.btnStartDownload)

        tvTitle.text = url
        layoutLoading.visibility = View.VISIBLE
        layoutContent.visibility = View.GONE
        btnStart.isEnabled = false
        btnCancel.text = if (openedFromShare) "Back" else "Close"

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

                val getSelectedOption = QualitySheetBinder.bind(
                    context = this@MainActivity,
                    sheetView = view,
                    metadata = metadata,
                    settings = remoteSettings
                )

                btnStart.isEnabled = true
                btnStart.setOnClickListener {
                    dialog.dismiss()
                    startBackgroundDownload(metadata.resolvedUrl, getSelectedOption(), openedFromShare)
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
