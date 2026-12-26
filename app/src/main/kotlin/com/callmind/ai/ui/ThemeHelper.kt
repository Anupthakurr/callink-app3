package com.callmind.ai.ui

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build

/**
 * Persists and applies the in-app appearance override (System / Light / Dark)
 * using Android's native UiModeManager API with zero AndroidX dependencies.
 */
object ThemeHelper {
    const val MODE_SYSTEM = "system"
    const val MODE_LIGHT = "light"
    const val MODE_DARK = "dark"

    private const val PREFS_NAME = "gocall_ui"
    private const val KEY_THEME_MODE = "theme_mode"

    fun getMode(context: Context): String {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_THEME_MODE, MODE_SYSTEM)
        return when (raw) {
            MODE_LIGHT, MODE_DARK, MODE_SYSTEM -> raw
            else -> MODE_SYSTEM
        }
    }

    fun applySaved(context: Context) {
        apply(context, getMode(context))
    }

    fun setMode(activity: Activity, mode: String) {
        val normalized = when (mode) {
            MODE_LIGHT, MODE_DARK -> mode
            else -> MODE_SYSTEM
        }
        val previous = getMode(activity)
        activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_THEME_MODE, normalized)
            .apply()
        apply(activity.applicationContext, normalized)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && previous != normalized) {
            activity.recreate()
        }
    }

    fun wrapContext(base: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return base
        val mode = getMode(base)
        if (mode == MODE_SYSTEM) return base
        val nightFlag = if (mode == MODE_DARK) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        val config = Configuration(base.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightFlag
        }
        return base.createConfigurationContext(config)
    }

    private fun apply(context: Context, mode: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val mgr = context.getSystemService(UiModeManager::class.java) ?: return
            val target = when (mode) {
                MODE_LIGHT -> UiModeManager.MODE_NIGHT_NO
                MODE_DARK -> UiModeManager.MODE_NIGHT_YES
                else -> UiModeManager.MODE_NIGHT_AUTO
            }
            if (mgr.nightMode != target) {
                runCatching { mgr.setApplicationNightMode(target) }
            }
        }
    }
}
