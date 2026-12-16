package com.localdownloader.app

import android.content.Context

data class ConnectedAppEntry(
    val packageName: String,
    val displayName: String,
    val defaultEnabled: Boolean = true
)

/**
 * SharedPreferences store for the YouTube & Facebook floating download button
 * used by SmartVideoAccessibilityService. TikTok is intentionally excluded.
 */
object ConnectedAppsPrefs {

    private const val PREFS_NAME = "connected_apps_prefs"
    private const val KEY_PREFIX = "enabled_pkg_"
    private const val KEY_FEATURE_ENABLED = "smart_video_button_enabled"

    const val YOUTUBE_PACKAGE = "com.google.android.youtube"
    const val FACEBOOK_PACKAGE = "com.facebook.katana"
    const val FACEBOOK_LITE_PACKAGE = "com.facebook.lite"

    val SUPPORTED_APPS: List<ConnectedAppEntry> = listOf(
        ConnectedAppEntry(YOUTUBE_PACKAGE, "YouTube", defaultEnabled = true),
        ConnectedAppEntry(FACEBOOK_PACKAGE, "Facebook", defaultEnabled = true)
    )

    private fun canonicalKey(packageName: String?): String? {
        return when (packageName) {
            YOUTUBE_PACKAGE -> YOUTUBE_PACKAGE
            FACEBOOK_PACKAGE, FACEBOOK_LITE_PACKAGE -> FACEBOOK_PACKAGE
            else -> null
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isFeatureEnabled(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_FEATURE_ENABLED, true)
    }

    fun setFeatureEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_FEATURE_ENABLED, enabled).apply()
    }

    fun isPackageEnabled(context: Context, packageName: String?): Boolean {
        val key = canonicalKey(packageName) ?: return false
        return prefs(context).getBoolean(KEY_PREFIX + key, true)
    }

    fun setPackageEnabled(context: Context, packageName: String, enabled: Boolean) {
        val key = canonicalKey(packageName) ?: return
        prefs(context).edit().putBoolean(KEY_PREFIX + key, enabled).apply()
    }
}
