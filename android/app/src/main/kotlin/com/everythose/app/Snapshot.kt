package com.everythose.app

/**
 * An immutable, in-memory copy of the file index, sorted by name.
 *
 * Stored as parallel arrays instead of one object per file: 200k files fit in a few
 * tens of MB and a full linear scan over the names takes only milliseconds.
 */
class Snapshot(
    val paths: Array<String>,
    val names: Array<String>,
    /** Lower-cased names, so a search can use a plain indexOf. */
    val lowerNames: Array<String>,
    val sizes: LongArray,
    val mtimes: LongArray,
    val dirs: BooleanArray,
    /** True for the file list of a connected PC; paths are then relative to its shared folder. */
    val remote: Boolean = false,
) {
    val size: Int get() = paths.size

    /** Dot-files and anything inside a dot-folder (.thumbnails, .trash…), hidden unless asked for. */
    val hidden = BooleanArray(paths.size) { names[it].startsWith('.') || paths[it].contains("/.") }

    companion object {
        val EMPTY = Snapshot(emptyArray(), emptyArray(), emptyArray(), LongArray(0), LongArray(0), BooleanArray(0))
        val EMPTY_REMOTE = Snapshot(emptyArray(), emptyArray(), emptyArray(), LongArray(0), LongArray(0), BooleanArray(0), remote = true)

        /** Builds a snapshot sorted by name, or in the given order when [sort] is false. */
        fun fromItems(items: List<Scanner.Item>, remote: Boolean = false, sort: Boolean = true): Snapshot {
            val sorted = if (!sort) items else items.sortedWith { a, b ->
                val c = a.name.compareTo(b.name, ignoreCase = true)
                if (c != 0) c else a.path.compareTo(b.path)
            }
            val n = sorted.size
            return Snapshot(
                paths = Array(n) { sorted[it].path },
                names = Array(n) { sorted[it].name },
                lowerNames = Array(n) { sorted[it].name.lowercase() },
                sizes = LongArray(n) { sorted[it].size },
                mtimes = LongArray(n) { sorted[it].mtime },
                dirs = BooleanArray(n) { sorted[it].dir },
                remote = remote,
            )
        }
    }
}
