package com.localdownloader.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView

/**
 * Shared binder for bottom_sheet_formats.xml so MainActivity and ShareOverlayActivity
 * render the exact same web-matching Video/Audio segmented tabs, High/Low Resolution
 * pill grids, and single Audio MP3 card.
 */
object QualitySheetBinder {

    fun bind(
        context: Context,
        sheetView: View,
        metadata: MediaMetadata,
        settings: RemoteSettings,
        onOptionPicked: ((FormatOption) -> Unit)? = null
    ): () -> FormatOption {
        val tvTitle = sheetView.findViewById<TextView>(R.id.tvVideoTitle)
        val tvSourceHost = sheetView.findViewById<TextView>(R.id.tvSourceHost)
        val layoutLoading = sheetView.findViewById<LinearLayout>(R.id.layoutSheetLoading)
        val layoutContent = sheetView.findViewById<LinearLayout>(R.id.layoutSheetContent)
        val layoutModeTabs = sheetView.findViewById<MaterialCardView>(R.id.layoutModeTabs)
        val tabVideo = sheetView.findViewById<TextView>(R.id.tabModeVideo)
        val tabAudio = sheetView.findViewById<TextView>(R.id.tabModeAudio)
        val layoutVideo = sheetView.findViewById<LinearLayout>(R.id.layoutVideoQualities)
        val layoutAudio = sheetView.findViewById<MaterialCardView>(R.id.layoutAudioQuality)

        tvTitle.text = if (metadata.note != null) {
            "${metadata.title}\n${metadata.note}"
        } else {
            metadata.title
        }

        val host = try {
            Uri.parse(metadata.resolvedUrl).host?.removePrefix("www.").orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (host.isNotBlank()) {
            tvSourceHost.text = host
            tvSourceHost.visibility = View.VISIBLE
        } else {
            tvSourceHost.visibility = View.GONE
        }

        layoutLoading.visibility = View.GONE
        layoutContent.visibility = View.VISIBLE

        val resButtons = linkedMapOf(
            2160 to sheetView.findViewById<MaterialButton>(R.id.btnRes2160),
            1440 to sheetView.findViewById<MaterialButton>(R.id.btnRes1440),
            1080 to sheetView.findViewById<MaterialButton>(R.id.btnRes1080),
            720 to sheetView.findViewById<MaterialButton>(R.id.btnRes720),
            480 to sheetView.findViewById<MaterialButton>(R.id.btnRes480),
            360 to sheetView.findViewById<MaterialButton>(R.id.btnRes360),
            240 to sheetView.findViewById<MaterialButton>(R.id.btnRes240)
        )

        var selectedModeAudio = false
        var selectedHeight = if (settings.defaultVideoQuality in resButtons.keys) {
            settings.defaultVideoQuality
        } else {
            720
        }

        val inkPrimary = ContextCompat.getColor(context, R.color.ink_primary)
        val inkWhite = ContextCompat.getColor(context, R.color.bg_surface)
        val bgInactive = ContextCompat.getColor(context, R.color.bg_subtle)
        val inkInactive = ContextCompat.getColor(context, R.color.ink_tab_inactive)

        fun renderMode() {
            layoutModeTabs.visibility = if (settings.enableAudioTab) View.VISIBLE else View.GONE
            if (!settings.enableAudioTab) {
                selectedModeAudio = false
            }

            if (selectedModeAudio) {
                tabAudio.setBackgroundResource(R.drawable.bg_tab_active)
                tabAudio.setTextColor(inkPrimary)
                tabAudio.setTypeface(null, Typeface.BOLD)
                tabVideo.background = null
                tabVideo.setTextColor(inkInactive)
                tabVideo.setTypeface(null, Typeface.NORMAL)
                layoutVideo.visibility = View.GONE
                layoutAudio.visibility = View.VISIBLE
            } else {
                tabVideo.setBackgroundResource(R.drawable.bg_tab_active)
                tabVideo.setTextColor(inkPrimary)
                tabVideo.setTypeface(null, Typeface.BOLD)
                tabAudio.background = null
                tabAudio.setTextColor(inkInactive)
                tabAudio.setTypeface(null, Typeface.NORMAL)
                layoutVideo.visibility = View.VISIBLE
                layoutAudio.visibility = View.GONE
            }
        }

        fun renderResButtons() {
            resButtons.forEach { (height, btn) ->
                val active = height == selectedHeight
                btn.backgroundTintList = ColorStateList.valueOf(if (active) inkPrimary else bgInactive)
                btn.setTextColor(if (active) inkWhite else inkPrimary)
            }
        }

        tabVideo.setOnClickListener {
            selectedModeAudio = false
            renderMode()
        }

        tabAudio.setOnClickListener {
            selectedModeAudio = true
            renderMode()
        }

        fun buildSelectedOption(): FormatOption {
            return if (selectedModeAudio) {
                metadata.options.firstOrNull { it.isAudio }
                    ?: FormatOption(
                        id = "audio_mp3_192",
                        label = "Audio · MP3",
                        formatSelector = "bestaudio/best",
                        isAudio = true,
                        ext = "mp3",
                        audioQuality = "192K"
                    )
            } else {
                val heightLabel = when (selectedHeight) {
                    2160 -> "High · 4K (2160p)"
                    1440 -> "High · 2K (1440p)"
                    1080 -> "High · 1080p HD"
                    720 -> "Low · 720p HD"
                    480 -> "Low · 480p SD"
                    360 -> "Low · 360p Fast"
                    else -> "Low · 240p Small"
                }
                FormatOption(
                    id = "video_${selectedHeight}p",
                    label = heightLabel,
                    formatSelector = "best[height<=${selectedHeight}][ext=mp4]/bestvideo[height<=${selectedHeight}][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=${selectedHeight}]+bestaudio/best[height<=${selectedHeight}]/best",
                    isAudio = false,
                    ext = "mp4"
                )
            }
        }

        resButtons.forEach { (height, btn) ->
            btn.setOnClickListener {
                selectedModeAudio = false
                selectedHeight = height
                renderResButtons()
                onOptionPicked?.invoke(buildSelectedOption())
            }
        }

        layoutAudio.setOnClickListener {
            selectedModeAudio = true
            renderMode()
            onOptionPicked?.invoke(buildSelectedOption())
        }

        renderMode()
        renderResButtons()

        return ::buildSelectedOption
    }
}
