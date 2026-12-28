package com.everythose.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.widget.Toast
import java.io.IOException
import java.util.concurrent.Executors

/**
 * "send to pc" in Android's share menu: takes files shared by any app and, after the user
 * confirms, sends them to the connected PC. Always asks first, because any app can open it.
 */
class ShareActivity : Activity() {

    private companion object {
        const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    }

    private var items: List<Sender.Item> = emptyList()

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(Theme.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Remote.init(this)
        if (Remote.server == null) return finishWith("connect a pc in Everythose first")
        val uris = sharedUris().filter { isSafe(it) }
        if (uris.isEmpty()) return finishWith("nothing here can be sent")
        val worker = Executors.newSingleThreadExecutor()
        worker.execute {
            val found = uris.map { describe(it) } // asks other apps, so not on the main thread
            runOnUiThread { if (!isDestroyed) { items = found; confirm() } }
        }
        worker.shutdown()
    }

    private fun sharedUris(): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(stream())
        Intent.ACTION_SEND_MULTIPLE -> streams()
        else -> emptyList()
    }

    @Suppress("DEPRECATION") // the typed version needs Android 13
    private fun stream(): Uri? = intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri

    @Suppress("DEPRECATION")
    private fun streams(): List<Uri> =
        intent.getParcelableArrayListExtra<android.os.Parcelable>(Intent.EXTRA_STREAM).orEmpty().filterIsInstance<Uri>()

    /**
     * Only files the sending app handed over. A file: link, or a link into Everythose's own provider,
     * would be read with this app's access, so another app could use it to reach the secret folder.
     */
    private fun isSafe(uri: Uri): Boolean =
        uri.scheme == ContentResolver.SCHEME_CONTENT &&
            uri.authority?.substringAfterLast('@') != "$packageName.files"

    private fun describe(uri: Uri): Sender.Item {
        var name: String? = null
        var size = -1L
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val s = c.getColumnIndex(OpenableColumns.SIZE)
                    if (n >= 0) name = c.getString(n)
                    if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                }
            }
        }
        var label = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        if ('.' !in label) {
            val type = runCatching { contentResolver.getType(uri) }.getOrNull()
            MimeTypeMap.getSingleton().getExtensionFromMimeType(type)?.let { label += ".$it" }
        }
        return Sender.Item(label, size, 0L) {
            contentResolver.openInputStream(uri) ?: throw IOException("couldn't read $label")
        }
    }

    private fun confirm() {
        val pc = Remote.server?.name?.lowercase() ?: return finish()
        val names = items.take(5).joinToString("\n") { it.name + if (it.size >= 0) "  ·  ${Format.size(it.size)}" else "" }
        val more = if (items.size > 5) "\nand ${items.size - 5} more" else ""
        AlertDialog.Builder(this)
            .setTitle(if (items.size == 1) "send to $pc?" else "send ${items.size} files to $pc?")
            .setMessage(names + more)
            .setPositiveButton("send") { _, _ -> withLocalNetwork() }
            .setNegativeButton(R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun withLocalNetwork() {
        if (Build.VERSION.SDK_INT < 37 || checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED) send()
        else requestPermissions(arrayOf(LOCAL_NETWORK), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) send()
        else finishWith("without the local network permission, Everythose can't reach your pc")
    }

    private fun send() = Sender.send(this, items) { finishWith(it) }

    private fun finishWith(msg: String) {
        Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
        finish()
    }
}
