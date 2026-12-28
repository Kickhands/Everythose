package com.everythose.app

import android.content.Context
import android.content.res.Configuration

/** The light / dark choice from settings. "system" follows the phone's own setting. */
object Theme {
    const val SYSTEM = "system"
    const val LIGHT = "light"
    const val DARK = "dark"

    fun get(c: Context): String =
        c.getSharedPreferences("ui", Context.MODE_PRIVATE).getString("theme", SYSTEM) ?: SYSTEM

    fun set(c: Context, mode: String) {
        c.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putString("theme", mode).commit()
    }

    fun label(mode: String) = when (mode) {
        LIGHT -> "light"
        DARK -> "dark"
        else -> "same as phone"
    }

    /** Applies the chosen theme; call from attachBaseContext, before any view is made. */
    fun wrap(base: Context): Context {
        val mode = get(base)
        if (mode == SYSTEM) return base
        val cfg = Configuration(base.resources.configuration)
        val night = if (mode == DARK) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        cfg.uiMode = (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        return base.createConfigurationContext(cfg)
    }
}
