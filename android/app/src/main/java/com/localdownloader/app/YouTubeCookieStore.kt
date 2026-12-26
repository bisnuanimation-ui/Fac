package com.localdownloader.app

import android.content.Context
import android.webkit.CookieManager
import java.io.File

/**
 * Stores real YouTube session cookies (Netscape format) on-device when the user
 * optionally connects their YouTube account via YouTubeLoginActivity, allowing
 * yt-dlp to bypass carrier-IP "Sign in to confirm you're not a bot" blocks.
 */
object YouTubeCookieStore {

    private const val COOKIE_FILE_NAME = "yt_cookies.txt"

    fun cookieFile(context: Context): File =
        File(context.applicationContext.filesDir, COOKIE_FILE_NAME)

    fun hasValidCookies(context: Context): Boolean {
        val f = cookieFile(context)
        if (!f.exists() || f.length() < 40L) return false
        return try {
            val content = f.readText()
            content.contains("SID") || content.contains("SAPISID") || content.contains("LOGIN_INFO")
        } catch (_: Exception) {
            false
        }
    }

    fun getCookiesFileIfValid(context: Context): File? {
        return if (hasValidCookies(context)) cookieFile(context) else null
    }

    /**
     * Copies saved YouTube cookies to an isolated temp file inside cacheDir/yt_cookies_tmp
     * (never inside a download job's media folder) before passing to yt-dlp, because yt-dlp
     * writes back to --cookies on exit and can corrupt or clear login tokens on 429/bot checks.
     */
    fun createWorkingCookieCopy(context: Context, scopeKey: String): File? {
        val src = getCookiesFileIfValid(context) ?: return null
        return try {
            val safeScope = scopeKey.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(32)
                .ifBlank { "default" }
            val isolatedDir = File(context.applicationContext.cacheDir, "yt_cookies_tmp/$safeScope")
            isolatedDir.mkdirs()
            val copy = File(isolatedDir, "session_work.txt")
            src.copyTo(copy, overwrite = true)
            copy
        } catch (_: Exception) {
            null
        }
    }

    fun createWorkingCookieCopy(context: Context, destDir: File): File? =
        createWorkingCookieCopy(context, destDir.name)

    fun cleanupWorkingCookieCopy(file: File?) {
        if (file == null) return
        try {
            val parent = file.parentFile
            file.delete()
            if (parent != null && parent.parentFile?.name == "yt_cookies_tmp") {
                parent.deleteRecursively()
            }
        } catch (_: Exception) {
        }
    }

    fun hasWebViewAuthCookies(): Boolean {
        val cm = try {
            CookieManager.getInstance()
        } catch (_: Exception) {
            return false
        }
        val ytCookies = cm.getCookie("https://www.youtube.com").orEmpty()
        val mobileCookies = cm.getCookie("https://m.youtube.com").orEmpty()
        val combined = "$ytCookies; $mobileCookies"
        return (combined.contains("SAPISID=") || combined.contains("__Secure-3PAPISID=")) &&
            (combined.contains("SID=") || combined.contains("__Secure-3PSID="))
    }

    fun saveFromCookieManager(context: Context): Boolean {
        val cm = try {
            CookieManager.getInstance()
        } catch (_: Exception) {
            return false
        }
        cm.flush()

        val targets = listOf(
            "https://www.youtube.com" to ".youtube.com",
            "https://m.youtube.com" to ".youtube.com",
            "https://consent.youtube.com" to ".youtube.com",
            "https://accounts.google.com" to ".google.com"
        )

        val seen = LinkedHashMap<String, Triple<String, String, String>>()
        for ((url, domain) in targets) {
            val raw = cm.getCookie(url).orEmpty()
            if (raw.isBlank()) continue
            for (part in raw.split(";")) {
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                val name = trimmed.substring(0, eq).trim()
                val value = trimmed.substring(eq + 1).trim()
                if (name.isBlank() || value.isBlank()) continue
                seen["$domain:$name"] = Triple(domain, name, value)
            }
        }

        if (seen.isEmpty()) return false

        val hasAuth = seen.keys.any {
            it.endsWith(":SAPISID") || it.endsWith(":__Secure-3PAPISID") || it.endsWith(":LOGIN_INFO")
        }
        if (!hasAuth) return false

        val expiry = (System.currentTimeMillis() / 1000L) + 365L * 24L * 3600L
        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        for ((domain, name, value) in seen.values) {
            val secure = if (name.startsWith("__Secure-") || name.startsWith("__Host-")) "TRUE" else "FALSE"
            sb.append("$domain\tTRUE\t/\t$secure\t$expiry\t$name\t$value\n")
        }

        return try {
            cookieFile(context).writeText(sb.toString())
            true
        } catch (_: Exception) {
            false
        }
    }

    fun clear(context: Context) {
        try {
            cookieFile(context).delete()
        } catch (_: Exception) {
        }
        try {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        } catch (_: Exception) {
        }
    }
}
