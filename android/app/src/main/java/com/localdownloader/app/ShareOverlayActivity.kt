package com.localdownloader.app

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.localdownloader.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Transparent overlay activity triggered directly by Share (ACTION_SEND) from Facebook, YouTube, etc.
 * Shows ONLY the compact resolution BottomSheet directly over the source app and closes immediately
 * after starting the background download — the user never enters MainActivity.
 */
class ShareOverlayActivity : AppCompatActivity() {

    private var sheetDialog: BottomSheetDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val sharedText = when {
            intent?.action == Intent.ACTION_SEND && intent.type == "text/plain" ->
                intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            else -> ""
        }

        val cleanedUrl = VideoFormatFetcher.extractFirstUrl(sharedText)
        if (!VideoFormatFetcher.isValidWebUrl(cleanedUrl)) {
            Toast.makeText(this, "No valid video link found.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // Load latest cached/remote settings quietly
        RemoteConfigManager.fetchAndActivate(applicationContext)
        showOverlaySheet(cleanedUrl)
    }

    private fun showOverlaySheet(url: String) {
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_formats, null)
        dialog.setContentView(view)
        sheetDialog = dialog

        val tvTitle = view.findViewById<TextView>(R.id.tvVideoTitle)
        val layoutLoading = view.findViewById<LinearLayout>(R.id.layoutSheetLoading)
        val scrollFormats = view.findViewById<ScrollView>(R.id.scrollFormats)
        val rgFormats = view.findViewById<RadioGroup>(R.id.rgFormats)
        val btnCancel = view.findViewById<MaterialButton>(R.id.btnSheetCancel)
        val btnStart = view.findViewById<MaterialButton>(R.id.btnStartDownload)

        tvTitle.text = url
        layoutLoading.visibility = View.VISIBLE
        scrollFormats.visibility = View.GONE
        btnStart.isEnabled = false
        btnCancel.text = "Close"

        btnCancel.setOnClickListener {
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            if (!isFinishing) {
                finish()
            }
        }

        dialog.show()

        lifecycleScope.launch {
            try {
                val metadata = withContext(Dispatchers.IO) {
                    VideoFormatFetcher.fetchFormats(applicationContext, url)
                }

                if (!dialog.isShowing || isFinishing) return@launch

                val settings = RemoteConfigManager.current()
                val options = if (settings.enableAudioTab) {
                    metadata.options
                } else {
                    metadata.options.filter { !it.isAudio }.ifEmpty { metadata.options }
                }

                tvTitle.text = if (metadata.note != null) {
                    "${metadata.title}\n${metadata.note}"
                } else {
                    metadata.title
                }

                layoutLoading.visibility = View.GONE
                scrollFormats.visibility = View.VISIBLE
                rgFormats.removeAllViews()

                val defaultQualityTag = "${settings.defaultVideoQuality}p"
                val defaultIndex = options
                    .indexOfFirst { !it.isAudio && it.label.contains(defaultQualityTag) }
                    .let { if (it >= 0) it else 0 }

                var selectedOption = options[defaultIndex]

                val maxScrollPx = (resources.displayMetrics.heightPixels * 0.45f).toInt()
                scrollFormats.post {
                    if (scrollFormats.height > maxScrollPx) {
                        scrollFormats.layoutParams = scrollFormats.layoutParams.apply {
                            height = maxScrollPx
                        }
                    }
                }

                options.forEachIndexed { index, option ->
                    val sizeLabel = VideoFormatFetcher.formatBytes(option.sizeBytes)
                    val fullLabel = if (sizeLabel != null) "${option.label} · $sizeLabel" else option.label
                    val rb = RadioButton(this@ShareOverlayActivity).apply {
                        id = View.generateViewId()
                        text = fullLabel
                        textSize = 15f
                        setPadding(12, 18, 12, 18)
                        setTextColor(ContextCompat.getColor(context, R.color.ink_primary))
                        isChecked = index == defaultIndex
                        tag = index
                    }
                    rgFormats.addView(rb)
                }

                rgFormats.setOnCheckedChangeListener { group: RadioGroup, checkedId: Int ->
                    val checked = group.findViewById<RadioButton>(checkedId)
                    val idx = checked?.tag as? Int ?: 0
                    selectedOption = options.getOrElse(idx) { selectedOption }
                }

                btnStart.isEnabled = true
                btnStart.setOnClickListener {
                    val serviceIntent = Intent(this@ShareOverlayActivity, DownloadService::class.java).apply {
                        action = DownloadService.ACTION_START_DOWNLOAD
                        putExtra(DownloadService.EXTRA_URL, metadata.resolvedUrl)
                        putExtra(DownloadService.EXTRA_FORMAT, selectedOption.formatSelector)
                        putExtra(DownloadService.EXTRA_IS_AUDIO, selectedOption.isAudio)
                        putExtra(DownloadService.EXTRA_EXT, selectedOption.ext)
                        putExtra(DownloadService.EXTRA_AUDIO_QUALITY, selectedOption.audioQuality)
                        putExtra(DownloadService.EXTRA_LABEL, selectedOption.label)
                    }
                    ContextCompat.startForegroundService(this@ShareOverlayActivity, serviceIntent)
                    Toast.makeText(
                        this@ShareOverlayActivity,
                        "Downloading in background...",
                        Toast.LENGTH_SHORT
                    ).show()
                    dialog.dismiss()
                }
            } catch (e: Exception) {
                Toast.makeText(
                    this@ShareOverlayActivity,
                    e.localizedMessage ?: "Could not fetch video formats.",
                    Toast.LENGTH_SHORT
                ).show()
                if (dialog.isShowing) {
                    dialog.dismiss()
                } else {
                    finish()
                }
            }
        }
    }

    override fun onDestroy() {
        sheetDialog?.setOnDismissListener(null)
        sheetDialog?.dismiss()
        sheetDialog = null
        super.onDestroy()
    }
}
