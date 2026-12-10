package com.everythose.app

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.RecursiveAction

/** Walks storage in parallel and lists every file and folder. */
object Scanner {

    class Item(val path: String, val name: String, val size: Long, val mtime: Long, val dir: Boolean)

    fun itemOf(f: File): Item {
        val isDir = f.isDirectory
        return Item(f.path, f.name, if (isDir) 0L else f.length(), f.lastModified(), isDir)
    }

    fun scan(roots: List<File>): List<Item> {
        val out = ConcurrentLinkedQueue<Item>()
        // Directory listing is I/O bound, so use more threads than cores.
        val pool = ForkJoinPool(maxOf(4, Runtime.getRuntime().availableProcessors() * 2))
        try {
            pool.invoke(object : RecursiveAction() {
                override fun compute() {
                    invokeAll(roots.filter { it.isDirectory }.map { DirTask(it.toPath(), out) })
                }
            })
        } finally {
            pool.shutdown()
        }
        return out.toList()
    }

    private class DirTask(val dir: Path, val out: ConcurrentLinkedQueue<Item>) : RecursiveAction() {
        override fun compute() {
            val subDirs = ArrayList<DirTask>()
            try {
                Files.newDirectoryStream(dir).use { stream ->
                    for (child in stream) {
                        val attrs = try {
                            // One stat call per entry; symlinks are not followed, so loops are impossible.
                            Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        } catch (_: IOException) {
                            continue
                        }
                        val isDir = attrs.isDirectory
                        out.add(
                            Item(
                                path = child.toString(),
                                name = child.fileName.toString(),
                                size = if (isDir) 0L else attrs.size(),
                                mtime = attrs.lastModifiedTime().toMillis(),
                                dir = isDir,
                            )
                        )
                        if (isDir && !isSkipped(child)) subDirs.add(DirTask(child, out))
                    }
                }
            } catch (_: Exception) {
                // Unreadable folder (permission denied, removed mid-scan): skip it.
            }
            invokeAll(subDirs)
        }
    }

    /** Android/data and Android/obb belong to other apps and cannot be read since Android 11. */
    private fun isSkipped(dir: Path): Boolean {
        val name = dir.fileName?.toString() ?: return false
        if (name != "data" && name != "obb") return false
        return dir.parent?.fileName?.toString() == "Android"
    }
}
