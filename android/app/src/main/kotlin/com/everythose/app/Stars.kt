package com.everythose.app

import android.content.Context
import android.content.SharedPreferences

/**
 * Starred files and folders: just a set of keys in preferences.
 * A phone file's key is its path; a PC file's key is "pc:" + its path on the PC.
 */
object Stars {
    private const val KEY = "starred"
    private lateinit var prefs: SharedPreferences
    private val set = HashSet<String>()

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences("stars", Context.MODE_PRIVATE)
        synchronized(set) { set.addAll(prefs.getStringSet(KEY, emptySet())!!) }
    }

    fun keyOf(snap: Snapshot, i: Int) = if (snap.remote) "pc:" + snap.paths[i] else snap.paths[i]

    fun has(key: String) = synchronized(set) { key in set }

    fun snapshot(): Set<String> = synchronized(set) { HashSet(set) }

    /** Stars or unstars; returns true if it is starred now. */
    fun toggle(key: String): Boolean = synchronized(set) {
        val now = if (set.remove(key)) false else { set.add(key); true }
        save()
        now
    }

    /** Stars or unstars several at once. */
    fun setAll(keys: Collection<String>, on: Boolean) = synchronized(set) {
        if (if (on) set.addAll(keys) else set.removeAll(keys.toSet())) save()
    }

    /** After a rename or move: the star (and stars on anything inside a folder) follow the new path. */
    fun moved(old: String, new: String) = synchronized(set) {
        val hit = set.filter { it == old || it.startsWith("$old/") }
        if (hit.isEmpty()) return
        for (k in hit) { set.remove(k); set.add(new + k.substring(old.length)) }
        save()
    }

    /** After a delete: forget the item and anything that was inside it. */
    fun removed(path: String) = synchronized(set) {
        if (set.removeAll { it == path || it.startsWith("$path/") }) save()
    }

    private fun save() = prefs.edit().putStringSet(KEY, HashSet(set)).apply()
}
