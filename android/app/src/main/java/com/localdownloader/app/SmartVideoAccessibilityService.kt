package com.localdownloader.app

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * YouTube-only AccessibilityService with a zero-blink state machine.
 *
 * Shows the compact 28dp floating download button strictly to the LEFT of YouTube's
 * Like button (between Subscribe and Like). Hides immediately when:
 *  - Leaving YouTube
 *  - Scrolling down into comments / recommendations
 *  - Master or YouTube toggle is turned off
 */
class SmartVideoAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var overlayManager: FloatingButtonOverlayManager? = null

    private var inYouTube: Boolean = false
    private var isScrolledDown: Boolean = false
    private var isButtonVisible: Boolean = false
    private var lastEvaluateAtMs: Long = 0L
    private var consecutiveMissCount: Int = 0
    private var lockedAnchorX: Int? = null
    private var lockedAnchorY: Int? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceConnected = true
        overlayManager = FloatingButtonOverlayManager(this)
        try {
            val currentPkg = rootInActiveWindow?.packageName?.toString().orEmpty()
            if (currentPkg == YOUTUBE_PKG && isAllowed()) {
                inYouTube = true
                evaluateYouTube()
            }
        } catch (_: Exception) {
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank()) return

        // Ignore system status bar / keyboards so they never trigger hide/show flicker
        if (pkg == "com.android.systemui" ||
            pkg.contains("inputmethod", ignoreCase = true) ||
            pkg.contains("gboard", ignoreCase = true) ||
            pkg.contains("keyboard", ignoreCase = true)
        ) {
            return
        }

        // Strictly YouTube only — hide immediately for every other app
        if (pkg != YOUTUBE_PKG) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                inYouTube = false
                isScrolledDown = false
                hideImmediately()
            }
            return
        }

        if (!isAllowed()) {
            hideImmediately()
            return
        }

        inYouTube = true

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                isScrolledDown = false
                consecutiveMissCount = 0
                evaluateYouTube()
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                handleScrollEvent(event)
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val now = System.currentTimeMillis()
                if (now - lastEvaluateAtMs >= EVAL_THROTTLE_MS) {
                    evaluateYouTube()
                }
            }
        }
    }

    private fun handleScrollEvent(event: AccessibilityEvent) {
        val deltaY = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) event.scrollDeltaY else 0
        val deltaX = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) event.scrollDeltaX else 0

        // Ignore horizontal carousels / action-bar chip scrolls
        if (deltaX != 0 && kotlin.math.abs(deltaX) > kotlin.math.abs(deltaY)) return

        when {
            deltaY > SCROLL_HIDE_THRESHOLD_PX -> {
                isScrolledDown = true
                hideImmediately()
            }
            deltaY < -SCROLL_SHOW_THRESHOLD_PX -> {
                isScrolledDown = false
                consecutiveMissCount = 0
                evaluateYouTube()
            }
            event.fromIndex == 0 && event.scrollY in 0..40 -> {
                isScrolledDown = false
                consecutiveMissCount = 0
                evaluateYouTube()
            }
        }
    }

    private fun evaluateYouTube() {
        if (!inYouTube || !isAllowed()) {
            hideImmediately()
            return
        }
        if (isScrolledDown) return

        lastEvaluateAtMs = System.currentTimeMillis()
        val root = findYouTubeRoot() ?: return // Never hide on a transient null root frame

        val likeRect = findYouTubeLikeButtonBounds(root)
        if (likeRect != null) {
            consecutiveMissCount = 0
            val density = resources.displayMetrics.density
            val btnSizePx = (32 * density).toInt()
            val gapPx = (3 * density).toInt()
            val newX = (likeRect.left - btnSizePx - gapPx).coerceAtLeast(8)
            val newY = likeRect.centerY() - (btnSizePx / 2)

            val prevX = lockedAnchorX
            val prevY = lockedAnchorY
            val shouldMove = prevX == null || prevY == null ||
                kotlin.math.abs(prevX - newX) > ANCHOR_DEADZONE_PX ||
                kotlin.math.abs(prevY - newY) > ANCHOR_DEADZONE_PX

            if (!isButtonVisible || shouldMove) {
                lockedAnchorX = newX
                lockedAnchorY = newY
                isButtonVisible = true
                overlayManager?.show(YOUTUBE_PKG, newX, newY)
            }
        } else {
            // Only hide after several consecutive misses so video animations never cause blinking
            if (isButtonVisible) {
                consecutiveMissCount++
                if (consecutiveMissCount >= MISS_HIDE_THRESHOLD) {
                    hideImmediately()
                }
            }
        }
    }

    private fun findYouTubeRoot(): AccessibilityNodeInfo? {
        try {
            val active = rootInActiveWindow
            if (active != null && active.packageName?.toString() == YOUTUBE_PKG) {
                return active
            }
        } catch (_: Exception) {
        }
        return try {
            val list = windows ?: return null
            for (win in list) {
                val r = win.root ?: continue
                if (r.packageName?.toString() == YOUTUBE_PKG) return r
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Bounded BFS lookup for YouTube's Like button bounds.
     * Skips non-button metadata rows like "6.5K likes" and "dislike".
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
            val isMetadata = desc.contains("views") || text.contains("views") || desc.contains("ago")

            val isLikeNode = !isDislike && !isMetadata && (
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

    private fun isAllowed(): Boolean {
        return ConnectedAppsPrefs.isFeatureEnabled(this) &&
            ConnectedAppsPrefs.isPackageEnabled(this, YOUTUBE_PKG)
    }

    private fun hideImmediately() {
        isButtonVisible = false
        consecutiveMissCount = 0
        lockedAnchorX = null
        lockedAnchorY = null
        overlayManager?.hide()
    }

    override fun onInterrupt() {
        hideImmediately()
    }

    override fun onDestroy() {
        isServiceConnected = false
        handler.removeCallbacksAndMessages(null)
        overlayManager?.destroy()
        overlayManager = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        var isServiceConnected: Boolean = false

        private const val YOUTUBE_PKG = ConnectedAppsPrefs.YOUTUBE_PACKAGE
        private const val EVAL_THROTTLE_MS = 700L
        private const val ANCHOR_DEADZONE_PX = 40
        private const val MISS_HIDE_THRESHOLD = 6
        private const val SCROLL_HIDE_THRESHOLD_PX = 120
        private const val SCROLL_SHOW_THRESHOLD_PX = 60
        private const val MAX_SEARCH_DEPTH = 18
        private const val MAX_CHILDREN_PER_NODE = 40
        private const val MAX_NODES_VISITED = 1400
    }
}
