package com.everythose.app

import java.io.File
import java.util.PriorityQueue

/** Numbers for the home screen, computed from the file list already in memory (no extra disk scan). */
object Home {
    class Category(val name: String) { var bytes = 0L; var count = 0 }
    class Folder(val label: String, val detail: String, val loc: String, val locked: Boolean = false)
    class Stats(
        val used: Long,
        val total: Long,
        val categories: List<Category>,
        val recent: List<Pair<Snapshot, Int>>,
        val starred: List<Pair<Snapshot, Int>>,
    )

    private val VIDEO = setOf("mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v", "wmv", "flv", "ts")
    private val PICTURE = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "svg", "dng", "tif", "tiff")
    private val AUDIO = setOf("mp3", "m4a", "wav", "flac", "ogg", "aac", "opus", "wma", "amr", "mid")
    private val DOCUMENT = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "odt", "ods", "odp",
        "csv", "rtf", "epub", "html", "htm", "json", "xml",
    )

    fun stats(volumes: List<File>, snaps: List<Snapshot>, stars: Set<String>, recentMax: Int = 8): Stats {
        val starred = ArrayList<Pair<Snapshot, Int>>()
        var total = 0L
        var free = 0L
        for (v in volumes) { total += v.totalSpace; free += v.usableSpace }
        val cats = listOf(Category("videos"), Category("pictures"), Category("audio"), Category("documents"))

        // Newest files: keep the [recentMax] newest in a small heap, one pass over the list.
        val recent = PriorityQueue<Pair<Snapshot, Int>>(recentMax + 1, compareBy { it.first.mtimes[it.second] })
        for (s in snaps) for (i in 0 until s.size) {
            if (stars.isNotEmpty() && Stars.keyOf(s, i) in stars) starred.add(s to i)
            if (s.dirs[i] || s.hidden[i]) continue
            if (!s.remote) {
                val n = s.lowerNames[i]
                val dot = n.lastIndexOf('.')
                if (dot > 0) {
                    val c = when (n.substring(dot + 1)) {
                        in VIDEO -> cats[0]
                        in PICTURE -> cats[1]
                        in AUDIO -> cats[2]
                        in DOCUMENT -> cats[3]
                        else -> null
                    }
                    if (c != null) { c.bytes += s.sizes[i]; c.count++ }
                }
            }
            if (recent.size < recentMax) recent.add(s to i)
            else {
                val oldest = recent.peek()!!
                if (s.mtimes[i] > oldest.first.mtimes[oldest.second]) { recent.poll(); recent.add(s to i) }
            }
        }
        return Stats(
            total - free, total, cats,
            recent.sortedByDescending { it.first.mtimes[it.second] },
            starred.sortedBy { it.first.lowerNames[it.second] },
        )
    }
}
