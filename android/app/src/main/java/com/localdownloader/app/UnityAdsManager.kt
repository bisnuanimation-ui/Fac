package com.localdownloader.app

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.CountDownTimer
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Policy-safe Unity Ads helper for local downloader:
 * - Game ID: 800541854
 * - Placements: BP_Interstitial_Android, BP_Banner_Android, BP_Rewarded_Android
 * - Counter rule: 1st download has no ad; from 2nd download onward, every 2nd download (count % 2 == 0) triggers ad flow.
 * - Pre-ad 1-5s countdown dialog with ✕ close button to cancel back cleanly, plus automatic download fallback on slow network/load fail/show fail.
 */
object UnityAdsManager {

    const val GAME_ID = "800541854"
    const val INTERSTITIAL_PLACEMENT_ID = "BP_Interstitial_Android"
    const val BANNER_PLACEMENT_ID = "BP_Banner_Android"
    const val REWARDED_PLACEMENT_ID = "BP_Rewarded_Android"

    /**
     * Switch to `false` when publishing your live production build.
     */
    const val TEST_MODE = true

    /**
     * Pre-ad countdown duration (1 to 5 seconds).
     */
    private const val PRE_AD_COUNTDOWN_SECONDS = 3

    private const val PREF_UNITY_ADS = "unity_ads_download_prefs"
    private const val KEY_DOWNLOAD_COUNT = "download_trigger_count"

    @Volatile
    private var initStarted = false

    @Volatile
    private var interstitialLoaded = false

    @Volatile
    private var rewardedLoaded = false

    private var bannerView: BannerView? = null
    private var pendingBannerContainer: ViewGroup? = null

    fun init(context: Context) {
        val appCtx = context.applicationContext
        if (UnityAds.isInitialized) {
            preloadInterstitial()
            preloadRewarded()
            return
        }
        if (initStarted) return
        initStarted = true

        try {
            UnityAds.initialize(
                appCtx,
                GAME_ID,
                TEST_MODE,
                object : IUnityAdsInitializationListener {
                    override fun onInitializationComplete() {
                        preloadInterstitial()
                        preloadRewarded()
                        pendingBannerContainer?.let { container ->
                            (container.context as? Activity)?.let { act ->
                                if (!act.isFinishing && !act.isDestroyed) {
                                    act.runOnUiThread { loadBannerInternal(act, container) }
                                }
                            }
                        }
                    }

                    override fun onInitializationFailed(
                        error: UnityAds.UnityAdsInitializationError,
                        message: String
                    ) {
                        initStarted = false
                    }
                }
            )
        } catch (_: Exception) {
            initStarted = false
        }
    }

    fun preloadInterstitial() {
        if (!UnityAds.isInitialized) return
        try {
            UnityAds.load(
                INTERSTITIAL_PLACEMENT_ID,
                UnityAdsLoadOptions(),
                object : IUnityAdsLoadListener {
                    override fun onUnityAdsAdLoaded(placementId: String) {
                        if (placementId == INTERSTITIAL_PLACEMENT_ID) {
                            interstitialLoaded = true
                        }
                    }

                    override fun onUnityAdsFailedToLoad(
                        placementId: String,
                        error: UnityAds.UnityAdsLoadError,
                        message: String
                    ) {
                        if (placementId == INTERSTITIAL_PLACEMENT_ID) {
                            interstitialLoaded = false
                        }
                    }
                }
            )
        } catch (_: Exception) {
            interstitialLoaded = false
        }
    }

