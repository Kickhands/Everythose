package com.everythose.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * One screen. Empty search box: browse folders. Typing: instant search.
 * Long-press anything for actions (open, share, rename, move, delete).
 */
class MainActivity : Activity() {

    private enum class Scope { PHONE, PC, ALL }

    private companion object {
        const val MAX_SHOWN = 1000
        const val PC_POLL_MS = 3000L
        const val REQ_LOCAL_NETWORK = 1
        const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
        /** Location prefix for the connected PC's folder tree: "pc:" is its root, "pc:/Videos" a folder. */
        const val PC = "pc:"
        /** Marker for the secret folder's card on the home screen. */
        const val SECRET = "secret:"
        const val SECRET_GRACE_MS = 2 * 60 * 1000L
        const val SOURCE_URL = "https://github.com/Kickhands/Everythose"
        val searcher = Executors.newSingleThreadExecutor()
        val files = Executors.newFixedThreadPool(2)
        val generation = AtomicInteger()
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }

    private lateinit var query: EditText
    private lateinit var status: TextView
    private lateinit var list: ListView
    private lateinit var searchPanel: View
    private lateinit var permissionPanel: View
    private lateinit var rescanButton: TextView
    private lateinit var pcButton: TextView
    private lateinit var pathView: TextView
    private lateinit var newFolderButton: TextView
    private lateinit var moveBar: View
    private lateinit var selectBar: View
    private lateinit var selectLabel: TextView
    private lateinit var moveLabel: TextView
    private lateinit var moveHere: TextView
    private lateinit var scopeViews: Map<Scope, TextView>
    private lateinit var header: View
    private lateinit var headline: TextView
    private lateinit var pathRow: View
    private lateinit var statusRow: View
    private lateinit var home: View
    private lateinit var pull: PullRefreshLayout
    private lateinit var homeContent: LinearLayout
    private val adapter = ResultAdapter()
    private val main = Handler(Looper.getMainLooper())
    private var scope = Scope.ALL
    private var lastKey = ""
    private var pendingNetworkAction: (() -> Unit)? = null

    /** Where the browser is: null = the top list (internal, sd card, pc), a local path, or PC + path. */
    private var loc: String? = null
    /** Local files and folders being moved, while the user picks where to put them. */
    private var moving: List<String>? = null

    /** Files picked in selection mode, by star key. Empty = not selecting. */
    private val selected = LinkedHashMap<String, Picked>()
    /** The place (folder, search, scope) the selection was made in; leaving it ends the selection. */
    private var selectedIn = ""

    /** The secret folder's path (inside this app's private storage). */
    private lateinit var secretPath: String
    private var leftForSecretFile = false
    private var stoppedAt = 0L
    private var pendingUpdate: Updater.Release? = null

    private val backCallback = OnBackInvokedCallback { goBack() }
    private var backRegistered = false

    private val poll = object : Runnable {
        override fun run() {
            Remote.refresh()
            main.postDelayed(this, PC_POLL_MS)
        }
    }

    /** Applies the theme chosen in settings (system / light / dark) before any view is made. */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Theme.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        Remote.init(this)
        Updater.noteStarted(this)?.let { toast("updated to $it"); Updater.cleanup(this) }
        if (savedInstanceState == null && Updater.dueForAutoCheck(this)) checkForUpdate(manual = false)
        Stars.init(this)
        secretPath = Secret.dir(this).path

        query = findViewById(R.id.query)
        status = findViewById(R.id.status)
        list = findViewById(R.id.list)
        searchPanel = findViewById(R.id.search_panel)
        permissionPanel = findViewById(R.id.permission_panel)
        rescanButton = findViewById(R.id.rescan)
        pcButton = findViewById(R.id.pc_button)
        pathView = findViewById(R.id.path)
        newFolderButton = findViewById(R.id.new_folder)
        moveBar = findViewById(R.id.move_bar)
        selectBar = findViewById(R.id.select_bar)
        selectLabel = findViewById(R.id.select_label)
        moveLabel = findViewById(R.id.move_label)
        moveHere = findViewById(R.id.move_here)
        header = findViewById(R.id.header)
        headline = findViewById(R.id.headline)
        pathRow = findViewById(R.id.path_row)
        statusRow = findViewById(R.id.status_row)
        home = findViewById(R.id.home)
        pull = findViewById(R.id.pull)
        homeContent = findViewById(R.id.home_content)
        scopeViews = mapOf(
            Scope.PHONE to findViewById(R.id.scope_phone),
            Scope.PC to findViewById(R.id.scope_pc),
            Scope.ALL to findViewById(R.id.scope_all),
        )

