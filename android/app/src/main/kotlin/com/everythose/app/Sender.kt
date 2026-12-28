package com.everythose.app

import android.app.Activity
import android.app.AlertDialog
import android.view.WindowManager
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Sends files to the connected PC's inbox, one after another, with a progress box that can cancel. */
object Sender {

    /** One file to send. [size] is -1 and [mtime] is 0 when unknown (files shared by other apps). */
    class Item(val name: String, val size: Long, val mtime: Long, val open: () -> InputStream)

    class Cancelled : IOException("cancelled")

    private val io = Executors.newSingleThreadExecutor()

    fun ofFile(path: String): Item {
        val f = File(path)
        return Item(f.name, f.length(), f.lastModified()) { f.inputStream() }
    }

    /** [done] runs on the main thread with a message for the user. */
    fun send(activity: Activity, items: List<Item>, done: (String) -> Unit) {
        val pc = Remote.server?.name?.lowercase() ?: "pc"
        val cancelled = AtomicBoolean()
        val box = AlertDialog.Builder(activity)
            .setTitle("sending to $pc")
            .setMessage("connecting…")
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> cancelled.set(true) }
            .create()
        // The phone would drop the Wi-Fi connection if it went to sleep halfway.
        box.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        box.show()
        fun ui(action: () -> Unit) = activity.runOnUiThread { if (!activity.isDestroyed) action() }

        io.execute {
            var sent = 0
            var firstError: String? = null
            try {
                Remote.checkCanSend()
                for ((n, item) in items.withIndex()) {
                    val title = if (items.size == 1) item.name else "${n + 1} of ${items.size}  ·  ${item.name}"
                    ui { box.setMessage(title) }
                    var shown = -1
                    try {
                        Remote.send(item) { bytes ->
                            if (cancelled.get()) throw Cancelled()
                            val pct = if (item.size > 0) (bytes * 100 / item.size).toInt().coerceAtMost(100) else -1
                            if (pct != shown) { shown = pct; ui { box.setMessage("$title\n$pct%") } }
                        }
                        sent++
                    } catch (e: Cancelled) {
                        throw e
                    } catch (e: Remote.Refused) {
                        throw e // the PC said no: the rest would fail the same way
                    } catch (e: Exception) {
                        if (firstError == null) firstError = e.message ?: "couldn't send ${item.name}"
                    }
                }
            } catch (e: Cancelled) {
                firstError = "cancelled"
            } catch (e: Exception) {
                firstError = e.message ?: "couldn't reach the pc"
            }
            val what = if (sent == 1) "1 file sent to $pc" else "$sent files sent to $pc"
            val msg = when {
                firstError == null -> what
                sent == 0 -> firstError
                else -> "$what  ·  ${items.size - sent} not sent: $firstError"
            }
            if (sent > 0) Remote.refresh()
            ui { box.dismiss(); done(msg) }
        }
    }
}