    fun preloadRewarded() {
        if (!UnityAds.isInitialized) return
        try {
            UnityAds.load(
                REWARDED_PLACEMENT_ID,
                UnityAdsLoadOptions(),
                object : IUnityAdsLoadListener {
                    override fun onUnityAdsAdLoaded(placementId: String) {
                        if (placementId == REWARDED_PLACEMENT_ID) {
                            rewardedLoaded = true
                        }
                    }

                    override fun onUnityAdsFailedToLoad(
                        placementId: String,
                        error: UnityAds.UnityAdsLoadError,
                        message: String
                    ) {
                        if (placementId == REWARDED_PLACEMENT_ID) {
                            rewardedLoaded = false
                        }
                    }
                }
            )
        } catch (_: Exception) {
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
        prefs.edit().putInt(KEY_DOWNLOAD_COUNT, nextCount).apply()
        return nextCount >= 2 && nextCount % 2 == 0
    }

    fun getDownloadCount(context: Context): Int {
        return context.getSharedPreferences(PREF_UNITY_ADS, Context.MODE_PRIVATE)
            .getInt(KEY_DOWNLOAD_COUNT, 0)
    }

    /**
     * Policy-safe download gate:
     * 1. On odd downloads (1st, 3rd, ...), runs [onProceedDownload] immediately.
     * 2. On even downloads (2nd, 4th, ...), opens a 1-5s countdown dialog with a clear ✕ Close button.
     *    - Tapping ✕ cancels and returns cleanly to the previous screen without forcing the download.
     *    - When countdown ends, shows BP_Interstitial_Android if ready; on ad complete/skip/failure
     *      OR if ad failed to load/network is slow, automatically falls back to [onProceedDownload]
     *      so downloads never get blocked.
     */
    fun runDownloadWithAdGate(
        activity: Activity,
        onProceedDownload: () -> Unit,
        onCancelled: (() -> Unit)? = null
    ) {
        init(activity)

        if (!incrementAndShouldShowAd(activity)) {
            onProceedDownload()
            return
        }

        if (activity.isFinishing || activity.isDestroyed) {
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
        fun completeDownloadOnce() {
            if (finished.compareAndSet(false, true)) {
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        onProceedDownload()
                    }
                }
            }
        }

        val countdownSec = PRE_AD_COUNTDOWN_SECONDS.coerceIn(1, 5)
        tvNumber.text = countdownSec.toString()
        tvSub.text = "Starting in ${countdownSec}s… Tap ✕ to go back"

        var timer: CountDownTimer? = null

        btnClose.setOnClickListener {
            if (finished.compareAndSet(false, true)) {
                timer?.cancel()
                if (dialog.isShowing) {
                    dialog.dismiss()
                }
                onCancelled?.invoke()
            }
        }

        timer = object : CountDownTimer(countdownSec * 1000L, 250L) {
            override fun onTick(millisUntilFinished: Long) {
                val secLeft = ((millisUntilFinished + 999L) / 1000L).toInt().coerceIn(1, countdownSec)
                tvNumber.text = secLeft.toString()
                tvSub.text = "Starting in ${secLeft}s… Tap ✕ to go back"
            }

            override fun onFinish() {
                if (finished.get()) return
                if (dialog.isShowing) {
                    dialog.dismiss()
                }
                if (activity.isFinishing || activity.isDestroyed) {
                    completeDownloadOnce()
                    return
                }
                if (UnityAds.isInitialized && interstitialLoaded) {
                    interstitialLoaded = false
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
                                    preloadInterstitial()
                                    completeDownloadOnce()
                                }

                                override fun onUnityAdsShowStart(placementId: String) {}

                                override fun onUnityAdsShowClick(placementId: String) {}

                                override fun onUnityAdsShowComplete(
                                    placementId: String,
                                    state: UnityAds.UnityAdsShowCompletionState
                                ) {
                                    preloadInterstitial()
                                    completeDownloadOnce()
                                }
                            }
                        )
                    } catch (_: Exception) {
                        preloadInterstitial()
                        completeDownloadOnce()
                    }
                } else {
                    // Fallback: Ad not loaded or network slow — start download immediately
                    preloadInterstitial()
                    completeDownloadOnce()
                }
            }
        }

        try {
            dialog.show()
            timer.start()
        } catch (_: Exception) {
            timer.cancel()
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
        pendingBannerContainer = container
        init(activity)
        if (UnityAds.isInitialized) {
            loadBannerInternal(activity, container)
        }
    }

    private fun loadBannerInternal(activity: Activity, container: ViewGroup) {
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            bannerView?.destroy()
            container.removeAllViews()
            container.visibility = View.GONE

            val banner = BannerView(activity, BANNER_PLACEMENT_ID, UnityBannerSize(320, 50))
            banner.listener = object : BannerView.Listener() {
                override fun onBannerLoaded(bannerAdView: BannerView) {
                    container.visibility = View.VISIBLE
                }

                override fun onBannerFailedToLoad(bannerAdView: BannerView, errorInfo: BannerErrorInfo) {
                    container.visibility = View.GONE
                }
            }
            bannerView = banner
            container.addView(banner)
            banner.load()
        } catch (_: Exception) {
            container.visibility = View.GONE
        }
    }

    fun destroyBanner() {
        try {
            bannerView?.destroy()
        } catch (_: Exception) {
        }
        bannerView = null
        pendingBannerContainer = null
    }
}
