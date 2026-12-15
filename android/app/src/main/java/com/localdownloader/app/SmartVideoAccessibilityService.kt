package com.localdownloader.app

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * YouTube-only AccessibilityService with a zero-blink state machine.
 *
 * Places the compact 28dp floating download button strictly in the gap between
 * YouTube's Subscribe button and Like button:
 *  1. Primary anchor: directly to the LEFT of the Like button.
 *  2. Reliable fallback: directly to the RIGHT of the Subscribe/Subscribed button
 *     (since YouTube's Litho UI sometimes omits Like's contentDescription).
 *
 * Hides immediately when leaving YouTube or scrolling down into comments/recommendations.
 */
class SmartVideoAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var overlayManager: FloatingButtonOverlayManager? = null

    private var inYouTube: Boolean = false
    private var isScrolledDown: Boolean = false
    private var isButtonVisible: Boolean = false
    private var autoHideDismissedForCurrentVideo: Boolean = false
    private var lastEvaluateAtMs: Long = 0L
    private var consecutiveMissCount: Int = 0
    private var lockedAnchorX: Int? = null
    private var lockedAnchorY: Int? = null

    private val delayedRetryRunnable = Runnable { evaluateYouTube() }
    private val autoHideRunnable = Runnable {
        autoHideDismissedForCurrentVideo = true
        hideImmediately()
    }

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
                autoHideDismissedForCurrentVideo = false
                consecutiveMissCount = 0
                evaluateYouTube()
                handler.removeCallbacks(delayedRetryRunnable)
                handler.postDelayed(delayedRetryRunnable, 450L)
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
                autoHideDismissedForCurrentVideo = false
                consecutiveMissCount = 0
                evaluateYouTube()
            }
            event.fromIndex == 0 && event.scrollY in 0..40 -> {
                isScrolledDown = false
                autoHideDismissedForCurrentVideo = false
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
        if (isScrolledDown || autoHideDismissedForCurrentVideo) return

        lastEvaluateAtMs = System.currentTimeMillis()
        val root = findYouTubeRoot() ?: return // Never hide on a transient null root frame

        val density = resources.displayMetrics.density
        val btnSizePx = (32 * density).toInt()
        val gapPx = (4 * density).toInt()
        val screenW = resources.displayMetrics.widthPixels

        val anchor = findActionBarAnchor(root, btnSizePx, gapPx, screenW)
        if (anchor != null) {
            consecutiveMissCount = 0
            val (newX, newY) = anchor
            val prevX = lockedAnchorX
            val prevY = lockedAnchorY
            val shouldMove = prevX == null || prevY == null ||
                kotlin.math.abs(prevX - newX) > ANCHOR_DEADZONE_PX ||
                kotlin.math.abs(prevY - newY) > ANCHOR_DEADZONE_PX

            if (!isButtonVisible) {
                lockedAnchorX = newX
                lockedAnchorY = newY
                isButtonVisible = true
                overlayManager?.show(YOUTUBE_PKG, newX, newY)
                // Stay visible for 10 seconds, then hide automatically so viewer is undisturbed
                handler.removeCallbacks(autoHideRunnable)
                handler.postDelayed(autoHideRunnable, AUTO_HIDE_MS)
            } else if (shouldMove) {
                lockedAnchorX = newX
                lockedAnchorY = newY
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
     * Single-pass bounded BFS looking for both:
     *  - YouTube's Like button (primary anchor: place our button to its LEFT)
     *  - YouTube's Subscribe / Subscribed button (fallback anchor: place our button to its RIGHT)
     */
    private fun findActionBarAnchor(
        root: AccessibilityNodeInfo,
        btnSizePx: Int,
        gapPx: Int,
        screenW: Int
    ): Pair<Int, Int>? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var visited = 0
        val screenH = resources.displayMetrics.heightPixels

        var likeRect: Rect? = null
        var subscribeRect: Rect? = null

        while (queue.isNotEmpty() && visited < MAX_NODES_VISITED) {
            val (node, depth) = queue.removeFirst()
            visited++

            val desc = node.contentDescription?.toString()?.lowercase()?.trim().orEmpty()
            val text = node.text?.toString()?.lowercase()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()
            val isDislike = desc.contains("dislike") || viewId.contains("dislike")
            val isMetadata = desc.contains("views") || text.contains("views") ||
                desc.contains("ago") || desc.contains("subscribers") || text.contains("subscribers")

            if (!isMetadata && !isDislike && likeRect == null) {
                val isLikeNode =
                    desc.contains("like this video") ||
                        desc.contains("i like this") ||
                        desc.contains("unlike") ||
                        desc == "like" ||
                        desc.startsWith("like,") ||
                        desc.startsWith("like ") ||
                        viewId.contains("like_button") ||
                        viewId.contains("segmented_like") ||
                        viewId.contains("thumbs_up") ||
                        text == "like"

                if (isLikeNode) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    val validSize = rect.width() in 18..(screenW / 2) && rect.height() in 18..260
                    val validPos = rect.top in 160..(screenH - 120) && rect.centerX() > (screenW / 5)
                    if (validSize && validPos) {
                        likeRect = rect
                    }
                }
            }

            if (!isMetadata && subscribeRect == null) {
                val isSubNode =
                    text == "subscribe" ||
                        text == "subscribed" ||
                        desc == "subscribe" ||
                        desc == "subscribed" ||
                        desc.startsWith("subscribe to ") ||
                        desc.startsWith("unsubscribe from ") ||
                        viewId.contains("subscribe_button")

                if (isSubNode) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    val validSize = rect.width() in 40..(screenW / 2) && rect.height() in 24..220
                    val validPos = rect.top in 160..(screenH - 120) && rect.left < (screenW / 2)
                    if (validSize && validPos) {
                        subscribeRect = rect
                    }
                }
            }

            if (subscribeRect != null && likeRect != null) break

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

        // Prefer right-of-Subscribe if both are found so it sits cleanly inside the red circle gap
        if (subscribeRect != null) {
            val x = (subscribeRect.right + gapPx).coerceIn(8, (screenW - btnSizePx - 8).coerceAtLeast(8))
            val y = subscribeRect.centerY() - (btnSizePx / 2)
            return x to y
        }
        if (likeRect != null) {
            val x = (likeRect.left - btnSizePx - gapPx).coerceAtLeast(8)
            val y = likeRect.centerY() - (btnSizePx / 2)
            return x to y
        }
        return null
    }

    private fun isAllowed(): Boolean {
        return ConnectedAppsPrefs.isFeatureEnabled(this) &&
            ConnectedAppsPrefs.isPackageEnabled(this, YOUTUBE_PKG)
    }

    private fun hideImmediately() {
        handler.removeCallbacks(delayedRetryRunnable)
        handler.removeCallbacks(autoHideRunnable)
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
        private const val AUTO_HIDE_MS = 10_000L
        private const val ANCHOR_DEADZONE_PX = 40
        private const val MISS_HIDE_THRESHOLD = 6
        private const val SCROLL_HIDE_THRESHOLD_PX = 120
        private const val SCROLL_SHOW_THRESHOLD_PX = 60
        private const val MAX_SEARCH_DEPTH = 26
        private const val MAX_CHILDREN_PER_NODE = 40
        private const val MAX_NODES_VISITED = 2000
    }
}
