package com.localdownloader.app

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton

/**
 * Optional in-app Google/YouTube sign-in WebView so users whose carrier/Wi-Fi IP
 * is flagged by YouTube's bot check can sign in once and download reliably.
 */
class YouTubeLoginActivity : AppCompatActivity() {

    private var webView: WebView? = null
    private var completed = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val density = resources.displayMetrics.density
        val pad = (14 * density).toInt()
        val inkPrimary = ContextCompat.getColor(this, R.color.ink_primary)
        val bgCanvas = ContextCompat.getColor(this, R.color.bg_canvas)
        val bgSurface = ContextCompat.getColor(this, R.color.bg_surface)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgCanvas)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(bgSurface)
            setPadding(pad, (10 * density).toInt(), pad, (10 * density).toInt())
        }

        val titleView = TextView(this).apply {
            text = "Sign in to YouTube (Fix Bot Check)"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(inkPrimary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnDone = MaterialButton(this).apply {
            text = "Save & Close"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(inkPrimary)
            setOnClickListener {
                if (YouTubeCookieStore.saveFromCookieManager(this@YouTubeLoginActivity)) {
                    Toast.makeText(
                        this@YouTubeLoginActivity,
                        "YouTube connected! You can download now.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                finish()
            }
        }

        topBar.addView(titleView)
        topBar.addView(btnDone)
        root.addView(topBar)

        val wv = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
        }
        webView = wv
        root.addView(wv)
        setContentView(root)

        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(wv, true)

        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!completed && url != null && url.contains("youtube.com", ignoreCase = true) &&
                    YouTubeCookieStore.hasWebViewAuthCookies()
                ) {
                    if (YouTubeCookieStore.saveFromCookieManager(this@YouTubeLoginActivity)) {
                        completed = true
                        Toast.makeText(
                            this@YouTubeLoginActivity,
                            "YouTube connected! IP bot check fixed.",
                            Toast.LENGTH_SHORT
                        ).show()
                        finish()
                    }
                }
            }
        }

        wv.loadUrl(
            "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fm.youtube.com"
        )
    }

    override fun onDestroy() {
        webView?.stopLoading()
        webView?.destroy()
        webView = null
        super.onDestroy()
    }
}
