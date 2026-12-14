package com.localdownloader.app

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.google.firebase.remoteconfig.remoteConfigSettings

data class RemoteSettings(
    val defaultVideoQuality: Int = 720,
    val enableAudioTab: Boolean = true,
    val showCommunitySection: Boolean = true,
    val autoFetchOnShare: Boolean = true,
    val maintenanceMode: Boolean = false,
    val appNoticeMessage: String = "",
    val facebookUrl: String = "https://www.facebook.com/share/1A3LRdQkkb/",
    val telegramUrl: String = "https://t.me/vBnCZb49IpVlYTJl"
)

object RemoteConfigManager {

    @Volatile
    private var cached: RemoteSettings = RemoteSettings()

    private var remoteConfig: FirebaseRemoteConfig? = null

    fun current(): RemoteSettings = cached

    fun fetchAndActivate(context: Context, onComplete: ((RemoteSettings) -> Unit)? = null) {
        try {
            // Safe when google-services.json is not yet added in local/CI builds
            val app = FirebaseApp.getApps(context).firstOrNull()
                ?: FirebaseApp.initializeApp(context)

            if (app == null) {
                onComplete?.invoke(cached)
                return
            }

            val rc = remoteConfig ?: FirebaseRemoteConfig.getInstance(app).also { instance ->
                val settings = remoteConfigSettings {
                    minimumFetchIntervalInSeconds = 3600L
                }
                instance.setConfigSettingsAsync(settings)
                instance.setDefaultsAsync(R.xml.remote_config_defaults)
                remoteConfig = instance
            }

            rc.fetchAndActivate().addOnCompleteListener {
                cached = readSettings(rc)
                onComplete?.invoke(cached)
            }
        } catch (_: Exception) {
            onComplete?.invoke(cached)
        }
    }

    private fun readSettings(rc: FirebaseRemoteConfig): RemoteSettings {
        val defaults = RemoteSettings()
        val quality = rc.getLong("default_video_quality").toInt()
        val fb = rc.getString("facebook_url").trim()
        val tg = rc.getString("telegram_url").trim()

        return RemoteSettings(
            defaultVideoQuality = if (quality in listOf(0, 2160, 1440, 1080, 720, 480)) quality else defaults.defaultVideoQuality,
            enableAudioTab = rc.getBoolean("enable_audio_tab"),
            showCommunitySection = rc.getBoolean("show_community_section"),
            autoFetchOnShare = rc.getBoolean("auto_fetch_on_share"),
            maintenanceMode = rc.getBoolean("maintenance_mode"),
            appNoticeMessage = rc.getString("app_notice_message").trim(),
            facebookUrl = if (fb.startsWith("http")) fb else defaults.facebookUrl,
            telegramUrl = if (tg.startsWith("http")) tg else defaults.telegramUrl
        )
    }
}
