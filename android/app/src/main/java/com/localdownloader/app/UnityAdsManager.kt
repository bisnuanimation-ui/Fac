package com.localdownloader.app

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewGroup

/**
 * Ad display is disabled per user request so all downloads start immediately
 * with zero countdown popups, zero interstitials, and zero banners.
 * This lightweight shim preserves API compatibility across existing activities.
 */
object UnityAdsManager {

    const val GAME_ID = "800541854"
    const val INTERSTITIAL_PLACEMENT_ID = "BP_Interstitial_Android"
    const val BANNER_PLACEMENT_ID = "BP_Banner_Android"
    const val REWARDED_PLACEMENT_ID = "BP_Rewarded_Android"
    const val TEST_MODE = false

    fun init(context: Context) {
        // Disabled: no ads initialized.
    }

    fun preloadInterstitial() {}

    fun preloadRewarded() {}

    fun incrementAndShouldShowAd(context: Context): Boolean = false

    fun getDownloadCount(context: Context): Int = 0

    fun runDownloadWithAdGate(
        activity: Activity,
        onProceedDownload: () -> Unit,
        onCancelled: (() -> Unit)? = null
    ) {
        onProceedDownload()
    }

    fun showRewardedAd(
        activity: Activity,
        onRewardEarned: () -> Unit,
        onFallbackOrClosed: () -> Unit
    ) {
        onFallbackOrClosed()
    }

    fun attachBanner(activity: Activity, container: ViewGroup) {
        container.removeAllViews()
        container.visibility = View.GONE
    }

    fun ensureBannerLoaded(activity: Activity, container: ViewGroup) {
        container.removeAllViews()
        container.visibility = View.GONE
    }

    fun refreshAds(activity: Activity, bannerContainer: ViewGroup? = null) {
        bannerContainer?.let {
            it.removeAllViews()
            it.visibility = View.GONE
        }
    }

    fun destroyBanner() {}
}
