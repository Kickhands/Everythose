package com.everythose.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.storage.StorageManager
import java.io.File
import java.util.concurrent.Executors

/**
 * App-wide holder of the file index. Survives activity recreation (rotation, etc.).
 * All callbacks are delivered on the main thread.
 */
object Index {
    @Volatile var snapshot: Snapshot = Snapshot.EMPTY
        private set
    @Volatile var scanning = false
        private set
    @Volatile var loaded = false
        private set
    /** Duration of the last completed scan, in ms; -1 if none yet in this run. */
    @Volatile var lastScanMs = -1L
        private set

    var onChanged: (() -> Unit)? = null

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var started = false

    /** Loads the saved index, then rescans storage. Safe to call repeatedly. */
    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        io.execute {
            snapshot = try { IndexStore(app).load() } catch (_: Exception) { Snapshot.EMPTY }
            loaded = true
            notifyChanged()
            scanNow(app)
        }
    }

    fun rescan(context: Context) {
        if (!scanning) rescan(context) {}
    }

    /** Scans again even if a scan is running (it may have passed a new file already), then calls [done]. */
    fun rescan(context: Context, done: () -> Unit) {
        val app = context.applicationContext
        io.execute { scanNow(app); main.post(done) }
    }

    private fun scanNow(app: Context) {
        scanning = true
        notifyChanged()
        try {
            val t0 = SystemClock.elapsedRealtime()
            val snap = Snapshot.fromItems(Scanner.scan(storageRoots(app)))
            lastScanMs = SystemClock.elapsedRealtime() - t0
            snapshot = snap
            notifyChanged()
            IndexStore(app).save(snap)
        } finally {
            scanning = false
            notifyChanged()
        }
    }

    /**
     * Updates the index right after a rename/move/delete/new folder, without a full rescan:
     * drops everything at or under [removeRoots], then adds [addRoots] and their contents.
     * Runs on the index thread, so it is applied after any scan already in progress.
     */
    fun apply(context: Context, removeRoots: List<String>, addRoots: List<File>) {
        val app = context.applicationContext
        io.execute {
            val old = snapshot
            val items = ArrayList<Scanner.Item>(old.size + 16)
            // Looks up each path and its parents in a set, so thousands of changes at once stay fast.
            val gone = HashSet(removeRoots).apply { addRoots.forEach { add(it.path) } }
            for (i in 0 until old.size) {
                val p = old.paths[i]
                if (generateSequence(p) { it.substringBeforeLast('/', "").ifEmpty { null } }.any { it in gone }) continue
                items.add(Scanner.Item(p, old.names[i], old.sizes[i], old.mtimes[i], old.dirs[i]))
            }
            val private = app.filesDir.path + "/"
            for (f in addRoots) {
                // Never index anything in the app's own storage (that's where the secret folder lives).
                if (!f.exists() || f.path.startsWith(private)) continue
                items.add(Scanner.itemOf(f))
                if (f.isDirectory) items.addAll(Scanner.scan(listOf(f)))
            }
            val snap = Snapshot.fromItems(items)
            snapshot = snap
            notifyChanged()
            runCatching { IndexStore(app).save(snap) }
        }
    }

    /** Internal storage plus any mounted SD card or USB drive, with a short label each. */
    fun volumes(context: Context): List<Pair<File, String>> {
        val sm = context.getSystemService(StorageManager::class.java)
        return sm.storageVolumes
            .mapNotNull { v -> v.directory?.let { it to if (v.isPrimary) "internal" else (if (v.isRemovable) "sd card" else v.getDescription(context).lowercase()) } }
            .distinctBy { it.first.absolutePath }
    }

    private fun storageRoots(context: Context): List<File> = volumes(context).map { it.first }

    private fun notifyChanged() {
        main.post { onChanged?.invoke() }
    }
}
