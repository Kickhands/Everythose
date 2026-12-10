package com.everythose.app

/**
 * Everything-style query language. Words are ANDed together:
 *
 *   report 2024        name contains "report" and "2024"
 *   "annual report"    quoted phrase
 *   ext:pdf;docx       extension (also ext:pdf,docx)
 *   size:>10mb         also <, >=, <=, a plain size (means >=) or a range 1mb..50mb
 *   folder:  file:     only folders / only files
 *   /Download/         a word with "/" matches anywhere in the full path
 *   !tmp               exclude names containing "tmp"
 *   hidden:            include hidden files (.nomedia, .thumbnails/…), left out by default
 */
class Query(
    val nameTerms: List<String>,
    val excludeTerms: List<String>,
    val pathTerms: List<String>,
    val exts: Set<String>?,
    val minSize: Long,
    val maxSize: Long,
    val onlyDirs: Boolean?,
    val includeHidden: Boolean,
) {
    val isEmpty get() = nameTerms.isEmpty() && excludeTerms.isEmpty() && pathTerms.isEmpty() &&
        exts == null && minSize == 0L && maxSize == Long.MAX_VALUE && onlyDirs == null

    companion object {
        private val TOKEN = Regex("\"([^\"]*)\"|(\\S+)")

        fun parse(text: String): Query {
            val names = ArrayList<String>()
            val excludes = ArrayList<String>()
            val paths = ArrayList<String>()
            var exts: MutableSet<String>? = null
            var minSize = 0L
            var maxSize = Long.MAX_VALUE
            var onlyDirs: Boolean? = null
            var includeHidden = false

            for (m in TOKEN.findAll(text)) {
                val quoted = m.groups[1]?.value
                if (quoted != null) {
                    if (quoted.isNotEmpty()) names.add(quoted.lowercase())
                    continue
                }
                val tok = m.value
                val lower = tok.lowercase()
                when {
                    lower.startsWith("ext:") -> {
                        val list = lower.substring(4).split(';', ',').map { it.trimStart('.') }.filter { it.isNotEmpty() }
                        if (list.isNotEmpty()) {
                            exts = (exts ?: HashSet()).apply { addAll(list) }
                            onlyDirs = false
                        }
                    }
                    lower.startsWith("size:") -> {
                        val range = parseSize(lower.substring(5))
                        if (range != null) {
                            minSize = maxOf(minSize, range.first)
                            maxSize = minOf(maxSize, range.second)
                            onlyDirs = false
                        } else names.add(lower)
                    }
                    lower == "folder:" || lower == "folders:" -> onlyDirs = true
                    lower == "file:" || lower == "files:" -> onlyDirs = false
                    lower == "hidden:" -> includeHidden = true
                    lower.length > 1 && lower.startsWith("!") -> excludes.add(lower.substring(1))
                    '/' in lower -> paths.add(lower)
                    else -> names.add(lower)
                }
            }
            // Searching for a dot-name (".nomedia") obviously wants hidden files.
            if (names.any { it.startsWith('.') }) includeHidden = true
            return Query(names, excludes, paths, exts, minSize, maxSize, onlyDirs, includeHidden)
        }

        /** Returns an inclusive [min, max] byte range, or null if the text is not a size. */
        fun parseSize(s: String): Pair<Long, Long>? {
            if (".." in s) {
                val (a, b) = s.split("..", limit = 2)
                val lo = if (a.isEmpty()) 0L else bytes(a) ?: return null
                val hi = if (b.isEmpty()) Long.MAX_VALUE else bytes(b) ?: return null
                return lo to hi
            }
            return when {
                s.startsWith(">=") -> bytes(s.substring(2))?.let { it to Long.MAX_VALUE }
                s.startsWith("<=") -> bytes(s.substring(2))?.let { 0L to it }
                s.startsWith(">") -> bytes(s.substring(1))?.let { it + 1 to Long.MAX_VALUE }
                s.startsWith("<") -> bytes(s.substring(1))?.let { 0L to it - 1 }
                else -> bytes(s)?.let { it to Long.MAX_VALUE }
            }
        }

        private val SIZE = Regex("(\\d+(?:\\.\\d+)?)(b|k|kb|m|mb|g|gb|t|tb)?")

        private fun bytes(s: String): Long? {
            val m = SIZE.matchEntire(s) ?: return null
            val n = m.groupValues[1].toDouble()
            val mult = when (m.groupValues[2]) {
                "k", "kb" -> 1L shl 10
                "m", "mb" -> 1L shl 20
                "g", "gb" -> 1L shl 30
                "t", "tb" -> 1L shl 40
                else -> 1L
            }
            return (n * mult).toLong()
        }
    }
}

