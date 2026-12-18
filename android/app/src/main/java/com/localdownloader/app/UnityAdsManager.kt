package com.localdownloader.app

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.unity3d.ads.IUnityAdsInitializationListener
import com.unity3d.ads.IUnityAdsLoadListener
import com.unity3d.ads.IUnityAdsShowListener
import com.unity3d.ads.UnityAds
import com.unity3d.ads.UnityAdsLoadOptions
import com.unity3d.ads.UnityAdsShowOptions
import com.unity3d.services.banners.BannerErrorInfo
import com.unity3d.services.banners.BannerView
import com.unity3d.services.banners.UnityBannerSize
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Policy-safe Unity Ads helper for local downloader:
 * - Game ID: 800541854
 * - Placements: BP_Interstitial_Android, BP_Banner_Android, BP_Rewarded_Android
 * - Counter rule: 1st download has no ad; from 2nd download onward, every 2nd download (count % 2 == 0) triggers ad flow.
 * - Double-click guard prevents rapid clicks from skipping or duplicating ad gates.
 * - Waits up to 5s (3s base countdown + up to 2s load grace if ad is mid-fetch) with active ✕ close button,
 *   then shows BP_Interstitial_Android; always falls back to starting the download if ad fails or times out.
 */
object UnityAdsManager {

    private const val TAG = "UnityAdsManager"

    const val GAME_ID = "800541854"
    const val INTERSTITIAL_PLACEMENT_ID = "BP_Interstitial_Android"
    const val BANNER_PLACEMENT_ID = "BP_Banner_Android"
    const val REWARDED_PLACEMENT_ID = "BP_Rewarded_Android"

    /**
     * Switch to `false` when publishing your live production build.
     */
    const val TEST_MODE = false

    /**
     * Base pre-ad countdown (3s) and max wait (5s) matching the 1-5s UX policy.
     */
    private const val PRE_AD_COUNTDOWN_SECONDS = 3
    private const val MAX_WAIT_FOR_AD_MS = 5000L

    private const val PREF_UNITY_ADS = "unity_ads_download_prefs"
    private const val KEY_DOWNLOAD_COUNT = "download_trigger_count"

    @Volatile
    private var isInitializing = false

    @Volatile
    private var interstitialLoaded = false

    @Volatile
    private var interstitialLoading = false

    @Volatile
    private var rewardedLoaded = false

    @Volatile
    private var rewardedLoading = false

    @Volatile
    private var bannerLoaded = false

    private val isGateActive = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bannerView: BannerView? = null
    private var pendingBannerContainer: WeakReference<ViewGroup>? = null

    @Volatile
    private var pendingInterstitialReadyAction: (() -> Unit)? = null

    @Volatile
    private var lastLoadError: String = ""

    @Volatile
    private var interstitialRetryCount = 0

    private val retryRunnable = Runnable {
        if (!interstitialLoaded && !interstitialLoading) {
            preloadInterstitial()
        }
    }

    private fun scheduleInterstitialRetry() {
        if (interstitialRetryCount >= 3) return
        interstitialRetryCount += 1
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.postDelayed(retryRunnable, interstitialRetryCount * 5000L)
    }

    fun init(context: Context) {
        val appCtx = context.applicationContext
        if (UnityAds.isInitialized) {
            isInitializing = false
            preloadInterstitial()
            preloadRewarded()
            return
        }
        if (isInitializing) return
        isInitializing = true

        try {
            UnityAds.initialize(
                appCtx,
                GAME_ID,
                TEST_MODE,
                object : IUnityAdsInitializationListener {
                    override fun onInitializationComplete() {
                        isInitializing = false
                        Log.d(TAG, "Unity Ads initialized (testMode=$TEST_MODE)")
                        preloadInterstitial()
                        preloadRewarded()
                        val container = pendingBannerContainer?.get()
                        val act = container?.context as? Activity
                        if (container != null && act != null && !act.isFinishing && !act.isDestroyed) {
                            act.runOnUiThread { loadBannerInternal(act, container) }
                        }
                    }

                    override fun onInitializationFailed(
                        error: UnityAds.UnityAdsInitializationError,
                        message: String
                    ) {
                        isInitializing = false
                        lastLoadError = "$error"
                        Log.w(TAG, "Unity Ads init failed ($error): $message")
                    }
                }
            )
        } catch (e: Exception) {
            isInitializing = false
            Log.w(TAG, "Unity Ads init exception: ${e.message}")
        }
    }

