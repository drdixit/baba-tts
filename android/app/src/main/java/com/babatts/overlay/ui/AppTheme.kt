package com.babatts.overlay.ui

import android.app.UiModeManager
import android.content.Context
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import com.babatts.overlay.service.FloatingOverlayService

/** The app's light/dark choice. The floating overlay is always dark glass and ignores it. */
enum class AppTheme(val prefValue: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        private const val PREF_APP_THEME = "app_theme"

        fun fromPref(value: String?): AppTheme = entries.firstOrNull { it.prefValue == value } ?: SYSTEM

        private fun prefs(context: Context) =
            context.getSharedPreferences(FloatingOverlayService.PREFS_NAME, Context.MODE_PRIVATE)

        fun load(context: Context): AppTheme = fromPref(prefs(context).getString(PREF_APP_THEME, null))

        fun save(context: Context, theme: AppTheme) {
            prefs(context).edit().putString(PREF_APP_THEME, theme.prefValue).apply()
            apply(context, theme)
        }

        fun apply(context: Context, theme: AppTheme = load(context)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Kept by Android, so the launch screen matches too.
                context.getSystemService(UiModeManager::class.java)?.setApplicationNightMode(
                    when (theme) {
                        SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
                        LIGHT -> UiModeManager.MODE_NIGHT_NO
                        DARK -> UiModeManager.MODE_NIGHT_YES
                    }
                )
            } else {
                AppCompatDelegate.setDefaultNightMode(
                    when (theme) {
                        SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                        LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                        DARK -> AppCompatDelegate.MODE_NIGHT_YES
                    }
                )
            }
        }
    }
}
