package com.localdownloader.app

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast

/**
 * YouTube-only AccessibilityService:
 *  - Shows the compact 28dp floating download button strictly in the gap between
 *    YouTube's Subscribe button and Like button.
 *  - Stays solidly visible for 20 full seconds (NO blinking, NO early miss-hide!).
 *  - Hides early ONLY when leaving YouTube or scrolling down into comments/recommendations.
 *  - Tapping the button grabs the current YouTube video link (via clipboard or automatic
 *    Share -> Copy link) and opens ShareOverlayActivity directly to pick video resolution
 *    and start downloading immediately.
 */
class SmartVideoAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var overlayManager: FloatingButtonOverlayManager? = null

    private var inYouTube: Boolean = false
    private var isScrolledDown: Boolean = false
    private var isButtonVisible: Boolean = false
    private var autoHideDismissedForCurrentVideo: Boolean = false
    private var isCapturingLink: Boolean = false
    private var lastEvaluateAtMs: Long = 0L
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
        overlayManager = FloatingButtonOverlayManager(this) {
            onFloatingButtonTapped()
        }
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

        // Strictly YouTube only — ignore transient GMS/WebView/ad helper windows,
        // and only hide when the actual active foreground window has left YouTube.
        if (pkg != YOUTUBE_PKG) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !isCapturingLink) {
                val isHelperWindow =
                    pkg.contains("gms", ignoreCase = true) ||
                        pkg.contains("webview", ignoreCase = true) ||
                        pkg.contains("adservices", ignoreCase = true) ||
                        pkg.contains("vending", ignoreCase = true)
                if (isHelperWindow) return

                val realActivePkg = try {
                    rootInActiveWindow?.packageName?.toString()
                } catch (_: Exception) {
                    null
                }
                if (realActivePkg != null && realActivePkg != YOUTUBE_PKG) {
                    inYouTube = false
                    isScrolledDown = false
                    hideImmediately()
                }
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
                if (isCapturingLink) return
                isScrolledDown = false
                autoHideDismissedForCurrentVideo = false
                evaluateYouTube()
                handler.removeCallbacks(delayedRetryRunnable)
                handler.postDelayed(delayedRetryRunnable, 450L)
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (isCapturingLink) return
                handleScrollEvent(event)
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (isCapturingLink) return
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
                // Verify the Subscribe/Like row actually scrolled off screen before hiding
                // so auto-scrolling comment previews or ads inside YouTube never cause blinking!
                val root = findYouTubeRoot() ?: return
                val density = resources.displayMetrics.density
                val anchor = findActionBarAnchor(
                    root,
                    (32 * density).toInt(),
                    (4 * density).toInt(),
                    resources.displayMetrics.widthPixels
                )
                if (anchor == null) {
                    isScrolledDown = true
                    hideImmediately()
                }
            }
            deltaY < -SCROLL_SHOW_THRESHOLD_PX -> {
                isScrolledDown = false
                autoHideDismissedForCurrentVideo = false
                evaluateYouTube()
            }
            event.fromIndex == 0 && event.scrollY in 0..40 -> {
                isScrolledDown = false
                autoHideDismissedForCurrentVideo = false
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

        // Once the button is already visible, KEEP IT ROCK-SOLID for the full 20 seconds!
        // Never hide early on a missed accessibility frame (that caused blinking).
        lastEvaluateAtMs = System.currentTimeMillis()
        val root = findYouTubeRoot() ?: return

        val density = resources.displayMetrics.density
        val btnSizePx = (32 * density).toInt()
        val gapPx = (4 * density).toInt()
        val screenW = resources.displayMetrics.widthPixels

        val anchor = findActionBarAnchor(root, btnSizePx, gapPx, screenW) ?: return
        val (newX, newY) = anchor

        if (!isButtonVisible) {
            lockedAnchorX = newX
            lockedAnchorY = newY
            isButtonVisible = true
            overlayManager?.show(YOUTUBE_PKG, newX, newY)
            // Stay solidly visible for 20 full seconds, then hide automatically
            handler.removeCallbacks(autoHideRunnable)
            handler.postDelayed(autoHideRunnable, AUTO_HIDE_MS)
        } else {
            // Only adjust position if the row moved significantly (e.g. Subscribe pill loaded in)
            val prevX = lockedAnchorX ?: newX
            val prevY = lockedAnchorY ?: newY
            if (kotlin.math.abs(prevX - newX) > ANCHOR_DEADZONE_PX ||
                kotlin.math.abs(prevY - newY) > ANCHOR_DEADZONE_PX
            ) {
                lockedAnchorX = newX
                lockedAnchorY = newY
                overlayManager?.show(YOUTUBE_PKG, newX, newY)
            }
        }
    }

    /**
     * One-tap flow: tries clipboard YouTube URL first; otherwise automatically clicks
     * YouTube's Share -> Copy link and launches ShareOverlayActivity immediately so the
     * user can pick a video resolution and start downloading right away.
     */
    private fun onFloatingButtonTapped() {
        val existingUrl = readClipboardUrl()
        if (isYouTubeUrl(existingUrl)) {
            openResolutionSheet(existingUrl)
            return
        }

        val root = findYouTubeRoot()
        val shareNode = root?.let { findShareButton(it) }
        if (shareNode == null) {
            Toast.makeText(
                this,
                "Tap Share → Copy link or Share → local downloader.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        isCapturingLink = true
        val clickedShare = shareNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clickedShare) {
            isCapturingLink = false
            Toast.makeText(
                this,
                "Tap Share → local downloader to pick resolution.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        // Wait briefly for YouTube's share sheet to open, tap "Copy link", then launch sheet
        handler.postDelayed({ attemptCopyLinkFromShareSheet(attemptsLeft = 4) }, 380L)
    }

    private fun attemptCopyLinkFromShareSheet(attemptsLeft: Int) {
        val root = findYouTubeRoot()
        val copyNode = root?.let { findCopyLinkNode(it) }
        if (copyNode != null && copyNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            handler.postDelayed({
                isCapturingLink = false
                // Launch ShareOverlayActivity in the foreground so Android 13 allows
                // reading the newly copied URL from the clipboard with zero restriction!
                openResolutionSheet(videoUrl = null, readFromClipboard = true)
            }, 300L)
            return
        }

        if (attemptsLeft > 1) {
            handler.postDelayed({ attemptCopyLinkFromShareSheet(attemptsLeft - 1) }, 260L)
        } else {
            isCapturingLink = false
            Toast.makeText(
                this,
                "Tap Copy link or Share → local downloader.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun openResolutionSheet(videoUrl: String?, readFromClipboard: Boolean = false) {
        hideImmediately()
        val intent = Intent(this, ShareOverlayActivity::class.java).apply {
            if (!videoUrl.isNullOrBlank()) {
                action = Intent.ACTION_SEND
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, videoUrl)
            }
            if (readFromClipboard) {
                putExtra(ShareOverlayActivity.EXTRA_READ_CLIPBOARD, true)
            }
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_NO_ANIMATION
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Could not open resolution picker.", Toast.LENGTH_SHORT).show()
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

    private fun isYouTubeUrl(url: String): Boolean {
        return VideoFormatFetcher.isValidWebUrl(url) &&
            (url.contains("youtube.com", ignoreCase = true) || url.contains("youtu.be", ignoreCase = true))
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

    private fun findShareButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES_VISITED) {
            val (node, depth) = queue.removeFirst()
            visited++
            val desc = node.contentDescription?.toString()?.lowercase()?.trim().orEmpty()
            val text = node.text?.toString()?.lowercase()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()
            val isShare =
                desc == "share" ||
                    desc.startsWith("share ") ||
                    text == "share" ||
                    viewId.contains("share_button")
            if (isShare && node.isClickable) return node
            if (depth >= MAX_SEARCH_DEPTH) continue
            val count = node.childCount.coerceAtMost(MAX_CHILDREN_PER_NODE)
            for (i in 0 until count) {
                val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                queue.add(child to (depth + 1))
            }
        }
        return null
    }

    private fun findCopyLinkNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < 600) {
            val (node, depth) = queue.removeFirst()
            visited++
            val desc = node.contentDescription?.toString()?.lowercase()?.trim().orEmpty()
            val text = node.text?.toString()?.lowercase()?.trim().orEmpty()
            if (desc.contains("copy link") || text.contains("copy link")) {
                var current: AccessibilityNodeInfo? = node
                while (current != null && !current.isClickable) {
                    current = current.parent
                }
                return current ?: node
            }
            if (depth >= MAX_SEARCH_DEPTH) continue
            val count = node.childCount.coerceAtMost(MAX_CHILDREN_PER_NODE)
            for (i in 0 until count) {
                val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                queue.add(child to (depth + 1))
            }
        }
        return null
    }

    /**
     * Single-pass bounded BFS looking for both:
     *  - YouTube's Subscribe / Subscribed button (preferred anchor: right edge -> red circle gap)
     *  - YouTube's Like button (fallback anchor: left edge)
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
        private const val AUTO_HIDE_MS = 20_000L
        private const val ANCHOR_DEADZONE_PX = 40
        private const val SCROLL_HIDE_THRESHOLD_PX = 240
        private const val SCROLL_SHOW_THRESHOLD_PX = 60
        private const val MAX_SEARCH_DEPTH = 26
        private const val MAX_CHILDREN_PER_NODE = 40
        private const val MAX_NODES_VISITED = 2000
    }
}
