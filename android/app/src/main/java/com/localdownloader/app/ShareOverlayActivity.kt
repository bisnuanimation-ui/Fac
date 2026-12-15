package com.localdownloader.app

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Transparent overlay activity triggered directly by:
 *  - Android Share (ACTION_SEND)
 *  - Floating download button (EXTRA_READ_CLIPBOARD = true, which safely reads the
 *    newly copied YouTube URL once this foreground activity gains window focus,
 *    bypassing Android 10+/13 background clipboard restrictions).
 *
 * Tapping any resolution option starts the background download immediately and closes.
 */
class ShareOverlayActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_READ_CLIPBOARD = "extra_read_clipboard"
    }

    private var sheetDialog: BottomSheetDialog? = null
    private var pendingClipboardRead = false
    private var sheetOpened = false
    private var downloadStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val sharedText = when {
            intent?.action == Intent.ACTION_SEND && intent.type == "text/plain" ->
                intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            else -> ""
        }

        val cleanedUrl = VideoFormatFetcher.extractFirstUrl(sharedText)
        if (VideoFormatFetcher.isValidWebUrl(cleanedUrl)) {
            RemoteConfigManager.fetchAndActivate(applicationContext)
            sheetOpened = true
            showOverlaySheet(cleanedUrl)
            return
        }

        if (intent?.getBooleanExtra(EXTRA_READ_CLIPBOARD, false) == true) {
            pendingClipboardRead = true
            RemoteConfigManager.fetchAndActivate(applicationContext)
            return
        }

        Toast.makeText(this, "No valid video link found.", Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && pendingClipboardRead && !sheetOpened) {
            pendingClipboardRead = false
            val clipUrl = readClipboardUrl()
            if (VideoFormatFetcher.isValidWebUrl(clipUrl)) {
                sheetOpened = true
                showOverlaySheet(clipUrl)
            } else {
                Toast.makeText(this, "No video link copied yet.", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    private fun readClipboardUrl(): String {
        return try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val text = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            VideoFormatFetcher.extractFirstUrl(text)
        } catch (_: Exception) {
            ""
        }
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

                fun startDownloadNow(selectedOption: FormatOption) {
                    if (downloadStarted) return
                    downloadStarted = true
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
                        "Downloading (${selectedOption.label})...",
                        Toast.LENGTH_SHORT
                    ).show()
                    dialog.dismiss()
                }

                val getSelectedOption = QualitySheetBinder.bind(
                    context = this@ShareOverlayActivity,
                    sheetView = view,
                    metadata = metadata,
                    settings = RemoteConfigManager.current(),
                    onOptionPicked = { option -> startDownloadNow(option) }
                )

                btnStart.isEnabled = true
                btnStart.setOnClickListener {
                    startDownloadNow(getSelectedOption())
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
