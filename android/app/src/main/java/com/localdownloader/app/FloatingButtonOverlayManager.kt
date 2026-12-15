package com.localdownloader.app

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Toast

/**
 * Manages the small, stationary floating download button via WindowManager (SYSTEM_ALERT_WINDOW).
 * Kept intentionally fixed at a clean side position instead of injecting into third-party app views.
 */
class FloatingButtonOverlayManager(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager

    private var overlayView: View? = null
    private var isShowing = false
    private var currentSourcePackage: String? = null

    fun show(sourcePackage: String) {
        currentSourcePackage = sourcePackage
        mainHandler.post {
            if (!canDrawOverlays()) return@post
            if (isShowing) {
                overlayView?.visibility = View.VISIBLE
                return@post
            }

            try {
                val view = LayoutInflater.from(context).inflate(R.layout.layout_smart_video_button, null)
                view.findViewById<View>(R.id.cardSmartDownloadBtn)?.setOnClickListener {
                    handleButtonTap()
                }

                val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }

                val density = context.resources.displayMetrics.density
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    overlayType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    x = (12 * density).toInt()
                    y = (40 * density).toInt()
                }

                windowManager?.addView(view, params)
                overlayView = view
                isShowing = true
            } catch (_: Exception) {
                overlayView = null
                isShowing = false
            }
        }
    }

    fun hide() {
        mainHandler.post {
            if (!isShowing) return@post
            overlayView?.visibility = View.GONE
        }
    }

    fun destroy() {
        mainHandler.post {
            try {
                overlayView?.let { windowManager?.removeView(it) }
            } catch (_: Exception) {
                // Already detached
            }
            overlayView = null
            isShowing = false
        }
    }

    private fun canDrawOverlays(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }

    private fun handleButtonTap() {
        val clipboardUrl = readClipboardUrl()
        if (VideoFormatFetcher.isValidWebUrl(clipboardUrl)) {
            // Directly open the transparent ShareOverlayActivity over the video app
            val intent = Intent(context, ShareOverlayActivity::class.java).apply {
                action = Intent.ACTION_SEND
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, clipboardUrl)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            try {
                context.startActivity(intent)
                return
            } catch (_: Exception) {
                // Fallback below
            }
        }

        // Graceful fallback: prompt user to tap Share -> local downloader or copy link
        val sourceName = currentSourcePackage?.let { pkg ->
            ConnectedAppsPrefs.SUPPORTED_APPS.firstOrNull { it.packageName == pkg }?.displayName
        } ?: "the app"
        Toast.makeText(
            context,
            "Copy the video link or tap Share → local downloader in $sourceName.",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun readClipboardUrl(): String {
        return try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val text = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            VideoFormatFetcher.extractFirstUrl(text)
        } catch (_: Exception) {
            ""
        }
    }
}