    fun preloadInterstitial() {
        if (!UnityAds.isInitialized) return
        if (interstitialLoaded) {
            val cb = pendingInterstitialReadyAction
            if (cb != null) {
                pendingInterstitialReadyAction = null
                mainHandler.post(cb)
            }
            return
        }
        if (interstitialLoading) return
        interstitialLoading = true

        try {
            UnityAds.load(
                INTERSTITIAL_PLACEMENT_ID,
                UnityAdsLoadOptions(),
                object : IUnityAdsLoadListener {
                    override fun onUnityAdsAdLoaded(placementId: String) {
                        if (placementId == INTERSTITIAL_PLACEMENT_ID) {
                            interstitialLoading = false
                            interstitialLoaded = true
                            interstitialRetryCount = 0
                            lastLoadError = ""
                            mainHandler.removeCallbacks(retryRunnable)
                            val cb = pendingInterstitialReadyAction
                            if (cb != null) {
                                pendingInterstitialReadyAction = null
                                mainHandler.post(cb)
                            }
                        }
                    }

                    override fun onUnityAdsFailedToLoad(
                        placementId: String,
                        error: UnityAds.UnityAdsLoadError,
                        message: String
                    ) {
                        if (placementId == INTERSTITIAL_PLACEMENT_ID) {
                            interstitialLoading = false
                            interstitialLoaded = false
                            lastLoadError = "$error"
                            Log.w(TAG, "Interstitial failed to load ($error): $message")
                            scheduleInterstitialRetry()
                        }
                    }
                }
            )
        } catch (e: Exception) {
            interstitialLoading = false
            interstitialLoaded = false
            Log.w(TAG, "Interstitial load exception: ${e.message}")
        }
    }

    fun preloadRewarded() {
        if (!UnityAds.isInitialized || rewardedLoaded || rewardedLoading) return
        rewardedLoading = true
        try {
            UnityAds.load(
                REWARDED_PLACEMENT_ID,
                UnityAdsLoadOptions(),
                object : IUnityAdsLoadListener {
                    override fun onUnityAdsAdLoaded(placementId: String) {
                        if (placementId == REWARDED_PLACEMENT_ID) {
                            rewardedLoading = false
                            rewardedLoaded = true
                        }
                    }

                    override fun onUnityAdsFailedToLoad(
                        placementId: String,
                        error: UnityAds.UnityAdsLoadError,
                        message: String
                    ) {
                        if (placementId == REWARDED_PLACEMENT_ID) {
                            rewardedLoading = false
                            rewardedLoaded = false
                        }
                    }
                }
            )
        } catch (_: Exception) {
            rewardedLoading = false
            rewardedLoaded = false
        }
    }

