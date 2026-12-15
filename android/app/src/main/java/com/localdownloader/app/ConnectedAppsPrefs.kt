package com.localdownloader.app

import android.content.Context

data class ConnectedAppEntry(
    val packageName: String,
    val displayName: String,
    val defaultEnabled: Boolean = true
)

/**
 * SharedPreferences store for Connected Apps toggles used by SmartVideoAccessibilityService.
 */
object ConnectedAppsPrefs {

    private const val PREFS_NAME = "connected_apps_prefs"
    private const val KEY_PREFIX = "enabled_pkg_"
    private const val KEY_FEATURE_ENABLED = "smart_video_button_enabled"

    val SUPPORTED_APPS: List<ConnectedAppEntry> = listOf(
        ConnectedAppEntry("com.google.android.youtube", "YouTube", defaultEnabled = true),
        ConnectedAppEntry("com.facebook.katana", "Facebook", defaultEnabled = true),
        ConnectedAppEntry("com.facebook.lite", "Facebook Lite", defaultEnabled = true),
        ConnectedAppEntry("com.zhiliaoapp.musically", "TikTok", defaultEnabled = true),
        ConnectedAppEntry("com.ss.android.ugc.trill", "TikTok (Asia)", defaultEnabled = true),
        ConnectedAppEntry("com.instagram.android", "Instagram", defaultEnabled = true)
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
        if (packageName.isNullOrBlank()) return false
        val entry = SUPPORTED_APPS.firstOrNull { it.packageName == packageName } ?: return false
        return prefs(context).getBoolean(KEY_PREFIX + packageName, entry.defaultEnabled)
    }

    fun setPackageEnabled(context: Context, packageName: String, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PREFIX + packageName, enabled).apply()
    }
}
