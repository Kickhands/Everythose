package com.everythose.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.JsonReader
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Connection to Everythose Desktop on a PC. The phone downloads the PC folder's full file
 * list (only when it changed, via ETag) and searches it locally, so PC search is as instant
 * as phone search. Files are opened through short-lived signed links from the PC.
 */
object Remote {

    class Server(val host: String, val port: Int, val token: String, val name: String) {
        val base: String get() = "http://" + (if (':' in host) "[$host]" else host) + ":" + port
        val address: String get() = "$host:$port"
    }

    enum class State { NONE, CONNECTING, OK, UNREACHABLE, PAUSED, REVOKED }

    @Volatile var server: Server? = null
        private set
    @Volatile var snapshot: Snapshot = Snapshot.EMPTY_REMOTE
        private set
    @Volatile var state: State = State.NONE
        private set

    var onChanged: (() -> Unit)? = null

    private const val PREFS = "remote"
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val refreshing = AtomicBoolean()
    @Volatile private var etag: String? = null
    private var loaded = false

    fun init(context: Context) {
        if (loaded) return
        loaded = true
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val host = p.getString("host", null) ?: return
        val token = p.getString("token", null) ?: return
        server = Server(host, p.getInt("port", 8787), token, p.getString("name", "PC") ?: "PC")
        state = State.CONNECTING
    }

    /** "192.168.1.20:8787" or "192.168.1.20" → host and port. */
    fun parseAddress(text: String): Pair<String, Int>? {
        val t = text.trim().removePrefix("http://").trimEnd('/')
        if (t.isEmpty()) return null
        val colon = t.lastIndexOf(':')
        if (colon > 0 && t.indexOf(':') == colon) {
            val port = t.substring(colon + 1).toIntOrNull() ?: return null
            return t.substring(0, colon) to port
        }
        return t to 8787
    }

