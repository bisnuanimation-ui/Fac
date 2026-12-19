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
 *  - Floating download button (EXTRA_READ_CLIPBOARD = true, reads the newly copied
 *    YouTube URL once this foreground activity gains window focus on Android 13).
 *
 * Uses DownloadPrefs:
 *  - When auto-download with saved quality is ON, starts the background download
 *    immediately WITHOUT popping up a sheet and keeps the user inside YouTube.
 *  - Otherwise shows only the compact resolution sheet over YouTube, saves the
 *    picked resolution for next time, starts downloading immediately, and returns
 *    directly back to YouTube.
 */
class ShareOverlayActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_READ_CLIPBOARD = "extra_read_clipboard"
    }

    private var sheetDialog: BottomSheetDialog? = null
    private var pendingClipboardRead = false
    private var sheetOpened = false
    private var downloadStarted = false
    private var runningAdGate = false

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
            handleResolvedUrl(cleanedUrl)
            return
        }

        if (intent?.getBooleanExtra(EXTRA_READ_CLIPBOARD, false) == true) {
            pendingClipboardRead = true
            RemoteConfigManager.fetchAndActivate(applicationContext)
            return
        }

        Toast.makeText(this, "No valid video link found.", Toast.LENGTH_SHORT).show()
        closeBackToSource()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && pendingClipboardRead && !sheetOpened) {
            pendingClipboardRead = false
            val clipUrl = readClipboardUrl()
            if (VideoFormatFetcher.isValidWebUrl(clipUrl)) {
                sheetOpened = true
                handleResolvedUrl(clipUrl)
            } else {
                Toast.makeText(this, "No video link copied yet.", Toast.LENGTH_SHORT).show()
                closeBackToSource()
            }
        }
    }

    private fun handleResolvedUrl(url: String) {
        // If user enabled "Auto-download with saved quality", skip the format sheet
        // but still pass through the shared Unity Ads 2-download counter gate.
        if (DownloadPrefs.isAutoDownloadEnabled(this)) {
            val savedOption = DownloadPrefs.formatOptionFor(this, DownloadPrefs.getDefaultQuality(this))
            runningAdGate = true
            UnityAdsManager.runDownloadWithAdGate(
                activity = this,
                onProceedDownload = {
                    runningAdGate = false
                    startDownloadService(url, savedOption)
                    closeBackToSource()
                },
                onCancelled = {
                    runningAdGate = false
                    closeBackToSource()
                }
            )
            return
        }
        showOverlaySheet(url)
    }

    private fun startDownloadService(url: String, selectedOption: FormatOption) {
        if (downloadStarted) return
        downloadStarted = true
        val serviceIntent = Intent(this, DownloadService::class.java).apply {
            action = DownloadService.ACTION_START_DOWNLOAD
            putExtra(DownloadService.EXTRA_URL, url)
            putExtra(DownloadService.EXTRA_FORMAT, selectedOption.formatSelector)
            putExtra(DownloadService.EXTRA_IS_AUDIO, selectedOption.isAudio)
            putExtra(DownloadService.EXTRA_EXT, selectedOption.ext)
            putExtra(DownloadService.EXTRA_AUDIO_QUALITY, selectedOption.audioQuality)
            putExtra(DownloadService.EXTRA_LABEL, selectedOption.label)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        Toast.makeText(
            this,
            "Downloading (${selectedOption.label})...",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun closeBackToSource() {
        finish()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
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
            if (!runningAdGate && !isFinishing) {
                closeBackToSource()
            }
        }

        dialog.show()

        lifecycleScope.launch {
            try {
                val metadata = withContext(Dispatchers.IO) {
                    VideoFormatFetcher.fetchFormats(applicationContext, url)
                }

                if (!dialog.isShowing || isFinishing) return@launch

                fun pickAndStart(selectedOption: FormatOption) {
                    // Remember last selected quality so users can auto-download future videos
                    val savedHeight = if (selectedOption.isAudio) {
                        DownloadPrefs.QUALITY_AUDIO_MP3
                    } else {
                        Regex("""(\d+)""").find(selectedOption.id)?.groupValues?.get(1)?.toIntOrNull()
                            ?: DownloadPrefs.getDefaultQuality(this@ShareOverlayActivity)
                    }
                    DownloadPrefs.setDefaultQuality(this@ShareOverlayActivity, savedHeight)
                    runningAdGate = true
                    dialog.dismiss()
                    UnityAdsManager.runDownloadWithAdGate(
                        activity = this@ShareOverlayActivity,
                        onProceedDownload = {
                            runningAdGate = false
                            startDownloadService(metadata.resolvedUrl, selectedOption)
                            closeBackToSource()
                        },
                        onCancelled = {
                            runningAdGate = false
                            closeBackToSource()
                        }
                    )
                }

                val savedDefault = DownloadPrefs.getDefaultQuality(this@ShareOverlayActivity)
                val resolvedHeight = DownloadPrefs.resolveHeight(this@ShareOverlayActivity, savedDefault)
                val settingsWithSaved = if (resolvedHeight > 0) {
                    RemoteConfigManager.current().copy(defaultVideoQuality = resolvedHeight)
                } else {
                    RemoteConfigManager.current()
                }

                val getSelectedOption = QualitySheetBinder.bind(
                    context = this@ShareOverlayActivity,
                    sheetView = view,
                    metadata = metadata,
                    settings = settingsWithSaved,
                    onOptionPicked = { option -> pickAndStart(option) }
                )

                btnStart.isEnabled = true
                btnStart.setOnClickListener {
                    pickAndStart(getSelectedOption())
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
                    closeBackToSource()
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
