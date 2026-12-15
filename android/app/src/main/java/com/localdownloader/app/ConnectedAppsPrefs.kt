package com.localdownloader.app

import android.content.Context

data class ConnectedAppEntry(
    val packageName: String,
    val displayName: String,
    val defaultEnabled: Boolean = true
)

/**
 * SharedPreferences store for the YouTube-only floating download button
 * used by SmartVideoAccessibilityService.
 */
object ConnectedAppsPrefs {

    private const val PREFS_NAME = "connected_apps_prefs"
    private const val KEY_PREFIX = "enabled_pkg_"
    private const val KEY_FEATURE_ENABLED = "smart_video_button_enabled"

    const val YOUTUBE_PACKAGE = "com.google.android.youtube"

    val SUPPORTED_APPS: List<ConnectedAppEntry> = listOf(
        ConnectedAppEntry(YOUTUBE_PACKAGE, "YouTube", defaultEnabled = true)
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isFeatureEnabled(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_FEATURE_ENABLED, true)
    }

    fun setFeatureEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_FEATURE_ENABLED, enabled).apply()
    }

    fun isPackageEnabled(context: Context, packageName: String?): Boolean {
        if (packageName != YOUTUBE_PACKAGE) return false
        return prefs(context).getBoolean(KEY_PREFIX + YOUTUBE_PACKAGE, true)
    }

    fun setPackageEnabled(context: Context, packageName: String, enabled: Boolean) {
        if (packageName != YOUTUBE_PACKAGE) return
        prefs(context).edit().putBoolean(KEY_PREFIX + YOUTUBE_PACKAGE, enabled).apply()
    }
}