    /** Pairs with a PC. [done] runs on the main thread with null on success, else an error message. */
    fun pair(context: Context, host: String, port: Int, code: String, deviceName: String, done: (String?) -> Unit) {
        val app = context.applicationContext
        io.execute {
            val error = try {
                val probe = Server(host, port, "", "")
                val conn = open("${probe.base}/api/pair", null)
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                val body = JSONObject().put("code", code.trim()).put("name", deviceName).toString()
                conn.outputStream.use { it.write(body.toByteArray()) }
                val status = conn.responseCode
                val text = (if (status < 400) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                conn.disconnect()
                if (status == 200) {
                    val json = JSONObject(text)
                    val s = Server(host, port, json.getString("token"), json.optString("name", "PC"))
                    app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString("host", s.host).putInt("port", s.port)
                        .putString("token", s.token).putString("name", s.name).apply()
                    server = s
                    etag = null
                    snapshot = Snapshot.EMPTY_REMOTE
                    state = State.CONNECTING
                    null
                } else {
                    when (status) {
                        403 -> "Wrong or expired code. Check the code on the PC."
                        429 -> "Too many tries. Wait a minute and try again."
                        503 -> "Sharing is paused on the PC."
                        else -> runCatching { JSONObject(text).getString("error") }.getOrDefault("PC answered $status")
                    }
                }
            } catch (e: IOException) {
                "Can't reach $host:$port. Is Everythose Desktop running, and is this phone on the same Wi-Fi?"
            } catch (e: Exception) {
                "That doesn't look like Everythose Desktop."
            }
            main.post { done(error) }
            if (error == null) refreshNow()
        }
    }

    fun disconnect(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        server = null
        snapshot = Snapshot.EMPTY_REMOTE
        state = State.NONE
        etag = null
        notifyChanged()
    }

    /** Fetches the file list if it changed. Cheap when nothing changed (HTTP 304). */
    fun refresh() {
        if (server == null) return
        io.execute { refreshNow() }
    }

    /** The same, then calls [done] on the main thread, whether or not the PC answered. */
    fun refresh(done: () -> Unit) {
        io.execute { refreshNow(); main.post(done) }
    }

    private fun refreshNow() {
        val s = server ?: return
        if (!refreshing.compareAndSet(false, true)) return
        val before = state
        try {
            val conn = open("${s.base}/api/index", s.token)
            etag?.let { conn.setRequestProperty("If-None-Match", it) }
            when (conn.responseCode) {
                200 -> {
                    val newEtag = conn.getHeaderField("ETag")
                    val (name, snap) = parseIndex(conn)
                    snapshot = snap
                    etag = newEtag
                    state = State.OK
                    if (name.isNotEmpty() && name != s.name) server = Server(s.host, s.port, s.token, name)
                    notifyChanged()
                    return
                }
                304 -> state = State.OK
                401 -> {
                    state = State.REVOKED
                    snapshot = Snapshot.EMPTY_REMOTE
                    etag = null
                    notifyChanged()
                    return
                }
                503 -> state = State.PAUSED
                else -> state = State.UNREACHABLE
            }
            conn.disconnect()
        } catch (_: IOException) {
            state = State.UNREACHABLE
        } finally {
            refreshing.set(false)
        }
        if (state != before) notifyChanged()
    }

    private fun parseIndex(conn: HttpURLConnection): Pair<String, Snapshot> {
        val items = ArrayList<Scanner.Item>()
        var name = ""
        JsonReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { r ->
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "name" -> name = r.nextString()
                    "entries" -> {
                        r.beginArray()
                        while (r.hasNext()) {
                            r.beginArray()
                            val rel = r.nextString()
                            val size = r.nextLong()
                            val mtime = r.nextLong()
                            val dir = r.nextInt() == 1
                            r.endArray()
                            items.add(Scanner.Item("/$rel", rel.substringAfterLast('/'), size, mtime, dir))
                        }
                        r.endArray()
                    }
                    else -> r.skipValue()
                }
            }
            r.endObject()
        }
        return name to Snapshot.fromItems(items, remote = true)
    }

    /** A signed URL for one PC file; players can stream it with seeking. Blocking. */
    fun link(remotePath: String): String {
        val s = server ?: throw IOException("Not connected")
        val rel = remotePath.removePrefix("/")
        val conn = open("${s.base}/api/link?path=" + java.net.URLEncoder.encode(rel, "UTF-8"), s.token)
        val status = conn.responseCode
        if (status != 200) {
            conn.disconnect()
            throw IOException(
                when (status) {
                    401 -> "This phone was removed on the PC"
                    404 -> "The file is no longer on the PC"
                    503 -> "Sharing is paused on the PC"
                    else -> "PC answered $status"
                }
            )
        }
        val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        return s.base + json.getString("url")
    }

    /** The PC won't take files at all right now, so trying the next one is pointless. */
    class Refused(message: String) : IOException(message)

    private fun refusal(status: Int): Refused? = when (status) {
        401 -> Refused("this phone was removed on the pc")
        403 -> Refused("turn on \"receive files\" in Everythose Desktop first")
        404, 405 -> Refused("update Everythose Desktop to send files")
        503 -> Refused("sharing is paused on the pc")
        else -> null
    }

    /** Throws [Refused] with a reason if the PC doesn't accept files. Blocking. */
    fun checkCanSend() {
        val s = server ?: throw Refused("no pc connected")
        val conn = open("${s.base}/api/upload", s.token)
        try {
            val status = conn.responseCode
            if (status != 200) throw refusal(status) ?: Refused("the pc answered $status")
        } catch (e: Refused) {
            throw e
        } catch (e: IOException) {
            throw Refused("can't reach the pc")
        } finally {
            conn.disconnect()
        }
    }

    /** Sends one file to the PC's inbox. [progress] gets the bytes sent so far and may throw to stop. Blocking. */
    fun send(item: Sender.Item, progress: (Long) -> Unit) {
        val s = server ?: throw Refused("no pc connected")
        val name = java.net.URLEncoder.encode(item.name, "UTF-8")
        item.open().use { input ->
            val conn = open("${s.base}/api/upload?name=$name&mtime=${item.mtime}", s.token)
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.readTimeout = 60_000
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                // Chunked, so a file whose size is unknown or changes while sending still arrives correctly,
                // and nothing is held in memory.
                conn.setChunkedStreamingMode(64 * 1024)
                // Closed only after the last byte: closing early would end the upload normally, and the
                // PC would keep half a file. On any error, disconnect() below cuts it off instead.
                val out = conn.outputStream
                val buf = ByteArray(64 * 1024)
                var done = 0L
                while (true) {
                    progress(done)
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                }
                out.close()
                val status = conn.responseCode
                if (status != 200) throw refusal(status) ?: IOException("the pc couldn't save ${item.name}")
            } finally {
                conn.disconnect()
            }
        }
    }

    /** Downloads [url] to [dest] (written to a temp file first, so a failed download leaves nothing). Blocking. */
    fun download(url: String, dest: File) {
        val conn = open(url, null)
        conn.readTimeout = 30_000
        if (conn.responseCode != 200) {
            conn.disconnect()
            throw IOException("Download failed (${conn.responseCode})")
        }
        dest.parentFile?.mkdirs()
        val tmp = File(dest.path + ".part")
        conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it, 64 * 1024) } }
        if (!tmp.renameTo(dest)) {
            tmp.delete()
            throw IOException("Could not save the file")
        }
    }

    private fun open(url: String, token: String?): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 3000
        conn.readTimeout = 15_000
        conn.useCaches = false
        if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
        return conn
    }

    private fun notifyChanged() {
        main.post { onChanged?.invoke() }
    }
}