/** Matches from one or more snapshots (phone, PC), merged in name order. */
class SearchResult(
    val snapshots: Array<Snapshot>,
    /** For each shown match: which snapshot it is in. */
    val sources: ByteArray,
    /** For each shown match: its index in that snapshot. At most the requested limit. */
    val hits: IntArray,
    /** Number of matches in total. */
    val total: Int,
    val micros: Long,
    /** Optional replacement for the second line of a row (used for the top-level list). */
    val details: Array<String?>? = null,
) {
    fun snapshotAt(pos: Int): Snapshot = snapshots[sources[pos].toInt()]
}

object Search {

    /** Returns null when [isStale] says a newer query has replaced this one. */
    fun run(snaps: List<Snapshot>, q: Query, limit: Int, isStale: () -> Boolean): SearchResult? {
        val t0 = System.nanoTime()
        val nameTerms = q.nameTerms.toTypedArray()
        val excludes = q.excludeTerms.toTypedArray()

        // 1. Each snapshot is already sorted by name: take its first `limit` matches.
        var total = 0
        val perSnap = ArrayList<IntArray>(snaps.size)
        for (snap in snaps) {
            val hits = IntArray(minOf(limit, snap.size))
            var shown = 0
            val names = snap.lowerNames
            for (i in 0 until snap.size) {
                if (i and 0xFFF == 0 && isStale()) return null
                if (!matches(snap, i, q, names[i], nameTerms, excludes)) continue
                if (shown < hits.size) hits[shown++] = i
                total++
            }
            perSnap.add(hits.copyOf(shown))
        }

        // 2. Merge them in name order, keeping the first `limit`.
        val n = minOf(limit, perSnap.sumOf { it.size })
        val outSrc = ByteArray(n)
        val outHit = IntArray(n)
        val pos = IntArray(snaps.size)
        for (k in 0 until n) {
            var best = -1
            for (s in snaps.indices) {
                if (pos[s] >= perSnap[s].size) continue
                if (best < 0) { best = s; continue }
                val a = snaps[s].names[perSnap[s][pos[s]]]
                val b = snaps[best].names[perSnap[best][pos[best]]]
                if (a.compareTo(b, ignoreCase = true) < 0) best = s
            }
            outSrc[k] = best.toByte()
            outHit[k] = perSnap[best][pos[best]++]
        }
        return SearchResult(snaps.toTypedArray(), outSrc, outHit, total, (System.nanoTime() - t0) / 1000)
    }

    private fun matches(
        snap: Snapshot, i: Int, q: Query, name: String,
        nameTerms: Array<String>, excludes: Array<String>,
    ): Boolean {
        if (!q.includeHidden && snap.hidden[i]) return false
        q.onlyDirs?.let { if (snap.dirs[i] != it) return false }
        val size = snap.sizes[i]
        if (size < q.minSize || size > q.maxSize) return false
        for (t in nameTerms) if (name.indexOf(t) < 0) return false
        for (t in excludes) if (name.indexOf(t) >= 0) return false
        q.exts?.let { exts ->
            val dot = name.lastIndexOf('.')
            if (dot < 0 || name.substring(dot + 1) !in exts) return false
        }
        for (t in q.pathTerms) if (!snap.paths[i].contains(t, ignoreCase = true)) return false
        return true
    }
}
