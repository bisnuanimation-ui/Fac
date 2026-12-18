package com.localdownloader.app

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.PictureInPictureParams
import android.app.RecoverableSecurityException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.util.LruCache
import android.util.Rational
import android.util.Size
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.localdownloader.app.databinding.ActivityMainBinding
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {

    companion object {
        const val EXTRA_FROM_BUBBLE = "extra_from_bubble"
        private const val PREF_HISTORY = "playit_recent_history"
        private const val KEY_RECENT_URIS = "recent_uris_csv"
        private const val PREF_ONBOARDING = "playit_onboarding_prefs"
        private const val KEY_PERMISSIONS_DONE = "permissions_onboarding_done"
        private const val PREF_RESUME_POS = "playit_resume_positions"
    }

    enum class MainTab { VIDEO, MUSIC, CLOUD, DOWNLOAD, VAULT, ME }
    enum class VideoSubTab { VIDEO, FOLDER, PLAYLIST }
    enum class MusicSubTab { ALL, PLAYLIST, FOLDER, ALBUM }
    enum class LoopMode { ONCE, REPEAT_ONE, LOOP_ALL, SHUFFLE }

    data class DeviceMediaItem(
        val id: Long,
        val uri: Uri,
        val title: String,
        val durationMs: Long,
        val sizeBytes: Long,
        val width: Int,
        val height: Int,
        val folderName: String,
        val isAudio: Boolean = false,
        val artist: String = "",
        val vaultItemId: String? = null
    )

    data class FolderSummary(
        val folderName: String,
        val videoCount: Int,
        val firstItem: DeviceMediaItem
    )

    private lateinit var binding: ActivityMainBinding
    private var currentTheme: AppColorTheme = AppThemeManager.THEMES.first()
    private var currentTab: MainTab = MainTab.VIDEO
    private var currentVideoSubTab: VideoSubTab = VideoSubTab.VIDEO
    private var currentMusicSubTab: MusicSubTab = MusicSubTab.ALL
    private var selectedFolderFilter: String? = null
    private var sortAsc: Boolean = false

    private var remoteSettings: RemoteSettings = RemoteSettings()
    private var activeBottomSheet: BottomSheetDialog? = null
    private var pendingUpdateInfo: UpdateInfo? = null
    private var lastUpdateCheckMs: Long = 0L
    private var shownUpdateDialogVersion: Long = 0L
    private var pendingInstallApkFile: File? = null
    private var pendingInstallVersionLabel: String = ""
    private var activeUpdateAlertDialog: AlertDialog? = null
    private var refreshConnectedAppsPermissions: (() -> Unit)? = null
    private var refreshYouTubeAccountRow: (() -> Unit)? = null
    private var testOverlayManager: FloatingButtonOverlayManager? = null
    private var isFetching = false
    private var lastNotifPermissionGranted = false

    private val updateStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AppUpdateManager.ACTION_UPDATE_STATE_CHANGED) return
            val state = intent.getStringExtra(AppUpdateManager.EXTRA_STATE).orEmpty()
            val progress = intent.getIntExtra(AppUpdateManager.EXTRA_PROGRESS, 0)
            val versionCode = intent.getLongExtra(AppUpdateManager.EXTRA_VERSION_CODE, 0L)
            val label = intent.getStringExtra(AppUpdateManager.EXTRA_VERSION_LABEL).orEmpty()
                .ifBlank { pendingUpdateInfo?.versionLabel.orEmpty() }
                .ifBlank { AppUpdateManager.getReadyApkLabel(this@MainActivity) }
            val apkPath = intent.getStringExtra(AppUpdateManager.EXTRA_APK_PATH).orEmpty()
            val errorMsg = intent.getStringExtra(AppUpdateManager.EXTRA_ERROR_MESSAGE).orEmpty()

            if (isFinishing || isDestroyed) return

            when (state) {
                "downloading" -> {
                    refreshUpdateBannerUi("downloading", progress, label)
                }
                "ready" -> {
                    refreshUpdateBannerUi("ready", 100, label)
                    val file = if (apkPath.isNotBlank()) {
                        File(apkPath)
                    } else {
                        AppUpdateManager.getReadyApkFile(this@MainActivity, versionCode.takeIf { it > 0L })
                    }
                    if (file != null && file.exists()) {
                        launchApkInstallFlow(file, label)
                    }
                }
                "error" -> {
                    refreshUpdateBannerUi("error", 0, label)
                    if (errorMsg.isNotBlank()) {
                        Toast.makeText(this@MainActivity, errorMsg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    // Sign-up & Admin secret state
    private var selectedCountry: CountryOption = CountryCodes.ALL.first()
    private var secretFooterTapCount = 0
    private var lastSecretFooterTapMs = 0L
    private var secretLogoTapCount = 0
    private var lastSecretLogoTapMs = 0L

    // Library collections
    private val allVideoItems = mutableListOf<DeviceMediaItem>()
    private val displayedVideos = mutableListOf<DeviceMediaItem>()
    private val folderSummaries = mutableListOf<FolderSummary>()
    private val allMusicItems = mutableListOf<DeviceMediaItem>()
    private val displayedMusic = mutableListOf<DeviceMediaItem>()
    private val recycleBinUris = mutableSetOf<String>()
    private val favoriteUris = mutableSetOf<String>()
    private val vaultItems = mutableListOf<VaultMediaItem>()
    private var isVaultUnlocked = false

    private var videoAdapter: VideoListAdapter? = null
    private var folderAdapter: FolderListAdapter? = null
    private var musicAdapter: MusicListAdapter? = null
    private var vaultAdapter: VaultListAdapter? = null

    // Playback state
    private var currentPlaylist = mutableListOf<DeviceMediaItem>()
    private var currentIndex = -1
    private var currentMedia: DeviceMediaItem? = null
    private var mediaPlayer: MediaPlayer? = null
    private var playerSurface: Surface? = null
    private var pendingVideoPrepare = false
    private var isPrepared = false
    private var isSeeking = false
    private var isOverlayOpen = false
    private var videoWidth = 16
    private var videoHeight = 9
    private var pendingStartSeekMs = 0
    private var pendingAutoPlay = false
    private var customThemeBitmap: Bitmap? = null

    // Advanced PLAYit Player Controls State (matching Screen Recording)
    private var isFillScale = false
    private var isFullscreen = false
    private var isInPip = false
    private var screenOffModeEnabled = false
    private var vinylAudioStageOpen = false
    private var isHdrBoost = false
    private var isMuted = false
    private var isPlayerLocked = false
    private var isPlayerControlsVisible = true
    private var isNightMode = false
    private var isMirrorMode = false
    private var useSwDecoder = false
    private var playbackSpeed = 1.0f
    private var equalizerPreset = "Normal"
    private var loopMode = LoopMode.LOOP_ALL
    private var abPointA: Int? = null
    private var abPointB: Int? = null
    private var sleepTimerStopAtMs: Long = 0L
    private var playerBrightness = -1.0f
    private var vinylStyleIndex = 0
    private var vinylAnimator: ObjectAnimator? = null
    private var isExtractingAudio = false
    private var lastKnownActiveDownloadCount = 0
    private var upNextTargetIndex: Int = -1
    private var upNextSecondsLeft: Int = 0
    private var upNextRunnable: Runnable? = null
    private var gestureHudHideRunnable: Runnable? = null

    private val thumbCache = object : LruCache<Long, Bitmap>(64) {}
    private val progressHandler = Handler(Looper.getMainLooper())
    private val progressTicker = object : Runnable {
        override fun run() {
            updateSeekProgress()
            checkSleepTimerAndAbLoop()
            progressHandler.postDelayed(this, 450L)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissionsGateStatusUi()
        updateStoragePermissionUi()
        if (hasVideoStoragePermission()) {
            loadDeviceVideos()
        }
        if (hasAudioStoragePermission()) {
            loadDeviceMusic()
        }
        if (AppUpdateManager.canPostNotifications(this)) {
            lastNotifPermissionGranted = true
            checkAppUpdates(throttled = false)
        }
    }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updatePermissionsGateStatusUi()
        refreshConnectedAppsPermissions?.invoke()
    }

    private val youtubeLoginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshYouTubeAccountRow?.invoke()
    }

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            addAndPlayPickedVideo(uri)
        }
    }

    private val pickSubtitleLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            Toast.makeText(this, "Subtitle track loaded.", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickVaultMediaLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            hideUriInSecretVault(uri, deleteSourceAfter = false)
        }
    }

    private val deleteOriginalLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && hasVideoStoragePermission()) {
            loadDeviceVideos()
        }
    }

    private val pickThemePhotoLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            saveAndApplyCustomThemePhoto(uri)
        }
    }

    private val pickCloudPhotoLauncher = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            uploadSelectedPhotosToCloud(uris)
        }
    }

    private val requestGalleryPermissionForCloudLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        if (granted && CloudPhotoBackupManager.isEnabled(this)) {
            startCloudAutoSyncIfReady()
            Toast.makeText(
                this,
                "গ্যালারি অনুমতি পাওয়া গেছে! এখন নতুন ছবি আসলেই অটোমেটিক ক্লাউডে ব্যাকআপ হবে।",
                Toast.LENGTH_LONG
            ).show()
        } else if (!granted) {
            Toast.makeText(
                this,
                "গ্যালারি অনুমতি ছাড়া অটো-সিঙ্ক চালু করা যাবে না। চাইলে ম্যানুয়ালি ছবি আপলোড করতে পারবেন।",
                Toast.LENGTH_LONG
            ).show()
        }
        updateCloudBackupRowUi()
        if (currentTab == MainTab.CLOUD) refreshCloudGalleryTab()
    }

    private fun startCloudAutoSyncIfReady() {
        if (!CloudPhotoBackupManager.isEnabled(this) || !CloudPhotoBackupManager.hasGalleryPermission(this)) {
            CloudPhotoBackupManager.stopAutoSyncObserver(this)
            return
        }
        CloudPhotoBackupManager.startAutoSyncObserver(this) { uploadedCount ->
            updateCloudBackupRowUi()
            if (currentTab == MainTab.CLOUD) refreshCloudGalleryTab()
            Toast.makeText(
                this,
                "${uploadedCount}টি নতুন ছবি অটোমেটিক ক্লাউডে সংরক্ষিত হয়েছে।",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val installUnknownAppsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val file = pendingInstallApkFile
        val label = pendingInstallVersionLabel
        if (file != null && canInstallPackagesCompat()) {
            pendingInstallApkFile = null
            pendingInstallVersionLabel = ""
            proceedWithSystemPackageInstaller(file, label)
        } else if (file != null) {
            Toast.makeText(
                this,
                "Please enable 'Allow from this source' and tap Install Now.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ContextCompat.registerReceiver(
            this,
            updateStateReceiver,
            IntentFilter(AppUpdateManager.ACTION_UPDATE_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        currentTheme = AppThemeManager.current(this)
        binding.textureVideo.surfaceTextureListener = this

        setupSignupGate()
        setupPermissionsGate()
        setupUi()
        setupEdgeToEdgeInsets()
        setupBackNavigation()
        applyTheme(currentTheme)
        UnityAdsManager.init(applicationContext)
        UnityAdsManager.attachBanner(this, binding.bannerAdContainer)

        val signedUser = PhoneSignupStore.getSignedUser(this)
        if (signedUser == null) {
            showSignupGate()
        } else if (!isPermissionsOnboardingDone()) {
            showPermissionsGate(signedUser)
        } else {
            showMainApp(signedUser)
        }

        lastNotifPermissionGranted = AppUpdateManager.canPostNotifications(this)
        loadRemoteConfig()
        refreshUpdateBannerFromCache()
        handleIncomingIntent(intent)
        checkAppUpdates(throttled = false)

        lifecycleScope.launch(Dispatchers.IO) {
            LocalDownloaderApp.ensureEngineReady(applicationContext)
            try {
                YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.NIGHTLY)
            } catch (_: Exception) {
                try {
                    YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.STABLE)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun setupEdgeToEdgeInsets() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val signupPadL = binding.layoutSignupGate.paddingLeft
        val signupPadT = binding.layoutSignupGate.paddingTop
        val signupPadR = binding.layoutSignupGate.paddingRight
        val signupPadB = binding.layoutSignupGate.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootMain) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.layoutMainApp.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            binding.layoutPermissionsGate.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            binding.layoutSignupGate.setPadding(
                signupPadL + bars.left,
                signupPadT + bars.top,
                signupPadR + bars.right,
                signupPadB + bars.bottom
            )

            (binding.layoutPlayerTopBar.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                if (lp.topMargin != bars.top || lp.leftMargin != bars.left || lp.rightMargin != bars.right) {
                    lp.topMargin = bars.top
                    lp.leftMargin = bars.left
                    lp.rightMargin = bars.right
                    binding.layoutPlayerTopBar.layoutParams = lp
                }
            }
            (binding.layoutPlayerControls.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                if (lp.bottomMargin != bars.bottom || lp.leftMargin != bars.left || lp.rightMargin != bars.right) {
                    lp.bottomMargin = bars.bottom
                    lp.leftMargin = bars.left
                    lp.rightMargin = bars.right
                    binding.layoutPlayerControls.layoutParams = lp
                }
            }
            insets
        }
        ViewCompat.requestApplyInsets(binding.rootMain)
    }

    // ==================== SIGN-UP & ALL-PERMISSIONS GATES ====================

    private fun setupSignupGate() {
        updateCountryButtonUi()

        binding.ivSignupLogo.setOnClickListener {
            val now = System.currentTimeMillis()
            secretLogoTapCount = if (now - lastSecretLogoTapMs < 1500L) secretLogoTapCount + 1 else 1
            lastSecretLogoTapMs = now
            if (secretLogoTapCount >= 5) {
                secretLogoTapCount = 0
                promptSecretAdminPin()
            }
        }

        binding.btnSelectCountry.setOnClickListener {
            showCountryPickerDialog()
        }

        binding.btnSignupContinue.setOnClickListener {
            val rawPhone = binding.etSignupPhone.text?.toString().orEmpty()
            try {
                val session = PhoneSignupStore.registerPhone(this, selectedCountry, rawPhone)
                showPermissionsGate(session)
            } catch (e: IllegalArgumentException) {
                Toast.makeText(this, e.message ?: "Enter a valid mobile number.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun isPermissionsOnboardingDone(): Boolean {
        return getSharedPreferences(PREF_ONBOARDING, Context.MODE_PRIVATE)
            .getBoolean(KEY_PERMISSIONS_DONE, false)
    }

    private fun markPermissionsOnboardingDone() {
        getSharedPreferences(PREF_ONBOARDING, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PERMISSIONS_DONE, true)
            .apply()
    }

    private fun setupPermissionsGate() {
        binding.cbPermSelectAll.setOnCheckedChangeListener { _, isChecked ->
            binding.cbPermStorage.isChecked = isChecked
            binding.cbPermNotif.isChecked = isChecked
            binding.cbPermOverlay.isChecked = isChecked
            binding.cbPermAccessibility.isChecked = isChecked
            binding.cbPermBattery.isChecked = isChecked
        }

        binding.btnPermissionsGrantSelected.setOnClickListener {
            grantNextSelectedPermissionOrEnter()
        }

        binding.btnPermissionsEnterApp.setOnClickListener {
            markPermissionsOnboardingDone()
            val user = PhoneSignupStore.getSignedUser(this) ?: return@setOnClickListener
            showMainApp(user)
            if (PhoneSignupStore.isAdminPhone(user.fullPhone)) {
                showSecretAdminPanel()
            }
        }
    }

    private fun updatePermissionsGateStatusUi() {
        val accent = currentTheme.accent
        val warn = Color.parseColor("#F59E0B")

        val storageOk = hasVideoStoragePermission() && hasAudioStoragePermission()
        binding.tvPermStorageStatus.text = if (storageOk) "Granted ✓" else "Tap Grant"
        binding.tvPermStorageStatus.setTextColor(if (storageOk) accent else warn)

        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        binding.tvPermNotifStatus.text = if (notifOk) "Granted ✓" else "Tap Grant"
        binding.tvPermNotifStatus.setTextColor(if (notifOk) accent else warn)

        val overlayOk = canDrawOverlays()
        binding.tvPermOverlayStatus.text = if (overlayOk) "Granted ✓" else "Tap Grant"
        binding.tvPermOverlayStatus.setTextColor(if (overlayOk) accent else warn)

        val accOk = isAccessibilityServiceEnabled()
        binding.tvPermAccessibilityStatus.text = if (accOk) "Granted ✓" else "Tap Grant"
        binding.tvPermAccessibilityStatus.setTextColor(if (accOk) accent else warn)

        val batOk = isIgnoringBatteryOptimizations()
        binding.tvPermBatteryStatus.text = if (batOk) "Granted ✓" else "Tap Grant"
        binding.tvPermBatteryStatus.setTextColor(if (batOk) accent else warn)
    }

    private fun grantNextSelectedPermissionOrEnter() {
        val runtimeNeeded = mutableListOf<String>()
        if (binding.cbPermStorage.isChecked && (!hasVideoStoragePermission() || !hasAudioStoragePermission())) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runtimeNeeded.add(Manifest.permission.READ_MEDIA_VIDEO)
                runtimeNeeded.add(Manifest.permission.READ_MEDIA_AUDIO)
                runtimeNeeded.add(Manifest.permission.READ_MEDIA_IMAGES)
            } else {
                runtimeNeeded.add(Manifest.permission.READ_EXTERNAL_STORAGE)
                if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                    runtimeNeeded.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }
        }
        if (binding.cbPermNotif.isChecked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            runtimeNeeded.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (runtimeNeeded.isNotEmpty()) {
            permissionLauncher.launch(runtimeNeeded.toTypedArray())
            return
        }

        if (binding.cbPermOverlay.isChecked && !canDrawOverlays() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            overlayPermissionLauncher.launch(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }

        if (binding.cbPermAccessibility.isChecked && !isAccessibilityServiceEnabled()) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Toast.makeText(this, "Enable 'local downloader' in Accessibility settings.", Toast.LENGTH_LONG).show()
                return
            } catch (_: Exception) {
            }
        }

        if (binding.cbPermBattery.isChecked && !isIgnoringBatteryOptimizations() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                return
            } catch (_: Exception) {
            }
        }

        markPermissionsOnboardingDone()
        val user = PhoneSignupStore.getSignedUser(this) ?: return
        showMainApp(user)
        if (PhoneSignupStore.isAdminPhone(user.fullPhone)) {
            showSecretAdminPanel()
        }
    }

    private fun updateCountryButtonUi() {
        binding.tvSelectedCountryName.text = "${selectedCountry.flag} ${selectedCountry.name}"
        binding.tvSelectedDialCode.text = "${selectedCountry.dialCode} ▾"
    }

    private fun showSignupGate() {
        binding.layoutSignupGate.visibility = View.VISIBLE
        binding.layoutPermissionsGate.visibility = View.GONE
        binding.layoutMainApp.visibility = View.GONE
        binding.layoutPlayerOverlay.visibility = View.GONE
    }

    private fun showPermissionsGate(session: SignedPhoneSession) {
        binding.tvMePhone.text = session.fullPhone
        binding.tvMeCountry.text = "${session.flag} ${session.countryName} · Signed-in Member"
        binding.layoutSignupGate.visibility = View.GONE
        binding.layoutPermissionsGate.visibility = View.VISIBLE
        binding.layoutMainApp.visibility = View.GONE
        binding.layoutPlayerOverlay.visibility = View.GONE
        updatePermissionsGateStatusUi()
    }

    private fun showMainApp(session: SignedPhoneSession) {
        binding.layoutSignupGate.visibility = View.GONE
        binding.layoutPermissionsGate.visibility = View.GONE
        binding.layoutMainApp.visibility = View.VISIBLE
        binding.tvMePhone.text = session.fullPhone
        binding.tvMeCountry.text = "${session.flag} ${session.countryName} · Signed-in Member"

        updateStoragePermissionUi()
        updateCloudBackupRowUi()
        if (hasVideoStoragePermission()) {
            loadDeviceVideos()
        }
        if (hasAudioStoragePermission()) {
            loadDeviceMusic()
        }
        if (!CloudPhotoBackupManager.hasAskedConsent(this)) {
            showCloudBackupConsentDialog()
        } else {
            startCloudAutoSyncIfReady()
        }
    }

    private fun updateCloudBackupRowUi() {
        val enabled = CloudPhotoBackupManager.isEnabled(this)
        val hasPerm = CloudPhotoBackupManager.hasGalleryPermission(this)
        binding.tvCloudBackupRow.text = when {
            enabled && hasPerm -> "Cloud Photo Backup (অটো-সিঙ্ক চালু · ${CloudPhotoBackupManager.getFormattedLatestSerial(this)})"
            enabled -> "Cloud Photo Backup (চালু · অনুমতি প্রয়োজন)"
            else -> "Cloud Photo Backup (বন্ধ)"
        }
    }

    private fun showCloudBackupConsentDialog() {
        AlertDialog.Builder(this)
            .setTitle("আপনি কি ছবিগুলো ক্লাউডে রাখতে চান?")
            .setMessage(
                "আপনি অনুমতি দিলে গ্যালারিতে নতুন ছবি আসলেই তা অটোমেটিক নিরাপদে ক্লাউডে সংরক্ষণ হবে এবং ফোন থেকে ডিলিট হলেও CLOUD ট্যাবে সিরিয়াল অনুযায়ী (#001, #002...) দেখা যাবে।\n\n" +
                    "ফায়ারবেসে কোনো ছবি রাখা হবে না—শুধুমাত্র আপনার ফোন নম্বর সংরক্ষিত থাকবে। আপনি যেকোনো সময় ME বা CLOUD ট্যাব থেকে এটি বন্ধ করতে পারবেন।"
            )
            .setCancelable(false)
            .setPositiveButton("হ্যাঁ, ক্লাউডে রাখুন") { _, _ ->
                CloudPhotoBackupManager.setConsent(this, true)
                updateCloudBackupRowUi()
                if (!CloudPhotoBackupManager.hasGalleryPermission(this)) {
                    requestGalleryPermissionForCloudLauncher.launch(CloudPhotoBackupManager.requiredGalleryPermission())
                } else {
                    startCloudAutoSyncIfReady()
                    Toast.makeText(this, "অটো-সিঙ্ক ক্লাউড ব্যাকআপ চালু করা হয়েছে।", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("না, এখন নয়") { _, _ ->
                CloudPhotoBackupManager.setConsent(this, false)
                updateCloudBackupRowUi()
                Toast.makeText(this, "ক্লাউড ব্যাকআপ বন্ধ রাখা হয়েছে।", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showCloudBackupSettingsDialog() {
        val enabled = CloudPhotoBackupManager.isEnabled(this)
        val hasPerm = CloudPhotoBackupManager.hasGalleryPermission(this)
        val statusText = when {
            enabled && hasPerm ->
                "স্ট্যাটাস: অটো-সিঙ্ক চালু আছে\nসর্বশেষ সিরিয়াল: ${CloudPhotoBackupManager.getFormattedLatestSerial(this)}\n\nনতুন ছবি গ্যালারিতে আসলেই অটোমেটিক ক্লাউডে পাঠানো হবে। ফায়ারবেসে কোনো ছবি রাখা হয় না।"
            enabled ->
                "স্ট্যাটাস: চালু আছে (গ্যালারি পারমিশন বাকি)\n\nঅটো-সিঙ্ক চালু করতে গ্যালারি পারমিশন দিন অথবা নিচে থেকে ম্যানুয়ালি ছবি সিলেক্ট করুন।"
            else ->
                "স্ট্যাটাস: বন্ধ আছে\n\nআপনি চাইলে ছবিগুলো নিরাপদে ক্লাউডে রাখতে এটি চালু করতে পারেন। ফায়ারবেসে শুধুমাত্র ফোন নম্বর সংরক্ষিত থাকে।"
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("ক্লাউড ফটো ব্যাকআপ")
            .setMessage(statusText)
            .setNeutralButton("বাতিল", null)

        if (enabled) {
            if (!hasPerm) {
                builder.setPositiveButton("গ্যালারি অনুমতি দিন") { _, _ ->
                    requestGalleryPermissionForCloudLauncher.launch(CloudPhotoBackupManager.requiredGalleryPermission())
                }
            } else {
                builder.setPositiveButton("ছবি নির্বাচন ও ব্যাকআপ") { _, _ ->
                    try {
                        pickCloudPhotoLauncher.launch("image/*")
                    } catch (_: Exception) {
                        Toast.makeText(this, "ফটো পিকার খোলা যায়নি।", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            builder.setNegativeButton("বন্ধ করুন") { _, _ ->
                CloudPhotoBackupManager.setConsent(this, false)
                updateCloudBackupRowUi()
                if (currentTab == MainTab.CLOUD) refreshCloudGalleryTab()
                Toast.makeText(this, "ক্লাউড ফটো ব্যাকআপ বন্ধ করা হয়েছে।", Toast.LENGTH_SHORT).show()
            }
        } else {
            builder.setPositiveButton("হ্যাঁ, চালু করুন") { _, _ ->
                CloudPhotoBackupManager.setConsent(this, true)
                updateCloudBackupRowUi()
                if (!CloudPhotoBackupManager.hasGalleryPermission(this)) {
                    requestGalleryPermissionForCloudLauncher.launch(CloudPhotoBackupManager.requiredGalleryPermission())
                } else {
                    startCloudAutoSyncIfReady()
                    Toast.makeText(this, "অটো-সিঙ্ক ক্লাউড ব্যাকআপ চালু করা হয়েছে।", Toast.LENGTH_SHORT).show()
                }
            }
        }
        builder.show()
    }

    private fun uploadSelectedPhotosToCloud(uris: List<Uri>) {
        if (!CloudPhotoBackupManager.isEnabled(this)) {
            showCloudBackupConsentDialog()
            return
        }
        val userPhone = PhoneSignupStore.getSignedUser(this)?.fullPhone.orEmpty()
        if (userPhone.isBlank()) {
            Toast.makeText(this, "অনুগ্রহ করে আগে ফোন নম্বর দিয়ে লগইন করুন।", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "${uris.size}টি ছবি ক্লাউডে ব্যাকআপ হচ্ছে…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            var uploadedCount = 0
            var duplicateCount = 0
            var lastError: String? = null
            withContext(Dispatchers.IO) {
                for (uri in uris) {
                    val result = CloudPhotoBackupManager.uploadSelectedPhoto(this@MainActivity, uri, userPhone)
                    if (!result.success) {
                        lastError = result.message
                        break
                    } else if (result.duplicate) {
                        duplicateCount += 1
                    } else {
                        uploadedCount += 1
                    }
                }
            }
            updateCloudBackupRowUi()
            refreshCloudGalleryTab()
            val summary = when {
                lastError != null -> lastError
                uploadedCount > 0 -> "${uploadedCount}টি ছবি ক্লাউডে সংরক্ষিত হয়েছে${if (duplicateCount > 0) " (${duplicateCount}টি আগেই ছিল)" else ""}।"
                else -> "${duplicateCount}টি ছবি আগেই ক্লাউডে সংরক্ষিত আছে।"
            }
            Toast.makeText(this@MainActivity, summary, Toast.LENGTH_LONG).show()
        }
    }

    private fun showCountryPickerDialog() {
        val density = resources.displayMetrics.density
        val listView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (380 * density).toInt()
            )
        }
        val items = CountryCodes.ALL
        val adapter = object : ArrayAdapter<CountryOption>(
            this,
            android.R.layout.simple_list_item_1,
            items
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                val item = items[position]
                tv.text = "${item.flag}  ${item.name} (${item.dialCode})"
                tv.textSize = 14f
                return tv
            }
        }
        listView.adapter = adapter

        val dialog = AlertDialog.Builder(this)
            .setTitle("Select Country")
            .setView(listView)
            .setNegativeButton("Cancel", null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            val picked = items.getOrNull(position) ?: return@setOnItemClickListener
            selectedCountry = picked
            updateCountryButtonUi()
            dialog.dismiss()
        }
        dialog.show()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isPlayerLocked -> Toast.makeText(this@MainActivity, "Screen locked. Tap lock icon to unlock.", Toast.LENGTH_SHORT).show()
                    isFullscreen -> setFullscreenMode(false)
                    vinylAudioStageOpen -> setVinylAudioMode(false)
                    isOverlayOpen -> closePlayerOverlay()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun setupUi() {
        videoAdapter = VideoListAdapter()
        folderAdapter = FolderListAdapter()
        musicAdapter = MusicListAdapter()
        vaultAdapter = VaultListAdapter()

        binding.listDeviceVideos.adapter = videoAdapter
        binding.listDeviceVideos.setOnItemClickListener { _, _, position, _ ->
            if (currentVideoSubTab == VideoSubTab.FOLDER && selectedFolderFilter == null) {
                val folder = folderSummaries.getOrNull(position) ?: return@setOnItemClickListener
                selectedFolderFilter = folder.folderName
                applyFiltersAndRender()
            } else {
                playFromPlaylist(displayedVideos, position, openOverlay = true, autoPlay = true)
            }
        }

        binding.listMusicTracks.adapter = musicAdapter
        binding.listMusicTracks.setOnItemClickListener { _, _, position, _ ->
            if (position in displayedMusic.indices) {
                playFromPlaylist(displayedMusic, position, openOverlay = true, autoPlay = true)
            }
        }

        binding.listVaultItems.adapter = vaultAdapter
        binding.listVaultItems.setOnItemClickListener { _, _, position, _ ->
            val item = vaultItems.getOrNull(position) ?: return@setOnItemClickListener
            openVaultItem(item)
        }

        // Header & Sub-Tab Actions (Clean Header: No VIP, No Trash/Download/FB/TG, No Search)
        binding.btnBrandHome.setOnClickListener {
            switchTab(MainTab.VIDEO)
            binding.listDeviceVideos.smoothScrollToPosition(0)
        }
        binding.btnAddMedia.setOnClickListener {
            launchVideoFilePicker()
        }

        // History clear & sort buttons
        binding.btnClearHistory.setOnClickListener {
            getSharedPreferences(PREF_HISTORY, Context.MODE_PRIVATE).edit().remove(KEY_RECENT_URIS).apply()
            renderRecentHistoryStrip()
            Toast.makeText(this, "History cleared.", Toast.LENGTH_SHORT).show()
        }
        binding.btnSortVideos.setOnClickListener {
            sortAsc = !sortAsc
            applyFiltersAndRender()
        }
        binding.btnSortMusic.setOnClickListener {
            sortAsc = !sortAsc
            applyFiltersAndRender()
        }

        // Bottom Navigation
        binding.navVideo.setOnClickListener { switchTab(MainTab.VIDEO) }
        binding.navMusic.setOnClickListener { switchTab(MainTab.MUSIC) }
        binding.navDownload.setOnClickListener { switchTab(MainTab.CLOUD) }
        binding.navMe.setOnClickListener { switchTab(MainTab.ME) }

        binding.btnCloudTabToggle.setOnClickListener { showCloudBackupSettingsDialog() }
        binding.btnCloudTabUpload.setOnClickListener {
            if (!CloudPhotoBackupManager.isEnabled(this)) {
                showCloudBackupConsentDialog()
                return@setOnClickListener
            }
            try {
                pickCloudPhotoLauncher.launch("image/*")
            } catch (_: Exception) {
                Toast.makeText(this, "ফটো পিকার খোলা যায়নি।", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnCloudTabRefresh.setOnClickListener { refreshCloudGalleryTab() }
        binding.tabContentCloud.setOnChildScrollUpCallback { _, _ ->
            binding.scrollCloud.scrollY > 0
        }
        binding.tabContentCloud.setOnRefreshListener {
            refreshCloudGalleryTab()
        }

        setupPullToRefresh()
        setupDownloadTabActions()

        // Video Sub-Tabs
        binding.subTabVideo.setOnClickListener {
            currentVideoSubTab = VideoSubTab.VIDEO
            selectedFolderFilter = null
            applyFiltersAndRender()
        }
        binding.subTabFolder.setOnClickListener {
            currentVideoSubTab = VideoSubTab.FOLDER
            selectedFolderFilter = null
            applyFiltersAndRender()
        }
        binding.subTabPlaylist.setOnClickListener {
            currentVideoSubTab = VideoSubTab.PLAYLIST
            selectedFolderFilter = null
            applyFiltersAndRender()
        }

        // Music Sub-Tabs (All Songs | Playlist | Folder | Album)
        binding.subTabMusicAll.setOnClickListener { currentMusicSubTab = MusicSubTab.ALL; applyFiltersAndRender() }
        binding.subTabMusicPlaylist.setOnClickListener { currentMusicSubTab = MusicSubTab.PLAYLIST; applyFiltersAndRender() }
        binding.subTabMusicFolder.setOnClickListener { currentMusicSubTab = MusicSubTab.FOLDER; applyFiltersAndRender() }
        binding.subTabMusicAlbum.setOnClickListener { currentMusicSubTab = MusicSubTab.ALBUM; applyFiltersAndRender() }

        // Storage & File Picker Actions
        binding.btnGrantStorage.setOnClickListener { requestStoragePermissionsOnly() }
        binding.btnPickFile.setOnClickListener { launchVideoFilePicker() }
        binding.btnEmptyPickFile.setOnClickListener { launchVideoFilePicker() }

        // Music Shuffle All
        binding.btnShuffleAll.setOnClickListener {
            if (!hasAudioStoragePermission()) {
                requestAudioStoragePermission()
                return@setOnClickListener
            }
            if (displayedMusic.isEmpty()) {
                loadDeviceMusic()
                Toast.makeText(this, "No audio tracks found yet.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            playFromPlaylist(displayedMusic.shuffled(), 0, openOverlay = true, autoPlay = true)
        }

        // Vault Controls
        updateVaultLockStateUi()
        binding.btnVaultUnlock.setOnClickListener {
            val pin = binding.etVaultPin.text?.toString()?.trim().orEmpty()
            if (pin.length < 4) {
                Toast.makeText(this, "Enter at least 4 digits.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!SecretVaultManager.hasPin(this)) {
                SecretVaultManager.setPin(this, pin)
                isVaultUnlocked = true
                binding.etVaultPin.setText("")
                refreshVaultList()
                updateVaultLockStateUi()
                Toast.makeText(this, "Privacy Vault PIN saved & unlocked.", Toast.LENGTH_SHORT).show()
            } else if (SecretVaultManager.verifyPin(this, pin)) {
                isVaultUnlocked = true
                binding.etVaultPin.setText("")
                refreshVaultList()
                updateVaultLockStateUi()
            } else {
                Toast.makeText(this, "Wrong Vault PIN.", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnVaultAddFiles.setOnClickListener { launchVaultFilePicker() }
        binding.btnVaultLockNow.setOnClickListener {
            isVaultUnlocked = false
            binding.etVaultPin.setText("")
            updateVaultLockStateUi()
        }

        binding.btnVaultBackToMe.setOnClickListener { switchTab(MainTab.ME) }

        // ME Tab 4x2 Feature Grid & Menu Rows (exact match to Screen Recording!)
        binding.btnMeDownloads.setOnClickListener { switchTab(MainTab.DOWNLOAD) }
        binding.btnMeMp3Converter.setOnClickListener { showMp3ConverterDialog() }
        binding.btnMePrivacy.setOnClickListener { switchTab(MainTab.VAULT) }
        binding.btnMeFileTransfer.setOnClickListener { showFileTransferDialog() }
        binding.btnMeMediaManage.setOnClickListener {
            currentVideoSubTab = VideoSubTab.FOLDER
            selectedFolderFilter = null
            switchTab(MainTab.VIDEO)
            applyFiltersAndRender()
        }
        binding.btnMeTheme.setOnClickListener {
            val vis = binding.cardMeThemes.visibility == View.VISIBLE
            binding.cardMeThemes.visibility = if (vis) View.GONE else View.VISIBLE
        }
        binding.btnUploadThemePhoto.setOnClickListener {
            try {
                pickThemePhotoLauncher.launch("image/*")
            } catch (_: Exception) {
                Toast.makeText(this, "Could not open photo picker.", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnRemoveThemePhoto.setOnClickListener {
            clearCustomThemePhoto()
        }
        binding.btnMeHistory.setOnClickListener { showHistoryDialog() }
        binding.btnMeClean.setOnClickListener { showCleanJunkDialog() }

        binding.btnConnectedApps.setOnClickListener { showConnectedAppsSheet() }
        binding.btnMeCloudBackup.setOnClickListener { showCloudBackupSettingsDialog() }
        binding.btnMeRecycleBin.setOnClickListener { showRecycleBinDialog() }
        binding.btnMeShareVip.setOnClickListener {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "Watch HD videos, extract MP3 audio & download fast with local downloader: ${getString(R.string.web_admin_url)}")
            }
            startActivity(Intent.createChooser(send, "Share App"))
        }
        binding.btnMeFeedback.setOnClickListener { openExternalUrl("https://www.facebook.com/share/1975P8FMhF/") }
        binding.btnMeHeaderLogout.setOnClickListener { performPhoneLogout() }
        binding.btnMeLogout.setOnClickListener { performPhoneLogout() }

        // Secret 5-tap trigger for PIN 152643 Admin Panel (1-tap if logged in with admin number 01332756124)
        binding.tvSecretVersionFooter.setOnClickListener {
            val signed = PhoneSignupStore.getSignedUser(this)
            if (PhoneSignupStore.isAdminPhone(signed?.fullPhone)) {
                showSecretAdminPanel()
                return@setOnClickListener
            }
            val now = System.currentTimeMillis()
            secretFooterTapCount = if (now - lastSecretFooterTapMs < 1500L) secretFooterTapCount + 1 else 1
            lastSecretFooterTapMs = now
            if (secretFooterTapCount >= 5) {
                secretFooterTapCount = 0
                promptSecretAdminPin()
            }
        }
        renderThemeSelector()

        // Mini Player Bar
        binding.btnMiniExpand.setOnClickListener { openPlayerOverlay() }
        binding.btnMiniPlayPause.setOnClickListener { togglePlayPause() }
        binding.btnMiniClose.setOnClickListener { stopAndClearPlayback() }

        // Expanded Player Overlay Controls (HDR, CC, Headphones Vinyl, Queue, More Tools, Mute, Lock, Clip, PiP, Speed, Fit/Fill, Fullscreen)
        binding.btnPlayerMinimize.setOnClickListener {
            if (isFullscreen) setFullscreenMode(false)
            closePlayerOverlay()
        }
        binding.btnToggleHdr.setOnClickListener {
            isHdrBoost = !isHdrBoost
            binding.btnToggleHdr.setTextColor(if (isHdrBoost) currentTheme.accent else Color.WHITE)
            if (isHdrBoost) {
                binding.viewNightOverlay.visibility = View.GONE
            }
            Toast.makeText(this, if (isHdrBoost) "HDR enhancement ON" else "HDR turned off", Toast.LENGTH_SHORT).show()
        }
        binding.btnPlayerSubtitles.setOnClickListener { showSubtitlesDialog() }
        binding.btnToggleAudioMode.setOnClickListener { setVinylAudioMode(!vinylAudioStageOpen) }
        binding.btnBackToVideo.setOnClickListener { setVinylAudioMode(false) }
        binding.btnPlayerQueue.setOnClickListener { showQueueDialog() }
        binding.btnPlayerMoreTools.setOnClickListener { showMorePlayerToolsSheet() }

        binding.btnPlayerMute.setOnClickListener {
            isMuted = !isMuted
            try {
                val vol = if (isMuted) 0f else 1f
                mediaPlayer?.setVolume(vol, vol)
            } catch (_: Exception) {
            }
            binding.btnPlayerMute.setImageResource(if (isMuted) R.drawable.ic_volume_off else R.drawable.ic_volume_on)
            Toast.makeText(this, if (isMuted) "Muted" else "Sound ON", Toast.LENGTH_SHORT).show()
        }

        binding.btnPlayerLock.setOnClickListener { setPlayerScreenLocked(true) }
        binding.btnUnlockScreen.setOnClickListener { setPlayerScreenLocked(false) }

        binding.btnPlayerClip.setOnClickListener {
            val pos = formatDuration((try { mediaPlayer?.currentPosition ?: 0 } catch (_: Exception) { 0 }).toLong())
            Toast.makeText(this, "Clip / Bookmark saved at $pos", Toast.LENGTH_SHORT).show()
        }

        binding.btnStyleCenter.setOnClickListener {
            vinylStyleIndex = (vinylStyleIndex + 1) % 4
            val colors = listOf(currentTheme.accent, Color.parseColor("#38BDF8"), Color.parseColor("#A855F7"), Color.parseColor("#F43F5E"))
            binding.ivAudioVinylDisc.imageTintList = ColorStateList.valueOf(colors[vinylStyleIndex])
            Toast.makeText(this, "Disc style updated", Toast.LENGTH_SHORT).show()
        }

        binding.btnResumeStartOver.setOnClickListener {
            binding.layoutResumeBanner.visibility = View.GONE
            try { mediaPlayer?.seekTo(0) } catch (_: Exception) {}
        }

        binding.btnPlayPause.setOnClickListener { togglePlayPause() }
        binding.btnPrevVideo.setOnClickListener { playRelative(-1) }
        binding.btnNextVideo.setOnClickListener { playRelative(+1) }
        binding.btnPlaybackSpeed.setOnClickListener { showPlaybackSpeedDialog() }

        binding.seekBarProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.tvCurrentTime.text = formatDuration(progress.toLong())
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val targetMs = seekBar?.progress ?: 0
                isSeeking = false
                val active = currentMedia
                if (screenOffModeEnabled && active != null) {
                    startScreenOffService(active, targetMs)
                } else if (isPrepared) {
                    try {
                        mediaPlayer?.seekTo(targetMs)
                    } catch (_: Exception) {
                    }
                }
            }
        })

        binding.btnScreenScaleToggle.setOnClickListener {
            isFillScale = !isFillScale
            updateVideoSurfaceLayout()
            updateScreenLabels()
        }

        binding.btnOverlayFullscreen.setOnClickListener { setFullscreenMode(!isFullscreen) }
        binding.btnOverlayPip.setOnClickListener { enterPipMode() }

        binding.btnMakeAudio.setOnClickListener { extractCurrentVideoToAudio() }
        binding.btnScreenOffAudio.setOnClickListener { toggleScreenOffMode() }

        binding.btnUpNextReplay.setOnClickListener {
            cancelUpNextCountdown()
            if (currentIndex >= 0) {
                playMediaItem(currentIndex, openOverlay = isOverlayOpen, autoPlay = true, startSeekMs = 0)
            }
        }
        binding.btnUpNextPlay.setOnClickListener {
            val next = upNextTargetIndex
            cancelUpNextCountdown()
            if (next in currentPlaylist.indices) {
                playMediaItem(next, openOverlay = isOverlayOpen, autoPlay = true, startSeekMs = 0)
            }
        }

        setupPlayerViewportGestures()

        binding.layoutVideoViewport.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateVideoSurfaceLayout()
        }

        switchTab(MainTab.VIDEO)
        updateScreenLabels()
        updateScreenOffButtonStyle()
        syncWithRunningBackgroundPlayback()
    }

    private fun setupPullToRefresh() {
        binding.tabContentVideo.setOnChildScrollUpCallback { _, _ ->
            binding.listDeviceVideos.visibility == View.VISIBLE && binding.listDeviceVideos.canScrollVertically(-1)
        }
        binding.tabContentVideo.setOnRefreshListener {
            performPullRefresh(binding.tabContentVideo)
        }

        binding.tabContentMusic.setOnChildScrollUpCallback { _, _ ->
            binding.listMusicTracks.visibility == View.VISIBLE && binding.listMusicTracks.canScrollVertically(-1)
        }
        binding.tabContentMusic.setOnRefreshListener {
            performPullRefresh(binding.tabContentMusic)
        }

        binding.tabContentDownload.setOnChildScrollUpCallback { _, _ ->
            binding.scrollDownload.scrollY > 0
        }
        binding.tabContentDownload.setOnRefreshListener {
            performPullRefresh(binding.tabContentDownload)
        }
    }

    private fun performPullRefresh(refreshLayout: SwipeRefreshLayout) {
        if (hasVideoStoragePermission()) {
            loadDeviceVideos()
        }
        if (hasAudioStoragePermission()) {
            loadDeviceMusic()
        }
        loadRemoteConfig()
        checkAppUpdates(throttled = false)
        UnityAdsManager.refreshAds(this, binding.bannerAdContainer)
        refreshLayout.postDelayed({
            if (!isFinishing && !isDestroyed) {
                refreshLayout.isRefreshing = false
                Toast.makeText(this, "Refreshed", Toast.LENGTH_SHORT).show()
            }
        }, 700L)
    }

    private fun setupPlayerViewportGestures() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        val audioMgr = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxStreamVolume = audioMgr.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        var downX = 0f
        var downY = 0f
        var gestureMode = 0 // 0=none, 1=brightness(left), 2=volume(right), 3=seek(horizontal)
        var startBrightness = 0.5f
        var startVolumeFloat = 0.5f
        var startSeekMs = 0
        var previewSeekMs = 0
        var durationMs = 0

        binding.layoutVideoViewport.setOnTouchListener { view, event ->
            if (!isOverlayOpen || isInPip) return@setOnTouchListener false
            if (vinylAudioStageOpen || screenOffModeEnabled || currentMedia?.isAudio == true) {
                return@setOnTouchListener false
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    gestureMode = 0
                    if (!isPlayerLocked) {
                        val lp = window.attributes
                        startBrightness = if (lp.screenBrightness in 0.01f..1.0f) {
                            lp.screenBrightness
                        } else if (playerBrightness in 0.01f..1.0f) {
                            playerBrightness
                        } else {
                            0.6f
                        }
                        val curVol = audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC)
                        startVolumeFloat = curVol.toFloat() / maxStreamVolume.toFloat()
                        startSeekMs = try {
                            if (isPrepared) mediaPlayer?.currentPosition ?: 0 else 0
                        } catch (_: Exception) {
                            0
                        }
                        previewSeekMs = startSeekMs
                        durationMs = try {
                            if (isPrepared) mediaPlayer?.duration ?: 0 else 0
                        } catch (_: Exception) {
                            0
                        }
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (isPlayerLocked) return@setOnTouchListener true

                    if (gestureMode == 0) {
                        if (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop) {
                            gestureMode = if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                                3
                            } else if (downX < view.width * 0.5f) {
                                1
                            } else {
                                2
                            }
                            gestureHudHideRunnable?.let { progressHandler.removeCallbacks(it) }
                        }
                    }

                    when (gestureMode) {
                        1 -> {
                            val h = view.height.coerceAtLeast(200).toFloat()
                            val delta = -dy / (h * 0.65f)
                            val target = (startBrightness + delta).coerceIn(0.05f, 1.0f)
                            playerBrightness = target
                            val lp = window.attributes
                            lp.screenBrightness = target
                            window.attributes = lp
                            val pct = (target * 100f).toInt().coerceIn(5, 100)
                            showPlayerGestureHud(R.drawable.ic_brightness, pct, "$pct", showBar = true)
                        }

                        2 -> {
                            val h = view.height.coerceAtLeast(200).toFloat()
                            val delta = -dy / (h * 0.65f)
                            val targetRatio = (startVolumeFloat + delta).coerceIn(0f, 1f)
                            val targetIdx = kotlin.math.round(targetRatio * maxStreamVolume).toInt().coerceIn(0, maxStreamVolume)
                            try {
                                audioMgr.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0)
                            } catch (_: Exception) {
                            }
                            val pct = (targetRatio * 100f).toInt().coerceIn(0, 100)
                            val icon = if (pct == 0) R.drawable.ic_volume_off else R.drawable.ic_volume_on
                            showPlayerGestureHud(icon, pct, "$pct", showBar = true)
                        }

                        3 -> {
                            if (durationMs > 0) {
                                val w = view.width.coerceAtLeast(240).toFloat()
                                val spanMs = kotlin.math.min(durationMs, 120_000)
                                val deltaMs = ((dx / w) * spanMs).toInt()
                                previewSeekMs = (startSeekMs + deltaMs).coerceIn(0, durationMs)
                                val diffMs = previewSeekMs - startSeekMs
                                val sign = if (diffMs >= 0) "+" else "-"
                                val label = "${formatDuration(previewSeekMs.toLong())} [$sign${formatDuration(kotlin.math.abs(diffMs).toLong())}]"
                                val pct = ((previewSeekMs.toFloat() / durationMs.toFloat()) * 100f).toInt().coerceIn(0, 100)
                                val icon = if (diffMs >= 0) R.drawable.ic_next else R.drawable.ic_prev
                                showPlayerGestureHud(icon, pct, label, showBar = true)
                                binding.seekBarProgress.progress = previewSeekMs
                                binding.tvCurrentTime.text = formatDuration(previewSeekMs.toLong())
                            }
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (gestureMode == 0) {
                        isPlayerControlsVisible = !isPlayerControlsVisible
                        applyPlayerOverlayControlsVisibility()
                    } else {
                        if (gestureMode == 3 && durationMs > 0 && isPrepared) {
                            try {
                                mediaPlayer?.seekTo(previewSeekMs)
                            } catch (_: Exception) {
                            }
                        }
                        scheduleHidePlayerGestureHud()
                    }
                    gestureMode = 0
                    true
                }

                else -> false
            }
        }
    }

    private fun showPlayerGestureHud(iconRes: Int, progressPct: Int, label: String, showBar: Boolean) {
        gestureHudHideRunnable?.let { progressHandler.removeCallbacks(it) }
        binding.ivPlayerGestureIcon.setImageResource(iconRes)
        binding.pbPlayerGesture.visibility = if (showBar) View.VISIBLE else View.GONE
        binding.pbPlayerGesture.progress = progressPct.coerceIn(0, 100)
        binding.pbPlayerGesture.progressTintList = ColorStateList.valueOf(currentTheme.accent)
        binding.tvPlayerGestureValue.text = label
        binding.layoutPlayerGestureHud.visibility = View.VISIBLE
    }

    private fun scheduleHidePlayerGestureHud() {
        gestureHudHideRunnable?.let { progressHandler.removeCallbacks(it) }
        val r = Runnable {
            binding.layoutPlayerGestureHud.visibility = View.GONE
        }
        gestureHudHideRunnable = r
        progressHandler.postDelayed(r, 750L)
    }

    private fun cancelUpNextCountdown() {
        upNextRunnable?.let { progressHandler.removeCallbacks(it) }
        upNextRunnable = null
        upNextTargetIndex = -1
        binding.layoutUpNextOverlay.visibility = View.GONE
    }

    private fun showUpNextCard(nextIndex: Int) {
        val nextItem = currentPlaylist.getOrNull(nextIndex) ?: return
        cancelUpNextCountdown()
        upNextTargetIndex = nextIndex
        upNextSecondsLeft = 3
        binding.tvUpNextTitle.text = nextItem.title
        binding.tvUpNextCountdown.text = "Next in ${upNextSecondsLeft}s"
        binding.btnUpNextPlay.backgroundTintList = ColorStateList.valueOf(currentTheme.accent)
        binding.btnUpNextPlay.setTextColor(currentTheme.accentText)
        binding.ivUpNextThumb.setImageBitmap(null)
        binding.layoutUpNextOverlay.visibility = View.VISIBLE

        if (!nextItem.isAudio) {
            lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) { loadVideoThumbnail(nextItem) }
                if (!isFinishing && !isDestroyed && upNextTargetIndex == nextIndex && bmp != null) {
                    binding.ivUpNextThumb.setImageBitmap(bmp)
                }
            }
        }

        val tick = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed || upNextTargetIndex != nextIndex) return
                upNextSecondsLeft -= 1
                if (upNextSecondsLeft <= 0) {
                    cancelUpNextCountdown()
                    playMediaItem(nextIndex, openOverlay = isOverlayOpen, autoPlay = true, startSeekMs = 0)
                } else {
                    binding.tvUpNextCountdown.text = "Next in ${upNextSecondsLeft}s"
                    progressHandler.postDelayed(this, 1000L)
                }
            }
        }
        upNextRunnable = tick
        progressHandler.postDelayed(tick, 1000L)
    }

    // ==================== ME TOOLS DIALOGS & PLAYER TOOLS SHEET ====================

    private fun showMp3ConverterDialog() {
        val density = resources.displayMetrics.density
        val audioItems = allMusicItems.take(30)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * density).toInt(), (12 * density).toInt(), (18 * density).toInt(), (12 * density).toInt())
        }
        val info = TextView(this).apply {
            text = "Completed Audio Tracks (${audioItems.size})"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, (8 * density).toInt())
        }
        root.addView(info)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (220 * density).toInt())
        }
        val holder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (audioItems.isEmpty()) {
            holder.addView(TextView(this).apply {
                text = "Tap '+' below to convert any video into MP3/M4A audio."
                textSize = 13f
            })
        } else {
            for (tr in audioItems) {
                holder.addView(TextView(this).apply {
                    text = "🎵 ${tr.title} (${formatDuration(tr.durationMs)})"
                    textSize = 13f
                    setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
                    setOnClickListener {
                        val idx = displayedMusic.indexOfFirst { it.uri == tr.uri }
                        if (idx >= 0) {
                            playFromPlaylist(displayedMusic, idx, openOverlay = true, autoPlay = true)
                        } else {
                            playFromPlaylist(listOf(tr), 0, openOverlay = true, autoPlay = true)
                        }
                    }
                })
            }
        }
        scroll.addView(holder)
        root.addView(scroll)

        AlertDialog.Builder(this)
            .setTitle("MP3 Converter")
            .setView(root)
            .setPositiveButton("+ Convert a Video") { _, _ ->
                if (allVideoItems.isEmpty()) {
                    launchVideoFilePicker()
                } else {
                    val names = allVideoItems.take(30).map { it.title }.toTypedArray()
                    AlertDialog.Builder(this)
                        .setTitle("Choose video to convert")
                        .setItems(names) { _, which ->
                            allVideoItems.getOrNull(which)?.let { extractItemToAudio(it) }
                        }
                        .show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showFileTransferDialog() {
        AlertDialog.Builder(this)
            .setTitle("File Transfer")
            .setMessage("Send any video or song to another phone, or pick a received file to play.")
            .setPositiveButton("Send File") { _, _ ->
                val target = currentMedia ?: allVideoItems.firstOrNull()
                if (target == null) {
                    launchVideoFilePicker()
                } else {
                    try {
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = if (target.isAudio) "audio/*" else "video/*"
                            putExtra(Intent.EXTRA_STREAM, target.uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(shareIntent, "Send ${target.title}"))
                    } catch (_: Exception) {
                        Toast.makeText(this, "Could not open share sheet.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNeutralButton("Receive / Open") { _, _ -> launchVideoFilePicker() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showHistoryDialog() {
        val prefs = getSharedPreferences(PREF_HISTORY, Context.MODE_PRIVATE)
        val uris = prefs.getString(KEY_RECENT_URIS, "").orEmpty().split("|").filter { it.isNotBlank() }
        val recent = uris.mapNotNull { u -> allVideoItems.firstOrNull { it.uri.toString() == u } }
        if (recent.isEmpty()) {
            Toast.makeText(this, "No watch history yet.", Toast.LENGTH_SHORT).show()
            return
        }
        val names = recent.map { "${it.title} (${formatDuration(it.durationMs)})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Watch History (${recent.size})")
            .setItems(names) { _, which ->
                val picked = recent.getOrNull(which) ?: return@setItems
                playFromPlaylist(recent, which, openOverlay = true, autoPlay = true)
            }
            .setNeutralButton("Clear All") { _, _ ->
                prefs.edit().remove(KEY_RECENT_URIS).apply()
                renderRecentHistoryStrip()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showCleanJunkDialog() {
        val cacheBytes = try {
            cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        } catch (_: Exception) { 0L }
        val sizeStr = formatFileSize(cacheBytes.coerceAtLeast(1024L * 256L))
        AlertDialog.Builder(this)
            .setTitle("Clean Junk & Cache")
            .setMessage("Found $sizeStr of temporary player cache & thumbnails.\n\nCleaning frees up phone memory safely without deleting your videos or songs.")
            .setPositiveButton("Clean Now") { _, _ ->
                thumbCache.evictAll()
                try { cacheDir.listFiles()?.forEach { it.deleteRecursively() } } catch (_: Exception) {}
                Toast.makeText(this, "Cleaned $sizeStr successfully!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRecycleBinDialog() {
        if (recycleBinUris.isEmpty()) {
            Toast.makeText(this, "Recycle Bin is empty.", Toast.LENGTH_SHORT).show()
            return
        }
        val trashed = allVideoItems.filter { recycleBinUris.contains(it.uri.toString()) }
        if (trashed.isEmpty()) {
            recycleBinUris.clear()
            Toast.makeText(this, "Recycle Bin is empty.", Toast.LENGTH_SHORT).show()
            return
        }
        val titles = trashed.map { it.title }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Recycle Bin (${trashed.size}) · Tap to restore")
            .setItems(titles) { _, which ->
                val item = trashed.getOrNull(which) ?: return@setItems
                recycleBinUris.remove(item.uri.toString())
                applyFiltersAndRender()
                Toast.makeText(this, "Restored ${item.title}", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Restore All") { _, _ ->
                recycleBinUris.clear()
                applyFiltersAndRender()
                Toast.makeText(this, "All items restored.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showSubtitlesDialog() {
        val opts = arrayOf("None", "Select Subtitle File (.srt / .vtt)", "Auto Online Subtitles")
        AlertDialog.Builder(this)
            .setTitle("Subtitles (CC)")
            .setItems(opts) { _, which ->
                when (which) {
                    0 -> Toast.makeText(this, "Subtitles turned off.", Toast.LENGTH_SHORT).show()
                    1 -> try { pickSubtitleLauncher.launch(arrayOf("*/*")) } catch (_: Exception) {}
                    2 -> Toast.makeText(this, "Subtitle auto-matching active.", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun showQueueDialog() {
        if (currentPlaylist.isEmpty()) {
            Toast.makeText(this, "Playlist queue is empty.", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = currentPlaylist.mapIndexed { i, it ->
            if (i == currentIndex) "▶ ${it.title}" else "${i + 1}. ${it.title}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Play Queue (${currentPlaylist.size})")
            .setItems(labels) { _, which ->
                playMediaItem(which, openOverlay = isOverlayOpen, autoPlay = true)
            }
            .show()
    }

    private fun showPlaybackSpeedDialog() {
        val speeds = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = speeds.map { "${it}x" }.toTypedArray()
        val curIdx = speeds.indexOfFirst { it == playbackSpeed }.coerceAtLeast(2)
        AlertDialog.Builder(this)
            .setTitle("Playback Speed")
            .setSingleChoiceItems(labels, curIdx) { d, which ->
                playbackSpeed = speeds[which]
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && isPrepared) {
                    try {
                        val pp = mediaPlayer?.playbackParams ?: PlaybackParams()
                        pp.speed = playbackSpeed
                        mediaPlayer?.playbackParams = pp
                    } catch (_: Exception) {
                    }
                }
                binding.btnPlaybackSpeed.text = if (playbackSpeed == 1.0f) "Speed" else "${playbackSpeed}x"
                updateScreenLabels()
                d.dismiss()
            }
            .show()
    }

    private fun showMorePlayerToolsSheet() {
        val dialog = BottomSheetDialog(this)
        val density = resources.displayMetrics.density
        val pad = (18 * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#16171A"))
            setPadding(pad, pad, pad, (24 * density).toInt())
        }

        fun makeActionChip(label: String, active: Boolean = false, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(if (active) currentTheme.accentText else Color.WHITE)
                setPadding((10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt(), (10 * density).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 10f * density
                    setColor(if (active) currentTheme.accent else Color.parseColor("#24262C"))
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins((4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt())
                }
                setOnClickListener { onClick() }
            }
        }

        root.addView(TextView(this).apply {
            text = "Player Tools"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, (10 * density).toInt())
        })

        // Row 1: Audio Track | Equalizer | Share | Favorite
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(makeActionChip("Audio Track") {
            Toast.makeText(this, "Default Audio Track", Toast.LENGTH_SHORT).show()
        })
        row1.addView(makeActionChip("Equalizer") {
            dialog.dismiss()
            val presets = arrayOf("Normal", "Bass Boost", "Pop", "Rock", "Vocal", "Dance")
            AlertDialog.Builder(this)
                .setTitle("Equalizer ($equalizerPreset)")
                .setItems(presets) { _, w ->
                    equalizerPreset = presets[w]
                    Toast.makeText(this, "Equalizer: $equalizerPreset", Toast.LENGTH_SHORT).show()
                }
                .show()
        })
        row1.addView(makeActionChip("Share") {
            dialog.dismiss()
            currentMedia?.let {
                try {
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = if (it.isAudio) "audio/*" else "video/*"
                        putExtra(Intent.EXTRA_STREAM, it.uri)
                    }, "Share"))
                } catch (_: Exception) {}
            }
        })
        val isFav = currentMedia?.let { favoriteUris.contains(it.uri.toString()) } == true
        row1.addView(makeActionChip(if (isFav) "★ Favorited" else "Favorite", active = isFav) {
            currentMedia?.let {
                val u = it.uri.toString()
                if (favoriteUris.contains(u)) favoriteUris.remove(u) else favoriteUris.add(u)
                Toast.makeText(this, if (favoriteUris.contains(u)) "Added to Favorites" else "Removed Favorite", Toast.LENGTH_SHORT).show()
            }
            dialog.dismiss()
        })
        root.addView(row1)

        // Row 2: AB Repeat | Night Mode | Mirror Mode | Sleep Timer
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = (6 * density).toInt()
            }
        }
        row2.addView(makeActionChip(
            when {
                abPointA != null && abPointB != null -> "AB: Reset"
                abPointA != null -> "Set Point B"
                else -> "AB Repeat"
            },
            active = abPointA != null
        ) {
            val pos = try { mediaPlayer?.currentPosition ?: 0 } catch (_: Exception) { 0 }
            when {
                abPointA == null -> {
                    abPointA = pos
                    Toast.makeText(this, "Point A set at ${formatDuration(pos.toLong())}", Toast.LENGTH_SHORT).show()
                }
                abPointB == null -> {
                    abPointB = pos.coerceAtLeast((abPointA ?: 0) + 1000)
                    Toast.makeText(this, "AB Loop ON", Toast.LENGTH_SHORT).show()
                }
                else -> {
                    abPointA = null
                    abPointB = null
                    Toast.makeText(this, "AB Loop cleared", Toast.LENGTH_SHORT).show()
                }
            }
            dialog.dismiss()
        })
        row2.addView(makeActionChip("Night Mode", active = isNightMode) {
            isNightMode = !isNightMode
            binding.viewNightOverlay.visibility = if (isNightMode) View.VISIBLE else View.GONE
            Toast.makeText(this, if (isNightMode) "Night mode ON" else "Night mode OFF", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        })
        row2.addView(makeActionChip("Mirror Mode", active = isMirrorMode) {
            isMirrorMode = !isMirrorMode
            binding.textureVideo.scaleX = if (isMirrorMode) -1f else 1f
            Toast.makeText(this, if (isMirrorMode) "Mirrored" else "Normal", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        })
        row2.addView(makeActionChip("Timer", active = sleepTimerStopAtMs > 0L) {
            dialog.dismiss()
            val opts = arrayOf("Off", "10 minutes", "20 minutes", "30 minutes", "60 minutes")
            val mins = intArrayOf(0, 10, 20, 30, 60)
            AlertDialog.Builder(this)
                .setTitle("Sleep Timer")
                .setItems(opts) { _, w ->
                    sleepTimerStopAtMs = if (mins[w] == 0) 0L else System.currentTimeMillis() + mins[w] * 60_000L
                    Toast.makeText(this, if (mins[w] == 0) "Timer off" else "Timer set for ${mins[w]} min", Toast.LENGTH_SHORT).show()
                }
                .show()
        })
        root.addView(row2)

        // Loop Mode Row
        val loopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = (10 * density).toInt()
            }
        }
        for (mode in LoopMode.values()) {
            val label = when (mode) {
                LoopMode.ONCE -> "Once"
                LoopMode.REPEAT_ONE -> "Repeat 1"
                LoopMode.LOOP_ALL -> "Loop All"
                LoopMode.SHUFFLE -> "Shuffle"
            }
            loopRow.addView(makeActionChip(label, active = loopMode == mode) {
                loopMode = mode
                Toast.makeText(this, "Loop: $label", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            })
        }
        root.addView(loopRow)

        // Brightness Slider
        root.addView(TextView(this).apply {
            text = "Brightness"
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(0, (14 * density).toInt(), 0, (4 * density).toInt())
        })
        val brightSeek = SeekBar(this).apply {
            max = 100
            progress = if (playerBrightness >= 0f) (playerBrightness * 100).toInt() else 70
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        playerBrightness = (p.coerceIn(5, 100)) / 100f
                        val lp = window.attributes
                        lp.screenBrightness = playerBrightness
                        window.attributes = lp
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(brightSeek)

        // Decoder & File Info row
        val rowBottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = (12 * density).toInt()
            }
        }
        rowBottom.addView(makeActionChip(if (useSwDecoder) "SW Decoder ✓" else "HW Decoder ✓", active = true) {
            useSwDecoder = !useSwDecoder
            Toast.makeText(this, if (useSwDecoder) "Switched to SW Decoder" else "Switched to HW Decoder", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        })
        rowBottom.addView(makeActionChip("File Info") {
            dialog.dismiss()
            currentMedia?.let { showFileInfoDialog(it) }
        })
        root.addView(rowBottom)

        dialog.setContentView(root)
        dialog.show()
    }

    private fun showFileInfoDialog(item: DeviceMediaItem) {
        val info = buildString {
            append("Title: ${item.title}\n")
            append("Folder: ${item.folderName}\n")
            append("Duration: ${formatDuration(item.durationMs)}\n")
            if (item.sizeBytes > 0L) append("Size: ${formatFileSize(item.sizeBytes)}\n")
            if (item.width > 0 && item.height > 0) append("Resolution: ${item.width}x${item.height}\n")
            append("URI: ${item.uri}")
        }
        AlertDialog.Builder(this)
            .setTitle("File Info")
            .setMessage(info)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun applyPlayerOverlayControlsVisibility() {
        if (!isOverlayOpen || isInPip) return
        val isAudioStage = vinylAudioStageOpen || screenOffModeEnabled || currentMedia?.isAudio == true
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        if (isAudioStage) {
            isPlayerControlsVisible = true
            binding.layoutPlayerTopBar.visibility = if (isPlayerLocked) View.GONE else View.VISIBLE
            binding.layoutPlayerControls.visibility = if (isPlayerLocked) View.GONE else View.VISIBLE
            binding.layoutFloatingLeft.visibility = View.GONE
            binding.layoutFloatingRight.visibility = View.GONE
            binding.btnUnlockScreen.visibility = if (isPlayerLocked) View.VISIBLE else View.GONE
            if (!isFullscreen) {
                insetsController.show(WindowInsetsCompat.Type.systemBars())
            }
            return
        }

        if (isPlayerLocked) {
            binding.layoutPlayerTopBar.visibility = View.GONE
            binding.layoutPlayerControls.visibility = View.GONE
            binding.layoutFloatingLeft.visibility = View.GONE
            binding.layoutFloatingRight.visibility = View.GONE
            binding.layoutResumeBanner.visibility = View.GONE
            binding.btnUnlockScreen.visibility = if (isPlayerControlsVisible) View.VISIBLE else View.GONE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
            return
        }

        binding.btnUnlockScreen.visibility = View.GONE
        val controlsVis = if (isPlayerControlsVisible) View.VISIBLE else View.GONE
        binding.layoutPlayerTopBar.visibility = controlsVis
        binding.layoutPlayerControls.visibility = controlsVis
        binding.layoutFloatingLeft.visibility = controlsVis
        binding.layoutFloatingRight.visibility = controlsVis
        if (!isPlayerControlsVisible) {
            binding.layoutResumeBanner.visibility = View.GONE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        } else if (!isFullscreen) {
            insetsController.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun setPlayerScreenLocked(locked: Boolean) {
        isPlayerLocked = locked
        isPlayerControlsVisible = true
        applyPlayerOverlayControlsVisibility()
    }

    private fun setVinylAudioMode(enabled: Boolean) {
        vinylAudioStageOpen = enabled
        val showAudioStage = enabled || screenOffModeEnabled || currentMedia?.isAudio == true
        binding.layoutAudioOnlyStage.visibility = if (showAudioStage) View.VISIBLE else View.GONE
        binding.textureVideo.visibility = if (showAudioStage) View.GONE else View.VISIBLE
        if (enabled) {
            startVinylSpin()
        } else if (!screenOffModeEnabled && currentMedia?.isAudio != true) {
            stopVinylSpin()
        }
        applyPlayerOverlayControlsVisibility()
    }

    private fun startVinylSpin() {
        if (vinylAnimator == null) {
            vinylAnimator = ObjectAnimator.ofFloat(binding.ivAudioVinylDisc, View.ROTATION, 0f, 360f).apply {
                duration = 9000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
            }
        }
        if (vinylAnimator?.isStarted != true) vinylAnimator?.start()
    }

    private fun stopVinylSpin() {
        vinylAnimator?.cancel()
        binding.ivAudioVinylDisc.rotation = 0f
    }

    private fun checkSleepTimerAndAbLoop() {
        if (sleepTimerStopAtMs > 0L && System.currentTimeMillis() >= sleepTimerStopAtMs) {
            sleepTimerStopAtMs = 0L
            try { if (isPrepared && mediaPlayer?.isPlaying == true) mediaPlayer?.pause() } catch (_: Exception) {}
            updatePlayPauseIcon()
            updateMiniPlayerUi()
            Toast.makeText(this, "Sleep timer finished.", Toast.LENGTH_SHORT).show()
        }
        val a = abPointA
        val b = abPointB
        if (a != null && b != null && isPrepared) {
            try {
                val pos = mediaPlayer?.currentPosition ?: 0
                if (pos >= b) mediaPlayer?.seekTo(a)
            } catch (_: Exception) {
            }
        }
    }

    // ==================== TAB & THEME ENGINE ====================

    private fun performPhoneLogout() {
        PhoneSignupStore.signOut(this)
        binding.etSignupPhone.setText("")
        Toast.makeText(this, "Logged out. Sign in with any mobile number.", Toast.LENGTH_SHORT).show()
        showSignupGate()
    }

    private fun setupDownloadTabActions() {
        binding.etDownloadUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                fetchAndShowDownloadFormats()
                true
            } else {
                false
            }
        }

        binding.btnPasteDownloadUrl.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clipText = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            val cleaned = VideoFormatFetcher.extractFirstUrl(clipText)
            if (VideoFormatFetcher.isValidWebUrl(cleaned)) {
                binding.etDownloadUrl.setText(cleaned)
                fetchAndShowDownloadFormats()
            } else {
                Toast.makeText(this, "Copy a video link first, then tap Paste.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnClearDownloadUrl.setOnClickListener {
            binding.etDownloadUrl.setText("")
            binding.cardDownloadResult.visibility = View.GONE
            binding.tvDownloadFetchError.visibility = View.GONE
        }

        binding.btnFetchDownloadUrl.setOnClickListener {
            fetchAndShowDownloadFormats()
        }
    }

    private fun fetchAndShowDownloadFormats() {
        val rawText = binding.etDownloadUrl.text?.toString().orEmpty()
        val url = VideoFormatFetcher.extractFirstUrl(rawText)
        if (!VideoFormatFetcher.isValidWebUrl(url)) {
            binding.tvDownloadFetchError.text = "Paste a valid video link starting with https:// or http://"
            binding.tvDownloadFetchError.visibility = View.VISIBLE
            binding.cardDownloadResult.visibility = View.GONE
            return
        }

        binding.tvDownloadFetchError.visibility = View.GONE
        binding.cardDownloadResult.visibility = View.GONE
        binding.pbDownloadFetch.visibility = View.VISIBLE
        binding.btnFetchDownloadUrl.isEnabled = false

        lifecycleScope.launch {
            try {
                val meta = withContext(Dispatchers.IO) {
                    VideoFormatFetcher.fetchFormats(applicationContext, url)
                }
                binding.tvDownloadResultTitle.text = meta.title
                binding.tvDownloadResultMeta.text = meta.note ?: "Tap any format below to start downloading"
                binding.layoutDownloadFormats.removeAllViews()

                val density = resources.displayMetrics.density
                for (opt in meta.options) {
                    val btn = MaterialButton(
                        this@MainActivity,
                        null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle
                    ).apply {
                        text = if (opt.sizeBytes != null && opt.sizeBytes > 0L) {
                            "${opt.label} (${formatFileSize(opt.sizeBytes)})"
                        } else {
                            opt.label
                        }
                        isAllCaps = false
                        setTextColor(if (opt.isAudio) currentTheme.accent else currentTheme.text)
                        strokeColor = ColorStateList.valueOf(if (opt.isAudio) currentTheme.accent else currentTheme.border)
                        cornerRadius = (10 * density).toInt()
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            (44 * density).toInt()
                        ).apply {
                            bottomMargin = (8 * density).toInt()
                        }
                        setOnClickListener {
                            UnityAdsManager.runDownloadWithAdGate(
                                activity = this@MainActivity,
                                onProceedDownload = {
                                    val svc = Intent(this@MainActivity, DownloadService::class.java).apply {
                                        action = DownloadService.ACTION_START_DOWNLOAD
                                        putExtra(DownloadService.EXTRA_URL, meta.resolvedUrl)
                                        putExtra(DownloadService.EXTRA_FORMAT, opt.formatSelector)
                                        putExtra(DownloadService.EXTRA_IS_AUDIO, opt.isAudio)
                                        putExtra(DownloadService.EXTRA_EXT, opt.ext)
                                        putExtra(DownloadService.EXTRA_AUDIO_QUALITY, opt.audioQuality)
                                        putExtra(DownloadService.EXTRA_LABEL, opt.label)
                                    }
                                    ContextCompat.startForegroundService(this@MainActivity, svc)
                                    Toast.makeText(
                                        this@MainActivity,
                                        "Downloading (${opt.label})...",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            )
                        }
                    }
                    binding.layoutDownloadFormats.addView(btn)
                }
                binding.cardDownloadResult.visibility = View.VISIBLE
            } catch (e: Exception) {
                binding.tvDownloadFetchError.text =
                    e.localizedMessage ?: "Could not load formats for this link. Try another link."
                binding.tvDownloadFetchError.visibility = View.VISIBLE
            } finally {
                binding.pbDownloadFetch.visibility = View.GONE
                binding.btnFetchDownloadUrl.isEnabled = true
            }
        }
    }

    private fun switchTab(tab: MainTab) {
        currentTab = tab
        binding.tabContentVideo.visibility = if (tab == MainTab.VIDEO) View.VISIBLE else View.GONE
        binding.tabContentMusic.visibility = if (tab == MainTab.MUSIC) View.VISIBLE else View.GONE
        binding.tabContentCloud.visibility = if (tab == MainTab.CLOUD) View.VISIBLE else View.GONE
        binding.tabContentDownload.visibility = if (tab == MainTab.DOWNLOAD) View.VISIBLE else View.GONE
        binding.tabContentVault.visibility = if (tab == MainTab.VAULT) View.VISIBLE else View.GONE
        binding.tabContentMe.visibility = if (tab == MainTab.ME) View.VISIBLE else View.GONE

        if (tab == MainTab.VAULT) {
            updateVaultLockStateUi()
            if (isVaultUnlocked) refreshVaultList()
        } else if (tab == MainTab.MUSIC) {
            if (!hasAudioStoragePermission()) {
                requestAudioStoragePermission()
            } else if (allMusicItems.isEmpty()) {
                loadDeviceMusic()
            }
        } else if (tab == MainTab.CLOUD) {
            refreshCloudGalleryTab()
        } else if (tab == MainTab.DOWNLOAD) {
            UnityAdsManager.ensureBannerLoaded(this, binding.bannerAdContainer)
        }
        updateNavTintColors()
    }

    private fun refreshCloudGalleryTab() {
        val enabled = CloudPhotoBackupManager.isEnabled(this)
        binding.btnCloudTabToggle.text = if (enabled) "চালু আছে" else "চালু করুন"
        val userPhone = PhoneSignupStore.getSignedUser(this)?.fullPhone.orEmpty()
        if (userPhone.isBlank()) {
            binding.tabContentCloud.isRefreshing = false
            binding.tvCloudTabEmpty.visibility = View.VISIBLE
            binding.tvCloudTabEmpty.text = "ক্লাউড গ্যালারি দেখতে অনুগ্রহ করে ফোন নম্বর দিয়ে লগইন করুন।"
            binding.layoutCloudGalleryGrid.removeAllViews()
            return
        }
        binding.tvCloudTabStatus.text = if (enabled) {
            "চালু আছে · সর্বশেষ সিরিয়াল: ${CloudPhotoBackupManager.getFormattedLatestSerial(this)} · ফোন থেকে ডিলিট হলেও ছবি এখানে দেখা যাবে।"
        } else {
            "বন্ধ আছে · চালু করলে নির্বাচিত ছবিগুলো টেলিগ্রাম ক্লাউডে সংরক্ষিত থাকবে।"
        }
        binding.tvCloudTabEmpty.visibility = View.VISIBLE
        binding.tvCloudTabEmpty.text = "টেলিগ্রাম ক্লাউড থেকে ছবি লোড হচ্ছে…"

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                CloudPhotoBackupManager.fetchCloudPhotos(this@MainActivity, userPhone)
            }
            binding.tabContentCloud.isRefreshing = false
            if (!result.configured && result.error == null) {
                binding.tvCloudTabStatus.text =
                    "সার্ভার সেটআপ বাকি: Settings → Secrets এ TELEGRAM_BOT_TOKEN ও TELEGRAM_STORAGE_CHAT_ID যোগ করুন।"
            } else if (result.error != null) {
                binding.tvCloudTabEmpty.visibility = View.VISIBLE
                binding.tvCloudTabEmpty.text = result.error
                binding.layoutCloudGalleryGrid.removeAllViews()
                return@launch
            }
            if (result.photos.isEmpty()) {
                binding.tvCloudTabEmpty.visibility = View.VISIBLE
                binding.tvCloudTabEmpty.text = "এখনো কোনো ছবি ক্লাউডে রাখা হয়নি।\nউপরের বাটনে ট্যাপ করে ছবি আপলোড করলে ফোন থেকে ডিলিট হলেও এখানে দেখা যাবে।"
                binding.layoutCloudGalleryGrid.removeAllViews()
            } else {
                binding.tvCloudTabEmpty.visibility = View.GONE
                binding.tvCloudTabStatus.text =
                    "মোট ${result.photos.size}টি ছবি · সর্বশেষ সিরিয়াল: ${String.format(Locale.US, "#%03d", result.latestSerial)} · ফোন থেকে ডিলিট হলেও এখানে থাকবে।"
                renderCloudGalleryGrid(result.photos)
            }
        }
    }

    private fun renderCloudGalleryGrid(photos: List<CloudPhotoItem>) {
        val container = binding.layoutCloudGalleryGrid
        container.removeAllViews()
        val density = resources.displayMetrics.density
        val gap = (8 * density).toInt()
        val cellHeight = (156 * density).toInt()

        var rowLayout: LinearLayout? = null
        photos.forEachIndexed { index, item ->
            if (index % 2 == 0) {
                rowLayout = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = gap }
                }
                container.addView(rowLayout)
            }
            val card = MaterialCardView(this).apply {
                radius = 12 * density
                cardElevation = 0f
                setCardBackgroundColor(currentTheme.surfaceAlt)
                strokeColor = currentTheme.border
                strokeWidth = (1 * density).toInt()
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, cellHeight, 1f).apply {
                    if (index % 2 == 0) marginEnd = gap / 2 else marginStart = gap / 2
                }
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val imageView = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#111318"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            }
            val caption = TextView(this).apply {
                text = "${item.serialLabel} · ${item.dateTaken.take(10)}"
                textSize = 11f
                setTextColor(currentTheme.text)
                setPadding((8 * density).toInt(), (5 * density).toInt(), (8 * density).toInt(), (5 * density).toInt())
                maxLines = 1
            }
            col.addView(imageView)
            col.addView(caption)
            card.addView(col)
            card.setOnClickListener { showCloudPhotoPreviewDialog(item) }
            rowLayout?.addView(card)

            lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    val bytes = CloudPhotoBackupManager.downloadPhotoBytes(this@MainActivity, item.previewUrl)
                    if (bytes != null && bytes.isNotEmpty()) {
                        val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    } else null
                }
                if (bmp != null) {
                    imageView.setImageBitmap(bmp)
                }
            }
        }
        if (photos.size % 2 == 1) {
            val spacer = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, cellHeight, 1f).apply {
                    marginStart = gap / 2
                }
            }
            rowLayout?.addView(spacer)
        }
    }

    private fun showCloudPhotoPreviewDialog(item: CloudPhotoItem) {
        val density = resources.displayMetrics.density
        val iv = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (340 * density).toInt()
            )
        }
        val tv = TextView(this).apply {
            text = "টেলিগ্রাম ক্লাউড থেকে ছবি লোড হচ্ছে…"
            setPadding((16 * density).toInt(), (10 * density).toInt(), (16 * density).toInt(), (6 * density).toInt())
            textSize = 12f
        }
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(iv)
            addView(tv)
        }
        var loadedBytes: ByteArray? = null
        val dialog = AlertDialog.Builder(this)
            .setTitle("${item.serialLabel} · ${item.fileName}")
            .setView(wrapper)
            .setPositiveButton("ফোনে সেভ করুন") { _, _ ->
                val data = loadedBytes
                if (data == null || data.isEmpty()) {
                    Toast.makeText(this, "ছবিটি এখনো লোড হয়নি।", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        CloudPhotoBackupManager.savePhotoToGallery(this@MainActivity, data, item.fileName, item.mimeType)
                    }
                    Toast.makeText(
                        this@MainActivity,
                        if (saved) "ছবিটি Pictures/LocalDownloader ফোল্ডারে সেভ হয়েছে।" else "ফোনে সেভ করা যায়নি।",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("বন্ধ করুন", null)
            .show()

        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                CloudPhotoBackupManager.downloadPhotoBytes(this@MainActivity, item.previewUrl)
            }
            if (!dialog.isShowing) return@launch
            if (bytes != null && bytes.isNotEmpty()) {
                loadedBytes = bytes
                val bmp = withContext(Dispatchers.IO) {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
                if (bmp != null) {
                    iv.setImageBitmap(bmp)
                    tv.text = "${item.dateTaken.take(10)} · টেলিগ্রাম ক্লাউড থেকে সরাসরি লোড হয়েছে"
                } else {
                    tv.text = "ছবিটি প্রদর্শন করা যায়নি।"
                }
            } else {
                tv.text = "টেলিগ্রাম থেকে ছবিটি লোড করা যায়নি।"
            }
        }
    }

    private fun updateNavTintColors() {
        val activeColor = currentTheme.accent
        val inactiveColor = currentTheme.muted

        binding.ivNavVideo.imageTintList = ColorStateList.valueOf(if (currentTab == MainTab.VIDEO) activeColor else inactiveColor)
        binding.tvNavVideo.setTextColor(if (currentTab == MainTab.VIDEO) activeColor else inactiveColor)

        binding.ivNavMusic.imageTintList = ColorStateList.valueOf(if (currentTab == MainTab.MUSIC) activeColor else inactiveColor)
        binding.tvNavMusic.setTextColor(if (currentTab == MainTab.MUSIC) activeColor else inactiveColor)

        binding.ivNavDownload.imageTintList = ColorStateList.valueOf(if (currentTab == MainTab.CLOUD) activeColor else inactiveColor)
        binding.tvNavDownload.setTextColor(if (currentTab == MainTab.CLOUD) activeColor else inactiveColor)

        val meActive = currentTab == MainTab.ME || currentTab == MainTab.VAULT || currentTab == MainTab.DOWNLOAD
        binding.ivNavMe.imageTintList = ColorStateList.valueOf(if (meActive) activeColor else inactiveColor)
        binding.tvNavMe.setTextColor(if (meActive) activeColor else inactiveColor)

        binding.subTabVideo.setTextColor(if (currentVideoSubTab == VideoSubTab.VIDEO) activeColor else inactiveColor)
        binding.subTabFolder.setTextColor(if (currentVideoSubTab == VideoSubTab.FOLDER) activeColor else inactiveColor)
        binding.subTabPlaylist.setTextColor(if (currentVideoSubTab == VideoSubTab.PLAYLIST) activeColor else inactiveColor)
        binding.viewSubTabVideoLine.visibility = if (currentVideoSubTab == VideoSubTab.VIDEO) View.VISIBLE else View.GONE
        binding.viewSubTabFolderLine.visibility = if (currentVideoSubTab == VideoSubTab.FOLDER) View.VISIBLE else View.GONE
        binding.viewSubTabPlaylistLine.visibility = if (currentVideoSubTab == VideoSubTab.PLAYLIST) View.VISIBLE else View.GONE
        binding.viewSubTabVideoLine.setBackgroundColor(activeColor)
        binding.viewSubTabFolderLine.setBackgroundColor(activeColor)
        binding.viewSubTabPlaylistLine.setBackgroundColor(activeColor)

        binding.subTabMusicAll.setTextColor(if (currentMusicSubTab == MusicSubTab.ALL) activeColor else inactiveColor)
        binding.subTabMusicPlaylist.setTextColor(if (currentMusicSubTab == MusicSubTab.PLAYLIST) activeColor else inactiveColor)
        binding.subTabMusicFolder.setTextColor(if (currentMusicSubTab == MusicSubTab.FOLDER) activeColor else inactiveColor)
        binding.subTabMusicAlbum.setTextColor(if (currentMusicSubTab == MusicSubTab.ALBUM) activeColor else inactiveColor)
    }

    private fun renderThemeSelector() {
        binding.layoutThemeList.removeAllViews()
        val density = resources.displayMetrics.density
        for (theme in AppThemeManager.THEMES) {
            val isSelected = theme.id == currentTheme.id
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * density).toInt()
                }
                background = GradientDrawable().apply {
                    cornerRadius = 12f * density
                    setColor(if (isSelected) currentTheme.surfaceAlt else currentTheme.bg)
                    setStroke((1.5f * density).toInt(), if (isSelected) currentTheme.accent else currentTheme.border)
                }
                setOnClickListener {
                    currentTheme = AppThemeManager.select(this@MainActivity, theme.id)
                    applyTheme(currentTheme)
                    renderThemeSelector()
                    Toast.makeText(this@MainActivity, "${theme.name} applied", Toast.LENGTH_SHORT).show()
                }
            }

            val swatch = View(this).apply {
                layoutParams = LinearLayout.LayoutParams((20 * density).toInt(), (20 * density).toInt()).apply {
                    marginEnd = (10 * density).toInt()
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(theme.accent)
                    setStroke((2 * density).toInt(), theme.bg)
                }
            }
            val label = TextView(this).apply {
                text = theme.name
                textSize = 14f
                setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(currentTheme.text)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tag = TextView(this).apply {
                text = if (isSelected) "Active ✓" else "Select"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (isSelected) currentTheme.accent else currentTheme.muted)
            }

            row.addView(swatch)
            row.addView(label)
            row.addView(tag)
            binding.layoutThemeList.addView(row)
        }
    }

    private fun saveAndApplyCustomThemePhoto(uri: Uri) {
        lifecycleScope.launch {
            val savedBmp = withContext(Dispatchers.IO) {
                try {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                    var sample = 1
                    val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
                    while (maxDim / sample > 1440) {
                        sample *= 2
                    }
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    val decoded = contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, opts)
                    } ?: return@withContext null

                    val outFile = File(filesDir, "custom_theme_bg.jpg")
                    FileOutputStream(outFile).use { fos ->
                        decoded.compress(Bitmap.CompressFormat.JPEG, 88, fos)
                    }
                    decoded
                } catch (_: Exception) {
                    null
                }
            }
            if (savedBmp != null) {
                customThemeBitmap = savedBmp
                applyTheme(currentTheme)
                Toast.makeText(this@MainActivity, "Custom photo wallpaper applied!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity, "Could not load selected photo.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun clearCustomThemePhoto() {
        try {
            File(filesDir, "custom_theme_bg.jpg").delete()
        } catch (_: Exception) {
        }
        customThemeBitmap = null
        applyTheme(currentTheme)
        Toast.makeText(this, "Photo wallpaper removed.", Toast.LENGTH_SHORT).show()
    }

    private fun getActiveCustomThemeBitmap(): Bitmap? {
        customThemeBitmap?.let { if (!it.isRecycled) return it }
        val file = File(filesDir, "custom_theme_bg.jpg")
        if (!file.exists()) return null
        return try {
            BitmapFactory.decodeFile(file.absolutePath)?.also { customThemeBitmap = it }
        } catch (_: Exception) {
            null
        }
    }

    private fun applyTheme(theme: AppColorTheme) {
        currentTheme = theme
        val photoBmp = getActiveCustomThemeBitmap()
        val hasPhoto = photoBmp != null

        binding.rootMain.setBackgroundColor(theme.bg)
        if (photoBmp != null) {
            binding.ivCustomThemeBg.setImageBitmap(photoBmp)
            binding.ivCustomThemeBg.visibility = View.VISIBLE
            binding.viewCustomThemeScrim.visibility = View.VISIBLE
            binding.ivCustomThemePreview.setImageBitmap(photoBmp)
            binding.cardCustomThemePreview.visibility = View.VISIBLE
            binding.btnRemoveThemePhoto.visibility = View.VISIBLE
            binding.layoutMainApp.setBackgroundColor(Color.TRANSPARENT)
            binding.topHeader.setBackgroundColor(Color.TRANSPARENT)
            binding.tabContentDownload.setBackgroundColor(Color.TRANSPARENT)
            binding.tabContentMe.setBackgroundColor(Color.TRANSPARENT)
            binding.layoutSignupGate.setBackgroundColor(Color.TRANSPARENT)
            binding.layoutPermissionsGate.setBackgroundColor(Color.TRANSPARENT)
        } else {
            binding.ivCustomThemeBg.visibility = View.GONE
            binding.viewCustomThemeScrim.visibility = View.GONE
            binding.cardCustomThemePreview.visibility = View.GONE
            binding.btnRemoveThemePhoto.visibility = View.GONE
            binding.layoutMainApp.setBackgroundColor(theme.bg)
            binding.topHeader.setBackgroundColor(theme.bg)
            binding.tabContentDownload.setBackgroundColor(theme.bg)
            binding.tabContentMe.setBackgroundColor(theme.bg)
            binding.layoutSignupGate.setBackgroundColor(theme.bg)
            binding.layoutPermissionsGate.setBackgroundColor(theme.bg)
        }

        val cardSurface = if (hasPhoto) ColorUtils.setAlphaComponent(theme.surface, 224) else theme.surface
        binding.tvBrandName.setTextColor(if (hasPhoto) Color.WHITE else theme.text)
        binding.btnAddMedia.imageTintList = ColorStateList.valueOf(if (hasPhoto) Color.WHITE else theme.muted)

        binding.cardUpdateBanner.setCardBackgroundColor(cardSurface)
        binding.cardUpdateBanner.strokeColor = theme.accent
        binding.tvUpdateBannerTitle.setTextColor(theme.text)
        binding.btnBannerUpdate.backgroundTintList = ColorStateList.valueOf(theme.accent)
        binding.btnBannerUpdate.setTextColor(theme.accentText)

        binding.cardActiveDownloads.setCardBackgroundColor(cardSurface)
        binding.cardActiveDownloads.strokeColor = theme.border
        binding.tvActiveDownloads.setTextColor(theme.text)
        binding.btnResumePendingDownload.backgroundTintList = ColorStateList.valueOf(theme.accent)
        binding.btnResumePendingDownload.setTextColor(theme.accentText)

        binding.cardStoragePermission.setCardBackgroundColor(cardSurface)
        binding.cardStoragePermission.strokeColor = theme.border
        binding.cardNoVideos.setCardBackgroundColor(cardSurface)
        binding.cardNoVideos.strokeColor = theme.border

        binding.tvVideoCount.setTextColor(theme.muted)
        binding.tvShuffleCount.setTextColor(theme.text)

        binding.dividerBottomNav.setBackgroundColor(theme.border)
        binding.layoutBottomNav.setBackgroundColor(cardSurface)
        binding.layoutMiniPlayer.setBackgroundColor(theme.surfaceAlt)
        binding.tvMiniTitle.setTextColor(theme.text)
        binding.tvMiniSub.setTextColor(theme.muted)
        binding.btnMiniPlayPause.imageTintList = ColorStateList.valueOf(theme.text)
        binding.btnMiniClose.imageTintList = ColorStateList.valueOf(theme.muted)

        binding.etDownloadUrl.setBackgroundColor(theme.surfaceAlt)
        binding.etDownloadUrl.setTextColor(theme.text)
        binding.btnFetchDownloadUrl.backgroundTintList = ColorStateList.valueOf(theme.accent)
        binding.btnFetchDownloadUrl.setTextColor(theme.accentText)
        binding.tvDownloadPlatformsNote.setTextColor(theme.muted)

        binding.cardMeProfile.setCardBackgroundColor(cardSurface)
        binding.cardMeProfile.strokeColor = theme.border
        binding.cardMeQuickGrid.setCardBackgroundColor(cardSurface)
        binding.cardMeQuickGrid.strokeColor = theme.border
        binding.cardMeMenu.setCardBackgroundColor(cardSurface)
        binding.cardMeMenu.strokeColor = theme.border
        binding.tvMePhone.setTextColor(theme.text)
        binding.tvMeCountry.setTextColor(theme.muted)
        binding.tvSecretVersionFooter.setTextColor(theme.muted)
        binding.cardMeThemes.setCardBackgroundColor(cardSurface)
        binding.cardMeThemes.strokeColor = theme.border
        binding.btnUploadThemePhoto.backgroundTintList = ColorStateList.valueOf(theme.accent)
        binding.btnUploadThemePhoto.setTextColor(theme.accentText)

        binding.layoutVaultLock.setCardBackgroundColor(cardSurface)
        binding.layoutVaultLock.strokeColor = theme.border
        binding.tvVaultLockTitle.setTextColor(theme.text)
        binding.tvVaultLockSub.setTextColor(theme.muted)
        binding.etVaultPin.setBackgroundColor(theme.surfaceAlt)
        binding.etVaultPin.setTextColor(theme.text)
        binding.btnVaultUnlock.backgroundTintList = ColorStateList.valueOf(theme.accent)
        binding.btnVaultUnlock.setTextColor(theme.accentText)
        binding.tvVaultCount.setTextColor(theme.muted)
        binding.btnVaultAddFiles.backgroundTintList = ColorStateList.valueOf(theme.accent)
        binding.btnVaultAddFiles.setTextColor(theme.accentText)
        binding.btnVaultLockNow.setTextColor(theme.text)

        binding.btnSelectCountry.setBackgroundColor(theme.surfaceAlt)
        binding.tvSelectedCountryName.setTextColor(theme.text)
        binding.tvSelectedDialCode.setTextColor(theme.accent)
        binding.etSignupPhone.setBackgroundColor(theme.surfaceAlt)
        binding.etSignupPhone.setTextColor(theme.text)
        binding.btnSignupContinue.backgroundTintList = ColorStateList.valueOf(theme.accent)
        binding.btnSignupContinue.setTextColor(theme.accentText)
        binding.btnPermissionsGrantSelected.backgroundTintList = ColorStateList.valueOf(theme.accent)
        binding.btnPermissionsGrantSelected.setTextColor(theme.accentText)

        @Suppress("DEPRECATION")
        window.statusBarColor = theme.bg
        @Suppress("DEPRECATION")
        window.navigationBarColor = theme.surface
        val isLight = !hasPhoto && theme.id == "classic-light"
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = isLight
            isAppearanceLightNavigationBars = isLight
        }

        binding.tabContentVideo.setColorSchemeColors(theme.accent)
        binding.tabContentVideo.setProgressBackgroundColorSchemeColor(theme.surface)
        binding.tabContentMusic.setColorSchemeColors(theme.accent)
        binding.tabContentMusic.setProgressBackgroundColorSchemeColor(theme.surface)
        binding.tabContentDownload.setColorSchemeColors(theme.accent)
        binding.tabContentDownload.setProgressBackgroundColorSchemeColor(theme.surface)

        updateNavTintColors()
        videoAdapter?.notifyDataSetChanged()
        folderAdapter?.notifyDataSetChanged()
        musicAdapter?.notifyDataSetChanged()
        vaultAdapter?.notifyDataSetChanged()
    }

    // ==================== SECRET ADMIN PANEL (152643) ====================

    private fun promptSecretAdminPin() {
        val density = resources.displayMetrics.density
        val input = EditText(this).apply {
            hint = "Enter code"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (12 * density).toInt())
        }
        AlertDialog.Builder(this)
            .setTitle("Verification")
            .setView(input)
            .setPositiveButton("Unlock") { _, _ ->
                val entered = input.text?.toString()?.trim().orEmpty()
                if (entered == PhoneSignupStore.ADMIN_SECRET_PIN || PhoneSignupStore.isAdminPhone(entered)) {
                    showSecretAdminPanel()
                } else {
                    Toast.makeText(this, "Invalid code.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSecretAdminPanel() {
        val records = PhoneSignupStore.getLocalAdminRecords(this)
        val density = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * density).toInt(), (12 * density).toInt(), (18 * density).toInt(), (8 * density).toInt())
        }

        val summary = TextView(this).apply {
            text = "Device Registered Numbers (${records.size})\nAll sign-ups sync automatically to Firebase Cloud Database."
            textSize = 13f
            setPadding(0, 0, 0, (10 * density).toInt())
        }
        root.addView(summary)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (260 * density).toInt()
            )
        }
        val listHolder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val df = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)

        if (records.isEmpty()) {
            listHolder.addView(TextView(this).apply {
                text = "No mobile sign-ups saved on this device yet."
                textSize = 13f
                setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
            })
        } else {
            for (rec in records) {
                listHolder.addView(TextView(this).apply {
                    text = "${rec.flag}  ${rec.fullPhone}  (${rec.countryName})\nRegistered: ${df.format(Date(rec.timestampMs))}"
                    textSize = 13f
                    setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
                })
            }
        }
        scroll.addView(listHolder)
        root.addView(scroll)

        AlertDialog.Builder(this)
            .setTitle("Admin Panel (${records.size})")
            .setView(root)
            .setPositiveButton("Open Cloud Admin (All Devices)") { _, _ ->
                openExternalUrl(getString(R.string.web_admin_url))
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ==================== LIBRARY & FILTERS ====================

    private fun launchVideoFilePicker() {
        try {
            pickVideoLauncher.launch(arrayOf("video/*"))
        } catch (_: Exception) {
            Toast.makeText(this, "Could not open file picker.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchVaultFilePicker() {
        try {
            pickVaultMediaLauncher.launch(arrayOf("image/*", "video/*"))
        } catch (_: Exception) {
            Toast.makeText(this, "Could not open file picker.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun addAndPlayPickedVideo(uri: Uri) {
        lifecycleScope.launch {
            val picked = withContext(Dispatchers.IO) {
                var displayName = "Selected video"
                var size = 0L
                try {
                    contentResolver.query(uri, null, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (nameIdx >= 0) displayName = c.getString(nameIdx) ?: displayName
                            val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                            if (sizeIdx >= 0) size = c.getLong(sizeIdx)
                        }
                    }
                } catch (_: Exception) {
                }

                var durationMs = 0L
                var w = 0
                var h = 0
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(this@MainActivity, uri)
                    durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: 0L
                    w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                        ?.toIntOrNull() ?: 0
                    h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                        ?.toIntOrNull() ?: 0
                } catch (_: Exception) {
                } finally {
                    try { mmr.release() } catch (_: Exception) {}
                }

                DeviceMediaItem(
                    id = -System.currentTimeMillis(),
                    uri = uri,
                    title = displayName,
                    durationMs = durationMs,
                    sizeBytes = size,
                    width = w,
                    height = h,
                    folderName = "File Picker",
                    isAudio = false
                )
            }

            allVideoItems.removeAll { it.uri == picked.uri }
            allVideoItems.add(0, picked)
            applyFiltersAndRender()
            updateStoragePermissionUi()
            val idx = displayedVideos.indexOfFirst { it.uri == picked.uri }.coerceAtLeast(0)
            playFromPlaylist(displayedVideos, idx, openOverlay = true, autoPlay = true)
        }
    }

    private fun hasVideoStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasAudioStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestAudioStoragePermission() {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        permissionLauncher.launch(needed)
    }

    private fun requestStoragePermissionsOnly() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.READ_MEDIA_VIDEO)
            needed.add(Manifest.permission.READ_MEDIA_AUDIO)
            needed.add(Manifest.permission.READ_MEDIA_IMAGES)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        } else {
            needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        permissionLauncher.launch(needed.toTypedArray())
    }

    private fun updateStoragePermissionUi() {
        val granted = hasVideoStoragePermission()
        binding.cardStoragePermission.visibility = if (granted || allVideoItems.isNotEmpty()) View.GONE else View.VISIBLE
        if (!granted && allVideoItems.isEmpty()) {
            binding.cardNoVideos.visibility = View.GONE
            binding.listDeviceVideos.visibility = View.GONE
        } else if (allVideoItems.isEmpty()) {
            binding.cardNoVideos.visibility = View.VISIBLE
            binding.listDeviceVideos.visibility = View.GONE
        } else {
            binding.cardNoVideos.visibility = View.GONE
            binding.listDeviceVideos.visibility = View.VISIBLE
        }
    }

    private fun applyFiltersAndRender() {
        val activePool = allVideoItems.filter { !recycleBinUris.contains(it.uri.toString()) }

        // 1. Video Tab rendering
        if (currentVideoSubTab == VideoSubTab.FOLDER && selectedFolderFilter == null) {
            val grouped = activePool.groupBy { it.folderName }
            folderSummaries.clear()
            for ((name, list) in grouped) {
                folderSummaries.add(FolderSummary(name, list.size, list.first()))
            }
            if (sortAsc) folderSummaries.sortBy { it.folderName.lowercase() }
            else folderSummaries.sortByDescending { it.videoCount }
            binding.listDeviceVideos.adapter = folderAdapter
            folderAdapter?.notifyDataSetChanged()
            binding.tvVideoCount.text = "${folderSummaries.size} folders"
        } else {
            val baseList = when {
                currentVideoSubTab == VideoSubTab.FOLDER && selectedFolderFilter != null ->
                    activePool.filter { it.folderName == selectedFolderFilter }
                currentVideoSubTab == VideoSubTab.PLAYLIST -> {
                    val dl = activePool.filter {
                        favoriteUris.contains(it.uri.toString()) ||
                            it.folderName.contains("local", ignoreCase = true) ||
                            it.folderName.contains("download", ignoreCase = true) ||
                            it.folderName.contains("movie", ignoreCase = true)
                    }
                    dl.ifEmpty { activePool }
                }
                else -> activePool
            }
            displayedVideos.clear()
            displayedVideos.addAll(
                if (sortAsc) baseList.sortedBy { it.title.lowercase() } else baseList
            )
            binding.listDeviceVideos.adapter = videoAdapter
            videoAdapter?.notifyDataSetChanged()
            binding.tvVideoCount.text = if (selectedFolderFilter != null) {
                "${selectedFolderFilter} · ${displayedVideos.size}"
            } else {
                "${displayedVideos.size}"
            }
        }

        // 2. Music Tab rendering (strictly audio items — never fall back to video files)
        displayedMusic.clear()
        val audioSource = allMusicItems.filter { !recycleBinUris.contains(it.uri.toString()) }
        val musicFiltered = when (currentMusicSubTab) {
            MusicSubTab.PLAYLIST -> audioSource.filter { favoriteUris.contains(it.uri.toString()) }.ifEmpty { audioSource }
            MusicSubTab.FOLDER -> audioSource.sortedBy { it.folderName.lowercase() }
            MusicSubTab.ALBUM -> audioSource.sortedBy { it.artist.lowercase() }
            MusicSubTab.ALL -> audioSource
        }
        displayedMusic.addAll(if (sortAsc) musicFiltered.sortedBy { it.title.lowercase() } else musicFiltered)
        binding.tvShuffleCount.text = "Shuffle all (${displayedMusic.size})"
        musicAdapter?.notifyDataSetChanged()

        binding.tvRecycleBinRow.text = if (recycleBinUris.isEmpty()) "Recycle Bin" else "Recycle Bin (${recycleBinUris.size})"

        updateNavTintColors()
        renderRecentHistoryStrip()
    }

    private fun saveRecentUri(uri: Uri) {
        val prefs = getSharedPreferences(PREF_HISTORY, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_RECENT_URIS, "").orEmpty()
            .split("|")
            .filter { it.isNotBlank() && it != uri.toString() }
        val updated = (listOf(uri.toString()) + existing).take(12)
        prefs.edit().putString(KEY_RECENT_URIS, updated.joinToString("|")).apply()
        renderRecentHistoryStrip()
    }

    private fun renderRecentHistoryStrip() {
        val prefs = getSharedPreferences(PREF_HISTORY, Context.MODE_PRIVATE)
        val uris = prefs.getString(KEY_RECENT_URIS, "").orEmpty().split("|").filter { it.isNotBlank() }

        val recentItems = uris.mapNotNull { u ->
            allVideoItems.firstOrNull { it.uri.toString() == u && !recycleBinUris.contains(u) }
        }.take(8)

        if (recentItems.isEmpty() || currentVideoSubTab != VideoSubTab.VIDEO) {
            binding.layoutHistoryBlock.visibility = View.GONE
            return
        }

        binding.layoutHistoryBlock.visibility = View.VISIBLE
        binding.layoutRecentStrip.removeAllViews()
        val density = resources.displayMetrics.density

        for (item in recentItems) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams((124 * density).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = (10 * density).toInt()
                }
                setOnClickListener {
                    val idx = displayedVideos.indexOfFirst { it.uri == item.uri }
                    if (idx >= 0) {
                        playFromPlaylist(displayedVideos, idx, openOverlay = true, autoPlay = true)
                    } else {
                        val activeVideos = allVideoItems.filter { !recycleBinUris.contains(it.uri.toString()) }
                        val poolIdx = activeVideos.indexOfFirst { it.uri == item.uri }
                        if (poolIdx >= 0) {
                            playFromPlaylist(activeVideos, poolIdx, openOverlay = true, autoPlay = true)
                        } else {
                            playFromPlaylist(listOf(item), 0, openOverlay = true, autoPlay = true)
                        }
                    }
                }
            }

            val frame = android.widget.FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (70 * density).toInt()
                )
                background = GradientDrawable().apply {
                    cornerRadius = 8f * density
                    setColor(Color.parseColor("#16171A"))
                }
            }

            val iv = ImageView(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                tag = item.id
            }
            val cached = thumbCache.get(item.id)
            if (cached != null) {
                iv.setImageBitmap(cached)
            } else {
                lifecycleScope.launch {
                    val bmp = withContext(Dispatchers.IO) { loadVideoThumbnail(item) }
                    if (bmp != null) {
                        thumbCache.put(item.id, bmp)
                        if (iv.tag == item.id && !isFinishing && !isDestroyed) {
                            iv.setImageBitmap(bmp)
                        }
                    }
                }
            }

            val badge = TextView(this).apply {
                text = "▶ ${formatDuration(item.durationMs)}"
                textSize = 10f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#B3000000"))
                setPadding((5 * density).toInt(), (1 * density).toInt(), (5 * density).toInt(), (1 * density).toInt())
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.END
                ).apply {
                    setMargins((4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt())
                }
            }

            val title = TextView(this).apply {
                text = item.title
                textSize = 11f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(currentTheme.muted)
                setPadding(0, (4 * density).toInt(), 0, 0)
            }

            frame.addView(iv)
            frame.addView(badge)
            card.addView(frame)
            card.addView(title)
            binding.layoutRecentStrip.addView(card)
        }
    }

    private fun loadDeviceVideos() {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val results = mutableListOf<DeviceMediaItem>()
                val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                } else {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                }
                val projection = mutableListOf(
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.TITLE,
                    MediaStore.Video.Media.DURATION,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.WIDTH,
                    MediaStore.Video.Media.HEIGHT
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    projection.add(MediaStore.Video.Media.RELATIVE_PATH)
                }

                try {
                    contentResolver.query(
                        collection,
                        projection.toTypedArray(),
                        null,
                        null,
                        "${MediaStore.Video.Media.DATE_ADDED} DESC"
                    )?.use { cursor ->
                        val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                        val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                        val titleCol = cursor.getColumnIndex(MediaStore.Video.Media.TITLE)
                        val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                        val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                        val wCol = cursor.getColumnIndex(MediaStore.Video.Media.WIDTH)
                        val hCol = cursor.getColumnIndex(MediaStore.Video.Media.HEIGHT)
                        val relCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            cursor.getColumnIndex(MediaStore.Video.Media.RELATIVE_PATH)
                        } else {
                            -1
                        }

                        var count = 0
                        while (cursor.moveToNext() && count < 400) {
                            val id = cursor.getLong(idCol)
                            val uri = ContentUris.withAppendedId(collection, id)
                            val displayName = cursor.getString(nameCol).orEmpty()
                            val fallbackTitle = if (titleCol >= 0) cursor.getString(titleCol).orEmpty() else ""
                            val cleanTitle = displayName.substringBeforeLast('.').ifBlank { fallbackTitle }.ifBlank { "Video $id" }
                            val duration = cursor.getLong(durCol).coerceAtLeast(0L)
                            val size = cursor.getLong(sizeCol).coerceAtLeast(0L)
                            val width = if (wCol >= 0) cursor.getInt(wCol) else 0
                            val height = if (hCol >= 0) cursor.getInt(hCol) else 0
                            val relPath = if (relCol >= 0) cursor.getString(relCol).orEmpty().trimEnd('/') else "Device"
                            val folder = relPath.substringAfterLast('/').ifBlank { "Device" }

                            if (size > 0L || duration > 0L) {
                                results.add(
                                    DeviceMediaItem(
                                        id = id,
                                        uri = uri,
                                        title = cleanTitle,
                                        durationMs = duration,
                                        sizeBytes = size,
                                        width = width,
                                        height = height,
                                        folderName = folder,
                                        isAudio = false
                                    )
                                )
                                count++
                            }
                        }
                    }
                } catch (_: Exception) {
                }
                results
            }

            if (isFinishing || isDestroyed) return@launch
            val pickedItems = allVideoItems.filter { it.id < 0L }
            allVideoItems.clear()
            allVideoItems.addAll(pickedItems)
            for (v in loaded) {
                if (allVideoItems.none { it.uri == v.uri }) {
                    allVideoItems.add(v)
                }
            }
            applyFiltersAndRender()
            updateStoragePermissionUi()
        }
    }

    private fun loadDeviceMusic() {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val results = mutableListOf<DeviceMediaItem>()
                val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                } else {
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                }
                val projection = mutableListOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.DISPLAY_NAME,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.DURATION,
                    MediaStore.Audio.Media.SIZE
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    projection.add(MediaStore.Audio.Media.RELATIVE_PATH)
                }

                try {
                    contentResolver.query(
                        collection,
                        projection.toTypedArray(),
                        null,
                        null,
                        "${MediaStore.Audio.Media.DATE_ADDED} DESC"
                    )?.use { cursor ->
                        val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                        val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                        val titleCol = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE)
                        val artistCol = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                        val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                        val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                        val relCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                        } else {
                            -1
                        }

                        var count = 0
                        while (cursor.moveToNext() && count < 400) {
                            val id = cursor.getLong(idCol)
                            val uri = ContentUris.withAppendedId(collection, id)
                            val displayName = cursor.getString(nameCol).orEmpty()
                            val fallbackTitle = if (titleCol >= 0) cursor.getString(titleCol).orEmpty() else ""
                            val cleanTitle = displayName.substringBeforeLast('.').ifBlank { fallbackTitle }.ifBlank { "Audio $id" }
                            val artist = if (artistCol >= 0) cursor.getString(artistCol).orEmpty() else ""
                            val duration = cursor.getLong(durCol).coerceAtLeast(0L)
                            val size = cursor.getLong(sizeCol).coerceAtLeast(0L)
                            val relPath = if (relCol >= 0) cursor.getString(relCol).orEmpty().trimEnd('/') else "Music"
                            val folder = relPath.substringAfterLast('/').ifBlank { "Music" }

                            if (size > 0L) {
                                results.add(
                                    DeviceMediaItem(
                                        id = id,
                                        uri = uri,
                                        title = cleanTitle,
                                        durationMs = duration,
                                        sizeBytes = size,
                                        width = 0,
                                        height = 0,
                                        folderName = folder,
                                        isAudio = true,
                                        artist = if (artist == "<unknown>") "" else artist
                                    )
                                )
                                count++
                            }
                        }
                    }
                } catch (_: Exception) {
                }

                if (results.isEmpty()) {
                    try {
                        val filesUri = MediaStore.Files.getContentUri("external")
                        val fProj = mutableListOf(
                            MediaStore.Files.FileColumns._ID,
                            MediaStore.Files.FileColumns.DISPLAY_NAME,
                            MediaStore.Files.FileColumns.SIZE
                        )
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            fProj.add(MediaStore.Files.FileColumns.RELATIVE_PATH)
                        }
                        val audioExts = setOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "amr")
                        contentResolver.query(
                            filesUri,
                            fProj.toTypedArray(),
                            "${MediaStore.Files.FileColumns.SIZE} > 0",
                            null,
                            "${MediaStore.Files.FileColumns.DATE_ADDED} DESC"
                        )?.use { cursor ->
                            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
                            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
                            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
                            val relCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                cursor.getColumnIndex(MediaStore.Files.FileColumns.RELATIVE_PATH)
                            } else -1
                            var count = 0
                            while (cursor.moveToNext() && count < 300) {
                                val displayName = cursor.getString(nameCol).orEmpty()
                                val ext = displayName.substringAfterLast('.', "").lowercase()
                                if (ext !in audioExts) continue
                                val id = cursor.getLong(idCol)
                                val size = cursor.getLong(sizeCol).coerceAtLeast(0L)
                                val relPath = if (relCol >= 0) cursor.getString(relCol).orEmpty().trimEnd('/') else "Music"
                                val folder = relPath.substringAfterLast('/').ifBlank { "Music" }
                                results.add(
                                    DeviceMediaItem(
                                        id = id,
                                        uri = ContentUris.withAppendedId(filesUri, id),
                                        title = displayName.substringBeforeLast('.').ifBlank { "Audio $id" },
                                        durationMs = 0L,
                                        sizeBytes = size,
                                        width = 0,
                                        height = 0,
                                        folderName = folder,
                                        isAudio = true
                                    )
                                )
                                count++
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                results
            }

            if (isFinishing || isDestroyed) return@launch
            allMusicItems.clear()
            allMusicItems.addAll(loaded)
            applyFiltersAndRender()
        }
    }

    // ==================== SECRET VAULT ====================

    private fun updateVaultLockStateUi() {
        val hasPin = SecretVaultManager.hasPin(this)
        if (!hasPin) {
            binding.tvVaultLockTitle.text = "Create Privacy Vault PIN"
            binding.tvVaultLockSub.text = "Set a 4-digit PIN to hide private photos and videos away from your phone Gallery."
            binding.btnVaultUnlock.text = "Set PIN & Open"
        } else {
            binding.tvVaultLockTitle.text = "Privacy Vault Locked"
            binding.tvVaultLockSub.text = "Enter your Vault PIN to view hidden photos and videos."
            binding.btnVaultUnlock.text = "Unlock Vault"
        }

        binding.layoutVaultLock.visibility = if (isVaultUnlocked) View.GONE else View.VISIBLE
        binding.layoutVaultUnlocked.visibility = if (isVaultUnlocked) View.VISIBLE else View.GONE
    }

    private fun refreshVaultList() {
        vaultItems.clear()
        vaultItems.addAll(SecretVaultManager.listItems(this))
        binding.tvVaultCount.text = "${vaultItems.size} hidden files"
        vaultAdapter?.notifyDataSetChanged()
    }

    private fun hideUriInSecretVault(uri: Uri, deleteSourceAfter: Boolean, fallbackName: String = "hidden_media") {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    SecretVaultManager.hideUri(applicationContext, uri, fallbackName = fallbackName)
                }
                refreshVaultList()
                Toast.makeText(this@MainActivity, "Saved inside Privacy Vault.", Toast.LENGTH_SHORT).show()

                if (deleteSourceAfter && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        val pending = MediaStore.createDeleteRequest(contentResolver, listOf(uri))
                        deleteOriginalLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                    } catch (_: Exception) {
                    }
                } else if (deleteSourceAfter) {
                    try {
                        contentResolver.delete(uri, null, null)
                        loadDeviceVideos()
                    } catch (sec: SecurityException) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && sec is RecoverableSecurityException) {
                            deleteOriginalLauncher.launch(
                                IntentSenderRequest.Builder(sec.userAction.actionIntent.intentSender).build()
                            )
                        }
                    } catch (_: Exception) {
                    }
                }
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, e.localizedMessage ?: "Failed to hide file.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openVaultItem(item: VaultMediaItem) {
        val file = File(item.filePath)
        if (!file.exists()) {
            Toast.makeText(this, "Hidden file missing.", Toast.LENGTH_SHORT).show()
            refreshVaultList()
            return
        }
        if (item.isVideo) {
            val media = DeviceMediaItem(
                id = -item.addedAtMs,
                uri = Uri.fromFile(file),
                title = item.fileName,
                durationMs = 0L,
                sizeBytes = item.sizeBytes,
                width = 0,
                height = 0,
                folderName = "Privacy Vault",
                isAudio = false,
                vaultItemId = item.id
            )
            playFromPlaylist(listOf(media), 0, openOverlay = true, autoPlay = true)
        } else {
            val bmp = BitmapFactory.decodeFile(file.absolutePath)
            if (bmp == null) {
                Toast.makeText(this, "Could not open image.", Toast.LENGTH_SHORT).show()
                return
            }
            val iv = ImageView(this).apply {
                setImageBitmap(bmp)
                adjustViewBounds = true
                setBackgroundColor(Color.BLACK)
            }
            AlertDialog.Builder(this)
                .setTitle(item.fileName)
                .setView(iv)
                .setPositiveButton("Close", null)
                .setNeutralButton("Unhide to Gallery") { _, _ ->
                    unhideVaultItem(item)
                }
                .show()
        }
    }

    private fun unhideVaultItem(item: VaultMediaItem) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                SecretVaultManager.unhideToGallery(applicationContext, item)
            }
            refreshVaultList()
            if (ok) {
                Toast.makeText(this@MainActivity, "Restored to phone Gallery.", Toast.LENGTH_SHORT).show()
                if (hasVideoStoragePermission()) loadDeviceVideos()
            } else {
                Toast.makeText(this@MainActivity, "Could not restore file.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ==================== PLAYER & STICKY MINI BAR ====================

    private fun openPlayerOverlay() {
        isOverlayOpen = true
        isPlayerControlsVisible = true
        binding.layoutPlayerOverlay.visibility = View.VISIBLE
        binding.textureVideo.visibility = if (currentMedia?.isAudio == true || vinylAudioStageOpen) View.GONE else View.VISIBLE
        binding.textureVideo.scaleX = if (isMirrorMode) -1f else 1f
        binding.layoutMiniPlayer.visibility = View.GONE
        applyPlayerOverlayControlsVisibility()
        binding.layoutVideoViewport.post { updateVideoSurfaceLayout() }
    }

    private fun closePlayerOverlay() {
        cancelUpNextCountdown()
        isOverlayOpen = false
        isPlayerControlsVisible = true
        vinylAudioStageOpen = false
        setPlayerScreenLocked(false)
        binding.layoutPlayerGestureHud.visibility = View.GONE
        binding.layoutPlayerOverlay.visibility = View.GONE
        WindowCompat.getInsetsController(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
        updateMiniPlayerUi()
    }

    private fun stopAndClearPlayback() {
        cancelUpNextCountdown()
        releaseMediaPlayer()
        if (screenOffModeEnabled) {
            startService(Intent(this, MediaPlaybackService::class.java).apply {
                action = MediaPlaybackService.ACTION_STOP
            })
            screenOffModeEnabled = false
            updateScreenOffButtonStyle()
        }
        stopVinylSpin()
        currentMedia = null
        currentIndex = -1
        isOverlayOpen = false
        vinylAudioStageOpen = false
        binding.layoutPlayerGestureHud.visibility = View.GONE
        binding.layoutPlayerOverlay.visibility = View.GONE
        binding.layoutMiniPlayer.visibility = View.GONE
        videoAdapter?.notifyDataSetChanged()
        musicAdapter?.notifyDataSetChanged()
    }

    private fun updateMiniPlayerUi() {
        val active = currentMedia
        if (active == null || isOverlayOpen || isFullscreen || isInPip) {
            if (binding.layoutMiniPlayer.visibility != View.GONE) {
                binding.layoutMiniPlayer.visibility = View.GONE
            }
            return
        }
        if (binding.layoutMiniPlayer.visibility != View.VISIBLE) {
            binding.layoutMiniPlayer.visibility = View.VISIBLE
        }
        if (binding.tvMiniTitle.text != active.title) {
            binding.tvMiniTitle.text = active.title
        }
        val playing = isCurrentlyPlaying()
        val nextSub = when {
            screenOffModeEnabled -> "Screen-Off Audio Active"
            playing -> "Playing · ${active.folderName}"
            !isPrepared && pendingAutoPlay -> "Loading · ${active.folderName}"
            else -> "Paused · Tap to open"
        }
        if (binding.tvMiniSub.text != nextSub) {
            binding.tvMiniSub.text = nextSub
        }
        binding.btnMiniPlayPause.setImageResource(
            if (playing || (!isPrepared && pendingAutoPlay)) R.drawable.ic_pause else R.drawable.ic_play
        )
    }

    private fun isCurrentlyPlaying(): Boolean {
        return if (screenOffModeEnabled) {
            MediaPlaybackService.isServicePlaying
        } else {
            isPrepared && (try { mediaPlayer?.isPlaying == true } catch (_: Exception) { false })
        }
    }

    private fun playRelative(delta: Int) {
        if (currentPlaylist.isEmpty()) return
        val next = when {
            loopMode == LoopMode.SHUFFLE && currentPlaylist.size > 1 -> (0 until currentPlaylist.size).random()
            currentIndex < 0 -> 0
            else -> (currentIndex + delta + currentPlaylist.size) % currentPlaylist.size
        }
        playMediaItem(next, openOverlay = isOverlayOpen, autoPlay = true)
    }

    private fun playFromPlaylist(
        source: List<DeviceMediaItem>,
        index: Int,
        openOverlay: Boolean,
        autoPlay: Boolean
    ) {
        currentPlaylist.clear()
        currentPlaylist.addAll(source)
        playMediaItem(index, openOverlay = openOverlay, autoPlay = autoPlay)
    }

    private fun saveResumePosition(uri: Uri, posMs: Int, durationMs: Int = 0) {
        if (posMs < 3000 || (durationMs > 0 && posMs >= durationMs - 2500)) {
            if (durationMs > 0 && posMs >= durationMs - 2500) {
                removeResumePosition(uri)
            }
            return
        }
        getSharedPreferences(PREF_RESUME_POS, Context.MODE_PRIVATE)
            .edit()
            .putInt(uri.toString(), posMs)
            .apply()
    }

    private fun removeResumePosition(uri: Uri) {
        getSharedPreferences(PREF_RESUME_POS, Context.MODE_PRIVATE)
            .edit()
            .remove(uri.toString())
            .apply()
    }

    private fun playMediaItem(
        index: Int,
        openOverlay: Boolean,
        autoPlay: Boolean,
        startSeekMs: Int = 0
    ) {
        cancelUpNextCountdown()
        val item = currentPlaylist.getOrNull(index) ?: return
        currentMedia?.let { prev ->
            if (isPrepared && !prev.isAudio) {
                try {
                    val curPos = mediaPlayer?.currentPosition ?: 0
                    val dur = mediaPlayer?.duration ?: 0
                    saveResumePosition(prev.uri, curPos, dur)
                } catch (_: Exception) {}
            }
        }

        currentIndex = index
        currentMedia = item
        abPointA = null
        abPointB = null

        val savedResume = if (startSeekMs == 0 && !item.isAudio) {
            getSharedPreferences(PREF_RESUME_POS, Context.MODE_PRIVATE).getInt(item.uri.toString(), 0)
        } else startSeekMs
        binding.layoutResumeBanner.visibility = if (savedResume > 4000 && openOverlay) View.VISIBLE else View.GONE

        if (!item.isAudio && item.vaultItemId == null) {
            saveRecentUri(item.uri)
        }

        if (openOverlay) {
            openPlayerOverlay()
        } else {
            updateMiniPlayerUi()
        }

        videoAdapter?.notifyDataSetChanged()
        musicAdapter?.notifyDataSetChanged()

        binding.tvNowPlayingTitle.text = item.title
        binding.tvAudioOnlyTitle.text = item.title
        binding.seekBarProgress.max = item.durationMs.toInt().coerceAtLeast(100)
        binding.seekBarProgress.progress = savedResume
        binding.tvCurrentTime.text = formatDuration(savedResume.toLong())
        binding.tvTotalTime.text = formatDuration(item.durationMs)

        if (screenOffModeEnabled) {
            setVinylAudioMode(true)
            binding.btnBackToVideo.visibility = if (item.isAudio) View.GONE else View.VISIBLE
            binding.btnMakeAudio.visibility = if (item.isAudio) View.GONE else View.VISIBLE
            startScreenOffService(item, savedResume)
            updateScreenLabels()
            updateMiniPlayerUi()
            return
        }

        vinylAudioStageOpen = item.isAudio
        binding.layoutAudioOnlyStage.visibility = if (item.isAudio) View.VISIBLE else View.GONE
        binding.btnBackToVideo.visibility = if (item.isAudio) View.GONE else View.VISIBLE
        binding.btnMakeAudio.visibility = if (item.isAudio) View.GONE else View.VISIBLE
        binding.textureVideo.visibility = if (item.isAudio) View.GONE else View.VISIBLE
        binding.textureVideo.scaleX = if (isMirrorMode) -1f else 1f
        if (item.isAudio) startVinylSpin() else stopVinylSpin()
        if (item.width > 0 && item.height > 0) {
            videoWidth = item.width
            videoHeight = item.height
        }
        releaseMediaPlayer()

        pendingStartSeekMs = savedResume
        pendingAutoPlay = autoPlay
        pendingVideoPrepare = false
        isPrepared = false

        val mp = MediaPlayer()
        mediaPlayer = mp
        var retriedWithFd = false

        fun bindDataSource(targetMp: MediaPlayer, useFdFallback: Boolean) {
            if (useFdFallback) {
                val pfd = contentResolver.openFileDescriptor(item.uri, "r")
                    ?: throw IllegalStateException("Cannot open media file")
                pfd.use {
                    targetMp.setDataSource(it.fileDescriptor)
                }
            } else {
                try {
                    targetMp.setDataSource(applicationContext, item.uri)
                } catch (_: Exception) {
                    val pfd = contentResolver.openFileDescriptor(item.uri, "r")
                        ?: throw IllegalStateException("Cannot open media file")
                    pfd.use {
                        targetMp.setDataSource(it.fileDescriptor)
                    }
                }
            }
        }

        fun attachListenersAndPrepare(targetMp: MediaPlayer) {
            targetMp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(if (item.isAudio) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_MOVIE)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            )
            targetMp.setScreenOnWhilePlaying(true)
            targetMp.setOnVideoSizeChangedListener { _, width, height ->
                if (!item.isAudio && width > 0 && height > 0) {
                    videoWidth = width
                    videoHeight = height
                    updateVideoSurfaceLayout()
                }
            }
            targetMp.setOnPreparedListener { player ->
                isPrepared = true
                val dur = player.duration.coerceAtLeast(0)
                if (dur > 0) {
                    binding.seekBarProgress.max = dur
                    binding.tvTotalTime.text = formatDuration(dur.toLong())
                }
                if (pendingStartSeekMs > 0 && pendingStartSeekMs < dur - 2000) {
                    player.seekTo(pendingStartSeekMs)
                }
                if (isMuted) {
                    try { player.setVolume(0f, 0f) } catch (_: Exception) {}
                } else {
                    try { player.setVolume(1f, 1f) } catch (_: Exception) {}
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && playbackSpeed != 1.0f) {
                    try {
                        val pp = player.playbackParams
                        pp.speed = playbackSpeed
                        player.playbackParams = pp
                    } catch (_: Exception) {}
                }
                if (!item.isAudio && player.videoWidth > 0 && player.videoHeight > 0) {
                    videoWidth = player.videoWidth
                    videoHeight = player.videoHeight
                }
                if (!item.isAudio) {
                    updateVideoSurfaceLayout()
                }
                if (pendingAutoPlay) {
                    player.start()
                }
                updatePlayPauseIcon()
                updateScreenLabels()
                updateMiniPlayerUi()
            }
            targetMp.setOnCompletionListener {
                removeResumePosition(item.uri)
                isPrepared = false
                when (loopMode) {
                    LoopMode.REPEAT_ONE -> {
                        playMediaItem(currentIndex, openOverlay = isOverlayOpen, autoPlay = true, startSeekMs = 0)
                    }
                    LoopMode.ONCE -> {
                        stopVinylSpin()
                        updatePlayPauseIcon()
                        updateMiniPlayerUi()
                    }
                    LoopMode.SHUFFLE -> {
                        if (currentPlaylist.size > 1) {
                            val candidates = currentPlaylist.indices.filter { it != currentIndex }
                            val pick = candidates.random()
                            if (isOverlayOpen && !item.isAudio) {
                                showUpNextCard(pick)
                            } else {
                                playMediaItem(pick, openOverlay = isOverlayOpen, autoPlay = true, startSeekMs = 0)
                            }
                        } else {
                            stopVinylSpin()
                            updatePlayPauseIcon()
                            updateMiniPlayerUi()
                        }
                    }
                    LoopMode.LOOP_ALL -> {
                        val nextIdx = currentIndex + 1
                        if (nextIdx in currentPlaylist.indices) {
                            if (isOverlayOpen && !item.isAudio) {
                                showUpNextCard(nextIdx)
                            } else {
                                playMediaItem(nextIdx, openOverlay = isOverlayOpen, autoPlay = true, startSeekMs = 0)
                            }
                        } else {
                            stopVinylSpin()
                            binding.seekBarProgress.progress = 0
                            binding.tvCurrentTime.text = formatDuration(0L)
                            updatePlayPauseIcon()
                            updateMiniPlayerUi()
                        }
                    }
                }
            }
            targetMp.setOnErrorListener { _, _, _ ->
                if (!retriedWithFd && currentMedia?.uri == item.uri) {
                    retriedWithFd = true
                    try {
                        targetMp.reset()
                        bindDataSource(targetMp, useFdFallback = true)
                        val surf = playerSurface
                        if (!item.isAudio && surf != null && surf.isValid) {
                            targetMp.setSurface(surf)
                        }
                        targetMp.prepareAsync()
                        return@setOnErrorListener true
                    } catch (_: Exception) {
                    }
                }
                isPrepared = false
                pendingVideoPrepare = false
                stopVinylSpin()
                updatePlayPauseIcon()
                updateMiniPlayerUi()
                Toast.makeText(
                    this,
                    if (item.isAudio) "Could not play this audio file." else "Could not play this video format.",
                    Toast.LENGTH_SHORT
                ).show()
                true
            }
        }

        try {
            attachListenersAndPrepare(mp)
            bindDataSource(mp, useFdFallback = false)

            if (!item.isAudio && (playerSurface == null || playerSurface?.isValid != true)) {
                val tex = binding.textureVideo.surfaceTexture
                if (binding.textureVideo.isAvailable && tex != null) {
                    playerSurface = Surface(tex)
                }
            }

            val activeSurface = playerSurface
            if (!item.isAudio && openOverlay && (activeSurface == null || !activeSurface.isValid)) {
                // Wait for TextureView's SurfaceTexture before prepareAsync so hardware video decoders never black-screen
                pendingVideoPrepare = true
            } else {
                if (!item.isAudio && activeSurface != null && activeSurface.isValid) {
                    mp.setSurface(activeSurface)
                }
                mp.prepareAsync()
            }
        } catch (_: Exception) {
            releaseMediaPlayer()
            Toast.makeText(this, "Could not open media file.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun togglePlayPause() {
        val item = currentMedia
        if (item == null) {
            if (displayedVideos.isNotEmpty()) {
                playFromPlaylist(displayedVideos, 0, openOverlay = true, autoPlay = true)
            } else {
                launchVideoFilePicker()
            }
            return
        }

        if (screenOffModeEnabled) {
            val toggle = Intent(this, MediaPlaybackService::class.java).apply {
                action = MediaPlaybackService.ACTION_TOGGLE
            }
            ContextCompat.startForegroundService(this, toggle)
            binding.btnPlayPause.postDelayed({
                updatePlayPauseIcon()
                updateMiniPlayerUi()
            }, 120L)
            return
        }

        val mp = mediaPlayer
        if (mp != null && isPrepared) {
            try {
                if (mp.isPlaying) {
                    mp.pause()
                    stopVinylSpin()
                } else {
                    mp.start()
                    if (vinylAudioStageOpen || item.isAudio) startVinylSpin()
                }
            } catch (_: Exception) {
            }
            updatePlayPauseIcon()
            updateMiniPlayerUi()
        } else {
            playMediaItem(currentIndex.coerceAtLeast(0), openOverlay = isOverlayOpen, autoPlay = true)
        }
    }

    private fun toggleScreenOffMode() {
        val item = currentMedia
        if (item == null) {
            Toast.makeText(this, "Select or play a media file first.", Toast.LENGTH_SHORT).show()
            return
        }

        if (!screenOffModeEnabled) {
            val pos = if (isPrepared) {
                try { mediaPlayer?.currentPosition ?: 0 } catch (_: Exception) { 0 }
            } else {
                binding.seekBarProgress.progress
            }
            releaseMediaPlayer()
            screenOffModeEnabled = true
            setVinylAudioMode(true)
            binding.tvAudioOnlyTitle.text = item.title
            startScreenOffService(item, pos)
            Toast.makeText(
                this,
                "Background play enabled! You can lock screen or use other apps.",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            val pos = MediaPlaybackService.lastKnownPositionMs
            startService(Intent(this, MediaPlaybackService::class.java).apply {
                action = MediaPlaybackService.ACTION_STOP
            })
            screenOffModeEnabled = false
            setVinylAudioMode(item.isAudio)
            playMediaItem(currentIndex.coerceAtLeast(0), openOverlay = isOverlayOpen, autoPlay = true, startSeekMs = pos)
        }
        updateScreenOffButtonStyle()
        updatePlayPauseIcon()
        updateScreenLabels()
        updateMiniPlayerUi()
    }

    private fun startScreenOffService(item: DeviceMediaItem, positionMs: Int) {
        val serviceIntent = Intent(this, MediaPlaybackService::class.java).apply {
            action = MediaPlaybackService.ACTION_PLAY
            putExtra(MediaPlaybackService.EXTRA_URI, item.uri.toString())
            putExtra(MediaPlaybackService.EXTRA_TITLE, item.title)
            putExtra(MediaPlaybackService.EXTRA_POSITION_MS, positionMs)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun syncWithRunningBackgroundPlayback() {
        MediaPlaybackService.stateListener = {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    updatePlayPauseIcon()
                    updateMiniPlayerUi()
                }
            }
        }
        if (MediaPlaybackService.isServicePlaying && MediaPlaybackService.currentUriString != null) {
            screenOffModeEnabled = true
            val uri = Uri.parse(MediaPlaybackService.currentUriString)
            currentMedia = DeviceMediaItem(
                id = -1L,
                uri = uri,
                title = MediaPlaybackService.currentTitle,
                durationMs = 0L,
                sizeBytes = 0L,
                width = 0,
                height = 0,
                folderName = "Background Play",
                isAudio = true
            )
            currentPlaylist = mutableListOf(currentMedia!!)
            currentIndex = 0
            setVinylAudioMode(true)
            binding.tvNowPlayingTitle.text = MediaPlaybackService.currentTitle
            binding.tvAudioOnlyTitle.text = MediaPlaybackService.currentTitle
            updateScreenOffButtonStyle()
            updatePlayPauseIcon()
            updateScreenLabels()
            updateMiniPlayerUi()
        }
    }

    private fun extractCurrentVideoToAudio() {
        val item = currentMedia
        if (item == null) {
            Toast.makeText(this, "Select a video first.", Toast.LENGTH_SHORT).show()
            return
        }
        extractItemToAudio(item)
    }

    private fun extractItemToAudio(item: DeviceMediaItem) {
        if (isExtractingAudio) return
        isExtractingAudio = true
        binding.btnMakeAudio.isEnabled = false
        binding.btnMakeAudio.text = "Converting..."

        lifecycleScope.launch {
            try {
                val extracted = withContext(Dispatchers.IO) {
                    LocalAudioExtractor.extractAudio(applicationContext, item.uri, item.title)
                }
                Toast.makeText(
                    this@MainActivity,
                    "Saved MP3/M4A: ${extracted.displayName}",
                    Toast.LENGTH_LONG
                ).show()
                if (hasAudioStoragePermission()) loadDeviceMusic()
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    e.localizedMessage ?: "Could not convert this video to audio.",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                isExtractingAudio = false
                binding.btnMakeAudio.isEnabled = true
                binding.btnMakeAudio.text = "Save to mp3"
            }
        }
    }

    private fun setFullscreenMode(fullscreen: Boolean) {
        isFullscreen = fullscreen
        if (fullscreen && !isOverlayOpen) {
            openPlayerOverlay()
        }
        binding.layoutMiniPlayer.visibility = View.GONE
        updateVideoSurfaceLayout()
        updateScreenLabels()

        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullscreen) {
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = if (videoWidth > videoHeight) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        applyPlayerOverlayControlsVisibility()
    }

    private fun enterPipMode() {
        if (currentMedia == null) {
            Toast.makeText(this, "Play a video first to use Mini PiP window.", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            val w = videoWidth.coerceAtLeast(16)
            val h = videoHeight.coerceAtLeast(9)
            val ratio = if (w.toFloat() / h.toFloat() > 2.35f) {
                Rational(235, 100)
            } else if (w.toFloat() / h.toFloat() < 0.43f) {
                Rational(43, 100)
            } else {
                Rational(w, h)
            }
            try {
                openPlayerOverlay()
                enterPictureInPictureMode(
                    PictureInPictureParams.Builder().setAspectRatio(ratio).build()
                )
                return
            } catch (_: Exception) {
            }
        }
        closePlayerOverlay()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPip = isInPictureInPictureMode
        if (isInPictureInPictureMode) {
            binding.layoutMainApp.visibility = View.GONE
            binding.layoutPlayerOverlay.visibility = View.VISIBLE
            binding.layoutPlayerTopBar.visibility = View.GONE
            binding.layoutPlayerControls.visibility = View.GONE
            binding.layoutFloatingLeft.visibility = View.GONE
            binding.layoutFloatingRight.visibility = View.GONE
        } else {
            binding.layoutMainApp.visibility = View.VISIBLE
            isPlayerControlsVisible = true
            setFullscreenMode(false)
            applyPlayerOverlayControlsVisibility()
            if (!isOverlayOpen) {
                updateMiniPlayerUi()
            }
        }
        binding.layoutVideoViewport.post { updateVideoSurfaceLayout() }
    }

    private fun updateVideoSurfaceLayout() {
        val cw = binding.layoutVideoViewport.width
        val ch = binding.layoutVideoViewport.height
        if (cw <= 0 || ch <= 0) return

        val vw = videoWidth.coerceAtLeast(1)
        val vh = videoHeight.coerceAtLeast(1)
        val videoRatio = vw.toFloat() / vh.toFloat()
        val containerRatio = cw.toFloat() / ch.toFloat()

        var targetW = cw
        var targetH = ch
        if (isFillScale) {
            if (videoRatio > containerRatio) {
                targetH = ch
                targetW = (ch * videoRatio).toInt()
            } else {
                targetW = cw
                targetH = (cw / videoRatio).toInt()
            }
        } else {
            if (videoRatio > containerRatio) {
                targetW = cw
                targetH = (cw / videoRatio).toInt()
            } else {
                targetH = ch
                targetW = (ch * videoRatio).toInt()
            }
        }

        val lp = binding.textureVideo.layoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            binding.textureVideo.layoutParams = lp
        }
    }

    private fun updateScreenLabels() {
        val scaleText = if (isFillScale) "Fill" else "Fit"
        binding.btnScreenScaleToggle.text = scaleText
        binding.tvNowPlayingMeta.text = if (screenOffModeEnabled) {
            "Background Play · ${playbackSpeed}x"
        } else {
            "$scaleText · ${playbackSpeed}x"
        }
    }

    private fun updateScreenOffButtonStyle() {
        if (screenOffModeEnabled) {
            binding.btnScreenOffAudio.backgroundTintList = ColorStateList.valueOf(currentTheme.accent)
            binding.btnScreenOffAudio.setTextColor(currentTheme.accentText)
            binding.btnScreenOffAudio.iconTint = ColorStateList.valueOf(currentTheme.accentText)
            binding.btnScreenOffAudio.text = "Turn off background play"
        } else {
            binding.btnScreenOffAudio.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            binding.btnScreenOffAudio.setTextColor(Color.WHITE)
            binding.btnScreenOffAudio.iconTint = ColorStateList.valueOf(Color.WHITE)
            binding.btnScreenOffAudio.text = "Turn on background play"
        }
    }

    private fun updatePlayPauseIcon() {
        val playing = isCurrentlyPlaying()
        val res = if (playing) R.drawable.ic_pause else R.drawable.ic_play
        binding.btnPlayPause.setImageResource(res)
        binding.btnMiniPlayPause.setImageResource(res)
    }

    private fun updateSeekProgress() {
        if (isSeeking) return
        if (screenOffModeEnabled) {
            updatePlayPauseIcon()
            val pair = MediaPlaybackService.positionProvider?.invoke()
            if (pair != null && pair.second > 0) {
                binding.seekBarProgress.max = pair.second
                binding.seekBarProgress.progress = pair.first.coerceIn(0, pair.second)
                binding.tvCurrentTime.text = formatDuration(pair.first.toLong())
                binding.tvTotalTime.text = formatDuration(pair.second.toLong())
            }
            return
        }
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        try {
            val pos = mp.currentPosition
            val dur = mp.duration
            if (dur > 0) {
                binding.seekBarProgress.max = dur
                binding.seekBarProgress.progress = pos
                binding.tvCurrentTime.text = formatDuration(pos.toLong())
                binding.tvTotalTime.text = formatDuration(dur.toLong())
                if (pos > 5000 && binding.layoutResumeBanner.visibility == View.VISIBLE) {
                    binding.layoutResumeBanner.visibility = View.GONE
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseMediaPlayer() {
        currentMedia?.let { cur ->
            if (isPrepared && !cur.isAudio) {
                try {
                    val curPos = mediaPlayer?.currentPosition ?: 0
                    val dur = mediaPlayer?.duration ?: 0
                    saveResumePosition(cur.uri, curPos, dur)
                } catch (_: Exception) {}
            }
        }
        isPrepared = false
        pendingVideoPrepare = false
        try {
            mediaPlayer?.setSurface(null)
            mediaPlayer?.reset()
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        playerSurface?.release()
        val s = Surface(surface)
        playerSurface = s
        val mp = mediaPlayer
        if (mp != null) {
            try {
                if (currentMedia?.isAudio != true) {
                    mp.setSurface(s)
                }
                if (pendingVideoPrepare) {
                    pendingVideoPrepare = false
                    mp.prepareAsync()
                }
            } catch (_: Exception) {
            }
        }
        binding.layoutVideoViewport.post { updateVideoSurfaceLayout() }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        updateVideoSurfaceLayout()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        try {
            mediaPlayer?.setSurface(null)
        } catch (_: Exception) {
        }
        playerSurface?.release()
        playerSurface = null
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        // Frame rendered cleanly
    }

    // ==================== UPDATES & DOWNLOADS ====================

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
        val readyFile = AppUpdateManager.getReadyApkFile(this, info.versionCode)
        val initialState = when {
            readyFile != null -> "ready"
            AppUpdateManager.isDownloadInProgress(this) -> "downloading"
            else -> "available"
        }
        refreshUpdateBannerUi(initialState, 0, info.versionLabel)

        if (shownUpdateDialogVersion != info.versionCode &&
            !AppUpdateManager.isDownloadInProgress(this) &&
            pendingInstallApkFile == null &&
            activeUpdateAlertDialog?.isShowing != true
        ) {
            shownUpdateDialogVersion = info.versionCode
            activeUpdateAlertDialog?.dismiss()
            val title = if (readyFile != null) {
                "Update ready (${info.versionLabel})"
            } else {
                "Update available (${info.versionLabel})"
            }
            val msg = if (readyFile != null) {
                "The new version is downloaded and ready to install."
            } else {
                "A new version of local downloader is ready. Download and install it now?"
            }
            val positiveLabel = if (readyFile != null) "Install Now" else "Update Now"
            activeUpdateAlertDialog = AlertDialog.Builder(this@MainActivity)
                .setTitle(title)
                .setMessage(msg)
                .setPositiveButton(positiveLabel) { d, _ ->
                    d.dismiss()
                    startOrInstallPendingUpdate()
                }
                .setNegativeButton("Later") { d, _ -> d.dismiss() }
                .show()
        }
    }

    private fun refreshUpdateBannerFromCache() {
        val readyFile = AppUpdateManager.getReadyApkFile(this)
        if (readyFile != null) {
            val label = AppUpdateManager.getReadyApkLabel(this).ifBlank { "New build" }
            val verCode = AppUpdateManager.getReadyApkVersionCode(this)
            if (pendingUpdateInfo == null && verCode > 0L) {
                pendingUpdateInfo = UpdateInfo(verCode, label, "")
            }
            refreshUpdateBannerUi("ready", 100, label)
        } else if (AppUpdateManager.isDownloadInProgress(this)) {
            refreshUpdateBannerUi("downloading", 0, pendingUpdateInfo?.versionLabel ?: "latest")
        }
    }

    private fun refreshUpdateBannerUi(state: String, progress: Int, label: String) {
        val verText = if (label.isNotBlank()) " ($label)" else ""
        when (state) {
            "downloading" -> {
                binding.tvUpdateBannerTitle.text = if (progress > 0) {
                    "Downloading update$verText · $progress%"
                } else {
                    "Downloading update$verText..."
                }
                binding.btnBannerUpdate.text = "Wait..."
                binding.btnBannerUpdate.isEnabled = false
                binding.btnBannerUpdate.setOnClickListener {}
            }
            "ready" -> {
                binding.tvUpdateBannerTitle.text = "Update ready$verText"
                binding.btnBannerUpdate.text = "Install Now"
                binding.btnBannerUpdate.isEnabled = true
                binding.btnBannerUpdate.setOnClickListener { startOrInstallPendingUpdate() }
            }
            "error" -> {
                binding.tvUpdateBannerTitle.text = "Update download failed"
                binding.btnBannerUpdate.text = "Retry"
                binding.btnBannerUpdate.isEnabled = true
                binding.btnBannerUpdate.setOnClickListener { startOrInstallPendingUpdate() }
            }
            else -> {
                binding.tvUpdateBannerTitle.text = "New version$verText"
                binding.btnBannerUpdate.text = "Update"
                binding.btnBannerUpdate.isEnabled = true
                binding.btnBannerUpdate.setOnClickListener { startOrInstallPendingUpdate() }
            }
        }
        if (!isFullscreen && !isInPip) {
            binding.cardUpdateBanner.visibility = View.VISIBLE
        }
    }

    private fun startOrInstallPendingUpdate() {
        val target = pendingUpdateInfo
        if (target != null && target.versionCode > 0L) {
            shownUpdateDialogVersion = target.versionCode
        }
        val ready = AppUpdateManager.getReadyApkFile(this, target?.versionCode)
        if (ready != null) {
            val label = target?.versionLabel ?: AppUpdateManager.getReadyApkLabel(this)
            launchApkInstallFlow(ready, label)
            return
        }
        if (target == null || target.apkUrl.isBlank()) {
            Toast.makeText(this, "Checking for latest update...", Toast.LENGTH_SHORT).show()
            checkAppUpdates(throttled = false)
            return
        }
        if (AppUpdateManager.isDownloadInProgress(this)) {
            Toast.makeText(this, "Update is already downloading...", Toast.LENGTH_SHORT).show()
            return
        }
        refreshUpdateBannerUi("downloading", 0, target.versionLabel)
        AppUpdateManager.startUpdateDownload(applicationContext, target)
        Toast.makeText(this, "Downloading update...", Toast.LENGTH_SHORT).show()
    }

    private fun canInstallPackagesCompat(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    private fun launchApkInstallFlow(apkFile: File, versionLabel: String) {
        if (isFinishing || isDestroyed) return
        val archiveInfo = AppUpdateManager.validateUpdateApk(this, apkFile)
        if (archiveInfo == null) {
            try { apkFile.delete() } catch (_: Exception) {}
            AppUpdateManager.clearReadyApk(this)
            refreshUpdateBannerUi("available", 0, versionLabel)
            Toast.makeText(this, "Update file is incomplete. Tap Update to download again.", Toast.LENGTH_LONG).show()
            return
        }

        val installedVer = AppUpdateManager.getInstalledVersionCode(this)
        val archiveVer = AppUpdateManager.getArchiveVersionCode(archiveInfo)
        if (archiveVer > 0L) {
            shownUpdateDialogVersion = maxOf(shownUpdateDialogVersion, archiveVer)
        }
        if (archiveVer in 1L..installedVer) {
            AppUpdateManager.clearReadyApk(this)
            AppUpdateManager.dismissUpdateNotifications(this)
            binding.cardUpdateBanner.visibility = View.GONE
            Toast.makeText(this, "Latest version is already installed.", Toast.LENGTH_SHORT).show()
            return
        }

        if (!AppUpdateManager.doSigningCertificatesMatch(this, apkFile)) {
            val exportedUri = AppUpdateManager.exportApkToDownloads(
                this,
                apkFile,
                versionLabel.ifBlank { "latest" }
            )
            activeUpdateAlertDialog?.dismiss()
            activeUpdateAlertDialog = AlertDialog.Builder(this)
                .setTitle("One-Time Clean Install Needed")
                .setMessage(
                    if (exportedUri != null) {
                        "Your current build uses an older temporary signature, so Android cannot overwrite it directly.\n\nWe saved the new installer to your Downloads folder. Tap 'Uninstall Old App' once, then open the saved APK from Downloads (future updates will install automatically)."
                    } else {
                        "Your current build uses an older temporary signature. Please uninstall the old app once before installing the new APK so future updates install automatically."
                    }
                )
                .setPositiveButton("Uninstall Old App") { _, _ ->
                    try {
                        startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")))
                    } catch (_: Exception) {
                        Toast.makeText(this, "Please uninstall the old app from phone settings.", Toast.LENGTH_LONG).show()
                    }
                }
                .setNeutralButton("Try Install Anyway") { _, _ ->
                    proceedWithSystemPackageInstaller(apkFile, versionLabel)
                }
                .setNegativeButton("Later", null)
                .show()
            return
        }

        proceedWithSystemPackageInstaller(apkFile, versionLabel)
    }

    private fun proceedWithSystemPackageInstaller(apkFile: File, versionLabel: String) {
        if (!canInstallPackagesCompat()) {
            pendingInstallApkFile = apkFile
            pendingInstallVersionLabel = versionLabel
            activeUpdateAlertDialog?.dismiss()
            activeUpdateAlertDialog = AlertDialog.Builder(this)
                .setTitle("Allow App Installs")
                .setMessage("To install the update, turn on 'Allow from this source' on the next screen, then press Back.")
                .setPositiveButton("Open Settings") { _, _ ->
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            installUnknownAppsLauncher.launch(
                                Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:$packageName")
                                )
                            )
                        }
                    } catch (_: Exception) {
                        Toast.makeText(this, "Enable Install unknown apps in Settings.", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        try {
            val apkUri = FileProvider.getUriForFile(
                this,
                "$packageName.fileprovider",
                apkFile
            )
            val viewInstallIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                clipData = ClipData.newRawUri("APK", apkUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            AppUpdateManager.dismissUpdateNotifications(this)
            try {
                startActivity(viewInstallIntent)
            } catch (_: Exception) {
                @Suppress("DEPRECATION")
                val fallbackInstallIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                    data = apkUri
                    clipData = ClipData.newRawUri("APK", apkUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                    putExtra(Intent.EXTRA_RETURN_RESULT, true)
                }
                startActivity(fallbackInstallIntent)
            }
        } catch (e: Exception) {
            AppUpdateManager.exportApkToDownloads(this, apkFile, versionLabel.ifBlank { "latest" })
            Toast.makeText(
                this,
                "Could not open installer directly (${e.localizedMessage ?: "blocked"}). Check Downloads folder.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onResume() {
        super.onResume()
        stopService(Intent(this, FloatingBubbleService::class.java))
        progressHandler.post(progressTicker)
        DownloadHistoryManager.setProgressListener {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    renderActiveDownloadsBanner()
                }
            }
        }
        DownloadService.resumeAllPendingIfOnline(applicationContext)
        renderActiveDownloadsBanner()
        refreshConnectedAppsPermissions?.invoke()
        refreshYouTubeAccountRow?.invoke()
        updatePermissionsGateStatusUi()

        if (PhoneSignupStore.getSignedUser(this) != null && isPermissionsOnboardingDone()) {
            updateStoragePermissionUi()
            if (hasVideoStoragePermission()) {
                loadDeviceVideos()
            }
            if (hasAudioStoragePermission()) {
                loadDeviceMusic()
            }
        }
        val notifNowGranted = AppUpdateManager.canPostNotifications(this)
        val notifJustEnabled = !lastNotifPermissionGranted && notifNowGranted
        lastNotifPermissionGranted = notifNowGranted
        if (notifJustEnabled) {
            checkAppUpdates(throttled = false)
        } else if (pendingUpdateInfo == null) {
            refreshUpdateBannerFromCache()
            checkAppUpdates(throttled = true)
        }
        val queuedFile = pendingInstallApkFile
        if (queuedFile != null && canInstallPackagesCompat()) {
            val queuedLabel = pendingInstallVersionLabel
            pendingInstallApkFile = null
            pendingInstallVersionLabel = ""
            proceedWithSystemPackageInstaller(queuedFile, queuedLabel)
        }
    }

    override fun onPause() {
        progressHandler.removeCallbacks(progressTicker)
        DownloadHistoryManager.setProgressListener(null)
        if (!isInPip && !screenOffModeEnabled && currentMedia?.isAudio != true && !vinylAudioStageOpen) {
            try {
                if (isPrepared && mediaPlayer?.isPlaying == true) {
                    mediaPlayer?.pause()
                    updatePlayPauseIcon()
                    updateMiniPlayerUi()
                }
            } catch (_: Exception) {
            }
        }
        super.onPause()
    }

    override fun onDestroy() {
        try { unregisterReceiver(updateStateReceiver) } catch (_: Exception) {}
        activeUpdateAlertDialog?.dismiss()
        activeUpdateAlertDialog = null
        progressHandler.removeCallbacks(progressTicker)
        stopVinylSpin()
        MediaPlaybackService.stateListener = null
        CloudPhotoBackupManager.stopAutoSyncObserver(this)
        UnityAdsManager.destroyBanner()
        releaseMediaPlayer()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun renderActiveDownloadsBanner() {
        val activeItems = DownloadHistoryManager.getActiveList()
        if (activeItems.size < lastKnownActiveDownloadCount && hasVideoStoragePermission()) {
            loadDeviceVideos()
        }
        lastKnownActiveDownloadCount = activeItems.size

        if (isFullscreen || isInPip) {
            binding.cardActiveDownloads.visibility = View.GONE
            return
        }

        if (activeItems.isNotEmpty()) {
            val first = activeItems.first()
            val pct = first.percent.coerceIn(0, 100)
            val extra = if (activeItems.size > 1) " (+${activeItems.size - 1} more)" else ""
            binding.cardActiveDownloads.visibility = View.VISIBLE
            binding.layoutPendingResumeActions.visibility = View.GONE
            binding.tvActiveDownloads.text = "${first.statusMessage.ifBlank { "Downloading" }} · ${first.title} ($pct%)$extra"
            binding.progressActiveDownload.isIndeterminate = pct == 0
            binding.progressActiveDownload.progress = pct
            return
        }

        val pendingItems = DownloadHistoryManager.getPendingResumes(this)
        if (pendingItems.isEmpty()) {
            binding.cardActiveDownloads.visibility = View.GONE
            return
        }

        val firstPending = pendingItems.first()
        val pct = firstPending.percent.coerceIn(0, 99)
        val extra = if (pendingItems.size > 1) " (+${pendingItems.size - 1} more)" else ""
        binding.cardActiveDownloads.visibility = View.VISIBLE
        binding.layoutPendingResumeActions.visibility = View.VISIBLE
        binding.tvActiveDownloads.text = "Paused at $pct% (Offline) · ${firstPending.title}$extra"
        binding.progressActiveDownload.isIndeterminate = false
        binding.progressActiveDownload.progress = pct

        binding.btnResumePendingDownload.setOnClickListener {
            if (!VideoDownloadEngine.isNetworkConnected(this)) {
                Toast.makeText(this, "Turn on mobile data or Wi-Fi to resume from $pct%.", Toast.LENGTH_SHORT).show()
            } else {
                DownloadService.resumePendingJob(applicationContext, firstPending)
                Toast.makeText(this, "Resuming from $pct%...", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnCancelPendingDownload.setOnClickListener {
            DownloadHistoryManager.removePendingResume(this, firstPending.jobKey)
            VideoDownloadEngine.deleteJobCache(this, firstPending.jobKey)
            renderActiveDownloadsBanner()
        }
    }

    private fun loadRemoteConfig() {
        RemoteConfigManager.fetchAndActivate(applicationContext) { settings ->
            remoteSettings = settings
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

    private fun showConnectedAppsSheet() {
        val dialog = BottomSheetDialog(this)
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val inkPrimary = currentTheme.text
        val inkSecondary = currentTheme.muted
        val dividerColor = currentTheme.border

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(currentTheme.surface)
            setPadding(pad, pad, pad, (24 * density).toInt())
        }

        val title = TextView(this).apply {
            text = "Download & App Settings"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(inkPrimary)
        }
        val subtitle = TextView(this).apply {
            text = "Floating download button for YouTube/Facebook, auto quality, and YouTube bot-check fix."
            textSize = 13f
            setTextColor(inkSecondary)
            setPadding(0, (4 * density).toInt(), 0, (14 * density).toInt())
        }
        root.addView(title)
        root.addView(subtitle)

        val ytHeader = TextView(this).apply {
            text = "YouTube Download Fix (Bot / IP Block)"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(inkPrimary)
            setPadding(0, 0, 0, (4 * density).toInt())
        }
        root.addView(ytHeader)

        val ytRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
            isClickable = true
            isFocusable = true
        }
        val ytLabel = TextView(this).apply {
            text = "YouTube Account"
            textSize = 14f
            setTextColor(inkPrimary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val ytStatus = TextView(this).apply {
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
        }
        ytRow.addView(ytLabel)
        ytRow.addView(ytStatus)

        val updateYtStatus = {
            val connected = YouTubeCookieStore.hasValidCookies(this)
            ytStatus.text = if (connected) "Connected ✓" else "Tap to Sign in"
            ytStatus.setTextColor(if (connected) currentTheme.accent else Color.parseColor("#F43F5E"))
        }
        updateYtStatus()
        refreshYouTubeAccountRow = updateYtStatus

        ytRow.setOnClickListener {
            if (YouTubeCookieStore.hasValidCookies(this)) {
                AlertDialog.Builder(this)
                    .setTitle("YouTube Account Connected")
                    .setMessage("Your YouTube cookies are saved so downloads bypass IP bot checks.")
                    .setPositiveButton("Sign in again") { _, _ ->
                        youtubeLoginLauncher.launch(Intent(this, YouTubeLoginActivity::class.java))
                    }
                    .setNegativeButton("Disconnect") { _, _ ->
                        YouTubeCookieStore.clear(this)
                        updateYtStatus()
                        Toast.makeText(this, "YouTube account disconnected.", Toast.LENGTH_SHORT).show()
                    }
                    .setNeutralButton("Close", null)
                    .show()
            } else {
                youtubeLoginLauncher.launch(Intent(this, YouTubeLoginActivity::class.java))
            }
        }
        root.addView(ytRow)

        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
                topMargin = (8 * density).toInt()
                bottomMargin = (10 * density).toInt()
            }
            setBackgroundColor(dividerColor)
        })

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
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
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
            gravity = Gravity.CENTER_VERTICAL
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
            setTextColor(currentTheme.accent)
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
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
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
                gravity = Gravity.CENTER_VERTICAL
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
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                    )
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
            val okColor = currentTheme.accent
            val offColor = Color.parseColor("#F43F5E")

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
            setTextColor(currentTheme.accentText)
            backgroundTintList = ColorStateList.valueOf(currentTheme.accent)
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
            refreshYouTubeAccountRow = null
        }
        dialog.setContentView(scroll)
        dialog.show()
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(this, "Could not open link.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return

        if (intent.getBooleanExtra(AppUpdateManager.EXTRA_OPEN_INSTALL_FROM_NOTIF, false)) {
            intent.removeExtra(AppUpdateManager.EXTRA_OPEN_INSTALL_FROM_NOTIF)
            val apkPath = intent.getStringExtra(AppUpdateManager.EXTRA_APK_PATH).orEmpty()
            val label = intent.getStringExtra(AppUpdateManager.EXTRA_VERSION_LABEL).orEmpty()
            val file = if (apkPath.isNotBlank()) File(apkPath) else AppUpdateManager.getReadyApkFile(this)
            if (file != null && file.exists()) {
                launchApkInstallFlow(file, label)
            } else {
                Toast.makeText(this, "Update file expired. Downloading again...", Toast.LENGTH_SHORT).show()
                checkAppUpdates(throttled = false)
            }
            return
        }

        if (intent.getBooleanExtra(AppUpdateManager.EXTRA_START_UPDATE_FROM_NOTIF, false)) {
            intent.removeExtra(AppUpdateManager.EXTRA_START_UPDATE_FROM_NOTIF)
            val url = intent.getStringExtra(AppUpdateManager.EXTRA_START_UPDATE_URL).orEmpty()
            val verCode = intent.getLongExtra(AppUpdateManager.EXTRA_VERSION_CODE, 0L)
            val label = intent.getStringExtra(AppUpdateManager.EXTRA_VERSION_LABEL).orEmpty()
            if (url.startsWith("https://")) {
                pendingUpdateInfo = UpdateInfo(verCode, label.ifBlank { "latest" }, url)
                startOrInstallPendingUpdate()
            } else {
                checkAppUpdates(throttled = false)
            }
            return
        }

        if (intent.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val cleaned = VideoFormatFetcher.extractFirstUrl(sharedText)
            if (VideoFormatFetcher.isValidWebUrl(cleaned)) {
                DownloadService.showQuickDownloadNotification(this, cleaned)
                openQuickSheetAndFetch(cleaned, openedFromShare = true)
            }
            return
        }

        if (intent.action == Intent.ACTION_VIEW && intent.data != null) {
            addAndPlayPickedVideo(intent.data!!)
        }
    }

    private fun openQuickSheetAndFetch(url: String, openedFromShare: Boolean) {
        if (isFetching) return
        isFetching = true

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
                Toast.makeText(
                    this@MainActivity,
                    e.localizedMessage ?: "Could not fetch video formats.",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                isFetching = false
            }
        }
    }

    private fun startBackgroundDownload(
        url: String,
        option: FormatOption,
        openedFromShare: Boolean
    ) {
        UnityAdsManager.runDownloadWithAdGate(
            activity = this,
            onProceedDownload = {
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
                Toast.makeText(this, "Download started in background.", Toast.LENGTH_SHORT).show()

                if (openedFromShare) {
                    moveTaskToBack(true)
                }
            }
        )
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.1f GB", mb / 1024.0)
        } else if (mb >= 1.0) {
            String.format(Locale.US, "%.0f MB", mb)
        } else {
            String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        }
    }

    // ==================== ADAPTERS ====================

    private inner class VideoListAdapter : BaseAdapter() {
        override fun getCount(): Int = displayedVideos.size
        override fun getItem(position: Int): DeviceMediaItem = displayedVideos[position]
        override fun getItemId(position: Int): Long = displayedVideos[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(parent.context)
                .inflate(R.layout.item_device_video, parent, false)
            val item = getItem(position)

            val cardRow = view.findViewById<MaterialCardView>(R.id.cardVideoRow)
            val ivThumb = view.findViewById<ImageView>(R.id.ivThumb)
            val tvDur = view.findViewById<TextView>(R.id.tvDurationBadge)
            val tvTitle = view.findViewById<TextView>(R.id.tvVideoItemTitle)
            val tvMeta = view.findViewById<TextView>(R.id.tvVideoItemMeta)
            val tvFolderBadge = view.findViewById<TextView>(R.id.tvVideoFolderBadge)
            val btnMore = view.findViewById<ImageButton>(R.id.btnItemMore)

            tvTitle.text = item.title
            tvDur.text = "▶ ${formatDuration(item.durationMs)}"
            val resPart = if (item.width > 0 && item.height > 0) "${item.height}p" else null
            val sizePart = formatFileSize(item.sizeBytes).takeIf { it.isNotBlank() }
            tvMeta.text = listOfNotNull(resPart, sizePart).joinToString(" | ").ifBlank { "HD Video" }
            tvFolderBadge.text = item.folderName

            val isCurrent = currentMedia?.uri == item.uri
            tvTitle.setTextColor(if (isCurrent) currentTheme.accent else currentTheme.text)
            tvMeta.setTextColor(currentTheme.muted)
            tvFolderBadge.setTextColor(currentTheme.muted)
            val hasPhotoBg = getActiveCustomThemeBitmap() != null
            val baseRowColor = if (isCurrent) currentTheme.surfaceAlt else currentTheme.surface
            cardRow.setCardBackgroundColor(if (hasPhotoBg) ColorUtils.setAlphaComponent(baseRowColor, 224) else baseRowColor)
            cardRow.strokeColor = if (isCurrent) currentTheme.accent else currentTheme.border

            view.setOnClickListener {
                playFromPlaylist(displayedVideos, position, openOverlay = true, autoPlay = true)
            }

            btnMore.setOnClickListener { anchor ->
                val menu = PopupMenu(this@MainActivity, anchor)
                menu.menu.add(0, 1, 0, "Play Video")
                menu.menu.add(0, 2, 1, "Background Play")
                menu.menu.add(0, 3, 2, "Convert to MP3 Audio")
                menu.menu.add(0, 4, 3, "Hide in Privacy Vault")
                menu.menu.add(0, 5, 4, "File Info")
                menu.menu.add(0, 6, 5, "Move to Recycle Bin")
                menu.setOnMenuItemClickListener { mItem ->
                    when (mItem.itemId) {
                        1 -> playFromPlaylist(displayedVideos, position, openOverlay = true, autoPlay = true)
                        2 -> {
                            currentPlaylist = displayedVideos.toMutableList()
                            screenOffModeEnabled = true
                            playMediaItem(position, openOverlay = false, autoPlay = true)
                            updateScreenOffButtonStyle()
                        }
                        3 -> extractItemToAudio(item)
                        4 -> hideUriInSecretVault(item.uri, deleteSourceAfter = true, fallbackName = item.title)
                        5 -> showFileInfoDialog(item)
                        6 -> {
                            recycleBinUris.add(item.uri.toString())
                            applyFiltersAndRender()
                            Toast.makeText(this@MainActivity, "Moved to Recycle Bin", Toast.LENGTH_SHORT).show()
                        }
                    }
                    true
                }
                menu.show()
            }

            ivThumb.tag = item.id
            val cached = thumbCache.get(item.id)
            if (cached != null) {
                ivThumb.setImageBitmap(cached)
            } else {
                ivThumb.setImageBitmap(null)
                lifecycleScope.launch {
                    val bmp = withContext(Dispatchers.IO) { loadVideoThumbnail(item) }
                    if (bmp != null) {
                        thumbCache.put(item.id, bmp)
                        if (ivThumb.tag == item.id && !isFinishing && !isDestroyed) {
                            ivThumb.setImageBitmap(bmp)
                        }
                    }
                }
            }

            return view
        }
    }

    private inner class FolderListAdapter : BaseAdapter() {
        override fun getCount(): Int = folderSummaries.size
        override fun getItem(position: Int): FolderSummary = folderSummaries[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(parent.context)
                .inflate(R.layout.item_music_track, parent, false)
            val folder = getItem(position)

            val tvNum = view.findViewById<TextView>(R.id.tvTrackNumber)
            val tvTitle = view.findViewById<TextView>(R.id.tvMusicTitle)
            val tvSub = view.findViewById<TextView>(R.id.tvMusicSubtitle)
            val btnMore = view.findViewById<ImageButton>(R.id.btnMusicMore)

            tvNum.text = "📁"
            tvTitle.text = folder.folderName
            tvTitle.setTextColor(currentTheme.text)
            tvSub.text = "${folder.videoCount} videos"
            tvSub.setTextColor(currentTheme.muted)
            btnMore.visibility = View.GONE
            return view
        }
    }

    private inner class MusicListAdapter : BaseAdapter() {
        override fun getCount(): Int = displayedMusic.size
        override fun getItem(position: Int): DeviceMediaItem = displayedMusic[position]
        override fun getItemId(position: Int): Long = displayedMusic[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(parent.context)
                .inflate(R.layout.item_music_track, parent, false)
            val item = getItem(position)

            val rowRoot = view.findViewById<LinearLayout>(R.id.rowMusicRoot)
            val tvNum = view.findViewById<TextView>(R.id.tvTrackNumber)
            val tvTitle = view.findViewById<TextView>(R.id.tvMusicTitle)
            val tvSub = view.findViewById<TextView>(R.id.tvMusicSubtitle)
            val btnMore = view.findViewById<ImageButton>(R.id.btnMusicMore)

            val isCurrent = currentMedia?.uri == item.uri
            tvNum.text = if (isCurrent) "ılı" else "${position + 1}"
            tvNum.setTextColor(if (isCurrent) currentTheme.accent else currentTheme.muted)

            tvTitle.text = item.title
            tvTitle.setTextColor(if (isCurrent) currentTheme.accent else currentTheme.text)

            val artistPart = item.artist.ifBlank { item.folderName }
            tvSub.text = "$artistPart · ${formatDuration(item.durationMs)}"
            tvSub.setTextColor(currentTheme.muted)

            rowRoot.setBackgroundColor(if (isCurrent) currentTheme.surfaceAlt else Color.TRANSPARENT)

            view.setOnClickListener {
                playFromPlaylist(displayedMusic, position, openOverlay = true, autoPlay = true)
            }

            btnMore.visibility = View.VISIBLE
            btnMore.setOnClickListener { anchor ->
                val menu = PopupMenu(this@MainActivity, anchor)
                menu.menu.add(0, 1, 0, "Play Track")
                menu.menu.add(0, 2, 1, "Background Play")
                menu.menu.add(0, 3, 2, "File Info")
                menu.setOnMenuItemClickListener { mItem ->
                    when (mItem.itemId) {
                        1 -> playFromPlaylist(displayedMusic, position, openOverlay = true, autoPlay = true)
                        2 -> {
                            currentPlaylist = displayedMusic.toMutableList()
                            screenOffModeEnabled = true
                            playMediaItem(position, openOverlay = false, autoPlay = true)
                            updateScreenOffButtonStyle()
                        }
                        3 -> showFileInfoDialog(item)
                    }
                    true
                }
                menu.show()
            }

            return view
        }
    }

    private inner class VaultListAdapter : BaseAdapter() {
        override fun getCount(): Int = vaultItems.size
        override fun getItem(position: Int): VaultMediaItem = vaultItems[position]
        override fun getItemId(position: Int): Long = vaultItems[position].addedAtMs

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(parent.context)
                .inflate(R.layout.item_music_track, parent, false)
            val item = getItem(position)

            val tvNum = view.findViewById<TextView>(R.id.tvTrackNumber)
            val tvTitle = view.findViewById<TextView>(R.id.tvMusicTitle)
            val tvSub = view.findViewById<TextView>(R.id.tvMusicSubtitle)
            val btnMore = view.findViewById<ImageButton>(R.id.btnMusicMore)

            tvNum.text = if (item.isVideo) "▶" else "🖼"
            tvNum.setTextColor(currentTheme.accent)
            tvTitle.text = item.fileName
            tvTitle.setTextColor(currentTheme.text)
            val typeTag = if (item.isVideo) "Hidden Video" else "Hidden Photo"
            val sz = formatFileSize(item.sizeBytes).ifBlank { "Private" }
            tvSub.text = "$typeTag · $sz"
            tvSub.setTextColor(currentTheme.muted)

            btnMore.visibility = View.VISIBLE
            btnMore.setOnClickListener { anchor ->
                val menu = PopupMenu(this@MainActivity, anchor)
                menu.menu.add(0, 1, 0, "Open / View")
                menu.menu.add(0, 2, 1, "Unhide to Gallery")
                menu.menu.add(0, 3, 2, "Delete Permanently")
                menu.setOnMenuItemClickListener { mItem ->
                    when (mItem.itemId) {
                        1 -> openVaultItem(item)
                        2 -> unhideVaultItem(item)
                        3 -> {
                            SecretVaultManager.deleteItem(this@MainActivity, item.id)
                            refreshVaultList()
                        }
                    }
                    true
                }
                menu.show()
            }

            return view
        }
    }

    @Suppress("DEPRECATION")
    private fun loadVideoThumbnail(item: DeviceMediaItem): Bitmap? {
        return try {
            if (item.id > 0L && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                contentResolver.loadThumbnail(item.uri, Size(220, 136), null)
            } else if (item.id > 0L) {
                MediaStore.Video.Thumbnails.getThumbnail(
                    contentResolver,
                    item.id,
                    MediaStore.Video.Thumbnails.MINI_KIND,
                    null
                )
            } else {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(this, item.uri)
                    mmr.frameAtTime
                } finally {
                    try { mmr.release() } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
