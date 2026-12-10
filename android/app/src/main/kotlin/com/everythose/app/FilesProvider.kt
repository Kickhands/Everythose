package com.everythose.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

/**
 * Minimal replacement for androidx FileProvider (saves a dependency).
 * Not exported: other apps can only read a file when we hand them a URI with a read grant.
 */
class FilesProvider : ContentProvider() {

    companion object {
        fun uriFor(context: Context, path: String): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(context.packageName + ".files")
                .path(path)
                .build()

        fun mimeOf(path: String): String {
            val ext = path.substringAfterLast('.', "").lowercase()
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
    }

    override fun onCreate() = true

    private fun fileOf(uri: Uri): File {
        val path = uri.path ?: throw FileNotFoundException("No path")
        val file = File(path).canonicalFile
        if (!file.isFile) throw FileNotFoundException(path)
        return file
    }

    override fun getType(uri: Uri): String = mimeOf(uri.path ?: "")

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only")
        return ParcelFileDescriptor.open(fileOf(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor {
        val file = fileOf(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = cols.map {
            when (it) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        return MatrixCursor(cols, 1).apply { addRow(row) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
