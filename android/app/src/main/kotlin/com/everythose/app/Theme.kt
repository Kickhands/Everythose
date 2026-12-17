package com.everythose.app

import android.content.Context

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
}
