package com.localdownloader.app

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Toast

/**
 * Manages the compact 36dp floating download button via WindowManager (SYSTEM_ALERT_WINDOW).
 * On YouTube, can anchor right above the Like button when its bounds are available;
 * otherwise falls back gracefully to a clean stationary side position.
 */
class FloatingButtonOverlayManager(
    private val context: Context,
    private val onTapOverride: (() -> Unit)? = null
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager

    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isShowing = false
    private var currentSourcePackage: String? = null

    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }

    fun show(sourcePackage: String, anchorX: Int? = null, anchorY: Int? = null) {
        currentSourcePackage = sourcePackage
        runOnMain {
            val isAccessibilityOverlay = Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1 &&
                context is android.accessibilityservice.AccessibilityService
            if (!isAccessibilityOverlay && !canDrawOverlays()) return@runOnMain

            val density = context.resources.displayMetrics.density
            val screenW = context.resources.displayMetrics.widthPixels
            val screenH = context.resources.displayMetrics.heightPixels
            val btnSizePx = (32 * density).toInt()

            val targetGravity: Int
            val targetX: Int
            val targetY: Int

            if (anchorX != null && anchorY != null) {
                targetGravity = Gravity.TOP or Gravity.START
                targetX = anchorX.coerceIn(8, (screenW - btnSizePx - 8).coerceAtLeast(8))
                targetY = anchorY.coerceIn(80, (screenH - btnSizePx - 80).coerceAtLeast(80))
            } else {
                targetGravity = Gravity.END or Gravity.CENTER_VERTICAL
                targetX = (12 * density).toInt()
                targetY = (40 * density).toInt()
            }

            val existing = overlayView
            if (isShowing && existing != null && layoutParams != null && existing.isAttachedToWindow) {
                val params = layoutParams!!
                val gravityChanged = params.gravity != targetGravity
                val dx = kotlin.math.abs(params.x - targetX)
                val dy = kotlin.math.abs(params.y - targetY)
                if (gravityChanged || dx > 10 || dy > 10) {
                    params.gravity = targetGravity
                    params.x = targetX
                    params.y = targetY
                    try {
                        windowManager?.updateViewLayout(existing, params)
                    } catch (_: Exception) {
                        // Ignore layout race
                    }
                }
                if (existing.visibility != View.VISIBLE) {
                    existing.visibility = View.VISIBLE
                }
                return@runOnMain
            } else if (existing != null) {
                try {
                    windowManager?.removeView(existing)
                } catch (_: Exception) {
                }
                overlayView = null
                layoutParams = null
                isShowing = false
            }

            try {
                val view = LayoutInflater.from(context).inflate(R.layout.layout_smart_video_button, null)
                view.findViewById<View>(R.id.cardSmartDownloadBtn)?.setOnClickListener {
                    handleButtonTap()
                }

                val preferredTypes = buildList {
                    if (isAccessibilityOverlay) {
                        add(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
                    }
                    if (canDrawOverlays()) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            add(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                        } else {
                            @Suppress("DEPRECATION")
                            add(WindowManager.LayoutParams.TYPE_PHONE)
                        }
                    }
                }

                var addedParams: WindowManager.LayoutParams? = null
                for (overlayType in preferredTypes) {
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        overlayType,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = targetGravity
                        x = targetX
                        y = targetY
                    }
                    try {
                        windowManager?.addView(view, params)
                        addedParams = params
                        break
                    } catch (e: Exception) {
                        Log.w("FloatingBtn", "addView failed for type=$overlayType: ${e.message}")
                    }
                }

                if (addedParams != null) {
                    overlayView = view
                    layoutParams = addedParams
                    isShowing = true
                } else {
                    Log.w("FloatingBtn", "All overlay types failed for pkg=$sourcePackage")
                    overlayView = null
                    layoutParams = null
                    isShowing = false
                }
            } catch (e: Exception) {
                Log.w("FloatingBtn", "Failed to inflate/show overlay: ${e.message}")
                overlayView = null
                layoutParams = null
                isShowing = false
            }
        }
    }

    fun hide() {
        runOnMain {
            if (!isShowing) return@runOnMain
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
            layoutParams = null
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
        if (onTapOverride != null) {
            onTapOverride.invoke()
            return
        }
        val clipboardUrl = readClipboardUrl()
        if (VideoFormatFetcher.isValidWebUrl(clipboardUrl)) {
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
