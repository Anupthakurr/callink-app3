package com.callmind.ai.ui

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build

/**
 * Persists and applies the in-app appearance override (System / Light / Dark)
 * using pure in-process Activity configuration overrides (no slow system-wide
 * UiModeManager black-screen relaunch and no AndroidX dependency).
 */
object ThemeHelper {
    const val MODE_SYSTEM = "system"
    const val MODE_LIGHT = "light"
    const val MODE_DARK = "dark"

    private const val PREFS_NAME = "gocall_ui"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_CLEARED_UIMODE_V2 = "cleared_uimode_override_v2"

    fun getMode(context: Context): String {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_THEME_MODE, MODE_SYSTEM)
        return when (raw) {
            MODE_LIGHT, MODE_DARK, MODE_SYSTEM -> raw
            else -> MODE_SYSTEM
        }
    }

    /** Clears any persisted API 31+ UiModeManager app override left by older builds (runs once). */
    fun clearLegacyNightOverrideIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_CLEARED_UIMODE_V2, false)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                context.getSystemService(UiModeManager::class.java)
                    ?.setApplicationNightMode(UiModeManager.MODE_NIGHT_AUTO)
            }
        }
        prefs.edit().putBoolean(KEY_CLEARED_UIMODE_V2, true).commit()
    }

    /**
     * Call inside Activity.attachBaseContext() immediately after super.attachBaseContext(newBase).
     * Overrides only uiMode so system font scaling and orientation continue working normally.
     */
    fun applyActivityOverride(activity: Activity, base: Context) {
        val mode = getMode(base)
        if (mode == MODE_SYSTEM) return
        val nightFlag = if (mode == MODE_DARK) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        val override = Configuration().apply {
            uiMode = (base.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightFlag
        }
        activity.applyOverrideConfiguration(override)
    }

    fun isCurrentlyDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    fun targetIsDark(context: Context, mode: String): Boolean = when (mode) {
        MODE_DARK -> true
        MODE_LIGHT -> false
        else -> isCurrentlyDark(context.applicationContext)
    }

    /**
     * Saves the chosen mode synchronously and recreates the Activity in-place without
     * window transition animations when the effective Light/Dark state actually changes.
     */
    fun setMode(activity: Activity, mode: String): Boolean {
        val normalized = when (mode) {
            MODE_LIGHT, MODE_DARK -> mode
            else -> MODE_SYSTEM
        }
        val wasDark = isCurrentlyDark(activity)
        val willBeDark = targetIsDark(activity, normalized)
        activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_THEME_MODE, normalized)
            .commit()
        if (wasDark == willBeDark) return false
        activity.window.setWindowAnimations(0)
        activity.recreate()
        return true
    }
}
