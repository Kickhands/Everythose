package com.everythose.app

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates the app from the project's GitHub Releases: looks at the latest release, and if its
 * version is newer, downloads the attached APK so Android's installer can update the app in place
 * (same signing key, so stars, settings, the secret folder and the PC pairing are all kept).
 */
object Updater {
    const val API = "https://api.github.com/repos/Kickhands/Everythose/releases/latest"
    private const val AUTO_CHECK_EVERY_MS = 12 * 60 * 60 * 1000L

    class Release(val version: String, val notes: String, val apkUrl: String, val size: Long)

    fun current(c: Context): String =
        runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull() ?: "0"

    private fun currentCode(c: Context): Long =
        runCatching { c.packageManager.getPackageInfo(c.packageName, 0).longVersionCode }.getOrDefault(0L)

    /** "v0.2.10" > "0.2.9": compares the numbers one by one. */
    fun isNewer(candidate: String, current: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").removePrefix("V")
            .split('.', '-', '+').map { it.toIntOrNull() ?: 0 }
        val a = parts(candidate)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun prefs(c: Context) = c.getSharedPreferences("update", Context.MODE_PRIVATE)

    /** At most twice a day, and never for a version the user chose to skip. */
    fun dueForAutoCheck(c: Context) =
        System.currentTimeMillis() - prefs(c).getLong("last_check", 0) > AUTO_CHECK_EVERY_MS

    fun skipped(c: Context, version: String) = prefs(c).getString("skip", null) == version
    fun skip(c: Context, version: String) = prefs(c).edit().putString("skip", version).apply()

    /** Blocking. Returns the latest release if it's newer than this app, or null. */
    fun check(c: Context): Release? {
        prefs(c).edit().putLong("last_check", System.currentTimeMillis()).apply()
        val conn = open(API)
        val json = try {
            if (conn.responseCode == 404) return null // no releases yet
            if (conn.responseCode != 200) throw IOException("GitHub answered ${conn.responseCode}")
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
        if (json.optBoolean("draft") || json.optBoolean("prerelease")) return null
        val version = json.getString("tag_name").removePrefix("v")
        if (!isNewer(version, current(c))) return null
        val assets = json.getJSONArray("assets")
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.getString("name").endsWith(".apk", ignoreCase = true)) {
                return Release(version, json.optString("body"), a.getString("browser_download_url"), a.optLong("size"))
            }
        }
        return null
    }

    /**
     * Blocking. Downloads the release's APK into the app's cache and checks that it really is a
     * newer Everythose before handing it to the installer.
     */
    fun download(c: Context, r: Release, progress: (Int) -> Unit): File {
        // Over https only (the release API is https, and so is GitHub's download link).
        if (API.startsWith("https://") && !r.apkUrl.startsWith("https://")) throw IOException("Insecure download link")
        val dir = File(c.cacheDir, "update").apply { deleteRecursively(); mkdirs() }
        val apk = File(dir, "everythose-${r.version}.apk")
        val conn = open(r.apkUrl)
        try {
            if (conn.responseCode != 200) throw IOException("Download failed (${conn.responseCode})")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: r.size
            conn.inputStream.use { input ->
                apk.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else -1
                        if (pct != last) { last = pct; progress(pct) }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        val info = c.packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES)
        if (info == null || info.packageName != c.packageName) {
            apk.delete(); throw IOException("The download isn't an Everythose app")
        }
        if (info.longVersionCode <= currentCode(c)) {
            apk.delete(); throw IOException("The download isn't newer than this version")
        }
        return apk
    }

    /** Remembers the version we're updating from, so the next start can say "updated". */
    fun noteStarted(c: Context): String? {
        val now = current(c)
        val before = prefs(c).getString("last_run", null)
        prefs(c).edit().putString("last_run", now).apply()
        return if (before != null && before != now && isNewer(now, before)) now else null
    }

    fun cleanup(c: Context) { File(c.cacheDir, "update").deleteRecursively() }

    private fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "Everythose-Android")
        return conn
    }
}
