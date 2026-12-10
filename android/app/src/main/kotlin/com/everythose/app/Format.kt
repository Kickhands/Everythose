package com.everythose.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Format {
    private val date = SimpleDateFormat("d MMM yyyy", Locale.getDefault())

    fun size(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = bytes / 1024.0
        var u = 0
        while (v >= 1024 && u < units.size - 1) { v /= 1024; u++ }
        return if (v >= 100) "%.0f %s".format(v, units[u]) else "%.1f %s".format(v, units[u])
    }

    fun date(millis: Long): String = synchronized(date) { date.format(Date(millis)) }

    fun count(n: Int): String = "%,d".format(n)

    /** /storage/emulated/0/Download → "internal / Download". */
    fun place(path: String): String {
        val short = when {
            path.startsWith("/storage/emulated/0") -> "internal" + path.removePrefix("/storage/emulated/0")
            path.startsWith("/storage/") -> "sd card" + path.removePrefix("/storage").let { p ->
                p.substring(p.indexOf('/', 1).let { if (it < 0) p.length else it })
            }
            else -> path
        }
        return short.replace("/", " / ")
    }

    /** The folder a local file is in, for search results. */
    fun folderOf(path: String): String = place(path.substringBeforeLast('/', ""))

    /** "/Videos/a.mp4" on a PC named DESKTOP → "DESKTOP / Videos". */
    fun remotePlace(path: String, pcName: String): String = (pcName + path).replace("/", " / ")

    fun remoteFolderOf(path: String, pcName: String): String =
        remotePlace(path.substringBeforeLast('/', ""), pcName)

    fun icon(name: String, dir: Boolean): String {
        if (dir) return "📁"
        return when (name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg", "png", "gif", "webp", "heic", "bmp", "svg" -> "🖼️"
            "mp4", "mkv", "mov", "avi", "webm", "3gp" -> "🎬"
            "mp3", "m4a", "wav", "flac", "ogg", "opus", "aac" -> "🎵"
            "pdf" -> "📕"
            "zip", "rar", "7z", "tar", "gz" -> "📦"
            "apk" -> "🤖"
            "doc", "docx", "odt", "rtf" -> "📝"
            "xls", "xlsx", "csv", "ods" -> "📊"
            "ppt", "pptx", "odp" -> "📽️"
            else -> "📄"
        }
    }
}
