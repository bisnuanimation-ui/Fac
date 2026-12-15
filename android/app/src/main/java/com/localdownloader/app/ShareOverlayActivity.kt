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
        val layoutContent = view.findViewById<LinearLayout>(R.id.layoutSheetContent)
        val btnCancel = view.findViewById<MaterialButton>(R.id.btnSheetCancel)
        val btnStart = view.findViewById<MaterialButton>(R.id.btnStartDownload)

        tvTitle.text = url
        layoutLoading.visibility = View.VISIBLE
        layoutContent.visibility = View.GONE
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

                val getSelectedOption = QualitySheetBinder.bind(
                    context = this@ShareOverlayActivity,
                    sheetView = view,
                    metadata = metadata,
                    settings = RemoteConfigManager.current()
                )

                btnStart.isEnabled = true
                btnStart.setOnClickListener {
                    val selectedOption = getSelectedOption()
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
