package com.localdownloader.app

import android.content.Context
import android.graphics.Color

data class AppColorTheme(
    val id: String,
    val name: String,
    val bg: Int,
    val surface: Int,
    val surfaceAlt: Int,
    val border: Int,
    val text: Int,
    val muted: Int,
    val accent: Int,
    val accentText: Int
)

object AppThemeManager {

    private const val PREFS_NAME = "app_theme_prefs"
    private const val KEY_THEME_ID = "selected_theme_id"

    val THEMES: List<AppColorTheme> = listOf(
        AppColorTheme(
            id = "playit-dark",
            name = "PLAYit Dark",
            bg = Color.parseColor("#0D0D0F"),
            surface = Color.parseColor("#16171A"),
            surfaceAlt = Color.parseColor("#1E2025"),
            border = Color.parseColor("#26282E"),
            text = Color.parseColor("#FFFFFF"),
            muted = Color.parseColor("#9BA0A8"),
            accent = Color.parseColor("#00D65B"),
            accentText = Color.parseColor("#071B0E")
        ),
        AppColorTheme(
            id = "amoled-emerald",
            name = "AMOLED Emerald",
            bg = Color.parseColor("#000000"),
            surface = Color.parseColor("#111214"),
            surfaceAlt = Color.parseColor("#1A1C20"),
            border = Color.parseColor("#23262C"),
            text = Color.parseColor("#FFFFFF"),
            muted = Color.parseColor("#8E939D"),
            accent = Color.parseColor("#10B981"),
            accentText = Color.parseColor("#041C13")
        ),
        AppColorTheme(
            id = "midnight-blue",
            name = "Midnight Blue",
            bg = Color.parseColor("#0B1120"),
            surface = Color.parseColor("#121B2E"),
            surfaceAlt = Color.parseColor("#19243D"),
            border = Color.parseColor("#253352"),
            text = Color.parseColor("#F8FAFC"),
            muted = Color.parseColor("#94A3B8"),
            accent = Color.parseColor("#3B82F6"),
            accentText = Color.parseColor("#FFFFFF")
        ),
        AppColorTheme(
            id = "royal-crimson",
            name = "Royal Crimson",
            bg = Color.parseColor("#110B0E"),
            surface = Color.parseColor("#1B1217"),
            surfaceAlt = Color.parseColor("#261920"),
            border = Color.parseColor("#38242E"),
            text = Color.parseColor("#FFF5F7"),
            muted = Color.parseColor("#B49AA6"),
            accent = Color.parseColor("#F43F5E"),
            accentText = Color.parseColor("#FFFFFF")
        ),
        AppColorTheme(
            id = "classic-light",
            name = "Classic Light",
            bg = Color.parseColor("#F7F7F5"),
            surface = Color.parseColor("#FFFFFF"),
            surfaceAlt = Color.parseColor("#F0F0EC"),
            border = Color.parseColor("#E4E4DF"),
            text = Color.parseColor("#111111"),
            muted = Color.parseColor("#666662"),
            accent = Color.parseColor("#111111"),
            accentText = Color.parseColor("#FFFFFF")
        )
    )

    fun current(context: Context): AppColorTheme {
        val id = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_THEME_ID, "playit-dark")
        return THEMES.firstOrNull { it.id == id } ?: THEMES.first()
    }

    fun select(context: Context, themeId: String): AppColorTheme {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_THEME_ID, themeId)
            .apply()
        return current(context)
    }
}
