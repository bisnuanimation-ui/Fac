package com.localdownloader.app

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Best-effort AccessibilityService that shows the small stationary floating download button
 * ONLY when:
 *  - The foreground app is enabled in ConnectedAppsPrefs
 *  - A video/media context appears active
 *  - The user has NOT scrolled down into comments/recommendations/feed
 *
 * Uses safe debouncing and lightweight node cue matching (no fragile hardcoded view indices).
 */
class SmartVideoAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var overlayManager: FloatingButtonOverlayManager? = null

    private var activePackage: String = ""
    private var isScrolledDown: Boolean = false
    private var lastEvaluateAtMs: Long = 0L
    private var pendingAnchorX: Int? = null
    private var pendingAnchorY: Int? = null
    private var consecutiveMissCount: Int = 0
    private var isButtonLogicalVisible: Boolean = false

    private val hideRunnable = Runnable {
        isButtonLogicalVisible = false
        overlayManager?.hide()
    }
    private val showRunnable = Runnable {
        if (activePackage.isNotBlank() &&
            ConnectedAppsPrefs.isFeatureEnabled(this) &&
            ConnectedAppsPrefs.isPackageEnabled(this, activePackage) &&
            !isScrolledDown
        ) {
            isButtonLogicalVisible = true
            overlayManager?.show(activePackage, pendingAnchorX, pendingAnchorY)
        }
    }
    private val heartbeatRunnable: Runnable = object : Runnable {
        override fun run() {
            if (activePackage.isNotBlank() &&
                activePackage != packageName &&
                ConnectedAppsPrefs.isFeatureEnabled(this@SmartVideoAccessibilityService) &&
                ConnectedAppsPrefs.isPackageEnabled(this@SmartVideoAccessibilityService, activePackage)
            ) {
                evaluateVideoContext(force = false)
                handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceConnected = true
        // Pass Service context (not applicationContext) so TYPE_ACCESSIBILITY_OVERLAY is authorized
        overlayManager = FloatingButtonOverlayManager(this)
        try {
            val currentPkg = rootInActiveWindow?.packageName?.toString().orEmpty()
            if (currentPkg.isNotBlank() && ConnectedAppsPrefs.isPackageEnabled(this, currentPkg)) {
                activePackage = currentPkg
                evaluateVideoContext(force = true)
                startHeartbeat()
            }
        } catch (_: Exception) {
        }
    }

    private fun startHeartbeat() {
        handler.removeCallbacks(heartbeatRunnable)
        handler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
    }

    private fun stopHeartbeat() {
        handler.removeCallbacks(heartbeatRunnable)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank()) return

        // Ignore system overlays & keyboards so they never wipe activePackage or hide the button
        if (pkg == "com.android.systemui" ||
            pkg.contains("inputmethod", ignoreCase = true) ||
            pkg.contains("gboard", ignoreCase = true) ||
            pkg.contains("keyboard", ignoreCase = true)
        ) {
            return
        }

        if (pkg == packageName) {
            stopHeartbeat()
            scheduleHide(0L)
            return
        }

        if (!ConnectedAppsPrefs.isFeatureEnabled(this)) {
            stopHeartbeat()
            scheduleHide(0L)
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (pkg != activePackage) {
                    activePackage = pkg
                    isScrolledDown = false
                    pendingAnchorX = null
                    pendingAnchorY = null
                    consecutiveMissCount = 0
                }
                if (!ConnectedAppsPrefs.isPackageEnabled(this, activePackage)) {
                    stopHeartbeat()
                    scheduleHide(0L)
                    return
                }
                evaluateVideoContext(force = true)
                startHeartbeat()
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (!ConnectedAppsPrefs.isPackageEnabled(this, pkg)) return
                activePackage = pkg
                handleScrollEvent(event)
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (!ConnectedAppsPrefs.isPackageEnabled(this, pkg)) return
                activePackage = pkg
                val now = System.currentTimeMillis()
                if (now - lastEvaluateAtMs >= CONTENT_EVAL_THROTTLE_MS) {
                    evaluateVideoContext(force = false)
                }
            }
        }
    }

    private fun handleScrollEvent(event: AccessibilityEvent) {
        val deltaY = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            event.scrollDeltaY
        } else {
            0
        }
        val deltaX = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            event.scrollDeltaX
        } else {
            0
        }

        // Ignore horizontal carousels / action-bar chip scrolls
        if (deltaX != 0 && kotlin.math.abs(deltaX) > kotlin.math.abs(deltaY)) {
            return
        }

        when {
            deltaY > SCROLL_HIDE_THRESHOLD_PX -> {
                // User scrolled down toward comments / recommendations
                isScrolledDown = true
                scheduleHide(DEBOUNCE_HIDE_MS)
            }
            deltaY < -SCROLL_SHOW_THRESHOLD_PX -> {
                // User scrolled back up toward video / action bar
                isScrolledDown = false
                evaluateVideoContext(force = true)
            }
            deltaY >= 0 && event.scrollY > SCROLL_ABSOLUTE_HIDE_PX -> {
                isScrolledDown = true
                scheduleHide(DEBOUNCE_HIDE_MS)
            }
            event.fromIndex == 0 && event.scrollY in 0..40 -> {
                isScrolledDown = false
                evaluateVideoContext(force = false)
            }
        }
    }

    private fun evaluateVideoContext(force: Boolean) {
        if (!force && isScrolledDown && activePackage != YOUTUBE_PKG) return
        lastEvaluateAtMs = System.currentTimeMillis()

        val root = findActiveAppRoot()

        if (root == null) {
            // Transient null root during YouTube animation/buffering — do NOT hide/blink!
            if (force && ConnectedAppsPrefs.isPackageEnabled(this, activePackage)) {
                handler.postDelayed({ evaluateVideoContext(force = false) }, 450L)
            }
            return
        }

        val isYouTube = activePackage == YOUTUBE_PKG
        val likeRect = if (isYouTube) {
            findYouTubeLikeButtonBounds(root)
        } else {
            null
        }

        if (isYouTube) {
            // Strictly show ONLY when YouTube's Like button is visibly on screen.
            // Position directly to the LEFT of the Like icon (between Subscribe and Like).
            if (likeRect != null) {
                isScrolledDown = false
                consecutiveMissCount = 0
                val density = resources.displayMetrics.density
                val btnSizePx = (32 * density).toInt()
                val gapPx = (3 * density).toInt()
                pendingAnchorX = (likeRect.left - btnSizePx - gapPx).coerceAtLeast(8)
                pendingAnchorY = likeRect.centerY() - (btnSizePx / 2)
                scheduleShow(if (isButtonLogicalVisible) 0L else DEBOUNCE_SHOW_MS)
            } else {
                consecutiveMissCount++
                if (isScrolledDown || consecutiveMissCount >= 2) {
                    scheduleHide(0L)
                }
            }
            return
        }

        val mediaActive = isAudioPlaying()
        val hasVideoCue = containsVideoPlayerCue(root)

        if (hasVideoCue || (mediaActive && !isScrolledDown)) {
            consecutiveMissCount = 0
            pendingAnchorX = null
            pendingAnchorY = null
            scheduleShow(if (isButtonLogicalVisible) 0L else DEBOUNCE_SHOW_MS)
        } else {
            consecutiveMissCount++
            if (consecutiveMissCount >= MISS_HIDE_THRESHOLD) {
                pendingAnchorX = null
                pendingAnchorY = null
                scheduleHide(DEBOUNCE_HIDE_MS)
            }
        }
    }

    private fun findActiveAppRoot(): AccessibilityNodeInfo? {
        try {
            val active = rootInActiveWindow
            if (active != null) return active
        } catch (_: Exception) {
        }
        return try {
            val list = windows ?: return null
            for (win in list) {
                val root = win.root ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg == activePackage) return root
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Best-effort bounded BFS lookup for YouTube's Like button bounds so we can float the
     * download button directly above it. Rejects non-button text rows like "5K likes".
     */
    private fun findYouTubeLikeButtonBounds(root: AccessibilityNodeInfo): android.graphics.Rect? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var visited = 0
        val screenH = resources.displayMetrics.heightPixels
        val screenW = resources.displayMetrics.widthPixels

        while (queue.isNotEmpty() && visited < MAX_NODES_VISITED) {
            val (node, depth) = queue.removeFirst()
            visited++

            val desc = node.contentDescription?.toString()?.lowercase()?.trim().orEmpty()
            val text = node.text?.toString()?.lowercase()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()
            val isDislike = desc.contains("dislike") || viewId.contains("dislike")
            val isViewsOrMetadata = desc.contains("views") || text.contains("views") || desc.contains("ago")
            val isLikeNode = !isDislike && !isViewsOrMetadata && (
                desc.contains("like this video") ||
                    desc.contains("i like this") ||
                    desc.contains("unlike") ||
                    desc == "like" ||
                    desc.startsWith("like,") ||
                    desc.startsWith("like ") ||
                    viewId.contains("like_button") ||
                    viewId.contains("segmented_like") ||
                    viewId.contains("thumbs_up") ||
                    (node.isClickable && text == "like")
                )

            if (isLikeNode) {
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                val validSize = rect.width() in 24..(screenW / 2) && rect.height() in 24..220
                val validPos = rect.top in 160..(screenH - 120) && rect.centerX() > (screenW / 5)
                if (validSize && validPos) {
                    return rect
                }
            }

            if (depth >= MAX_SEARCH_DEPTH) continue
            val count = node.childCount.coerceAtMost(MAX_CHILDREN_PER_NODE)
            for (i in 0 until count) {
                val child = try {
                    node.getChild(i)
                } catch (_: Exception) {
                    null
                } ?: continue
                queue.add(child to (depth + 1))
            }
        }
        return null
    }

    private fun isAudioPlaying(): Boolean {
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.isMusicActive == true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Best-effort bounded BFS looking for common media/video player cues across
     * YouTube, Facebook Reels/Watch, TikTok, and Instagram Reels.
     */
    private fun containsVideoPlayerCue(root: AccessibilityNodeInfo): Boolean {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var visited = 0

        while (queue.isNotEmpty() && visited < MAX_NODES_VISITED) {
            val (node, depth) = queue.removeFirst()
            visited++

            val cls = node.className?.toString()?.lowercase().orEmpty()
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()
            val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
            val text = node.text?.toString()?.lowercase().orEmpty()

            val isCueMatch =
                cls.contains("player") ||
                    cls.contains("videoview") ||
                    cls.contains("surfaceview") ||
                    cls.contains("textureview") ||
                    cls.contains("seekbar") ||
                    cls.contains("exoplayer") ||
                    viewId.contains("player") ||
                    viewId.contains("reel") ||
                    viewId.contains("shorts") ||
                    viewId.contains("seekbar") ||
                    viewId.contains("video_container") ||
                    viewId.contains("watch_player") ||
                    viewId.contains("clips_video") ||
                    viewId.contains("video_view") ||
                    desc.contains("pause video") ||
                    desc.contains("play video") ||
                    desc.contains("mute") ||
                    desc.contains("unmute") ||
                    desc.contains("full screen") ||
                    desc.contains("fullscreen") ||
                    desc.contains("enter fullscreen") ||
                    desc.contains("captions") ||
                    desc.contains("audio is") ||
                    text.contains("subscribe") ||
                    text.contains("remix")

            if (isCueMatch) return true

            if (depth >= MAX_SEARCH_DEPTH) continue
            val count = node.childCount.coerceAtMost(MAX_CHILDREN_PER_NODE)
            for (i in 0 until count) {
                val child = try {
                    node.getChild(i)
                } catch (_: Exception) {
                    null
                } ?: continue
                queue.add(child to (depth + 1))
            }
        }
        return false
    }

    private fun scheduleShow(delayMs: Long) {
        handler.removeCallbacks(hideRunnable)
        if (delayMs <= 0L) {
            if (activePackage.isNotBlank() &&
                ConnectedAppsPrefs.isFeatureEnabled(this) &&
                ConnectedAppsPrefs.isPackageEnabled(this, activePackage) &&
                !isScrolledDown
            ) {
                isButtonLogicalVisible = true
                overlayManager?.show(activePackage, pendingAnchorX, pendingAnchorY)
            }
            return
        }
        handler.removeCallbacks(showRunnable)
        handler.postDelayed(showRunnable, delayMs)
    }

    private fun scheduleHide(delayMs: Long) {
        handler.removeCallbacks(showRunnable)
        handler.removeCallbacks(hideRunnable)
        if (delayMs <= 0L) {
            isButtonLogicalVisible = false
            pendingAnchorX = null
            pendingAnchorY = null
            consecutiveMissCount = 0
            overlayManager?.hide()
        } else {
            handler.postDelayed(hideRunnable, delayMs)
        }
    }

    override fun onInterrupt() {
        stopHeartbeat()
        scheduleHide(0L)
    }

    override fun onDestroy() {
        isServiceConnected = false
        stopHeartbeat()
        handler.removeCallbacksAndMessages(null)
        overlayManager?.destroy()
        overlayManager = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var isServiceConnected: Boolean = false

        private const val YOUTUBE_PKG = "com.google.android.youtube"
        private const val CONTENT_EVAL_THROTTLE_MS = 650L
        private const val HEARTBEAT_INTERVAL_MS = 1800L
        private const val DEBOUNCE_SHOW_MS = 160L
        private const val DEBOUNCE_HIDE_MS = 1200L
        private const val MISS_HIDE_THRESHOLD = 3
        private const val SCROLL_HIDE_THRESHOLD_PX = 140
        private const val SCROLL_SHOW_THRESHOLD_PX = 60
        private const val SCROLL_ABSOLUTE_HIDE_PX = 500
        private const val MAX_SEARCH_DEPTH = 18
        private const val MAX_CHILDREN_PER_NODE = 40
        private const val MAX_NODES_VISITED = 1400
    }
}
