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
 * YouTube & Facebook AccessibilityService (TikTok intentionally excluded):
 *  - YouTube: compact floating button strictly in the Subscribe-right / Like-left gap (unchanged).
 *  - Facebook Reels: compact floating button anchored next to the bottom-right three-dot (...)
 *    menu / sound button; tapping opens three-dot (or Share) -> Copy link -> ShareOverlayActivity.
 *  - Stays solidly visible for 20 full seconds (NO blinking, NO early miss-hide!).
 *  - Re-appears automatically when scrolling to a new video/Reel.
 */
class SmartVideoAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var overlayManager: FloatingButtonOverlayManager? = null

    private var activeAppPkg: String? = null
    private var isScrolledDown: Boolean = false
    private var isButtonVisible: Boolean = false
    private var autoHideDismissedForCurrentVideo: Boolean = false
    private var isCapturingLink: Boolean = false
    private var lastEvaluateAtMs: Long = 0L
    private var lockedAnchorX: Int? = null
    private var lockedAnchorY: Int? = null

    private val delayedRetryRunnable = Runnable { evaluateActiveApp() }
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
            if (isSupportedPackage(currentPkg) && isAllowed(currentPkg)) {
                activeAppPkg = currentPkg
                evaluateActiveApp()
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

        // Strictly YouTube & Facebook only (TikTok excluded) — ignore transient GMS/WebView/ad helper windows,
        // and only hide when the actual active foreground window has left both supported apps.
        if (!isSupportedPackage(pkg)) {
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
                if (realActivePkg != null && !isSupportedPackage(realActivePkg)) {
                    activeAppPkg = null
                    isScrolledDown = false
                    hideImmediately()
                }
            }
            return
        }

        if (!isAllowed(pkg)) {
            if (activeAppPkg == pkg) hideImmediately()
            return
        }

        if (activeAppPkg != pkg) {
            activeAppPkg = pkg
            isScrolledDown = false
            autoHideDismissedForCurrentVideo = false
            hideImmediately()
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (isCapturingLink) return
                isScrolledDown = false
                autoHideDismissedForCurrentVideo = false
                evaluateActiveApp()
                handler.removeCallbacks(delayedRetryRunnable)
                handler.postDelayed(delayedRetryRunnable, 120L)
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (isCapturingLink) return
                handleScrollEvent(event)
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (isCapturingLink) return
                val now = System.currentTimeMillis()
                val throttle = if (isFacebookPackage(pkg)) FB_EVAL_THROTTLE_MS else EVAL_THROTTLE_MS
                if (now - lastEvaluateAtMs >= throttle) {
                    evaluateActiveApp()
                }
            }
        }
    }

    private fun handleScrollEvent(event: AccessibilityEvent) {
        val pkg = activeAppPkg ?: return
        val deltaY = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) event.scrollDeltaY else 0
        val deltaX = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) event.scrollDeltaX else 0

        // Ignore horizontal carousels / action-bar chip scrolls
        if (deltaX != 0 && kotlin.math.abs(deltaX) > kotlin.math.abs(deltaY)) return

        // Facebook: immediately re-evaluate on scroll so the button snaps fast to the active playing video or hides on static posts
        if (isFacebookPackage(pkg)) {
            if (kotlin.math.abs(deltaY) > FB_REEL_SWIPE_THRESHOLD_PX) {
                isScrolledDown = false
                autoHideDismissedForCurrentVideo = false
                handler.removeCallbacks(autoHideRunnable)
                evaluateActiveApp()
                handler.removeCallbacks(delayedRetryRunnable)
                handler.postDelayed(delayedRetryRunnable, 90L)
            } else {
                evaluateActiveApp()
            }
            return
        }

        // YouTube scroll handling (100% unchanged)
        when {
            deltaY > SCROLL_HIDE_THRESHOLD_PX -> {
                // Verify the Subscribe/Like row actually scrolled off screen before hiding
                // so auto-scrolling comment previews or ads inside YouTube never cause blinking!
                val root = findAppRoot(YOUTUBE_PKG) ?: return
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
                evaluateActiveApp()
            }
            event.fromIndex == 0 && event.scrollY in 0..40 -> {
                isScrolledDown = false
                autoHideDismissedForCurrentVideo = false
                evaluateActiveApp()
            }
        }
    }

    private fun evaluateActiveApp() {
        val pkg = activeAppPkg
        if (pkg == null || !isAllowed(pkg)) {
            hideImmediately()
            return
        }
        val isFb = isFacebookPackage(pkg)
        if (!isFb && (isScrolledDown || autoHideDismissedForCurrentVideo)) return

        lastEvaluateAtMs = System.currentTimeMillis()
        val root = findAppRoot(pkg)
        if (root == null) {
            if (isFb) hideImmediately()
            return
        }

        val density = resources.displayMetrics.density
        val btnSizePx = (32 * density).toInt()
        val gapPx = (4 * density).toInt()
        val screenW = resources.displayMetrics.widthPixels

        val anchor = if (isFb) {
            findFacebookAnchor(root, btnSizePx, gapPx, screenW)
        } else {
            findActionBarAnchor(root, btnSizePx, gapPx, screenW)
        }

        if (anchor == null) {
            // For Facebook: if no video is playing on screen, hide button immediately!
            if (isFb) {
                autoHideDismissedForCurrentVideo = false
                hideImmediately()
            }
            return
        }

        if (isFb && autoHideDismissedForCurrentVideo) {
            // If scrolled to a noticeably different vertical video position, wake it back up right away
            val prevY = lockedAnchorY
            if (prevY != null && kotlin.math.abs(prevY - anchor.second) > FB_NEW_VIDEO_SHIFT_PX) {
                autoHideDismissedForCurrentVideo = false
            } else {
                return
            }
        }

        val (newX, newY) = anchor
        val deadzone = if (isFb) FB_ANCHOR_DEADZONE_PX else ANCHOR_DEADZONE_PX

        if (!isButtonVisible) {
            lockedAnchorX = newX
            lockedAnchorY = newY
            isButtonVisible = true
            overlayManager?.show(pkg, newX, newY)
            // Stay solidly visible for 20 full seconds per video, then hide automatically
            handler.removeCallbacks(autoHideRunnable)
            handler.postDelayed(autoHideRunnable, AUTO_HIDE_MS)
        } else {
            val prevX = lockedAnchorX ?: newX
            val prevY = lockedAnchorY ?: newY
            if (kotlin.math.abs(prevX - newX) > deadzone ||
                kotlin.math.abs(prevY - newY) > deadzone
            ) {
                lockedAnchorX = newX
                lockedAnchorY = newY
                overlayManager?.show(pkg, newX, newY)
            }
        }
    }

    /**
     * One-tap flow:
     *  - YouTube: tries clipboard YT URL first, else Share -> Copy link (unchanged).
     *  - Facebook: tries clipboard FB URL first, else Three-dot (...) menu -> Copy link
     *    (matching user's screen recording), with Share -> Copy link fallback.
     */
    private fun onFloatingButtonTapped() {
        val pkg = activeAppPkg ?: YOUTUBE_PKG
        val isFb = isFacebookPackage(pkg)
        val existingUrl = readClipboardUrl()
        if ((!isFb && isYouTubeUrl(existingUrl)) || (isFb && isFacebookUrl(existingUrl))) {
            openResolutionSheet(existingUrl)
            return
        }

        val root = findAppRoot(pkg)
        val triggerNode = if (isFb) {
            root?.let { findFacebookMoreButton(it) ?: findShareButton(it) }
        } else {
            root?.let { findShareButton(it) }
        }

        if (triggerNode == null) {
            Toast.makeText(
                this,
                if (isFb) "Tap ⋮ or Share → Copy link." else "Tap Share → Copy link or Share → local downloader.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        isCapturingLink = true
        val clickedTrigger = triggerNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clickedTrigger) {
            isCapturingLink = false
            Toast.makeText(
                this,
                if (isFb) "Tap ⋮ → Copy link to download." else "Tap Share → local downloader to pick resolution.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        // Wait briefly for the menu/share sheet to open, tap "Copy link", then launch sheet
        handler.postDelayed({ attemptCopyLinkFromShareSheet(pkg = pkg, attemptsLeft = 6) }, 180L)
    }

    private fun attemptCopyLinkFromShareSheet(pkg: String, attemptsLeft: Int) {
        val root = findAppRoot(pkg)
        val copyNode = root?.let { findCopyLinkNode(it) }
        if (copyNode != null && copyNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            handler.postDelayed({
                isCapturingLink = false
                // Launch ShareOverlayActivity in the foreground so Android 13 allows
                // reading the newly copied URL from the clipboard with zero restriction!
                openResolutionSheet(videoUrl = null, readFromClipboard = true)
            }, 140L)
            return
        }

        if (attemptsLeft > 1) {
            handler.postDelayed({ attemptCopyLinkFromShareSheet(pkg = pkg, attemptsLeft = attemptsLeft - 1) }, 140L)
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

    private fun isFacebookUrl(url: String): Boolean {
        return VideoFormatFetcher.isValidWebUrl(url) &&
            (url.contains("facebook.com", ignoreCase = true) ||
                url.contains("fb.watch", ignoreCase = true) ||
                url.contains("fb.com", ignoreCase = true))
    }

    private fun findAppRoot(targetPkg: String): AccessibilityNodeInfo? {
        try {
            val active = rootInActiveWindow
            if (active != null && active.packageName?.toString() == targetPkg) {
                return active
            }
        } catch (_: Exception) {
        }
        return try {
            val list = windows ?: return null
            for (win in list) {
                val r = win.root ?: continue
                if (r.packageName?.toString() == targetPkg) return r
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

    /**
     * Strict Facebook active-video detector & anchor:
     *  ONLY shows the floating button when active video/Reels playback UI is actually present
     *  on screen (mute/unmute sound toggle, video scrubber/SeekBar, pause/play video,
     *  fullscreen toggle, or Reels/Groot video player container).
     *  Never matches static text/photo posts before a video plays!
     */
    private fun findFacebookAnchor(
        root: AccessibilityNodeInfo,
        btnSizePx: Int,
        gapPx: Int,
        screenW: Int
    ): Pair<Int, Int>? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var visited = 0
        val screenH = resources.displayMetrics.heightPixels

        val audioActive = try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            am?.isMusicActive == true
        } catch (_: Exception) {
            false
        }

        var hasVideoEvidence = false
        var soundRect: Rect? = null
        var moreReelsRect: Rect? = null
        var fullscreenRect: Rect? = null
        var videoPlayerRect: Rect? = null

        while (queue.isNotEmpty() && visited < FB_MAX_NODES_VISITED) {
            val (node, depth) = queue.removeFirst()
            visited++

            val desc = node.contentDescription?.toString()?.lowercase()?.trim().orEmpty()
            val text = node.text?.toString()?.lowercase()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()
            val cls = node.className?.toString()?.lowercase().orEmpty()

            // 1. Check strict video-player evidence (photo/text posts do not have these)
            val isSoundNode =
                desc.contains("mute") ||
                    desc.contains("unmute") ||
                    desc.contains("turn off sound") ||
                    desc.contains("turn on sound") ||
                    desc.contains("sound") ||
                    desc.contains("volume") ||
                    viewId.contains("mute") ||
                    viewId.contains("audio_toggle")

            val isSeekOrPlayer =
                cls.contains("seekbar") ||
                    viewId.contains("seekbar") ||
                    viewId.contains("scrubber") ||
                    viewId.contains("video_progress") ||
                    viewId.contains("video_player") ||
                    viewId.contains("reels") ||
                    viewId.contains("groot") ||
                    viewId.contains("video_controls") ||
                    viewId.contains("playback")

            val isVideoControlText =
                desc.contains("pause video") ||
                    desc.contains("play video") ||
                    desc == "pause" ||
                    desc.contains("double tap to pause") ||
                    desc.contains("tap to pause") ||
                    desc.contains("full screen") ||
                    desc.contains("fullscreen") ||
                    desc.contains("video settings") ||
                    desc.contains("watch in full screen") ||
                    desc.contains("reel")

            if (isSoundNode || isSeekOrPlayer || isVideoControlText) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 16 && r.height() > 16 && r.bottom > 100 && r.top < screenH - 30) {
                    hasVideoEvidence = true
                    if (isSeekOrPlayer && r.width() > screenW / 2 && r.height() > 180) {
                        videoPlayerRect = r
                    }
                    if (desc.contains("full screen") || desc.contains("fullscreen") || viewId.contains("fullscreen")) {
                        if (r.centerX() > screenW * 0.55f && r.width() in 20..220 && r.height() in 20..220) {
                            fullscreenRect = r
                        }
                    }
                }
            }

            // 2. Capture bottom-right sound button (preferred anchor on feed/watch & reels)
            if (isSoundNode && soundRect == null) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val validSize = rect.width() in 18..220 && rect.height() in 18..220
                val validPos = rect.centerX() > (screenW * 0.55f) && rect.top in (screenH * 0.14f).toInt()..(screenH - 30)
                if (validSize && validPos) {
                    soundRect = rect
                    hasVideoEvidence = true
                }
            }

            // 3. Capture Reels bottom-right three-dot (...) menu button
            if (moreReelsRect == null) {
                val isMore =
                    desc.contains("more options") ||
                        desc.contains("more actions") ||
                        desc == "more" ||
                        desc == "menu" ||
                        text == "more" ||
                        viewId.contains("more_options") ||
                        viewId.contains("overflow") ||
                        viewId.contains("menu_button")
                if (isMore) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    val validSize = rect.width() in 20..220 && rect.height() in 20..220
                    val validPos = rect.centerX() > (screenW * 0.65f) && rect.top in (screenH * 0.52f).toInt()..(screenH - 40)
                    if (validSize && validPos) {
                        moreReelsRect = rect
                    }
                }
            }

            if (hasVideoEvidence && soundRect != null && moreReelsRect != null) break

            if (depth >= MAX_SEARCH_DEPTH) continue
            val count = node.childCount.coerceAtMost(MAX_CHILDREN_PER_NODE)
            for (i in 0 until count) {
                val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
                queue.add(child to (depth + 1))
            }
        }

        // Strict guard: NEVER appear before an actual Facebook video is active/playing!
        val videoPlayingNow = hasVideoEvidence || (audioActive && (videoPlayerRect != null || moreReelsRect != null))
        if (!videoPlayingNow) return null

        val target = moreReelsRect ?: soundRect ?: fullscreenRect
        if (target != null) {
            val x = (target.left - btnSizePx - gapPx).coerceIn(8, (screenW - btnSizePx - 8).coerceAtLeast(8))
            val y = (target.centerY() - (btnSizePx / 2)).coerceIn(80, (screenH - btnSizePx - 60).coerceAtLeast(80))
            return x to y
        }

        val player = videoPlayerRect ?: return null
        val x = (player.right - btnSizePx - (14 * resources.displayMetrics.density).toInt())
            .coerceIn(8, (screenW - btnSizePx - 8).coerceAtLeast(8))
        val y = (player.bottom - btnSizePx - (14 * resources.displayMetrics.density).toInt())
            .coerceIn(80, (screenH - btnSizePx - 60).coerceAtLeast(80))
        return x to y
    }

    private fun findFacebookMoreButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var visited = 0
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        while (queue.isNotEmpty() && visited < MAX_NODES_VISITED) {
            val (node, depth) = queue.removeFirst()
            visited++
            val desc = node.contentDescription?.toString()?.lowercase()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()
            val isMore =
                desc.contains("more options") ||
                    desc.contains("more actions") ||
                    desc == "more" ||
                    desc == "menu" ||
                    viewId.contains("more_options") ||
                    viewId.contains("overflow")
            if (isMore) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.centerX() > (screenW * 0.65f) && rect.top > (screenH * 0.45f)) {
                    var current: AccessibilityNodeInfo? = node
                    while (current != null && !current.isClickable) {
                        current = current.parent
                    }
                    return current ?: node
                }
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

    private fun isSupportedPackage(pkg: String): Boolean {
        return pkg == YOUTUBE_PKG || isFacebookPackage(pkg)
    }

    private fun isFacebookPackage(pkg: String): Boolean {
        return pkg == FACEBOOK_PKG || pkg == FACEBOOK_LITE_PKG
    }

    private fun isAllowed(pkg: String): Boolean {
        return ConnectedAppsPrefs.isFeatureEnabled(this) &&
            ConnectedAppsPrefs.isPackageEnabled(this, pkg)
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
        private const val FACEBOOK_PKG = ConnectedAppsPrefs.FACEBOOK_PACKAGE
        private const val FACEBOOK_LITE_PKG = ConnectedAppsPrefs.FACEBOOK_LITE_PACKAGE
        private const val EVAL_THROTTLE_MS = 350L
        private const val FB_EVAL_THROTTLE_MS = 100L
        private const val AUTO_HIDE_MS = 20_000L
        private const val ANCHOR_DEADZONE_PX = 40
        private const val FB_ANCHOR_DEADZONE_PX = 10
        private const val FB_NEW_VIDEO_SHIFT_PX = 140
        private const val SCROLL_HIDE_THRESHOLD_PX = 240
        private const val SCROLL_SHOW_THRESHOLD_PX = 60
        private const val FB_REEL_SWIPE_THRESHOLD_PX = 60
        private const val MAX_SEARCH_DEPTH = 26
        private const val MAX_CHILDREN_PER_NODE = 40
        private const val MAX_NODES_VISITED = 2000
        private const val FB_MAX_NODES_VISITED = 1400
    }
}