    /**
     * Increments persisted download count and returns true when an ad should run:
     * - 1st download (count == 1): false (no ad)
     * - 2nd, 4th, 6th... (count >= 2 && count % 2 == 0): true
     */
    fun incrementAndShouldShowAd(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREF_UNITY_ADS, Context.MODE_PRIVATE)
        val nextCount = prefs.getInt(KEY_DOWNLOAD_COUNT, 0) + 1
        prefs.edit().putInt(KEY_DOWNLOAD_COUNT, nextCount).commit()
        return nextCount >= 2 && nextCount % 2 == 0
    }

    fun getDownloadCount(context: Context): Int {
        return context.getSharedPreferences(PREF_UNITY_ADS, Context.MODE_PRIVATE)
            .getInt(KEY_DOWNLOAD_COUNT, 0)
    }

    /**
     * Policy-safe download gate:
     * 1. Guards against accidental rapid double-taps stacking dialogs or skipping counts.
     * 2. On odd downloads (1st, 3rd, ...), starts [onProceedDownload] immediately while preloading ads for next time.
     * 3. On even downloads (2nd, 4th, ...), shows the 3s countdown dialog with ✕ cancel button, waits briefly up to 5s total
     *    if interstitial is still finishing loading, shows BP_Interstitial_Android, and always falls back cleanly to
     *    [onProceedDownload] if network is unavailable or load fails.
     */
    fun runDownloadWithAdGate(
        activity: Activity,
        onProceedDownload: () -> Unit,
        onCancelled: (() -> Unit)? = null
    ) {
        init(activity)

        if (!isGateActive.compareAndSet(false, true)) {
            return
        }

        if (!incrementAndShouldShowAd(activity)) {
            isGateActive.set(false)
            onProceedDownload()
            return
        }

        if (activity.isFinishing || activity.isDestroyed) {
            isGateActive.set(false)
            onProceedDownload()
            return
        }

        if (!interstitialLoaded) {
            preloadInterstitial()
        }

        val dialogView = LayoutInflater.from(activity).inflate(R.layout.dialog_ad_countdown, null)
        val btnClose = dialogView.findViewById<TextView>(R.id.btnAdDialogClose)
        val tvNumber = dialogView.findViewById<TextView>(R.id.tvAdCountdownNumber)
        val tvSub = dialogView.findViewById<TextView>(R.id.tvAdCountdownSub)

        val dialog = AlertDialog.Builder(activity)
            .setView(dialogView)
            .setCancelable(false)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val finished = AtomicBoolean(false)
        var countdownTimer: CountDownTimer? = null
        var maxTimeoutRunnable: Runnable? = null

        fun cleanupHandlers() {
            countdownTimer?.cancel()
            maxTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingInterstitialReadyAction = null
        }

        fun completeDownloadOnce() {
            if (finished.compareAndSet(false, true)) {
                cleanupHandlers()
                isGateActive.set(false)
                activity.runOnUiThread {
                    if (dialog.isShowing) {
                        try { dialog.dismiss() } catch (_: Exception) {}
                    }
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        onProceedDownload()
                    }
                }
            }
        }

        fun showInterstitialOrFallback() {
            if (finished.get()) return
            if (activity.isFinishing || activity.isDestroyed) {
                completeDownloadOnce()
                return
            }
            if (UnityAds.isInitialized && interstitialLoaded) {
                cleanupHandlers()
                interstitialLoaded = false
                if (dialog.isShowing) {
                    try { dialog.dismiss() } catch (_: Exception) {}
                }
                val showStartWatchdog = Runnable {
                    if (!finished.get()) {
                        Log.w(TAG, "Interstitial show timed out before starting; falling back to download")
                        preloadInterstitial()
                        completeDownloadOnce()
                    }
                }
                mainHandler.postDelayed(showStartWatchdog, 6000L)

                mainHandler.postDelayed({
                    if (finished.get() || activity.isFinishing || activity.isDestroyed) {
                        mainHandler.removeCallbacks(showStartWatchdog)
                        completeDownloadOnce()
                        return@postDelayed
                    }
                    try {
                        UnityAds.show(
                            activity,
                            INTERSTITIAL_PLACEMENT_ID,
                            UnityAdsShowOptions(),
                            object : IUnityAdsShowListener {
                                override fun onUnityAdsShowFailure(
                                    placementId: String,
                                    error: UnityAds.UnityAdsShowError,
                                    message: String
                                ) {
                                    mainHandler.removeCallbacks(showStartWatchdog)
                                    Log.w(TAG, "Interstitial show failed ($error): $message")
                                    preloadInterstitial()
                                    completeDownloadOnce()
                                }

                                override fun onUnityAdsShowStart(placementId: String) {
                                    mainHandler.removeCallbacks(showStartWatchdog)
                                }

                                override fun onUnityAdsShowClick(placementId: String) {}

                                override fun onUnityAdsShowComplete(
                                    placementId: String,
                                    state: UnityAds.UnityAdsShowCompletionState
                                ) {
                                    mainHandler.removeCallbacks(showStartWatchdog)
                                    preloadInterstitial()
                                    completeDownloadOnce()
                                }
                            }
                        )
                    } catch (_: Exception) {
                        mainHandler.removeCallbacks(showStartWatchdog)
                        preloadInterstitial()
                        completeDownloadOnce()
                    }
                }, 60L)
            } else {
                val reason = if (lastLoadError.isNotBlank()) " ($lastLoadError)" else ""
                activity.runOnUiThread {
                    Toast.makeText(
                        activity,
                        "Unity ad not ready$reason — starting download.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                preloadInterstitial()
                completeDownloadOnce()
            }
        }

        val countdownSec = PRE_AD_COUNTDOWN_SECONDS.coerceIn(1, 5)
        tvNumber.text = countdownSec.toString()
        tvSub.text = "Starting in ${countdownSec}s… Tap ✕ to go back"

        btnClose.setOnClickListener {
            if (finished.compareAndSet(false, true)) {
                cleanupHandlers()
                isGateActive.set(false)
                if (dialog.isShowing) {
                    try { dialog.dismiss() } catch (_: Exception) {}
                }
                onCancelled?.invoke()
            }
        }

        countdownTimer = object : CountDownTimer(countdownSec * 1000L, 250L) {
            override fun onTick(millisUntilFinished: Long) {
                val secLeft = ((millisUntilFinished + 999L) / 1000L).toInt().coerceIn(1, countdownSec)
                tvNumber.text = secLeft.toString()
                tvSub.text = "Starting in ${secLeft}s… Tap ✕ to go back"
            }

            override fun onFinish() {
                if (finished.get()) return
                if (UnityAds.isInitialized && interstitialLoaded) {
                    showInterstitialOrFallback()
                } else {
                    // Wait up to 2 extra seconds (total 5s cap) if ad is still warming up on mobile network
                    tvNumber.text = "…"
                    tvSub.text = "Loading sponsor ad… Tap ✕ to go back"
                    pendingInterstitialReadyAction = { showInterstitialOrFallback() }
                    preloadInterstitial()

                    val graceMs = (MAX_WAIT_FOR_AD_MS - countdownSec * 1000L).coerceAtLeast(1000L)
                    val fallbackTask = Runnable {
                        if (!finished.get()) {
                            showInterstitialOrFallback()
                        }
                    }
                    maxTimeoutRunnable = fallbackTask
                    mainHandler.postDelayed(fallbackTask, graceMs)
                }
            }
        }

        try {
            dialog.show()
            countdownTimer.start()
        } catch (_: Exception) {
            completeDownloadOnce()
        }
    }

    /**
     * Optional helper for Rewarded Ad placement (BP_Rewarded_Android).
     */
    fun showRewardedAd(
        activity: Activity,
        onRewardEarned: () -> Unit,
        onFallbackOrClosed: () -> Unit
    ) {
        init(activity)
        if (!UnityAds.isInitialized || !rewardedLoaded || activity.isFinishing || activity.isDestroyed) {
            preloadRewarded()
            onFallbackOrClosed()
            return
        }
        rewardedLoaded = false
        try {
            UnityAds.show(
                activity,
                REWARDED_PLACEMENT_ID,
                UnityAdsShowOptions(),
                object : IUnityAdsShowListener {
                    override fun onUnityAdsShowFailure(
                        placementId: String,
                        error: UnityAds.UnityAdsShowError,
                        message: String
                    ) {
                        preloadRewarded()
                        onFallbackOrClosed()
                    }

                    override fun onUnityAdsShowStart(placementId: String) {}

                    override fun onUnityAdsShowClick(placementId: String) {}

                    override fun onUnityAdsShowComplete(
                        placementId: String,
                        state: UnityAds.UnityAdsShowCompletionState
                    ) {
                        preloadRewarded()
                        if (state == UnityAds.UnityAdsShowCompletionState.COMPLETED) {
                            onRewardEarned()
                        } else {
                            onFallbackOrClosed()
                        }
                    }
                }
            )
        } catch (_: Exception) {
            preloadRewarded()
            onFallbackOrClosed()
        }
    }

    fun attachBanner(activity: Activity, container: ViewGroup) {
        pendingBannerContainer = WeakReference(container)
        init(activity)
        if (UnityAds.isInitialized && !bannerLoaded) {
            loadBannerInternal(activity, container)
        }
    }

    fun ensureBannerLoaded(activity: Activity, container: ViewGroup) {
        pendingBannerContainer = WeakReference(container)
        init(activity)
        if (UnityAds.isInitialized && !bannerLoaded) {
            loadBannerInternal(activity, container)
        }
    }

    fun refreshAds(activity: Activity, bannerContainer: ViewGroup? = null) {
        interstitialLoaded = false
        interstitialLoading = false
        rewardedLoaded = false
        rewardedLoading = false
        bannerLoaded = false
        if (bannerContainer != null) {
            pendingBannerContainer = WeakReference(bannerContainer)
        }
        init(activity)
        if (UnityAds.isInitialized) {
            preloadInterstitial()
            preloadRewarded()
            if (bannerContainer != null) {
                loadBannerInternal(activity, bannerContainer)
            }
        }
    }

    private fun loadBannerInternal(activity: Activity, container: ViewGroup) {
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            bannerView?.destroy()
            container.removeAllViews()
            // Keep container visible so Unity BannerView can attach & measure non-zero bounds reliably
            container.visibility = View.VISIBLE

            val banner = BannerView(activity, BANNER_PLACEMENT_ID, UnityBannerSize(320, 50))
            banner.listener = object : BannerView.Listener() {
                override fun onBannerLoaded(bannerAdView: BannerView) {
                    bannerLoaded = true
                    container.visibility = View.VISIBLE
                }

                override fun onBannerFailedToLoad(bannerAdView: BannerView, errorInfo: BannerErrorInfo) {
                    bannerLoaded = false
                    Log.w(TAG, "Banner failed to load (${errorInfo.errorCode}): ${errorInfo.errorMessage}")
                    container.visibility = View.GONE
                }
            }
            bannerView = banner
            container.addView(banner)
            banner.load()
        } catch (_: Exception) {
            bannerLoaded = false
            container.visibility = View.GONE
        }
    }

    fun destroyBanner() {
        try {
            bannerView?.destroy()
        } catch (_: Exception) {
        }
        bannerLoaded = false
        bannerView = null
        pendingBannerContainer = null
    }
}
