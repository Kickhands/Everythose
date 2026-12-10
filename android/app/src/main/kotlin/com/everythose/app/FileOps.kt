package com.everythose.app

import android.content.Context
import android.media.MediaScannerConnection
import java.io.File
import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files

/**
 * Rename, move, new folder, delete. Plain framework file calls: no extra libraries.
 * Every function throws IOException with a message that can be shown to the user as is.
 */
object FileOps {

    private val BAD_CHARS = Regex("[/\\\\:*?\"<>|\\u0000]")

    fun checkName(name: String): String? = when {
        name.isBlank() -> "Type a name"
        name == "." || name == ".." -> "That name isn't allowed"
        BAD_CHARS.containsMatchIn(name) -> "Names can't contain / \\ : * ? \" < > |"
        name.length > 255 -> "That name is too long"
        else -> null
    }

    fun rename(path: String, newName: String): File {
        val name = newName.trim()
        checkName(name)?.let { throw IOException(it) }
        val src = File(path)
        val dest = File(src.parentFile, name)
        if (dest.path == src.path) return src
        // Changing only upper/lower case is allowed; any other existing name is a clash.
        if (dest.exists() && !dest.path.equals(src.path, ignoreCase = true)) {
            throw IOException("\"$name\" already exists here")
        }
        if (!src.renameTo(dest)) throw IOException("Couldn't rename \"${src.name}\"")
        return dest
    }

    /** Moves [path] into [destDir], keeping its name, or using [name] when given. */
    fun move(path: String, destDir: String, name: String? = null): File {
        val src = File(path)
        val dir = File(destDir)
        if (!src.exists()) throw IOException("\"${src.name}\" no longer exists")
        if (!dir.isDirectory) throw IOException("That folder no longer exists")
        if (src.parentFile?.canonicalPath == dir.canonicalPath && name == null) throw IOException("It's already in this folder")
        if (src.isDirectory) {
            val s = src.canonicalPath
            val d = dir.canonicalPath
            if (d == s || d.startsWith("$s/")) throw IOException("A folder can't be moved into itself")
        }
        val dest = File(dir, name ?: src.name)
        if (dest.exists()) throw IOException("\"${dest.name}\" already exists in that folder")
        try {
            // Same storage: an instant rename. A single file across storages is copied, then removed.
            Files.move(src.toPath(), dest.toPath())
        } catch (_: DirectoryNotEmptyException) {
            // A folder with files, across storages (phone ↔ SD card ↔ secret folder): copy all, then remove.
            copyThenDelete(src, dest)
        } catch (e: java.nio.file.FileSystemException) {
            throw IOException("Couldn't move \"${src.name}\"")
        }
        return dest
    }

    private fun copyThenDelete(src: File, dest: File) {
        val copied = try {
            src.copyRecursively(dest, overwrite = false)
        } catch (e: Exception) {
            false
        }
        if (!copied) {
            dest.deleteRecursively() // don't leave half a copy behind; the original is untouched
            throw IOException("Couldn't move \"${src.name}\" (not enough space?)")
        }
        if (!src.deleteRecursively()) throw IOException("Copied \"${src.name}\", but couldn't remove the original")
    }

    fun newFolder(parent: String, name: String): File {
        val n = name.trim()
        checkName(n)?.let { throw IOException(it) }
        val dir = File(parent, n)
        if (dir.exists()) throw IOException("\"$n\" already exists here")
        if (!dir.mkdir()) throw IOException("Couldn't create the folder")
        return dir
    }

    /** Permanent: there is no trash for files outside the media store. Callers confirm first. */
    fun delete(path: String) {
        val f = File(path)
        if (!f.exists()) return
        if (!f.deleteRecursively()) throw IOException("Couldn't delete everything in \"${f.name}\"")
    }

    /** "name.ext", "name (2).ext", "name (3).ext"… the first that doesn't exist in [dir]. */
    fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.', name)
        val ext = if ('.' in name) "." + name.substringAfterLast('.') else ""
        var n = 2
        while (f.exists()) f = File(dir, "$base ($n)$ext").also { n++ }
        return f
    }

    /** Tell the gallery / music apps about changed files so they don't show stale entries. */
    fun notifyMedia(context: Context, vararg paths: String) {
        val files = paths.filter { !File(it).isDirectory }
        if (files.isNotEmpty()) MediaScannerConnection.scanFile(context.applicationContext, files.toTypedArray(), null, null)
    }
}