        // Draw edge to edge, but keep content clear of the status bar, nav bar and keyboard.
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsets.CONSUMED
        }

        adapter.isSelected = { it in selected }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> tap(pos) }
        list.setOnItemLongClickListener { _, _, pos, _ ->
            if (selected.isNotEmpty()) toggleSelected(pos) else showActions(pos)
            true
        }

        query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = refresh()
        })

        val prefs = getSharedPreferences("ui", Context.MODE_PRIVATE)
        scope = runCatching { Scope.valueOf(prefs.getString("scope", "ALL")!!) }.getOrDefault(Scope.ALL)
        for ((s, v) in scopeViews) v.setOnClickListener {
            scope = s
            prefs.edit().putString("scope", s.name).apply()
            // Keep the current folder if it belongs to the chosen scope, otherwise go to the top.
            val l = loc
            if (l != null && ((s == Scope.PHONE && l.startsWith(PC)) || (s == Scope.PC && !l.startsWith(PC)))) loc = null
            refresh()
        }

        findViewById<View>(R.id.settings_button).setOnClickListener { showSettings() }
        pull.onRefresh = { pullRefresh() }
        rescanButton.setOnClickListener { Index.rescan(this) }
        pcButton.setOnClickListener { if (Remote.server == null) showPairDialog() else showPcDialog() }
        pathView.setOnClickListener { if (query.text.isEmpty()) up() }
        newFolderButton.setOnClickListener { askNewFolder() }
        moveHere.setOnClickListener { moveHere() }
        findViewById<View>(R.id.move_cancel).setOnClickListener { moving = null; refresh() }
        findViewById<View>(R.id.select_cancel).setOnClickListener { endSelection() }
        findViewById<View>(R.id.select_all).setOnClickListener { selectAll() }
        findViewById<View>(R.id.select_actions).setOnClickListener { showSelectionActions() }
        status.setOnClickListener { Toast.makeText(this, status.contentDescription, Toast.LENGTH_LONG).show() }
        findViewById<View>(R.id.grant).setOnClickListener { askForAllFilesAccess() }

        files.execute { cleanDownloadCache() }
        handlePairLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handlePairLink(intent)
    }

    override fun onResume() {
        super.onResume()
        // Back from "Install unknown apps" settings: carry on with the update if it was allowed.
        pendingUpdate?.let { if (packageManager.canRequestPackageInstalls()) { pendingUpdate = null; startUpdate(it) } }
        Remote.onChanged = { refresh() }
        main.post(poll)
        if (Environment.isExternalStorageManager()) {
            Index.onChanged = { refresh() }
            Index.start(this)
        }
        refresh()
    }

    override fun onPause() {
        super.onPause()
        Index.onChanged = null
        Remote.onChanged = null
        main.removeCallbacks(poll)
    }

    override fun onStart() {
        super.onStart()
        // The secret folder locks whenever the app leaves the screen, except for a short
        // trip to another app to view one of its files.
        if (Secret.unlocked && (!leftForSecretFile || System.currentTimeMillis() - stoppedAt > SECRET_GRACE_MS)) {
            Secret.unlocked = false
        }
        leftForSecretFile = false
    }

    override fun onStop() {
        super.onStop()
        stoppedAt = System.currentTimeMillis()
    }

    private fun askForAllFilesAccess() {
        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    // ---------- screen state ----------

    private val hasFiles get() = Environment.isExternalStorageManager()
    private val searching get() = query.text.isNotEmpty() && moving == null
    private fun isLocalFolder(l: String?) = l != null && !l.startsWith(PC)

    /** Redraws everything that depends on state, then fills the list (browse or search). */
    private fun refresh() {
        if (Remote.state == Remote.State.REVOKED) {
            toast("The PC removed this phone. Connect again with a new code.")
            Remote.disconnect(this)
            if (loc?.startsWith(PC) == true) loc = null
        }
        if (Remote.server == null && loc?.startsWith(PC) == true) loc = null
        // Secret folder: never shown while locked; locks as soon as you leave it.
        val inSecret = isSecret(loc)
        if (inSecret && !Secret.unlocked) loc = null
        if (!isSecret(loc)) Secret.unlocked = false
        // No screenshots or app-switcher previews while the secret folder is on screen.
        if (isSecret(loc)) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)

        for ((s, v) in scopeViews) v.isSelected = s == scope
        val server = Remote.server
        pcButton.text = when {
            server == null -> getString(R.string.connect_pc)
            Remote.state == Remote.State.OK -> server.name.lowercase()
            else -> server.name.lowercase() + " · offline"
        }

        val showPermission = !hasFiles && scope != Scope.PC
        permissionPanel.visibility = if (showPermission) View.VISIBLE else View.GONE
        searchPanel.visibility = if (showPermission) View.GONE else View.VISIBLE

        if (selected.isNotEmpty() && selectedIn != placeKey()) selected.clear()
        updateSelectBar()

        val m = moving
        moveBar.visibility = if (m != null) View.VISIBLE else View.GONE
        if (m != null) {
            moveLabel.text = "move  " + if (m.size == 1) File(m[0]).name else itemCount(m.size)
            moveHere.isEnabled = isLocalFolder(loc)
        }
        query.isEnabled = m == null
        val atHome = !searching && loc == null
        header.visibility = if (atHome) View.VISIBLE else View.GONE
        home.visibility = if (atHome) View.VISIBLE else View.GONE
        list.visibility = if (atHome) View.GONE else View.VISIBLE
        pathRow.visibility = if (!atHome && !searching) View.VISIBLE else View.GONE
        statusRow.visibility = if (atHome) View.GONE else View.VISIBLE
        newFolderButton.visibility = if (!searching && isLocalFolder(loc)) View.VISIBLE else View.GONE
        rescanButton.visibility = if (searching) View.VISIBLE else View.GONE
        pathView.text = "‹   " + placeLabel(loc)
        updateBackCallback()

        if (searching) runSearch() else browse()
    }

    /** Pulled down: scan the phone again and ask the PC for changes, whichever of them is on screen. */
    private fun pullRefresh() {
        val since = android.os.SystemClock.uptimeMillis()
        var waiting = 1
        val done = {
            if (--waiting == 0) {
                refresh()
                // A scan can take a blink; keep the ring long enough to see that something happened.
                val left = 500 - (android.os.SystemClock.uptimeMillis() - since)
                main.postDelayed({ pull.finish() }, left.coerceAtLeast(0))
            }
        }
        if (hasFiles && scope != Scope.PC) { waiting++; Index.rescan(this, done) }
        if (Remote.server != null && scope != Scope.PHONE) { waiting++; Remote.refresh(done) }
        done()
    }

    private fun isSecret(path: String?) = path != null && (path == secretPath || path.startsWith("$secretPath/"))

    private fun placeLabel(l: String?): String = when {
        l == null -> "everything"
        isSecret(l) -> ("secret" + l.removePrefix(secretPath)).replace("/", " / ")
        l.startsWith(PC) -> Format.remotePlace(l.removePrefix(PC), Remote.server?.name?.lowercase() ?: "pc")
        else -> Format.place(l)
    }

    // ---------- browse ----------

    private fun browse() {
        val l = loc ?: return buildHome()
        val key = "browse\u0000$l\u0000$scope"
        val gen = generation.incrementAndGet()
        searcher.execute {
            val t0 = System.nanoTime()
            val snap = if (l.startsWith(PC)) pcListing(l.removePrefix(PC)) else localListing(l)
            val result = SearchResult(
                arrayOf(snap), ByteArray(snap.size), IntArray(snap.size) { it }, snap.size,
                (System.nanoTime() - t0) / 1000,
            )
            main.post {
                if (generation.get() != gen) return@post
                adapter.browsing = true
                show(result, key)
                val n = result.total
                status.text = when (n) {
                    0 -> "empty"
                    1 -> "1 item"
                    else -> "${Format.count(n)} items"
                } + (pcNote()?.let { "  ·  $it" } ?: "")
            }
        }
    }

    // ---------- home ----------

    /** Works out the home screen's numbers off the main thread, then draws it. */
    private fun buildHome() {
        val gen = generation.incrementAndGet()
        val scopeNow = scope
        val vols = if (hasFiles && scopeNow != Scope.PC) Index.volumes(this) else emptyList()
        val snaps = snapshotsForScope()
        searcher.execute {
            val stats = Home.stats(vols.map { it.first }, snaps, Stars.snapshot())
            val folders = folderCards(vols, scopeNow)
            main.post { if (generation.get() == gen) renderHome(stats, folders) }
        }
    }

    /** internal, sd card, the PC, then common phone folders that exist. */
    private fun folderCards(vols: List<Pair<File, String>>, scope: Scope): List<Home.Folder> {
        val out = ArrayList<Home.Folder>()
        for ((dir, label) in vols) out += Home.Folder(label, Format.size(dir.usableSpace) + " free", dir.path)
        val s = Remote.server
        if (scope != Scope.PHONE && s != null) {
            out += Home.Folder(
                s.name.lowercase(),
                when (Remote.state) {
                    Remote.State.OK -> "pc · ${Format.count(Remote.snapshot.size)} items"
                    Remote.State.PAUSED -> "pc · paused"
                    Remote.State.CONNECTING, Remote.State.NONE -> "pc · connecting…"
                    else -> "pc · offline"
                },
                PC,
            )
        }
        if (scope != Scope.PC) {
            val n = Secret.itemCount(this)
            val detail = when {
                !Secret.hasPin(this) -> "set up"
                n == 1 -> "locked · 1 item"
                else -> "locked · ${Format.count(n)} items"
            }
            out += Home.Folder("secret", detail, SECRET, locked = true)
        }
        val root = vols.firstOrNull()?.first
        if (root != null) for (name in listOf("Download", "Documents", "DCIM", "Pictures", "Movies", "Music")) {
            val f = File(root, name)
            val n = f.list()?.count { !it.startsWith(".") } ?: continue
            out += Home.Folder(name.lowercase(), if (n == 1) "1 item" else "${Format.count(n)} items", f.path)
        }
        return out
    }

    private fun renderHome(st: Home.Stats, folders: List<Home.Folder>) {
        headline.text = when {
            st.total > 0 -> {
                val pct = (st.used * 100 / st.total).toInt()
                if (pct >= 85) "your storage is almost full." else "your storage is $pct% full."
            }
            Remote.server != null -> "your pc is connected."
            else -> "connect a pc to begin."
        }
        val scrollY = home.scrollY
        homeContent.removeAllViews()
        if (st.total > 0) homeContent.addView(storageCard(st))
        if (folders.isNotEmpty()) {
            homeContent.addView(sectionTitle("folders"))
            homeContent.addView(folderStrip(folders))
        }
        if (st.starred.isNotEmpty()) {
            homeContent.addView(sectionTitle("starred"))
            for ((snap, i) in st.starred) homeContent.addView(homeRow(snap, i))
        }
        homeContent.addView(sectionTitle("recent files"))
        if (st.recent.isEmpty()) {
            homeContent.addView(TextView(this).apply {
                text = "nothing here yet"
                setTextColor(getColor(R.color.muted))
                setPadding(dp(24), dp(4), dp(24), dp(4))
            })
        }
        for ((snap, i) in st.recent) homeContent.addView(homeRow(snap, i))
        home.post { home.scrollTo(0, scrollY) }
    }

    /** A file row on the home screen (starred or recent): tap opens, long-press shows actions. */
    private fun homeRow(snap: Snapshot, i: Int): View {
        val row = layoutInflater.inflate(R.layout.item_file, homeContent, false)
        row.background = ripple()
        val where = if (snap.remote) Remote.server?.name?.lowercase() ?: "pc"
            else Format.folderOf(snap.paths[i]).substringAfterLast(" / ")
        val detail = if (snap.dirs[i]) "$where  ·  folder"
            else "$where  ·  ${Format.size(snap.sizes[i])}  ·  ${Format.date(snap.mtimes[i])}"
        ResultAdapter.bind(row, snap, i, detail)
        val p = Picked(snap, i)
        row.setOnClickListener { if (p.dir) openFolder(p) else if (moving == null) openFile(p, share = false) }
        row.setOnLongClickListener { showActionsFor(p, offerShowInFolder = true); true }
        return row
    }

    /** The dark card: "4.1 GB of 12 GB used", a ring, and a bar per kind of file. */
    private fun storageCard(st: Home.Stats): View {
        val onCard = getColor(R.color.on_card)
        val cardMuted = getColor(R.color.card_muted)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = getDrawable(R.drawable.card_dark)
            setPadding(dp(22), dp(20), dp(22), dp(22))
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(24), dp(12), dp(24), 0) }
        }
        card.addView(TextView(this).apply { text = "storage"; setTextColor(cardMuted); textSize = 13f })
        card.addView(TextView(this).apply {
            text = "${Format.size(st.used)} of ${Format.size(st.total)} used"
            setTextColor(onCard); textSize = 17f
            setPadding(0, dp(2), 0, dp(18))
        })
        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        body.addView(RingView(this).apply {
            progress = st.used.toFloat() / st.total
            label = "${st.used * 100 / st.total}%"
        }, LinearLayout.LayoutParams(dp(92), dp(92)))
        val bars = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val max = st.categories.maxOf { it.bytes }.coerceAtLeast(1)
        for (c in st.categories) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            row.addView(TextView(this).apply { text = c.name; setTextColor(onCard); textSize = 13f },
                LinearLayout.LayoutParams(dp(74), WRAP))
            row.addView(BarView(this).apply { fraction = c.bytes.toFloat() / max },
                LinearLayout.LayoutParams(0, dp(4), 1f))
            row.addView(TextView(this).apply {
                text = Format.size(c.bytes); setTextColor(cardMuted); textSize = 12f; gravity = Gravity.END
            }, LinearLayout.LayoutParams(dp(62), WRAP))
            bars.addView(row)
        }
        body.addView(bars, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(20) })
        card.addView(body)
        return card
    }

    /** A sideways-scrolling row of rounded folder cards. */
    private fun folderStrip(folders: List<Home.Folder>): View {
        val strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(18), 0, dp(18), 0) }
        for (f in folders) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = getDrawable(R.drawable.card_light)
                foreground = ripple()
                setPadding(dp(16), dp(16), dp(16), dp(16))
                setOnClickListener { if (f.loc == SECRET) openSecret() else { loc = f.loc; refresh() } }
            }
            card.addView(ImageView(this).apply { setImageResource(if (f.locked) R.drawable.ic_lock else R.drawable.ic_folder) },
                LinearLayout.LayoutParams(dp(26), dp(26)))
            card.addView(TextView(this).apply {
                text = f.label; setTextColor(getColor(R.color.fg)); textSize = 15f
                isSingleLine = true; ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(20), 0, 0)
            })
            card.addView(TextView(this).apply {
                text = f.detail; setTextColor(getColor(R.color.muted)); textSize = 12f
                isSingleLine = true; ellipsize = TextUtils.TruncateAt.END
            })
            strip.addView(card, LinearLayout.LayoutParams(dp(136), WRAP).apply { setMargins(dp(6), 0, dp(6), 0) })
        }
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(strip)
        }
    }

    private fun sectionTitle(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(getColor(R.color.fg))
        textSize = 17f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(24), dp(28), dp(24), dp(10))
    }

    private fun ripple(): Drawable? {
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        return getDrawable(tv.resourceId)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun localListing(path: String): Snapshot {
        val children = File(path).listFiles().orEmpty()
            .filter { !it.name.startsWith(".") }
            .map { Scanner.itemOf(it) }
        return Snapshot.fromItems(sortFoldersFirst(children), sort = false)
    }

    /** Children of a PC folder, from the file list already on the phone (no network round trip). */
    private fun pcListing(rel: String): Snapshot {
        val snap = Remote.snapshot
        val children = ArrayList<Scanner.Item>()
        for (i in 0 until snap.size) {
            val p = snap.paths[i]
            if (p.substringBeforeLast('/', "") != rel || snap.names[i].startsWith(".")) continue
            children.add(Scanner.Item(p, snap.names[i], snap.sizes[i], snap.mtimes[i], snap.dirs[i]))
        }
        return Snapshot.fromItems(sortFoldersFirst(children), remote = true, sort = false)
    }

    private fun sortFoldersFirst(items: List<Scanner.Item>) = items.sortedWith { a, b ->
        if (a.dir != b.dir) (if (a.dir) -1 else 1) else a.name.compareTo(b.name, ignoreCase = true)
    }

    private fun up() {
        val l = loc ?: return
        loc = if (l.startsWith(PC)) {
            val rel = l.removePrefix(PC)
            if (rel.isEmpty()) null else PC + rel.substringBeforeLast('/', "")
        } else {
            if (l == secretPath || Index.volumes(this).any { it.first.path == l }) null else File(l).parent
        }
        refresh()
    }

    // ---------- search ----------

    private fun snapshotsForScope(): List<Snapshot> {
        val phone = if (hasFiles) Index.snapshot else Snapshot.EMPTY
        return when (scope) {
            Scope.PHONE -> listOf(phone)
            Scope.PC -> listOf(Remote.snapshot)
            Scope.ALL -> if (Remote.server != null) listOf(phone, Remote.snapshot) else listOf(phone)
        }
    }

    /** Runs the query on a background thread; an older query still running is abandoned. */
    private fun runSearch() {
        val text = query.text.toString()
        val snaps = snapshotsForScope()
        val key = "search\u0000$scope\u0000$text"
        val gen = generation.incrementAndGet()
        searcher.execute {
            val result = Search.run(snaps, Query.parse(text), MAX_SHOWN) { generation.get() != gen }
                ?: return@execute
            main.post {
                if (generation.get() != gen) return@post
                adapter.browsing = false
                show(result, key)
                showSearchStatus(result)
            }
        }
    }

    private fun show(result: SearchResult, key: String) {
        // Jump to the top only when the user went somewhere new, not when files changed underneath.
        val scrollToTop = key != lastKey
        lastKey = key
        if (selected.isNotEmpty()) {
            // Files that vanished underneath must not stay selected.
            val shown = HashSet<String>()
            for (pos in result.hits.indices) shown += Stars.keyOf(result.snapshotAt(pos), result.hits[pos])
            selected.keys.retainAll(shown)
            updateSelectBar()
            updateBackCallback()
        }
        adapter.result = result
        if (scrollToTop) list.post { list.setSelection(0) }
    }

    private fun showSearchStatus(r: SearchResult) {
        val sb = StringBuilder()
        sb.append(Format.count(r.total)).append(if (r.total == 1) " result" else " results")
        if (r.total > r.hits.size) sb.append(" (top ").append(Format.count(r.hits.size)).append(")")
        sb.append("  ·  ").append(if (r.micros < 1000) "<1 ms" else "${r.micros / 1000} ms")
        when {
            scope == Scope.PC || !hasFiles -> {}
            !Index.loaded -> sb.append("  ·  loading index…")
            Index.scanning -> sb.append("  ·  indexing…")
        }
        if (scope != Scope.PHONE) pcNote()?.let { sb.append("  ·  ").append(it) }
        status.text = sb

        val scan = if (Index.lastScanMs >= 0) "Last phone scan took %.1f s. ".format(Index.lastScanMs / 1000.0) else ""
        val pc = Remote.server?.let { "PC ${it.name} at ${it.address}: ${Format.count(Remote.snapshot.size)} items." } ?: "No PC connected."
        status.contentDescription = "Phone: ${Format.count(Index.snapshot.size)} items indexed. $scan$pc"
        rescanButton.isEnabled = !Index.scanning
    }

    private fun pcNote(): String? = when {
        Remote.server == null -> if (scope == Scope.PC) "no pc connected" else null
        else -> when (Remote.state) {
            Remote.State.OK, Remote.State.NONE -> null
            Remote.State.CONNECTING -> "pc connecting…"
            Remote.State.UNREACHABLE -> "pc offline"
            Remote.State.PAUSED -> "pc paused"
            Remote.State.REVOKED -> "pc removed this phone"
        }
    }

    // ---------- tap / long-press ----------

    private class Picked(val snap: Snapshot, val i: Int) {
        val path get() = snap.paths[i]
        val name get() = snap.names[i]
        val dir get() = snap.dirs[i]
        val remote get() = snap.remote || path == PC
    }

    private fun picked(pos: Int): Picked? {
        val r = adapter.result ?: return null
        if (pos !in 0 until r.hits.size) return null
        return Picked(r.snapshotAt(pos), r.hits[pos])
    }

    private fun tap(pos: Int) {
        if (selected.isNotEmpty()) return toggleSelected(pos)
        val p = picked(pos) ?: return
        if (p.dir) openFolder(p) else if (moving == null) openFile(p, share = false)
    }

    private fun openFolder(p: Picked) {
        loc = when {
            p.path == PC -> PC
            p.snap.remote -> PC + p.path
            else -> p.path
        }
        if (query.text.isNotEmpty()) query.setText("") else refresh() // setText refreshes by itself
    }

    private fun openFile(p: Picked, share: Boolean) {
        if (p.snap.remote) openRemote(p.path, p.name, share) else openLocal(p.path, p.name, share)
    }

    private fun showActions(pos: Int) {
        picked(pos)?.let { showActionsFor(it, offerShowInFolder = searching) { startSelection(pos) } }
    }

    private fun showActionsFor(p: Picked, offerShowInFolder: Boolean, onSelect: (() -> Unit)? = null) {
        if (moving != null) return
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (p.remote) {
            actions += "open" to { if (p.dir) openFolder(p) else openFile(p, false) }
            if (!p.dir) {
                actions += "save to phone" to { saveToPhone(p.path, p.name) }
                actions += "share" to { openFile(p, true) }
            }
        } else {
            actions += "open" to { if (p.dir) openFolder(p) else openFile(p, false) }
            if (!p.dir) actions += "share" to { openFile(p, true) }
            actions += "rename" to { askRename(p.path) }
            if (!p.dir && !isSecret(p.path) && Remote.server != null) actions += "send to pc" to { sendToPc(listOf(p.path)) }
            if (isSecret(p.path)) {
                actions += "move out" to { startMove(listOf(p.path)) }
            } else {
                actions += "move" to { startMove(listOf(p.path)) }
                actions += "move to secret" to { moveToSecret(listOf(p.path)) }
            }
            actions += "delete" to { askDelete(p.path, p.dir) }
        }
        val key = Stars.keyOf(p.snap, p.i)
        if (!isSecret(p.path)) actions.add(1, (if (Stars.has(key)) "unstar" else "star") to {
            toast(if (Stars.toggle(key)) "starred" else "unstarred")
            adapter.notifyDataSetChanged()
            refresh()
        })
        if (onSelect != null) actions.add(0, "select" to onSelect)
        if (offerShowInFolder) actions += "show in folder" to {
            loc = if (p.remote) PC + p.path.substringBeforeLast('/', "") else File(p.path).parent
            if (query.text.isNotEmpty()) query.setText("") else refresh()
        }
        AlertDialog.Builder(this)
            .setTitle(p.name)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    // ---------- select several ----------

    private fun itemCount(n: Int) = if (n == 1) "1 item" else "${Format.count(n)} items"

    private fun placeKey() = "$scope\u0000$loc\u0000${query.text}"

    private fun startSelection(pos: Int) {
        selected.clear()
        selectedIn = placeKey()
        // Put the keyboard away: from here on it's all tapping.
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            .hideSoftInputFromWindow(query.windowToken, 0)
        toggleSelected(pos)
    }

    private fun toggleSelected(pos: Int) {
        val p = picked(pos) ?: return
        val key = Stars.keyOf(p.snap, p.i)
        if (selected.remove(key) == null) selected[key] = p
        selectionChanged()
    }

    /** Selects everything in the list; a second tap clears it again. */
    private fun selectAll() {
        val n = adapter.count
        if (selected.size == n) return endSelection()
        for (pos in 0 until n) picked(pos)?.let { selected[Stars.keyOf(it.snap, it.i)] = it }
        selectionChanged()
    }

    private fun endSelection() {
        selected.clear()
        selectionChanged()
    }

    private fun selectionChanged() {
        adapter.notifyDataSetChanged()
        updateSelectBar()
        updateBackCallback()
    }

    private fun updateSelectBar() {
        selectBar.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
        selectLabel.text = "${Format.count(selected.size)} selected"
    }

    /** The long-press menu, for everything selected at once. Offers only what works on all of it. */
    private fun showSelectionActions() {
        val items = selected.values.toList()
        if (items.isEmpty()) return
        val keys = selected.keys.toList()
        val actions = ArrayList<Pair<String, () -> Unit>>()
        val noFolders = items.none { it.dir }
        val local = items.none { it.remote }
        val secret = local && items.all { isSecret(it.path) }
        // A search can list a folder and also files inside it: acting on the folder covers those.
        val paths = topMost(items.map { it.path })

        if (!secret) {
            val allStarred = keys.all { Stars.has(it) }
            actions += (if (allStarred) "unstar" else "star") to {
                Stars.setAll(keys, !allStarred)
                toast("${itemCount(keys.size)} ${if (allStarred) "unstarred" else "starred"}")
                endSelection()
            }
        }
        if (local) {
            if (noFolders) actions += "share" to { shareLocal(items.map { it.path }); endSelection() }
            if (noFolders && !secret && Remote.server != null) {
                actions += "send to pc" to { endSelection(); sendToPc(items.map { it.path }) }
            }
            actions += (if (secret) "move out" else "move") to { endSelection(); startMove(paths) }
            if (!secret) actions += "move to secret" to { endSelection(); moveToSecret(paths) }
            actions += "delete" to { askDeleteSeveral(paths) }
        } else if (noFolders && items.all { it.remote }) {
            actions += "save to phone" to { endSelection(); saveToPhone(items.map { it.path to it.name }) }
        }
        AlertDialog.Builder(this)
            .setTitle("${Format.count(items.size)} selected")
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    /** Drops paths that are inside another path in the list. */
    private fun topMost(paths: List<String>): List<String> {
        val all = paths.toHashSet()
        return paths.filter { p -> generateSequence(File(p).parent) { File(it).parent }.none { it in all } }
    }

    private fun askDeleteSeveral(paths: List<String>) {
        val inside = paths.sumOf { File(it).walkTopDown().count() - 1 }
        val extra = if (inside > 0) "This includes ${itemCount(inside)} inside the selected folders. " else ""
        AlertDialog.Builder(this)
            .setTitle("delete ${itemCount(paths.size)}?")
            .setMessage(extra + "This can't be undone.")
            .setPositiveButton("delete") { _, _ ->
                endSelection()
                runFileOp {
                    forEachItem(paths, "deleted") { path ->
                        FileOps.delete(path)
                        Stars.removed(path)
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun shareLocal(paths: List<String>) {
        if (paths.size == 1) return openLocal(paths[0], File(paths[0]).name, share = true)
        if (paths.any { isSecret(it) }) leftForSecretFile = true
        val uris = ArrayList(paths.map { FilesProvider.uriFor(this, it) })
        // One type for all if they match ("image/*" for mixed images), otherwise anything.
        val mimes = paths.map { FilesProvider.mimeOf(it) }.distinct()
        val groups = mimes.map { it.substringBefore('/') }.distinct()
        val send = Intent(Intent.ACTION_SEND_MULTIPLE)
            .setType(mimes.singleOrNull() ?: groups.singleOrNull()?.let { "$it/*" } ?: "*/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, uris[0]).apply {
            for (u in uris.drop(1)) addItem(ClipData.Item(u))
        }
        startActivity(Intent.createChooser(send, itemCount(paths.size))
                .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(this, ShareActivity::class.java))))
    }

    // ---------- file actions ----------

    private fun askRename(path: String) {
        val f = File(path)
        val input = EditText(this).apply {
            setText(f.name)
            setSingleLine()
            // Select the name without the extension, like desktop file managers.
            val dot = f.name.lastIndexOf('.')
            setSelection(0, if (!f.isDirectory && dot > 0) dot else f.name.length)
        }
        nameDialog("rename", input) { newName ->
            runFileOp {
                val dest = FileOps.rename(path, newName)
                Stars.moved(path, dest.path)
                Index.apply(this, listOf(path), listOf(dest))
                FileOps.notifyMedia(this, path, dest.path)
                null
            }
        }
    }

    private fun askNewFolder() {
        val parent = loc?.takeIf { isLocalFolder(it) } ?: return
        val input = EditText(this).apply { setSingleLine(); hint = "folder name" }
        nameDialog("new folder", input) { name ->
            runFileOp {
                val dir = FileOps.newFolder(parent, name)
                Index.apply(this, emptyList(), listOf(dir))
                null
            }
        }
    }

    private fun askDelete(path: String, isDir: Boolean) {
        val f = File(path)
        val inside = if (isDir) f.walkTopDown().count() - 1 else 0
        val msg = when {
            !isDir -> "This can't be undone."
            inside == 0 -> "The folder is empty. This can't be undone."
            inside == 1 -> "The folder and the 1 item inside it will be deleted. This can't be undone."
            else -> "The folder and the ${Format.count(inside)} items inside it will be deleted. This can't be undone."
        }
        AlertDialog.Builder(this)
            .setTitle("delete \"${f.name}\"?")
            .setMessage(msg)
            .setPositiveButton("delete") { _, _ ->
                runFileOp {
                    FileOps.delete(path)
                    Stars.removed(path)
                    Index.apply(this, listOf(path), emptyList())
                    FileOps.notifyMedia(this, path)
                    "deleted"
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun startMove(paths: List<String>) {
        moving = paths
        if (query.text.isNotEmpty()) query.setText("")
        if (!isLocalFolder(loc)) loc = File(paths.first()).parent
        refresh()
        toast("open the folder to move ${if (paths.size == 1) "it" else "them"} to, then tap \"move here\"")
    }

    private fun moveHere() {
        val src = moving ?: return
        val dest = loc?.takeIf { isLocalFolder(it) } ?: return
        runFileOp {
            val added = ArrayList<File>()
            val msg = forEachItem(src, "moved", added) { path ->
                val moved = FileOps.move(path, dest)
                if (isSecret(moved.path)) Stars.removed(path) else Stars.moved(path, moved.path)
                added += moved
            }
            main.post { moving = null; refresh() }
            msg
        }
    }

    /**
     * Runs [op] on each path, carrying on past failures, then updates the index once for everything
     * that changed. Throws only if nothing worked, so a failed move can be tried in another folder.
     */
    private fun forEachItem(paths: List<String>, done: String, added: List<File> = emptyList(), op: (String) -> Unit): String {
        var firstError: IOException? = null
        val ok = ArrayList<String>()
        for (path in paths) try {
            op(path)
            ok += path
        } catch (e: IOException) {
            if (firstError == null) firstError = e
        }
        if (ok.isNotEmpty()) {
            Index.apply(this, ok, added)
            FileOps.notifyMedia(this, *(ok + added.map { it.path }).toTypedArray())
        }
        val error = firstError ?: return if (paths.size == 1) done else "${itemCount(ok.size)} $done"
        if (ok.isEmpty()) throw error
        return "${itemCount(ok.size)} $done  ·  ${paths.size - ok.size} failed: ${error.message}"
    }

    // ---------- settings ----------

    private fun showSettings() {
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
        val items = arrayOf(
            "theme  ·  ${Theme.label(Theme.get(this))}",
            "check for updates",
            "source code  ·  github  ↗",
            "version  ·  $version",
        )
        AlertDialog.Builder(this)
            .setTitle("settings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> askTheme()
                    1 -> checkForUpdate(manual = true)
                    2 -> try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SOURCE_URL)))
                    } catch (_: ActivityNotFoundException) {
                        toast("no browser found")
                    }
                }
            }
            .setNegativeButton("close", null)
            .show()
    }

    private fun askTheme() {
        val modes = arrayOf(Theme.SYSTEM, Theme.LIGHT, Theme.DARK)
        val current = modes.indexOf(Theme.get(this))
        AlertDialog.Builder(this)
            .setTitle("theme")
            .setSingleChoiceItems(modes.map { Theme.label(it) }.toTypedArray(), current) { d, which ->
                d.dismiss()
                if (which != current) {
                    Theme.set(this, modes[which])
                    recreate()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------- updates ----------

    /** Asks GitHub for a newer release. Automatic checks stay quiet unless there is one. */
    private fun checkForUpdate(manual: Boolean) {
        if (manual) toast("checking for updates…")
        files.execute {
            val result = runCatching { Updater.check(this) }
            main.post {
                if (isFinishing || isDestroyed) return@post
                val r = result.getOrNull()
                when {
                    result.isFailure -> if (manual) toast("couldn't check for updates · ${result.exceptionOrNull()?.message ?: "no connection"}")
                    r == null -> if (manual) toast("you're up to date · ${Updater.current(this)}")
                    !manual && Updater.skipped(this, r.version) -> {}
                    else -> showUpdate(r, manual)
                }
            }
        }
    }

    private fun showUpdate(r: Updater.Release, manual: Boolean) {
        val notes = r.notes.lineSequence()
            .map { it.trim().removePrefix("#").removePrefix("#").removePrefix("#").trim().replace("**", "").replace("`", "") }
            .filter { it.isNotEmpty() && !it.startsWith("|") }
            .joinToString("\n")
            .let { if (it.length > 500) it.take(500).trimEnd() + "…" else it }
        val size = if (r.size > 0) "  ·  ${Format.size(r.size)}" else ""
        val b = AlertDialog.Builder(this)
            .setTitle("update available")
            .setMessage("version ${r.version}$size\nyou have ${Updater.current(this)}" + if (notes.isNotEmpty()) "\n\n$notes" else "")
            .setPositiveButton("update") { _, _ -> startUpdate(r) }
            .setNegativeButton("later", null)
        if (!manual) b.setNeutralButton("skip this version") { _, _ -> Updater.skip(this, r.version) }
        b.show()
    }

    /** Downloads the new APK, then hands it to Android's installer, which updates in place. */
    private fun startUpdate(r: Updater.Release) {
        if (!packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle("allow updates")
                .setMessage("Android needs your OK once to let Everythose install its own updates. " +
                    "Turn on \"Allow from this source\", then come back.")
                .setPositiveButton("open settings") { _, _ ->
                    pendingUpdate = r
                    startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        val progress = AlertDialog.Builder(this)
            .setTitle("updating")
            .setMessage("downloading ${r.version}…")
            .setCancelable(false)
            .show()
        files.execute {
            val result = runCatching {
                Updater.download(this, r) { pct ->
                    if (pct >= 0) main.post { progress.setMessage("downloading ${r.version}…  $pct%") }
                }
            }
            main.post {
                progress.dismiss()
                val apk = result.getOrElse {
                    toast("update failed · ${it.message ?: "download error"}")
                    return@post
                }
                val install = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(FilesProvider.uriFor(this, apk.path), "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try {
                    startActivity(install)
                } catch (_: ActivityNotFoundException) {
                    toast("no installer found")
                }
            }
        }
    }

    // ---------- secret folder ----------

    /** Moves phone files or folders into the secret folder (setting up a PIN first if needed). */
    private fun moveToSecret(paths: List<String>) {
        withSecretPin {
            runFileOp {
                val dir = Secret.dir(this)
                forEachItem(paths, "moved to secret") { path ->
                    FileOps.move(path, dir.path, FileOps.uniqueFile(dir, File(path).name).name)
                    Stars.removed(path)
                }
            }
        }
    }

    /** The secret card: ask for the PIN (or create one), then show the folder. */
    private fun openSecret() {
        val show = { Secret.unlocked = true; loc = secretPath; if (query.text.isNotEmpty()) query.setText("") else refresh() }
        if (!Secret.hasPin(this)) { setupPin(show); return }
        if (Secret.unlocked) { show(); return }
        pinDialog(
            "secret folder", "enter your pin",
            neutral = "forgot pin" to { askResetSecret() },
        ) { pin, dialog, input ->
            files.execute {
                val r = Secret.check(this, pin)
                main.post {
                    when (r) {
                        is Secret.Check.Ok -> { dialog.dismiss(); show() }
                        is Secret.Check.Wrong -> {
                            input.setText("")
                            input.error = if (r.triesBeforeWait > 1) "wrong pin · ${r.triesBeforeWait} tries left"
                                else if (r.triesBeforeWait == 1) "wrong pin · 1 try left" else "wrong pin"
                        }
                        is Secret.Check.Wait -> {
                            input.setText("")
                            input.error = "too many tries · wait ${waitText(r.seconds)}"
                        }
                    }
                }
            }
        }
    }

    /** Runs [action] once a PIN exists, asking the user to create one first if needed. */
    private fun withSecretPin(action: () -> Unit) {
        if (Secret.hasPin(this)) action() else setupPin { Secret.unlocked = false; action() }
    }

    private fun setupPin(onDone: () -> Unit) {
        pinDialog(
            "create a pin",
            "6 digits to open the secret folder.\n\nIf you forget it, the only way back in is to delete " +
                "everything in the secret folder. Its files are also deleted if you uninstall Everythose.",
        ) { first, d1, _ ->
            d1.dismiss()
            pinDialog("confirm pin", "type the same 6 digits again") { second, d2, input ->
                if (second != first) { input.setText(""); input.error = "doesn't match"; return@pinDialog }
                d2.dismiss()
                files.execute {
                    Secret.setPin(this, first)
                    main.post { toast("pin set"); onDone() }
                }
            }
        }
    }

    private fun askResetSecret() {
        val n = Secret.itemCount(this)
        AlertDialog.Builder(this)
            .setTitle("delete the secret folder?")
            .setMessage(
                (if (n == 0) "It's empty. " else "The ${Format.count(n)} items in it will be deleted. ") +
                    "This can't be undone. Then you can create a new pin."
            )
            .setPositiveButton("delete") { _, _ ->
                runFileOp { Secret.reset(this); "secret folder deleted" }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** A 6-digit PIN box. [onPin] runs when 6 digits are typed (or ok is tapped). */
    private fun pinDialog(
        title: String,
        message: String,
        neutral: Pair<String, () -> Unit>? = null,
        onPin: (String, AlertDialog, EditText) -> Unit,
    ) {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(android.text.InputFilter.LengthFilter(6))
            gravity = Gravity.CENTER
            textSize = 28f
            letterSpacing = 0.5f
            setSingleLine()
        }
        val box = android.widget.FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setView(box)
            .setPositiveButton("ok", null)
            .setNegativeButton(R.string.cancel, null)
        if (neutral != null) builder.setNeutralButton(neutral.first) { _, _ -> neutral.second() }
        val dialog = builder.create()
        val submit = {
            val pin = input.text.toString()
            if (Secret.isValidPin(pin)) onPin(pin, dialog, input) else input.error = "6 digits"
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { if (s?.length == 6) submit() }
        })
        dialog.setOnShowListener {
            input.requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submit() }
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    private fun waitText(seconds: Long) = if (seconds < 60) "${seconds}s" else "${(seconds + 59) / 60} min"

    /** Sends phone files to the PC's inbox folder. */
    private fun sendToPc(paths: List<String>) {
        withLocalNetwork { Sender.send(this, paths.map { Sender.ofFile(it) }) { toastLong(it) } }
    }

    /** Copies a PC file into the phone's Download folder. */
    private fun saveToPhone(remotePath: String, name: String) = saveToPhone(listOf(remotePath to name))

    /** Copies PC files (path to name) into Download, one after another. */
    private fun saveToPhone(items: List<Pair<String, String>>) {
        if (!hasFiles) { toast("Allow file access first"); return }
        toast(if (items.size == 1) "saving ${items[0].second}…" else "saving ${itemCount(items.size)}…")
        withLocalNetwork {
            runFileOp {
                val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val saved = ArrayList<File>()
                var firstError: IOException? = null
                for ((remotePath, name) in items) try {
                    val dest = FileOps.uniqueFile(downloads, name)
                    Remote.download(Remote.link(remotePath), dest)
                    saved += dest
                } catch (e: IOException) {
                    if (firstError == null) firstError = e
                }
                if (saved.isEmpty()) throw firstError ?: IOException("Nothing to save")
                Index.apply(this, emptyList(), saved)
                FileOps.notifyMedia(this, *saved.map { it.path }.toTypedArray())
                val where = if (items.size == 1) Format.place(saved[0].path) else Format.place(downloads.path)
                val what = if (items.size == 1) "saved to $where" else "${itemCount(saved.size)} saved to $where"
                if (firstError == null) what else "$what  ·  ${items.size - saved.size} failed: ${firstError.message}"
            }
        }
    }

    /** Runs a file operation off the main thread; shows its message or error, then refreshes. */
    private fun runFileOp(op: () -> String?) {
        files.execute {
            val msg = try { op() } catch (e: IOException) { e.message ?: "Something went wrong" }
            main.post {
                msg?.let { toast(it) }
                refresh()
            }
        }
    }

    private fun nameDialog(title: String, input: EditText, onOk: (String) -> Unit) {
        val box = android.widget.FrameLayout(this).apply {
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 3, pad, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("ok", null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            input.requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val err = FileOps.checkName(input.text.toString().trim())
                if (err != null) input.error = err else { dialog.dismiss(); onOk(input.text.toString()) }
            }
        }
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
    }

    // ---------- back ----------

    /** Back: end a selection, then clear the search, then go up a folder, then cancel a move, then leave the app. */
    private fun goBack() {
        when {
            selected.isNotEmpty() -> endSelection()
            query.text.isNotEmpty() && moving == null -> query.setText("")
            loc != null -> up()
            moving != null -> { moving = null; refresh() }
        }
    }

    /** Only take over Back when there is somewhere to go back to, so the system gesture works otherwise. */
    private fun updateBackCallback() {
        val need = query.text.isNotEmpty() || loc != null || moving != null
        if (need == backRegistered) return
        if (need) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback)
        else onBackInvokedDispatcher.unregisterOnBackInvokedCallback(backCallback)
        backRegistered = need
    }

    // ---------- open / share ----------

    private fun openLocal(path: String, name: String, share: Boolean) {
        if (isSecret(path)) leftForSecretFile = true
        val uri = FilesProvider.uriFor(this, path)
        val mime = FilesProvider.mimeOf(path)
        if (share) {
            val send = Intent(Intent.ACTION_SEND)
                .setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(name, uri)
            startActivity(Intent.createChooser(send, name)
                .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(this, ShareActivity::class.java))))
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            toast("No app can open this file")
        }
    }

    /** Video and audio stream straight from the PC (with seeking); anything else is downloaded first. */
    private fun openRemote(path: String, name: String, share: Boolean) {
        val mime = FilesProvider.mimeOf(name)
        val stream = !share && (mime.startsWith("video/") || mime.startsWith("audio/"))
        toast(if (stream) "opening $name…" else "getting $name from the pc…")
        withLocalNetwork {
            files.execute {
                try {
                    val url = Remote.link(path)
                    if (stream) {
                        main.post {
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), mime))
                            } catch (_: ActivityNotFoundException) {
                                toast("No app can play this. Downloading instead…")
                                files.execute { downloadThenOpen(url, path, name, share = false) }
                            }
                        }
                    } else {
                        downloadThenOpen(url, path, name, share)
                    }
                } catch (e: Exception) {
                    main.post { toast(e.message ?: "Couldn't get the file") }
                }
            }
        }
    }

    private fun downloadThenOpen(url: String, path: String, name: String, share: Boolean) {
        try {
            // One folder per remote path, so two files with the same name never collide.
            val dest = File(cacheDir, "remote/" + Integer.toHexString(path.hashCode()) + "/" + name)
            Remote.download(url, dest)
            main.post { openLocal(dest.absolutePath, name, share) }
        } catch (e: Exception) {
            main.post { toast(e.message ?: "Download failed") }
        }
    }

    /** Downloaded PC files are kept for a day, then removed. */
    private fun cleanDownloadCache() {
        val cutoff = System.currentTimeMillis() - 24 * 3600 * 1000L
        File(cacheDir, "remote").walkBottomUp().forEach { f ->
            if (f.isFile && f.lastModified() < cutoff) f.delete()
            else if (f.isDirectory && f.list().isNullOrEmpty()) f.delete()
        }
    }

    // ---------- pairing ----------

    private fun isEmulator() = Build.FINGERPRINT.contains("generic") || Build.MODEL.startsWith("sdk_gphone")

    private fun deviceName(): String =
        Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL

    private fun showPairDialog(prefillAddress: String? = null, prefillCode: String? = null) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_pair, null)
        val address = view.findViewById<EditText>(R.id.address)
        val code = view.findViewById<EditText>(R.id.code)
        address.setText(prefillAddress ?: if (isEmulator()) "10.0.2.2:8787" else "")
        code.setText(prefillCode ?: "")
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.pair_title)
            .setView(view)
            .setPositiveButton(R.string.pair_connect, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val hp = Remote.parseAddress(address.text.toString())
                when {
                    hp == null -> address.error = "Type the address shown on the PC"
                    code.text.length != 6 -> code.error = "The code has 6 digits"
                    else -> {
                        dialog.dismiss()
                        pair(hp.first, hp.second, code.text.toString())
                    }
                }
            }
        }
        dialog.show()
    }

    private fun pair(host: String, port: Int, code: String) {
        withLocalNetwork {
            toast("connecting to $host:$port…")
            Remote.pair(this, host, port, code, deviceName()) { error ->
                if (error != null) {
                    AlertDialog.Builder(this).setTitle("Couldn't connect").setMessage(error)
                        .setPositiveButton(R.string.close, null).show()
                } else {
                    toast("connected to ${Remote.server?.name}")
                    if (scope == Scope.PHONE) {
                        scope = Scope.ALL
                        getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putString("scope", scope.name).apply()
                    }
                    refresh()
                }
            }
        }
    }

    private fun showPcDialog() {
        val s = Remote.server ?: return
        val stateText = when (Remote.state) {
            Remote.State.OK -> "Connected. ${Format.count(Remote.snapshot.size)} files and folders shared."
            Remote.State.CONNECTING, Remote.State.NONE -> "Connecting…"
            Remote.State.UNREACHABLE -> "Can't reach the PC. Is Everythose Desktop running, and is this phone on the same Wi-Fi?"
            Remote.State.PAUSED -> "Sharing is paused on the PC."
            Remote.State.REVOKED -> "The PC removed this phone."
        }
        AlertDialog.Builder(this)
            .setTitle(s.name)
            .setMessage("${s.address}\n\n$stateText\n\nFiles you send go to its Inbox folder. This phone can't change or delete files on the PC.")
            .setPositiveButton(R.string.close, null)
            .setNegativeButton(R.string.disconnect) { _, _ ->
                Remote.disconnect(this)
                refresh()
            }
            .show()
    }

    /** everythose://pair?h=HOST&p=PORT&c=CODE&n=NAME, from the QR code on the PC. */
    private fun handlePairLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "everythose" || data.host != "pair") return
        setIntent(Intent(this, MainActivity::class.java)) // don't handle it again on rotation
        val host = data.getQueryParameter("h") ?: return
        val port = data.getQueryParameter("p")?.toIntOrNull() ?: 8787
        val code = data.getQueryParameter("c") ?: ""
        val name = data.getQueryParameter("n") ?: host
        // Never connect silently from a link: show what will happen and let the user confirm.
        AlertDialog.Builder(this)
            .setTitle(R.string.pair_title)
            .setMessage("Connect to \"$name\" at $host:$port?\n\nIts shared folder will become searchable on this phone.")
            .setPositiveButton(R.string.pair_connect) { _, _ -> pair(host, port, code) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------- local network permission (Android 17+) ----------

    private fun withLocalNetwork(action: () -> Unit) {
        if (Build.VERSION.SDK_INT < 37 || checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED) {
            action()
            return
        }
        pendingNetworkAction = action
        requestPermissions(arrayOf(LOCAL_NETWORK), REQ_LOCAL_NETWORK)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_LOCAL_NETWORK) return
        val action = pendingNetworkAction
        pendingNetworkAction = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            action?.invoke()
            Remote.refresh()
        } else {
            toast("Without the local network permission, Everythose can't reach your PC.")
        }
    }

    private fun toastLong(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
