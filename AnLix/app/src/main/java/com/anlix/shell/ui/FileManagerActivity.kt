package com.anlix.shell.ui

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.anlix.shell.R
import com.anlix.shell.files.ConflictPolicy
import com.anlix.shell.files.FileCategory
import com.anlix.shell.files.FileEntry
import com.anlix.shell.files.FileManagerCore
import com.anlix.shell.files.FileOperations
import com.anlix.shell.files.FileTypeDetector
import com.anlix.shell.files.MediaSupport
import com.anlix.shell.files.OpResult
import com.anlix.shell.files.SortMode
import com.anlix.shell.ide.FileIconProvider
import com.anlix.shell.runtime.UbuntuRuntime
import com.anlix.shell.ui.media.MediaIntents
import com.anlix.shell.storage.AccessMode
import com.anlix.shell.storage.StorageVolumeScanner
import com.anlix.shell.storage.VolumeDescriptor
import com.anlix.shell.util.StorageHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Inbuilt graphical file manager.
 *
 * Opens on the Ubuntu root (the guest rootfs) and browses it like any other
 * folder tree, with shortcuts to Home, phone storage (/sdcard) and every
 * OTG/SD volume Android reports. Paths are shown the way Ubuntu sees them
 * (/home/ubuntu/…, /sdcard/…), never as host paths, except for places that
 * have no guest name.
 *
 * Design follows the Settings system: flat toolbar, icon tiles, chips and
 * the shared [CustomDialog] for every popup — no stock Android dialogs.
 * Listing, searching, copying and thumbnail decoding all run off the main
 * thread; big transfers show a cancellable progress dialog.
 */
class FileManagerActivity : AppCompatActivity() {

    private lateinit var toolbar: Toolbar
    private lateinit var shortcutsRow: LinearLayout
    private lateinit var breadcrumbRow: LinearLayout
    private lateinit var breadcrumbScroll: HorizontalScrollView
    private lateinit var searchInput: EditText
    private lateinit var searchClear: ImageView
    private lateinit var searchRecursiveChip: TextView
    private lateinit var listView: RecyclerView
    private lateinit var emptyView: View
    private lateinit var emptyIcon: ImageView
    private lateinit var emptyTitle: TextView
    private lateinit var emptySubtitle: TextView
    private lateinit var loadingView: ProgressBar
    private lateinit var statusView: TextView
    private lateinit var bottomBar: LinearLayout

    private lateinit var adapter: EntryAdapter

    private val runtime: UbuntuRuntime by lazy { UbuntuRuntime.getInstance(this) }
    private val rootfsDir: File get() = runtime.rootfsDir
    private val homeDir: File get() = File(rootfsDir, "home/ubuntu")

    // getSdcardMountDir probes the storage on every call; displayPath runs
    // per breadcrumb/search row, so cache it and drop the cache on resume
    // (all-files access may have been granted while we were away).
    private var cachedSdcardDir: File? = null
    private val sdcardDir: File
        get() = cachedSdcardDir ?: StorageHelper.getSdcardMountDir(this)
            .also { cachedSdcardDir = it }
    private val volumesDir: File get() = runtime.externalVolumesDir()

    private var currentDir: File = File("/")
    private val history = ArrayDeque<File>()
    private var entries: List<FileEntry> = emptyList()
    private var volumes: List<VolumeDescriptor> = emptyList()
    /** Host paths of volumes probed readable off the main thread. */
    private var readableVolumePaths: Set<String> = emptySet()

    private val selection = LinkedHashSet<String>()
    private var clipboard: List<File> = emptyList()
    private var clipboardCut = false

    private var showHidden = false
    private var sortMode = SortMode.NAME
    private var sortDescending = false
    private var searchRecursive = false
    private var searchActive = false

    private var loadJob: Job? = null
    private var searchJob: Job? = null
    private var operationRunning = false
    private var firstResume = true

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val dateFormat = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.ENGLISH)

    // Bounded by bytes, not entry count: a folder of camera photos must not
    // pin hundreds of megabytes in thumbnails.
    /** At most a few thumbnail decodes at once, however fast the list scrolls. */
    private val thumbnailSemaphore = Semaphore(3)

    private val thumbnailCache = object : LruCache<String, Bitmap>(THUMB_CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }

    /** Sniffed real categories, keyed like thumbnails (path|mtime|size). */
    private val categoryCache = LruCache<String, FileCategory>(CATEGORY_CACHE_ENTRIES)

    /** Header reads are tiny; a few at once, never blocking scroll. */
    private val sniffSemaphore = Semaphore(4)

    /** Keys with a sniff already running, so fast scrolling queues no
     *  duplicates. Touched on the main thread only. */
    private val sniffInFlight = HashSet<String>()

    private data class Shortcut(
        val label: String,
        val dir: File?,
        val volume: VolumeDescriptor? = null
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_file_manager)

        showHidden = prefs.getBoolean(KEY_SHOW_HIDDEN, false)
        sortMode = runCatching {
            SortMode.valueOf(prefs.getString(KEY_SORT_MODE, SortMode.NAME.name)!!)
        }.getOrDefault(SortMode.NAME)
        sortDescending = prefs.getBoolean(KEY_SORT_DESC, false)
        searchRecursive = prefs.getBoolean(KEY_SEARCH_RECURSIVE, false)

        bindViews()
        setupInsets()
        setupSearch()
        setupList()

        val restored = savedInstanceState?.getString(KEY_CURRENT_DIR)?.let { File(it) }
        // Always open on the Ubuntu root; before setup finishes its empty
        // state explains why, with phone storage one chip away.
        currentDir = if (restored != null && restored.isDirectory) restored else rootfsDir

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })

        refreshVolumes()
        loadCurrent()
        cleanShareCacheAsync()
    }

    override fun onResume() {
        super.onResume()
        if (firstResume) {
            firstResume = false
            return
        }
        // An OTG stick may have been plugged in (or storage access granted)
        // while we were away; rescan and show fresh sizes/dates.
        cachedSdcardDir = null
        refreshVolumes()
        if (!operationRunning && !searchActive) loadCurrent(preserveScroll = true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_CURRENT_DIR, currentDir.absolutePath)
    }

    // ── Setup ─────────────────────────────────────────────────────────────

    private fun bindViews() {
        toolbar = findViewById(R.id.fm_toolbar)
        shortcutsRow = findViewById(R.id.fm_shortcuts)
        breadcrumbRow = findViewById(R.id.fm_breadcrumb)
        breadcrumbScroll = findViewById(R.id.fm_breadcrumb_scroll)
        searchInput = findViewById(R.id.fm_search)
        searchClear = findViewById(R.id.fm_search_clear)
        searchRecursiveChip = findViewById(R.id.fm_search_recursive)
        listView = findViewById(R.id.fm_list)
        emptyView = findViewById(R.id.fm_empty)
        emptyIcon = findViewById(R.id.fm_empty_icon)
        emptyTitle = findViewById(R.id.fm_empty_title)
        emptySubtitle = findViewById(R.id.fm_empty_subtitle)
        loadingView = findViewById(R.id.fm_loading)
        statusView = findViewById(R.id.fm_status)
        bottomBar = findViewById(R.id.fm_bottom_bar)

        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        // The toolbar arrow leaves the file manager entirely; only the
        // system back button/gesture walks up through folders (handleBack).
        toolbar.setNavigationOnClickListener { finish() }
        // Tapping the empty space beside the breadcrumb copies the
        // current folder's full path (segment taps are handled in
        // updateBreadcrumb: ancestor = navigate, current = copy).
        breadcrumbScroll.setOnClickListener { copyPath(currentDir) }
        breadcrumbScroll.setOnLongClickListener {
            copyPath(currentDir)
            true
        }
        updateRecursiveChip()
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(toolbar) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(top = bars.top, left = bars.left, right = bars.right)
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(bottomBar) { view, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(bottom = maxOf(nav.bottom, ime.bottom) + dp(4))
            insets
        }
    }

    private fun setupSearch() {
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString().orEmpty()
                searchClear.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
                searchJob?.cancel()
                if (query.isBlank()) {
                    if (searchActive) {
                        searchActive = false
                        loadCurrent()
                    }
                    return
                }
                searchJob = lifecycleScope.launch {
                    delay(SEARCH_DEBOUNCE_MS)
                    runSearch(query.trim())
                }
            }
        })
        searchClear.setOnClickListener { searchInput.setText("") }
        searchRecursiveChip.setOnClickListener {
            searchRecursive = !searchRecursive
            prefs.edit().putBoolean(KEY_SEARCH_RECURSIVE, searchRecursive).apply()
            updateRecursiveChip()
            val query = searchInput.text.toString().trim()
            if (query.isNotEmpty()) {
                searchJob?.cancel()
                searchJob = lifecycleScope.launch { runSearch(query) }
            }
        }
    }

    private fun updateRecursiveChip() {
        searchRecursiveChip.setBackgroundResource(
            if (searchRecursive) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected
        )
        searchRecursiveChip.setTextColor(
            ContextCompat.getColor(
                this,
                if (searchRecursive) R.color.terminal_bg else R.color.text_secondary
            )
        )
    }

    private fun setupList() {
        adapter = EntryAdapter()
        listView.layoutManager = LinearLayoutManager(this)
        listView.adapter = adapter
        listView.setHasFixedSize(true)
    }

    // ── Path mapping ──────────────────────────────────────────────────────

    /**
     * Host root → guest prefix pairs, longest match wins in
     * [FileManagerCore.displayPath]. The rootfs maps to "" so its children
     * display as /usr, /home/ubuntu and so on.
     */
    private fun pathMappings(): List<Pair<File, String>> {
        val mappings = mutableListOf<Pair<File, String>>()
        mappings += rootfsDir to ""
        mappings += sdcardDir to "/sdcard"
        mappings += volumesDir to "/mnt"
        mappings += File("/storage") to "/storage"
        for (volume in volumes) {
            val host = volume.hostPath?.let { File(it) } ?: continue
            if (volume.primary) continue // already the /sdcard shortcut
            mappings += host to (volume.guestPath ?: "/storage/${volume.uuid}")
        }
        return mappings
    }

    private fun displayPath(file: File): String =
        FileManagerCore.displayPath(file, pathMappings())

    /** Roots the user may climb up to but not above. */
    private fun allowedRoots(): List<File> =
        pathMappings().map { it.first } + homeDir

    private fun isWithinAllowedRoots(dir: File): Boolean =
        allowedRoots().any { root ->
            FileManagerCore.relativeSegments(dir, root) != null
        }

    // ── Shortcuts ─────────────────────────────────────────────────────────

    private fun refreshVolumes() {
        lifecycleScope.launch {
            val scanned = withContext(Dispatchers.IO) {
                runCatching { StorageVolumeScanner(this@FileManagerActivity).scan() }
                    .getOrDefault(emptyList())
            }
            // Probing a pendrive with listFiles() can block; do it here, not
            // while building chips on the main thread.
            readableVolumePaths = withContext(Dispatchers.IO) {
                scanned.mapNotNull { it.hostPath }
                    .filter { path ->
                        val dir = File(path)
                        dir.isDirectory &&
                            runCatching { dir.listFiles() != null }.getOrDefault(false)
                    }
                    .toSet()
            }
            volumes = scanned
            buildShortcuts()
            updateBreadcrumb()
        }
    }

    private fun shortcuts(): List<Shortcut> {
        val list = mutableListOf(
            Shortcut("Ubuntu  /", rootfsDir),
            Shortcut("Home", homeDir),
            Shortcut("Phone storage", sdcardDir)
        )
        for (volume in volumes) {
            if (volume.primary) continue
            val host = volume.hostPath?.let { File(it) }
            val readable = host != null && host.absolutePath in readableVolumePaths
            when {
                readable -> list += Shortcut(volume.label, host, volume)
                volume.importedPath != null -> {
                    val imported = File(volumesDir, volume.label)
                    if (imported.isDirectory) {
                        list += Shortcut("${volume.label} (imported)", imported, volume)
                    } else {
                        list += Shortcut(volume.label, null, volume)
                    }
                }
                else -> list += Shortcut(volume.label, null, volume)
            }
        }
        return list
    }

    private fun buildShortcuts() {
        shortcutsRow.removeAllViews()
        val shortcuts = shortcuts()
        // The active shortcut is the longest root containing the current
        // folder, so Home lights up instead of Ubuntu when inside Home.
        val active = shortcuts
            .filter { it.dir != null }
            .filter { FileManagerCore.relativeSegments(currentDir, it.dir!!) != null }
            .maxByOrNull { it.dir!!.absolutePath.length }
        for (shortcut in shortcuts) {
            val chip = TextView(this).apply {
                text = shortcut.label
                textSize = 13f
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                isClickable = true
                isFocusable = true
                val selected = shortcut === active
                setBackgroundResource(
                    if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected
                )
                setTextColor(
                    ContextCompat.getColor(
                        this@FileManagerActivity,
                        when {
                            selected -> R.color.terminal_bg
                            shortcut.dir == null -> R.color.text_hint
                            else -> R.color.text_primary
                        }
                    )
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setOnClickListener {
                    val dir = shortcut.dir
                    if (dir == null) {
                        showVolumeUnavailable(shortcut.volume)
                    } else {
                        navigateTo(dir)
                    }
                }
            }
            shortcutsRow.addView(chip)
        }
    }

    private fun showVolumeUnavailable(volume: VolumeDescriptor?) {
        val label = volume?.label ?: "This volume"
        val message = when (volume?.accessMode) {
            AccessMode.SAF_TREE ->
                "\"$label\" is plugged in, but Android does not let AnLix read it " +
                    "directly. Import it from Settings → Storage & USB, or allow " +
                    "all-files access and try again."
            AccessMode.NONE ->
                "\"$label\" is not mounted or Android refused access to it. " +
                    "Reconnect the device and try again."
            else ->
                "\"$label\" cannot be opened right now. Allowing all-files access " +
                    "usually fixes phone and OTG storage."
        }
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_folder, ContextCompat.getColor(this, R.color.accent_yellow))
            .setTitle("Storage not accessible")
            .setMessage(message)
            .setPositiveButton("Permissions & access") {
                startActivity(Intent(this, PermissionsActivity::class.java))
            }
            .setNeutralButton("Close")
            .show()
    }

    // ── Breadcrumb ────────────────────────────────────────────────────────

    private fun updateBreadcrumb() {
        breadcrumbRow.removeAllViews()
        val trail = FileManagerCore.breadcrumbs(currentDir, pathMappings())
        trail.forEachIndexed { index, (label, dir) ->
            if (index > 0) {
                breadcrumbRow.addView(TextView(this).apply {
                    text = "›"
                    textSize = 15f
                    setTextColor(ContextCompat.getColor(this@FileManagerActivity, R.color.text_hint))
                    setPadding(dp(2), dp(4), dp(2), dp(4))
                })
            }
            val isLast = index == trail.lastIndex
            breadcrumbRow.addView(TextView(this).apply {
                text = label
                textSize = 14f
                typeface = android.graphics.Typeface.create(
                    if (isLast) "sans-serif-medium" else "sans-serif",
                    android.graphics.Typeface.NORMAL
                )
                setTextColor(
                    ContextCompat.getColor(
                        this@FileManagerActivity,
                        if (isLast) R.color.accent_green else R.color.text_secondary
                    )
                )
                // Plain text path, no pill chip: padding only keeps the
                // tap target comfortable, borderless ripple gives feedback.
                // Tap an ancestor to navigate there; tap the current
                // (green) folder to copy the full path. Long-press any
                // segment copies that segment's path.
                setPadding(dp(4), dp(6), dp(4), dp(6))
                isClickable = true
                isFocusable = true
                val ripple = android.util.TypedValue()
                theme.resolveAttribute(
                    android.R.attr.selectableItemBackgroundBorderless, ripple, true
                )
                setBackgroundResource(ripple.resourceId)
                contentDescription = if (isLast) {
                    "Current folder ${displayPath(dir)}. Tap to copy path"
                } else {
                    "Go to ${displayPath(dir)}. Long-press to copy path"
                }
                setOnClickListener {
                    if (isLast) copyPath(dir) else navigateTo(dir)
                }
                setOnLongClickListener {
                    copyPath(dir)
                    true
                }
            })
        }
        breadcrumbScroll.post {
            breadcrumbScroll.fullScroll(View.FOCUS_RIGHT)
        }
        // The breadcrumb above the search bar is the one place the path
        // shows; the toolbar keeps just the back arrow and "Files" (no
        // duplicate subtitle path under the title).
        supportActionBar?.subtitle = null
        buildShortcuts()
    }

    // ── Navigation ────────────────────────────────────────────────────────

    /**
     * Guest bind mounts have no real host folder behind them: rootfs/sdcard
     * is an empty mount point, the phone storage is bound over it inside
     * Ubuntu. Redirect those to the real host folder so browsing /sdcard
     * from the Ubuntu root shows the phone, not an empty directory.
     */
    private fun resolveMountRedirect(dir: File): File? {
        val segments = FileManagerCore.relativeSegments(dir, rootfsDir) ?: return dir
        if (segments.size != 1) return dir
        return when (segments[0]) {
            "sdcard" -> sdcardDir
            "mnt" -> volumesDir
            "storage" -> File("/storage").takeIf {
                runCatching { it.listFiles() != null }.getOrDefault(false)
            } ?: dir
            // Virtual filesystems exist only inside the guest; their host
            // mount points are empty and would mislead.
            "proc", "sys", "dev" -> null
            else -> dir
        }
    }

    private fun navigateTo(dir: File, pushHistory: Boolean = true) {
        val resolved = resolveMountRedirect(dir)
        if (resolved == null) {
            CustomDialog.Builder(this)
                .setIcon(R.drawable.ic_info, ContextCompat.getColor(this, R.color.accent_cyan))
                .setTitle("Virtual folder")
                .setMessage(
                    "\"${dir.name}\" is a virtual filesystem that exists only " +
                        "inside Ubuntu. Open it from the terminal instead."
                )
                .setPositiveButton("OK")
                .show()
            return
        }
        if (!resolved.isDirectory &&
            resolved.absolutePath != rootfsDir.absolutePath
        ) {
            toast("\"${resolved.name}\" is not a folder or is no longer available.")
            return
        }
        // A missing rootfs still navigates: the empty state explains that
        // Ubuntu setup has not run yet instead of a bare toast.
        if (resolved.absolutePath == currentDir.absolutePath && !searchActive) {
            loadCurrent(preserveScroll = true)
            return
        }
        if (pushHistory) history.addLast(currentDir)
        currentDir = resolved
        clearSelection()
        if (searchInput.text.isNotEmpty()) {
            searchActive = false
            searchInput.setText("")
        }
        loadCurrent()
    }

    private fun goUp(): Boolean {
        val parent = currentDir.parentFile ?: return false
        // Climb only while the parent is still inside a known root, so Up
        // from the Ubuntu root cannot wander into the app's private folder.
        if (!isWithinAllowedRoots(parent)) return false
        if (parent.absolutePath == currentDir.absolutePath) return false
        history.addLast(currentDir)
        currentDir = parent
        clearSelection()
        loadCurrent()
        return true
    }

    private fun handleBack() {
        when {
            selection.isNotEmpty() -> clearSelection()
            searchActive || searchInput.text.isNotEmpty() -> searchInput.setText("")
            history.isNotEmpty() -> {
                val previous = history.removeLast()
                if (previous.isDirectory) {
                    currentDir = previous
                    clearSelection()
                    loadCurrent()
                } else {
                    handleBack()
                }
            }
            goUp() -> Unit
            else -> finish()
        }
    }

    // ── Listing and search ────────────────────────────────────────────────

    private fun loadCurrent(preserveScroll: Boolean = false) {
        searchActive = false
        val dir = currentDir
        val scrollState = if (preserveScroll) {
            (listView.layoutManager as? LinearLayoutManager)?.onSaveInstanceState()
        } else null
        loadJob?.cancel()
        if (entries.isEmpty()) loadingView.visibility = View.VISIBLE
        updateBreadcrumb()
        updateBottomBar()
        loadJob = lifecycleScope.launch {
            val listed = withContext(Dispatchers.IO) {
                FileManagerCore.listEntries(dir, showHidden, sortMode, sortDescending)
            }
            if (dir.absolutePath != currentDir.absolutePath) return@launch
            loadingView.visibility = View.GONE
            when {
                listed == null && !rootfsDir.isDirectory &&
                    dir.absolutePath == rootfsDir.absolutePath -> showEmptyState(
                    icon = R.drawable.ic_folder_open,
                    title = "Ubuntu is not set up yet",
                    subtitle = "Finish the first-run setup, then your Linux files " +
                        "will appear here. Phone storage is available above."
                )
                listed == null -> showEmptyState(
                    icon = R.drawable.ic_shield_check,
                    title = "Cannot read this folder",
                    subtitle = if (StorageHelper.hasFullStorageAccess(this@FileManagerActivity)) {
                        "Android refused access, or the storage was removed. " +
                            "Reconnect it and tap Refresh."
                    } else {
                        "Allow all-files access in Permissions & access to browse " +
                            "phone and OTG storage."
                    }
                )
                listed.isEmpty() -> showEmptyState(
                    icon = R.drawable.ic_folder_open,
                    title = "This folder is empty",
                    subtitle = if (showHidden) {
                        "Tap New below to create a file or folder."
                    } else {
                        "Tap New below to create a file or folder. Hidden files " +
                            "can be shown from the Sort menu."
                    }
                )
                else -> {
                    entries = listed
                    adapter.submit(listed)
                    emptyView.visibility = View.GONE
                    listView.visibility = View.VISIBLE
                }
            }
            if (listed == null || listed.isEmpty()) {
                entries = emptyList()
                adapter.submit(emptyList())
            }
            updateStatus()
            if (scrollState != null) {
                (listView.layoutManager as? LinearLayoutManager)
                    ?.onRestoreInstanceState(scrollState)
            }
        }
    }

    private fun runSearch(query: String) {
        val dir = currentDir
        searchActive = true
        clearSelection()
        loadingView.visibility = View.VISIBLE
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                FileManagerCore.search(
                    root = dir,
                    query = query,
                    recursive = searchRecursive,
                    showHidden = showHidden,
                    sortMode = sortMode,
                    descending = sortDescending
                )
            }
            if (!searchActive || dir.absolutePath != currentDir.absolutePath) return@launch
            loadingView.visibility = View.GONE
            entries = outcome.entries
            adapter.submit(outcome.entries)
            if (outcome.entries.isEmpty()) {
                showEmptyState(
                    icon = R.drawable.ic_search,
                    title = "No matches for \"$query\"",
                    subtitle = if (searchRecursive) {
                        "Nothing in this folder or its subfolders matches."
                    } else {
                        "Turn on Subfolders to search inside nested folders too."
                    }
                )
            } else {
                emptyView.visibility = View.GONE
                listView.visibility = View.VISIBLE
            }
            statusView.text = buildString {
                append("${outcome.entries.size} result")
                if (outcome.entries.size != 1) append("s")
                append(" for \"$query\"")
                if (outcome.truncated) {
                    append(" · stopped at the safety limit, results may be incomplete")
                }
            }
            statusView.visibility = View.VISIBLE
        }
    }

    private fun showEmptyState(icon: Int, title: String, subtitle: String) {
        emptyIcon.setImageResource(icon)
        emptyTitle.text = title
        emptySubtitle.text = subtitle
        emptyView.visibility = View.VISIBLE
        listView.visibility = View.GONE
    }

    private fun updateStatus() {
        if (searchActive) return
        val text = when {
            selection.isNotEmpty() -> "${selection.size} selected"
            clipboard.isNotEmpty() -> {
                val verb = if (clipboardCut) "cut" else "copied"
                "${clipboard.size} item${if (clipboard.size == 1) "" else "s"} $verb · " +
                    "open a folder and tap Paste"
            }
            else -> null
        }
        statusView.text = text.orEmpty()
        statusView.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    // ── Bottom action bar ─────────────────────────────────────────────────

    private data class BarAction(
        val icon: Int,
        val label: String,
        val enabled: Boolean = true,
        val destructive: Boolean = false,
        val onClick: (View) -> Unit
    )

    private fun updateBottomBar() {
        val actions = if (selection.isNotEmpty()) {
            listOf(
                BarAction(R.drawable.ic_copy, "Copy") { copySelection(cut = false) },
                BarAction(R.drawable.ic_cut, "Cut") { copySelection(cut = true) },
                BarAction(R.drawable.ic_share, "Share") { shareFiles(selectedFiles()) },
                BarAction(R.drawable.ic_trash, "Delete", destructive = true) {
                    confirmDelete(selectedFiles())
                },
                BarAction(R.drawable.ic_more_vert, "More") { showSelectionMenu(it) }
            )
        } else {
            listOf(
                BarAction(R.drawable.ic_add, "New") { showNewMenu(it) },
                BarAction(
                    R.drawable.ic_paste, "Paste",
                    enabled = clipboard.isNotEmpty()
                ) { pasteClipboard() },
                BarAction(R.drawable.ic_sort, "Sort") { showSortMenu(it) },
                BarAction(R.drawable.ic_refresh, "Refresh") {
                    refreshVolumes()
                    loadCurrent(preserveScroll = true)
                },
                BarAction(R.drawable.ic_more_vert, "More") { showMoreMenu(it) }
            )
        }
        bottomBar.removeAllViews()
        for (action in actions) {
            bottomBar.addView(barButton(action))
        }
        supportActionBar?.title = when {
            selection.isNotEmpty() -> "${selection.size} selected"
            else -> "Files"
        }
        updateStatus()
    }

    private fun barButton(action: BarAction): View {
        val tint = ContextCompat.getColor(
            this,
            when {
                !action.enabled -> R.color.text_hint
                action.destructive -> R.color.accent_red
                else -> R.color.text_primary
            }
        )
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = dp(56)
            setPadding(dp(4), dp(6), dp(4), dp(6))
            isClickable = action.enabled
            isFocusable = action.enabled
            alpha = if (action.enabled) 1f else 0.45f
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            val ripple = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            setBackgroundResource(ripple.resourceId)
            addView(ImageView(this@FileManagerActivity).apply {
                setImageResource(action.icon)
                setColorFilter(tint)
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
                contentDescription = action.label
            })
            addView(TextView(this@FileManagerActivity).apply {
                text = action.label
                textSize = 11.5f
                gravity = Gravity.CENTER
                setTextColor(tint)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3) }
            })
            if (action.enabled) {
                setOnClickListener { action.onClick(it) }
            }
        }
    }

    // ── Selection ─────────────────────────────────────────────────────────

    private fun selectedFiles(): List<File> =
        entries.filter { it.file.absolutePath in selection }.map { it.file }
            .ifEmpty { selection.map { File(it) } }

    private fun toggleSelection(entry: FileEntry) {
        val key = entry.file.absolutePath
        if (!selection.remove(key)) selection.add(key)
        adapter.notifyDataSetChanged()
        updateBottomBar()
    }

    private fun clearSelection() {
        if (selection.isEmpty()) return
        selection.clear()
        adapter.notifyDataSetChanged()
        updateBottomBar()
    }

    private fun selectAll() {
        selection.clear()
        entries.forEach { selection.add(it.file.absolutePath) }
        adapter.notifyDataSetChanged()
        updateBottomBar()
    }

    // ── Menus ─────────────────────────────────────────────────────────────

    private fun showNewMenu(anchor: View) {
        val items = mutableListOf<MenuHelper.Item>(
            MenuHelper.Item.Action(R.drawable.ic_folder_plus, "New folder") {
                promptCreateFolder()
            },
            MenuHelper.Item.Action(R.drawable.ic_file_plus, "New file") {
                promptCreateFile()
            }
        )
        if (clipboard.isNotEmpty()) {
            items += MenuHelper.Item.Divider
            items += MenuHelper.Item.Action(
                R.drawable.ic_paste,
                "Paste ${clipboard.size} item${if (clipboard.size == 1) "" else "s"}"
            ) { pasteClipboard() }
        }
        MenuHelper.show(this, anchor, title = "Create", items = items)
    }

    private fun showSortMenu(anchor: View) {
        fun sortItem(mode: SortMode, label: String) = MenuHelper.Item.Action(
            icon = R.drawable.ic_sort,
            title = label,
            checked = sortMode == mode
        ) {
            sortMode = mode
            prefs.edit().putString(KEY_SORT_MODE, mode.name).apply()
            reloadKeepingSearch()
        }
        MenuHelper.show(
            this, anchor, title = "Sort by",
            items = listOf(
                sortItem(SortMode.NAME, "Name"),
                sortItem(SortMode.SIZE, "Size"),
                sortItem(SortMode.DATE, "Date modified"),
                MenuHelper.Item.Divider,
                MenuHelper.Item.Action(
                    icon = R.drawable.ic_arrow_up,
                    title = "Descending",
                    checked = sortDescending
                ) {
                    sortDescending = !sortDescending
                    prefs.edit().putBoolean(KEY_SORT_DESC, sortDescending).apply()
                    reloadKeepingSearch()
                },
                MenuHelper.Item.Action(
                    icon = R.drawable.ic_visibility,
                    title = "Show hidden files",
                    checked = showHidden
                ) {
                    showHidden = !showHidden
                    prefs.edit().putBoolean(KEY_SHOW_HIDDEN, showHidden).apply()
                    reloadKeepingSearch()
                }
            )
        )
    }

    private fun reloadKeepingSearch() {
        val query = searchInput.text.toString().trim()
        if (searchActive && query.isNotEmpty()) {
            searchJob?.cancel()
            searchJob = lifecycleScope.launch { runSearch(query) }
        } else {
            loadCurrent(preserveScroll = true)
        }
    }

    private fun showMoreMenu(anchor: View) {
        MenuHelper.show(
            this, anchor, title = "Files",
            items = listOf(
                MenuHelper.Item.Action(R.drawable.ic_check, "Select all") { selectAll() },
                MenuHelper.Item.Action(
                    R.drawable.ic_visibility,
                    "Show hidden files",
                    checked = showHidden
                ) {
                    showHidden = !showHidden
                    prefs.edit().putBoolean(KEY_SHOW_HIDDEN, showHidden).apply()
                    reloadKeepingSearch()
                },
                MenuHelper.Item.Action(R.drawable.ic_search, "Go to path…") { promptGoToPath() },
                MenuHelper.Item.Action(R.drawable.ic_info, "Folder properties") {
                    showInfo(FileManagerCore.entryFor(currentDir))
                },
                MenuHelper.Item.Divider,
                MenuHelper.Item.Action(R.drawable.ic_refresh, "Refresh storage") {
                    refreshVolumes()
                    loadCurrent(preserveScroll = true)
                    toast("Storage refreshed")
                },
                MenuHelper.Item.Action(
                    R.drawable.ic_shield_check, "Permissions & access"
                ) {
                    startActivity(Intent(this, PermissionsActivity::class.java))
                }
            )
        )
    }

    private fun showSelectionMenu(anchor: View) {
        val files = selectedFiles()
        val items = mutableListOf<MenuHelper.Item>()
        if (files.size == 1) {
            items += MenuHelper.Item.Action(R.drawable.ic_edit, "Rename") {
                promptRename(files.first())
            }
            items += MenuHelper.Item.Action(R.drawable.ic_info, "Properties") {
                showInfo(FileManagerCore.entryFor(files.first()))
            }
        } else {
            items += MenuHelper.Item.Action(R.drawable.ic_info, "Properties") {
                showSelectionInfo(files)
            }
        }
        items += MenuHelper.Item.Action(R.drawable.ic_check, "Select all") { selectAll() }
        items += MenuHelper.Item.Action(R.drawable.ic_close, "Clear selection") {
            clearSelection()
        }
        MenuHelper.show(this, anchor, title = "${files.size} selected", items = items)
    }

    private fun showItemMenu(anchor: View, entry: FileEntry) {
        val file = entry.file
        val items = mutableListOf<MenuHelper.Item>()
        if (entry.isDirectory) {
            items += MenuHelper.Item.Action(R.drawable.ic_folder_open, "Open") {
                navigateTo(file)
            }
        } else {
            if (FileManagerCore.isTextFile(entry.name)) {
                items += MenuHelper.Item.Action(R.drawable.ic_code, "Open in Code IDE") {
                    openInIde(file)
                }
            }
            when (categoryOf(entry)) {
                FileCategory.IMAGE ->
                    items += MenuHelper.Item.Action(R.drawable.ic_file_image, "View") {
                        openImageViewer(entry)
                    }
                FileCategory.AUDIO, FileCategory.VIDEO ->
                    items += MenuHelper.Item.Action(R.drawable.ic_play, "Play") {
                        openMediaPlayer(entry)
                    }
                else -> Unit
            }
            items += MenuHelper.Item.Action(R.drawable.ic_launch, "Open with…") {
                openWith(file)
            }
            items += MenuHelper.Item.Action(R.drawable.ic_share, "Share / export") {
                shareFiles(listOf(file))
            }
        }
        items += MenuHelper.Item.Divider
        items += MenuHelper.Item.Action(R.drawable.ic_copy, "Copy") {
            clipboard = listOf(file)
            clipboardCut = false
            clearSelection()
            updateBottomBar()
            toast("Copied \"${file.name}\"")
        }
        items += MenuHelper.Item.Action(R.drawable.ic_cut, "Cut") {
            clipboard = listOf(file)
            clipboardCut = true
            clearSelection()
            updateBottomBar()
            toast("Cut \"${file.name}\"")
        }
        items += MenuHelper.Item.Action(R.drawable.ic_edit, "Rename") { promptRename(file) }
        items += MenuHelper.Item.Action(R.drawable.ic_info, "Properties") { showInfo(entry) }
        items += MenuHelper.Item.Action(R.drawable.ic_copy, "Copy path") { copyPath(file) }
        items += MenuHelper.Item.Divider
        items += MenuHelper.Item.Action(
            R.drawable.ic_trash, "Delete", destructive = true
        ) { confirmDelete(listOf(file)) }
        MenuHelper.show(this, anchor, title = entry.name, items = items)
    }

    /** Copies the full guest path (e.g. /home/ubuntu/downloads/Seal). */
    private fun copyPath(file: File) {
        val path = displayPath(file)
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("Path", path))
        toast("Copied: $path")
    }

    // ── Item activation ───────────────────────────────────────────────────

    private fun onEntryClicked(entry: FileEntry) {
        if (selection.isNotEmpty()) {
            toggleSelection(entry)
            return
        }
        val file = entry.file
        when {
            entry.isDirectory -> navigateTo(file)
            categoryOf(entry) == FileCategory.IMAGE -> openImageViewer(entry)
            categoryOf(entry) == FileCategory.AUDIO ||
                categoryOf(entry) == FileCategory.VIDEO -> openMediaPlayer(entry)
            FileManagerCore.isTextFile(entry.name) -> openInIde(file)
            else -> openWith(file)
        }
    }

    /** Sniffed category when known, else the category the name claims. */
    private fun categoryOf(entry: FileEntry): FileCategory {
        val key = "${entry.file.absolutePath}|${entry.modifiedMs}|${entry.sizeBytes}"
        return categoryCache.get(key) ?: FileTypeDetector.categoryForName(entry.name)
    }

    /** Same-category files currently listed, in display order. */
    private fun siblingsOf(entry: FileEntry): Pair<List<String>, Int> {
        val category = categoryOf(entry)
        val siblings = entries.filter {
            !it.isDirectory && categoryOf(it) == category
        }
        val paths = siblings.map { it.file.absolutePath }
        val index = MediaSupport.indexOfPath(paths, entry.file.absolutePath)
        return (if (paths.isEmpty()) listOf(entry.file.absolutePath) else paths) to index
    }

    private fun openImageViewer(entry: FileEntry) {
        val (paths, index) = siblingsOf(entry)
        startActivity(MediaIntents.viewerIntent(this, paths, index))
    }

    private fun openMediaPlayer(entry: FileEntry) {
        val (paths, index) = siblingsOf(entry)
        val kind = if (categoryOf(entry) == FileCategory.VIDEO) {
            MediaIntents.KIND_VIDEO
        } else {
            MediaIntents.KIND_AUDIO
        }
        startActivity(MediaIntents.playerIntent(this, paths, index, kind))
    }

    private fun openInIde(file: File) {
        // The IDE only opens files under its allowed roots (rootfs, phone
        // storage, imported and removable volumes). Anything else — reached
        // through an odd symlink — gets an honest explanation, not a toast
        // from another screen.
        val allowed = allowedRoots().any { root ->
            FileManagerCore.isSameOrInside(file, root)
        }
        if (!allowed) {
            CustomDialog.Builder(this)
                .setIcon(R.drawable.ic_code, ContextCompat.getColor(this, R.color.accent_yellow))
                .setTitle("Outside the IDE workspace")
                .setMessage(
                    "\"${file.name}\" lives outside the folders Code IDE can open. " +
                        "Copy it into Home or phone storage first, or share it to " +
                        "another editor."
                )
                .setPositiveButton("Share / export") { shareFiles(listOf(file)) }
                .setNeutralButton("Close")
                .show()
            return
        }
        val intent = Intent(this, CodeIdeActivity::class.java).apply {
            data = Uri.fromFile(file)
            flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        startActivity(intent)
    }

    private fun openWith(file: File) {
        lifecycleScope.launch {
            val uri = shareableUri(file) ?: run {
                showInfo(FileManagerCore.entryFor(file))
                return@launch
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, FileManagerCore.mimeTypeFor(file.name))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri(file.name, uri)
            }
            try {
                startActivity(Intent.createChooser(intent, "Open \"${file.name}\" with"))
            } catch (e: ActivityNotFoundException) {
                CustomDialog.Builder(this@FileManagerActivity)
                    .setIcon(R.drawable.ic_file, ContextCompat.getColor(this@FileManagerActivity, R.color.accent_yellow))
                    .setTitle("No app can open this file")
                    .setMessage(
                        "No installed app handles \"${file.name}\". You can share " +
                            "it to another device or open it from the terminal."
                    )
                    .setPositiveButton("Share / export") { shareFiles(listOf(file)) }
                    .setNeutralButton("Close")
                    .show()
            }
        }
    }

    // ── Create / rename / go to ───────────────────────────────────────────

    private fun promptCreateFolder() {
        val input = CustomDialog.createInput(this, hint = "Folder name")
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_folder_plus, ContextCompat.getColor(this, R.color.accent_green))
            .setTitle("New folder")
            .setMessage("In ${displayPath(currentDir)}")
            .setView(input)
            .setPositiveButtonWithResult("Create") {
                val name = input.text.toString().trim()
                val error = FileManagerCore.validateName(name)
                if (error != null) {
                    toast(error)
                    false
                } else {
                    runSimpleOp { FileOperations.createFolder(currentDir, name) }
                    true
                }
            }
            .setNeutralButton("Cancel")
            .show()
    }

    private fun promptCreateFile() {
        val input = CustomDialog.createInput(this, hint = "File name, e.g. notes.txt")
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_file_plus, ContextCompat.getColor(this, R.color.accent_green))
            .setTitle("New file")
            .setMessage("In ${displayPath(currentDir)}")
            .setView(input)
            .setPositiveButtonWithResult("Create") {
                val name = input.text.toString().trim()
                val error = FileManagerCore.validateName(name)
                if (error != null) {
                    toast(error)
                    false
                } else {
                    lifecycleScope.launch {
                        val created = withContext(Dispatchers.IO) {
                            runCatching { FileOperations.createFile(currentDir, name) }
                        }
                        created.onSuccess { file ->
                            loadCurrent(preserveScroll = true)
                            if (FileManagerCore.isTextFile(file.name)) openInIde(file)
                            else toast("Created \"${file.name}\"")
                        }.onFailure { toast(it.message ?: "Could not create the file.") }
                    }
                    true
                }
            }
            .setNeutralButton("Cancel")
            .show()
    }

    private fun promptRename(file: File) {
        val input = CustomDialog.createInput(this, hint = "New name", initialText = file.name)
        // Pre-select the base name so typing replaces it but keeps the extension.
        val (base, _) = FileManagerCore.splitName(file.name)
        if (base.isNotEmpty() && !file.isDirectory) input.setSelection(0, base.length)
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_edit, ContextCompat.getColor(this, R.color.accent_green))
            .setTitle("Rename")
            .setMessage(displayPath(file))
            .setView(input)
            .setPositiveButtonWithResult("Rename") {
                val name = input.text.toString().trim()
                val error = FileManagerCore.validateName(name)
                when {
                    error != null -> {
                        toast(error)
                        false
                    }
                    name == file.name -> true
                    FileManagerCore.isSensitiveHostPath(file, rootfsDir) -> {
                        confirmSensitive(
                            actionLabel = "Rename anyway",
                            detail = "Renaming \"${file.name}\" can break Ubuntu, " +
                                "because system programs look for it by this name."
                        ) {
                            runSimpleOp { FileOperations.rename(file, name) }
                        }
                        true
                    }
                    else -> {
                        runSimpleOp { FileOperations.rename(file, name) }
                        true
                    }
                }
            }
            .setNeutralButton("Cancel")
            .show()
    }

    private fun promptGoToPath() {
        val input = CustomDialog.createInput(
            this,
            hint = "/home/ubuntu, ~/projects, /sdcard/Download…",
            initialText = displayPath(currentDir)
        )
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_search, ContextCompat.getColor(this, R.color.accent_green))
            .setTitle("Go to path")
            .setMessage("Use the path as Ubuntu sees it.")
            .setView(input)
            .setPositiveButtonWithResult("Go") {
                val target = resolveGuestPath(input.text.toString().trim())
                when {
                    target == null -> {
                        toast("Enter a path first.")
                        false
                    }
                    target.isDirectory -> {
                        navigateTo(target)
                        true
                    }
                    target.isFile -> {
                        target.parentFile?.let { navigateTo(it) }
                        true
                    }
                    else -> {
                        toast("\"${input.text.toString().trim()}\" does not exist.")
                        false
                    }
                }
            }
            .setNeutralButton("Cancel")
            .show()
    }

    /** Maps a guest path (/home/…, ~/…, /sdcard/…, /mnt/…) to its host folder. */
    private fun resolveGuestPath(raw: String): File? {
        if (raw.isEmpty()) return null
        val path = when {
            raw == "~" -> return homeDir
            raw.startsWith("~/") -> "/home/ubuntu/" + raw.removePrefix("~/")
            raw.startsWith("/") -> raw
            else -> return File(currentDir, raw)
        }
        return when {
            path == "/sdcard" || path.startsWith("/sdcard/") ->
                File(sdcardDir, path.removePrefix("/sdcard").trimStart('/'))
            path == "/mnt" || path.startsWith("/mnt/") ->
                File(volumesDir, path.removePrefix("/mnt").trimStart('/'))
            path.startsWith("/storage/") -> File(path)
            else -> File(rootfsDir, path.trimStart('/'))
        }
    }

    private fun runSimpleOp(op: () -> File) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { op() } }
            result.onSuccess {
                clearSelection()
                loadCurrent(preserveScroll = true)
            }.onFailure {
                showError(it.message ?: "The operation failed.")
            }
        }
    }

    // ── Copy / cut / paste / delete ───────────────────────────────────────

    private fun copySelection(cut: Boolean) {
        val files = selectedFiles()
        if (files.isEmpty()) return
        clipboard = files
        clipboardCut = cut
        clearSelection()
        updateBottomBar()
        toast(
            "${files.size} item${if (files.size == 1) "" else "s"} " +
                "${if (cut) "cut" else "copied"} — open a folder and tap Paste"
        )
    }

    private fun pasteClipboard() {
        if (operationRunning) {
            toast("Another operation is still running.")
            return
        }
        val sources = clipboard
        if (sources.isEmpty()) return
        val destDir = currentDir
        val verb = if (clipboardCut) "move" else "copy"

        // Pasting a folder into itself can never succeed; say so up front.
        val intoItself = sources.firstOrNull { source ->
            source.isDirectory &&
                !java.nio.file.Files.isSymbolicLink(source.toPath()) &&
                FileManagerCore.isSameOrInside(destDir, source)
        }
        if (intoItself != null) {
            showError("Cannot $verb \"${intoItself.name}\" into itself.")
            return
        }
        if (clipboardCut && sources.all { it.parentFile?.absolutePath == destDir.absolutePath }) {
            toast("These items are already in this folder.")
            return
        }

        val sensitive = (clipboardCut &&
            FileManagerCore.anySensitive(sources, rootfsDir)) ||
            FileManagerCore.isSensitiveHostPath(destDir, rootfsDir)
        val conflicts = sources.filter { source ->
            val dest = File(destDir, source.name)
            FileManagerCore.existsNoFollow(dest) &&
                FileManagerCore.canonicalOrAbsolute(dest) !=
                FileManagerCore.canonicalOrAbsolute(source)
        }

        fun proceed(policy: ConflictPolicy) {
            if (sensitive) {
                confirmSensitive(
                    actionLabel = if (clipboardCut) "Move anyway" else "Copy anyway",
                    detail = if (clipboardCut) {
                        "Moving system files out of ${displayPath(sources.first().parentFile ?: destDir)} " +
                            "can stop Ubuntu from starting or break installed programs."
                    } else {
                        "Writing into ${displayPath(destDir)} changes Ubuntu system " +
                            "files and can break installed programs."
                    }
                ) { executeTransfer(sources, destDir, policy) }
            } else {
                executeTransfer(sources, destDir, policy)
            }
        }

        if (conflicts.isEmpty()) {
            proceed(ConflictPolicy.KEEP_BOTH)
        } else {
            val names = conflicts.take(5).joinToString("\n") { "• ${it.name}" }
            val more = if (conflicts.size > 5) "\n• …and ${conflicts.size - 5} more" else ""
            CustomDialog.Builder(this)
                .setIcon(R.drawable.ic_copy, ContextCompat.getColor(this, R.color.accent_yellow))
                .setTitle("Already exists here")
                .setMessage(
                    "${conflicts.size} item${if (conflicts.size == 1) "" else "s"} " +
                        "already exist in ${displayPath(destDir)}:\n$names$more"
                )
                .setItems(
                    listOf(
                        "Keep both (rename the pasted copies)",
                        "Replace the existing items",
                        "Cancel"
                    )
                ) { index ->
                    when (index) {
                        0 -> proceed(ConflictPolicy.KEEP_BOTH)
                        1 -> proceed(ConflictPolicy.REPLACE)
                        else -> Unit
                    }
                }
                .show()
        }
    }

    private fun executeTransfer(sources: List<File>, destDir: File, policy: ConflictPolicy) {
        val cut = clipboardCut
        val progress = ProgressDialogHolder(
            title = if (cut) "Moving…" else "Copying…",
            indeterminate = false
        )
        progress.show()
        operationRunning = true
        val cancelled = AtomicBoolean(false)
        progress.onCancel = { cancelled.set(true) }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val callback: (Long, Long, String) -> Unit = { done, total, name ->
                    progress.update(done, total, name)
                }
                if (cut) {
                    FileOperations.moveAll(sources, destDir, policy, callback) { cancelled.get() }
                } else {
                    FileOperations.copyAll(sources, destDir, policy, callback) { cancelled.get() }
                }
            }
            operationRunning = false
            progress.dismiss()
            if (cut && result.failures.isEmpty() && !result.cancelled) {
                clipboard = emptyList()
                clipboardCut = false
            }
            reportResult(
                result,
                successMessage = "${result.succeeded} item" +
                    "${if (result.succeeded == 1) "" else "s"} " +
                    "${if (cut) "moved" else "copied"} to ${displayPath(destDir)}"
            )
            loadCurrent(preserveScroll = true)
            updateBottomBar()
        }
    }

    private fun confirmDelete(files: List<File>) {
        if (operationRunning) {
            toast("Another operation is still running.")
            return
        }
        if (files.isEmpty()) return
        val names = files.take(5).joinToString("\n") { "• ${it.name}" }
        val more = if (files.size > 5) "\n• …and ${files.size - 5} more" else ""
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_trash, ContextCompat.getColor(this, R.color.accent_red))
            .setTitle(
                "Delete ${files.size} item${if (files.size == 1) "" else "s"}?"
            )
            .setMessage(
                "$names$more\n\nThis cannot be undone. Folders are deleted with " +
                    "everything inside them; links are removed without touching " +
                    "their targets."
            )
            .setPositiveButton("Delete", destructive = true) {
                if (FileManagerCore.anySensitive(files, rootfsDir)) {
                    confirmSensitive(
                        actionLabel = "I understand, delete",
                        detail = "At least one item is an Ubuntu system file. " +
                            "Deleting it can stop Ubuntu from starting or break " +
                            "installed programs, and it cannot be restored from here."
                    ) { executeDelete(files) }
                } else {
                    executeDelete(files)
                }
            }
            .setNeutralButton("Cancel")
            .show()
    }

    private fun executeDelete(files: List<File>) {
        val progress = ProgressDialogHolder(title = "Deleting…", indeterminate = true)
        progress.show()
        operationRunning = true
        val cancelled = AtomicBoolean(false)
        progress.onCancel = { cancelled.set(true) }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                FileOperations.deleteAll(
                    files,
                    onProgress = { _, _, name -> progress.update(0, 0, name) }
                ) { cancelled.get() }
            }
            operationRunning = false
            progress.dismiss()
            // Deleted items must not stay on the clipboard.
            val deletedPaths = files.map { it.absolutePath }.toSet()
            clipboard = clipboard.filter { it.absolutePath !in deletedPaths }
            if (clipboard.isEmpty()) clipboardCut = false
            clearSelection()
            reportResult(
                result,
                successMessage = "${result.succeeded} item" +
                    "${if (result.succeeded == 1) "" else "s"} deleted"
            )
            loadCurrent(preserveScroll = true)
            updateBottomBar()
        }
    }

    /** Extra, deliberate confirmation for Ubuntu system paths. */
    private fun confirmSensitive(
        actionLabel: String,
        detail: String,
        action: () -> Unit
    ) {
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_shield_check, ContextCompat.getColor(this, R.color.accent_red))
            .setTitle("Ubuntu system files")
            .setMessage(detail)
            .setPositiveButton(actionLabel, destructive = true) { action() }
            .setNeutralButton("Cancel")
            .show()
    }

    private fun reportResult(result: OpResult, successMessage: String) {
        when {
            result.cancelled -> toast("Cancelled. Finished items were kept.")
            result.failures.isEmpty() -> toast(successMessage)
            else -> {
                val lines = result.failures.take(6).joinToString("\n") {
                    "• ${File(it.path).name}: ${it.message}"
                }
                val more = if (result.failures.size > 6) {
                    "\n• …and ${result.failures.size - 6} more"
                } else ""
                CustomDialog.Builder(this)
                    .setIcon(
                        R.drawable.ic_info,
                        ContextCompat.getColor(this, R.color.accent_yellow)
                    )
                    .setTitle("Finished with problems")
                    .setMessage(
                        "$successMessage.\n\n${result.failures.size} item" +
                            "${if (result.failures.size == 1) "" else "s"} failed:\n$lines$more"
                    )
                    .setPositiveButton("OK")
                    .show()
            }
        }
    }

    private fun showError(message: String) {
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_close, ContextCompat.getColor(this, R.color.accent_red))
            .setTitle("Something went wrong")
            .setMessage(message)
            .setPositiveButton("OK")
            .show()
    }

    // ── Properties ──────────────────────────────────────────────

    private fun infoRows(entry: FileEntry, sizeText: String): List<Pair<String, String>> {
        val file = entry.file
        val rows = mutableListOf<Pair<String, String>>()
        rows += "Name" to if (file.absolutePath == rootfsDir.absolutePath) {
            "/ (Ubuntu root)"
        } else {
            entry.name
        }
        rows += "Location" to displayPath(file)
        rows += "Type" to when {
            entry.isSymlink && entry.isDirectory -> "Link to folder"
            entry.isSymlink -> "Link to file"
            entry.isDirectory -> "Folder"
            else -> FileManagerCore.mimeTypeFor(entry.name)
        }
        FileManagerCore.symlinkTarget(file)?.let { rows += "Link target" to it }
        rows += "Size" to sizeText
        rows += "Modified" to if (entry.modifiedMs > 0) {
            dateFormat.format(Date(entry.modifiedMs))
        } else "—"
        rows += "Permissions" to FileManagerCore.permissionString(file) +
            "  (${if (file.canRead()) "readable" else "not readable"}, " +
            "${if (file.canWrite()) "writable" else "read-only"}" +
            "${if (file.canExecute()) ", executable" else ""})"
        if (FileManagerCore.isSensitiveHostPath(file, rootfsDir)) {
            rows += "Warning" to "Ubuntu system file — deleting or moving it can break Ubuntu."
        }
        return rows
    }

    private fun infoView(rows: List<Pair<String, String>>): Pair<LinearLayout, TextView?> {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        var sizeValue: TextView? = null
        for ((label, value) in rows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(5), 0, dp(5))
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@FileManagerActivity, R.color.text_secondary))
                layoutParams = LinearLayout.LayoutParams(dp(96), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            val valueView = TextView(this).apply {
                text = value
                textSize = 13.5f
                setTextColor(ContextCompat.getColor(this@FileManagerActivity, R.color.text_primary))
                setTextIsSelectable(true)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            if (label == "Size") sizeValue = valueView
            row.addView(valueView)
            container.addView(row)
        }
        return container to sizeValue
    }

    private fun showInfo(entry: FileEntry) {
        val initialSize = if (entry.isDirectory && !entry.isSymlink) {
            "Measuring…"
        } else {
            FileManagerCore.formatSize(entry.sizeBytes)
        }
        val (view, sizeValue) = infoView(infoRows(entry, initialSize))
        val builder = CustomDialog.Builder(this)
            .setIcon(
                if (entry.isDirectory) R.drawable.ic_folder else R.drawable.ic_file,
                ContextCompat.getColor(this, R.color.accent_green)
            )
            .setTitle("Properties")
            .setView(view)
            .setNeutralButton("Close")
        if (!entry.isDirectory) {
            builder.setPositiveButton("Share / export") { shareFiles(listOf(entry.file)) }
        }
        builder.show()
        if (entry.isDirectory && !entry.isSymlink && sizeValue != null) {
            lifecycleScope.launch {
                val measured = withContext(Dispatchers.IO) {
                    FileManagerCore.measureSize(entry.file)
                }
                sizeValue.text = buildString {
                    append(FileManagerCore.formatSize(measured.bytes))
                    if (measured.truncated) append(" or more")
                    append(" · ${measured.fileCount} files, ${measured.dirCount} folders")
                    if (measured.truncated) append(" (count stopped at the safety limit)")
                }
            }
        }
    }

    private fun showSelectionInfo(files: List<File>) {
        val sizeText = "Measuring…"
        val rows = listOf(
            "Items" to files.size.toString(),
            "Size" to sizeText,
            "Location" to displayPath(currentDir)
        )
        val (view, sizeValue) = infoView(rows)
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_info, ContextCompat.getColor(this, R.color.accent_green))
            .setTitle("Properties")
            .setView(view)
            .setNeutralButton("Close")
            .show()
        if (sizeValue != null) {
            lifecycleScope.launch {
                val measured = withContext(Dispatchers.IO) {
                    var bytes = 0L
                    var truncated = false
                    for (file in files) {
                        val size = FileManagerCore.measureSize(file)
                        bytes += size.bytes
                        truncated = truncated || size.truncated
                    }
                    bytes to truncated
                }
                sizeValue.text = FileManagerCore.formatSize(measured.first) +
                    if (measured.second) " or more" else ""
            }
        }
    }

    /** Decodes an image downsampled so its longest side is about [maxPx]. */
    private fun decodeSampled(file: File, maxPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxPx &&
            bounds.outHeight / (sample * 2) >= maxPx
        ) {
            sample *= 2
        }
        // Very wide/tall images: keep sampling until the long side fits.
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxPx * 2) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return runCatching {
            BitmapFactory.decodeFile(file.absolutePath, options)
        }.getOrNull()
    }

    // ── Share / export ────────────────────────────────────────────────────

    /**
     * A FileProvider URI for [file]. Rootfs, phone storage and /storage
     * volumes are covered by file_paths.xml; anything else (reached through
     * an unusual symlink) is first copied into the share cache so the grant
     * stays scoped to exactly the file the user picked.
     */
    private suspend fun shareableUri(file: File): Uri? {
        return try {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        } catch (e: IllegalArgumentException) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(cacheDir, SHARE_CACHE_DIR).apply { mkdirs() }
                    val copy = FileManagerCore.uniqueDestination(dir, file.name)
                    file.inputStream().use { input ->
                        copy.outputStream().use { output -> input.copyTo(output) }
                    }
                    FileProvider.getUriForFile(
                        this@FileManagerActivity,
                        "$packageName.fileprovider",
                        copy
                    )
                }.getOrNull()
            }
        }
    }

    private fun shareFiles(files: List<File>) {
        val shareable = files.filter { it.isFile }
        if (shareable.isEmpty()) {
            CustomDialog.Builder(this)
                .setIcon(R.drawable.ic_share, ContextCompat.getColor(this, R.color.accent_yellow))
                .setTitle("Folders cannot be shared")
                .setMessage(
                    "Android shares files, not folders. Open the folder and " +
                        "share the files inside, or copy it to phone storage."
                )
                .setPositiveButton("OK")
                .show()
            return
        }
        if (shareable.size < files.size) {
            toast("Folders were skipped; sharing ${shareable.size} file(s).")
        }
        lifecycleScope.launch {
            val uris = shareable.mapNotNull { shareableUri(it) }
            if (uris.isEmpty()) {
                showError("Could not prepare these files for sharing.")
                return@launch
            }
            val intent = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).apply {
                    type = FileManagerCore.mimeTypeFor(shareable.first().name)
                    putExtra(Intent.EXTRA_STREAM, uris.first())
                }
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "*/*"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                }
            }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = ClipData.newRawUri("shared files", uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            try {
                startActivity(Intent.createChooser(intent, "Share / export"))
            } catch (e: ActivityNotFoundException) {
                showError("No app on this phone can receive shared files.")
            }
        }
    }

    private fun cleanShareCacheAsync() {
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                File(cacheDir, SHARE_CACHE_DIR).listFiles()?.forEach { it.delete() }
            }
        }
    }

    // ── Progress dialog ───────────────────────────────────────────────────

    /**
     * Cancellable progress shown through the shared dialog component.
     * Updates arrive from the IO thread and are throttled before touching
     * views, so a fast copy cannot flood the main thread.
     */
    private inner class ProgressDialogHolder(
        private val title: String,
        private val indeterminate: Boolean
    ) {
        var onCancel: (() -> Unit)? = null
        private var dialog: Dialog? = null
        private lateinit var statusText: TextView
        private lateinit var percentText: TextView
        private lateinit var progressBar: ProgressBar
        private val lastUpdateMs = AtomicLong(0L)
        @Volatile private var cancelRequested = false

        fun show() {
            val container = LinearLayout(this@FileManagerActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            statusText = TextView(this@FileManagerActivity).apply {
                text = "Preparing…"
                textSize = 13.5f
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                setTextColor(
                    ContextCompat.getColor(this@FileManagerActivity, R.color.text_primary)
                )
            }
            progressBar = ProgressBar(
                this@FileManagerActivity, null, android.R.attr.progressBarStyleHorizontal
            ).apply {
                max = 1000
                progress = 0
                isIndeterminate = indeterminate
                progressTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(this@FileManagerActivity, R.color.accent_green)
                )
                indeterminateTintList = progressTintList
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(10)
                ).apply { topMargin = dp(14) }
            }
            percentText = TextView(this@FileManagerActivity).apply {
                text = if (indeterminate) "" else "0%"
                textSize = 12.5f
                setTextColor(
                    ContextCompat.getColor(this@FileManagerActivity, R.color.text_secondary)
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            container.addView(statusText)
            container.addView(progressBar)
            container.addView(percentText)

            dialog = CustomDialog.Builder(this@FileManagerActivity)
                .setIcon(
                    R.drawable.ic_copy,
                    ContextCompat.getColor(this@FileManagerActivity, R.color.accent_green)
                )
                .setTitle(title)
                .setView(container)
                .setCancelable(false)
                .setPositiveButtonWithResult("Cancel", destructive = true) {
                    if (!cancelRequested) {
                        cancelRequested = true
                        statusText.text = "Cancelling…"
                        onCancel?.invoke()
                    }
                    false // stay open until the operation really stops
                }
                .show()
        }

        fun update(doneBytes: Long, totalBytes: Long, currentName: String) {
            val now = System.currentTimeMillis()
            val previous = lastUpdateMs.get()
            val finished = totalBytes > 0 && doneBytes >= totalBytes
            if (!finished && now - previous < PROGRESS_THROTTLE_MS) return
            if (!lastUpdateMs.compareAndSet(previous, now)) return
            runOnUiThread {
                if (dialog?.isShowing != true || cancelRequested) return@runOnUiThread
                if (currentName.isNotEmpty()) statusText.text = currentName
                if (totalBytes > 0) {
                    val fraction = (doneBytes.toDouble() / totalBytes).coerceIn(0.0, 1.0)
                    progressBar.isIndeterminate = false
                    progressBar.progress = (fraction * 1000).toInt()
                    percentText.text = "${(fraction * 100).toInt()}% · " +
                        "${FileManagerCore.formatSize(doneBytes)} of " +
                        FileManagerCore.formatSize(totalBytes)
                }
            }
        }

        fun dismiss() {
            dialog?.dismiss()
            dialog = null
        }
    }

    // ── List adapter ──────────────────────────────────────────────────────

    private inner class EntryAdapter : RecyclerView.Adapter<EntryAdapter.Holder>() {

        private var items: List<FileEntry> = emptyList()

        fun submit(newItems: List<FileEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val root: View = view.findViewById(R.id.fm_item_root)
            val icon: ImageView = view.findViewById(R.id.fm_item_icon)
            val thumb: ImageView = view.findViewById(R.id.fm_item_thumb)
            val playBadge: ImageView = view.findViewById(R.id.fm_item_play_badge)
            val check: TextView = view.findViewById(R.id.fm_item_check)
            val name: TextView = view.findViewById(R.id.fm_item_name)
            val subtitle: TextView = view.findViewById(R.id.fm_item_subtitle)
            val path: TextView = view.findViewById(R.id.fm_item_path)
            val more: ImageView = view.findViewById(R.id.fm_item_more)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_file_entry, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = items[position]
            val selected = entry.file.absolutePath in selection
            val selecting = selection.isNotEmpty()

            holder.name.text = entry.name
            holder.subtitle.text = buildString {
                if (entry.isDirectory) {
                    append("Folder")
                } else {
                    append(FileManagerCore.formatSize(entry.sizeBytes))
                }
                if (entry.modifiedMs > 0) {
                    append(" · ")
                    append(dateFormat.format(Date(entry.modifiedMs)))
                }
                if (entry.isSymlink) append(" · link")
                if (entry.isHidden) append(" · hidden")
            }
            if (searchActive) {
                holder.path.text = entry.file.parentFile?.let { displayPath(it) } ?: ""
                holder.path.visibility = View.VISIBLE
            } else {
                holder.path.visibility = View.GONE
            }

            holder.root.setBackgroundColor(
                if (selected) {
                    ContextCompat.getColor(this@FileManagerActivity, R.color.ide_accent_soft)
                } else {
                    android.graphics.Color.TRANSPARENT
                }
            )
            holder.check.visibility = if (selecting) View.VISIBLE else View.GONE
            holder.check.text = if (selected) "✓" else ""
            holder.check.setBackgroundResource(
                if (selected) R.drawable.bg_checkbox_on else R.drawable.bg_checkbox_off
            )
            holder.more.visibility = if (selecting) View.GONE else View.VISIBLE

            bindIcon(holder, entry)

            holder.root.setOnClickListener { onEntryClicked(entry) }
            holder.root.setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                toggleSelection(entry)
                true
            }
            holder.more.setOnClickListener { showItemMenu(it, entry) }
        }

        private fun bindIcon(holder: Holder, entry: FileEntry) {
            // Hidden entries are dimmed; reset on every bind so a recycled
            // row never inherits the previous file's alpha.
            val alpha = if (entry.isHidden) HIDDEN_ICON_ALPHA else 1f
            holder.icon.alpha = alpha
            holder.thumb.alpha = alpha
            holder.thumb.visibility = View.GONE
            holder.playBadge.visibility = View.GONE
            holder.icon.visibility = View.VISIBLE

            val key = "${entry.file.absolutePath}|${entry.modifiedMs}|${entry.sizeBytes}"
            // Recycle guard for every async result below (thumbnail, sniff).
            holder.thumb.tag = key

            if (entry.isSymlink) {
                FileIconProvider.applyCategoryToImageView(
                    holder.icon, FileCategory.SYMLINK, entry.name
                )
                return
            }
            if (entry.isDirectory) {
                FileIconProvider.applyToFileImageView(holder.icon, entry.name, true)
                return
            }

            val nameCategory = FileTypeDetector.categoryForName(entry.name)
            val cachedCategory = categoryCache.get(key)
            showCategoryIcon(holder, entry, key, cachedCategory ?: nameCategory, nameCategory)
            if (cachedCategory == null && entry.sizeBytes > 0) {
                sniffCategory(holder, entry, key, nameCategory)
            }
        }

        /**
         * Sets the icon for [category] and, for images/videos, starts the
         * thumbnail load. When the category is what the name already says,
         * the normal themed/language icon path is used; a sniffed category
         * that disagrees with the name is applied directly.
         */
        private fun showCategoryIcon(
            holder: Holder,
            entry: FileEntry,
            key: String,
            category: FileCategory,
            nameCategory: FileCategory
        ) {
            holder.thumb.visibility = View.GONE
            holder.playBadge.visibility = View.GONE
            holder.icon.visibility = View.VISIBLE
            if (category == nameCategory) {
                FileIconProvider.applyToFileImageView(holder.icon, entry.name, false)
            } else {
                FileIconProvider.applyCategoryToImageView(holder.icon, category, entry.name)
            }
            if (category == FileCategory.IMAGE || category == FileCategory.VIDEO) {
                loadThumbnail(holder, entry, key, category)
            }
        }

        private fun loadThumbnail(
            holder: Holder,
            entry: FileEntry,
            key: String,
            category: FileCategory
        ) {
            val cached = thumbnailCache.get(key)
            if (cached != null) {
                holder.thumb.setImageBitmap(cached)
                holder.thumb.visibility = View.VISIBLE
                holder.icon.visibility = View.GONE
                holder.playBadge.visibility =
                    if (category == FileCategory.VIDEO) View.VISIBLE else View.GONE
                return
            }
            lifecycleScope.launch {
                val bitmap = thumbnailSemaphore.withPermit {
                    withContext(Dispatchers.IO) {
                        if (category == FileCategory.VIDEO) {
                            extractVideoThumbnail(entry.file, THUMB_MAX_PX)
                        } else {
                            decodeSampled(entry.file, THUMB_MAX_PX)
                        }
                    }
                } ?: return@launch // decode failed: the category icon stays
                thumbnailCache.put(key, bitmap)
                // The row may have been recycled for another file meanwhile.
                if (holder.thumb.tag == key) {
                    holder.thumb.setImageBitmap(bitmap)
                    holder.thumb.visibility = View.VISIBLE
                    holder.icon.visibility = View.GONE
                    holder.playBadge.visibility =
                        if (category == FileCategory.VIDEO) View.VISIBLE else View.GONE
                }
            }
        }

        /**
         * Reads the first bytes off the main thread and resolves the real
         * category, catching extension-less files and wrong extensions
         * (a video named ".bin", a PDF named ".txt"). Directories and
         * symlinks never reach here.
         */
        private fun sniffCategory(
            holder: Holder,
            entry: FileEntry,
            key: String,
            nameCategory: FileCategory
        ) {
            if (!sniffInFlight.add(key)) return
            lifecycleScope.launch {
                try {
                    val resolved = sniffSemaphore.withPermit {
                        withContext(Dispatchers.IO) {
                            val header = readHeader(entry.file)
                            // Unreadable file: keep the name category and
                            // cache it, so scrolling does not retry the
                            // failing read on every bind.
                            if (header == null) {
                                nameCategory
                            } else {
                                FileTypeDetector.resolve(entry.name, header)
                            }
                        }
                    }
                    categoryCache.put(key, resolved)
                    if (resolved != nameCategory && holder.thumb.tag == key) {
                        showCategoryIcon(holder, entry, key, resolved, nameCategory)
                    }
                } finally {
                    sniffInFlight.remove(key)
                }
            }
        }

        /** First [SNIFF_HEADER_BYTES] bytes of [file], or null if unreadable. */
        private fun readHeader(file: File): ByteArray? = try {
            file.inputStream().use { input ->
                val buffer = ByteArray(SNIFF_HEADER_BYTES)
                var read = 0
                while (read < buffer.size) {
                    val n = input.read(buffer, read, buffer.size - read)
                    if (n < 0) break
                    read += n
                }
                buffer.copyOf(read)
            }
        } catch (e: Exception) {
            null
        }

        /** One frame from [file], scaled to ~[maxPx]; null when unreadable. */
        private fun extractVideoThumbnail(file: File, maxPx: Int): Bitmap? {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                // Destination size from the video's own dimensions (swapped
                // for portrait rotation) so the scaled frame keeps its
                // aspect ratio; unknown dimensions fall back to a full
                // frame scaled below.
                val videoW = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: 0
                val videoH = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: 0
                val rotation = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
                val srcW = if (rotation == 90 || rotation == 270) videoH else videoW
                val srcH = if (rotation == 90 || rotation == 270) videoW else videoH
                val dstW: Int
                val dstH: Int
                if (srcW > 0 && srcH > 0) {
                    val scale = maxPx.toFloat() / maxOf(srcW, srcH)
                    dstW = (srcW * scale).toInt().coerceAtLeast(1)
                    dstH = (srcH * scale).toInt().coerceAtLeast(1)
                } else {
                    dstW = 0
                    dstH = 0
                }
                // Many videos open on a black/fade-in frame (the old code
                // took the 1-second frame and showed a black box). Try
                // spread-out points starting a quarter in, and reject
                // near-black frames; if every candidate is black, return
                // null so the red video icon shows instead of a black box.
                val durationMs = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                var frame: Bitmap? = null
                for (candidateUs in MediaSupport.thumbnailCandidatesUs(durationMs)) {
                    val candidate = frameAt(retriever, candidateUs, dstW, dstH)
                        ?: continue
                    if (isNearBlack(candidate)) {
                        candidate.recycle()
                        continue
                    }
                    frame = candidate
                    break
                }
                if (frame == null) return null
                val longest = maxOf(frame.width, frame.height)
                if (longest <= maxPx) return frame
                val scale = maxPx.toFloat() / longest
                val scaled = Bitmap.createScaledBitmap(
                    frame,
                    (frame.width * scale).toInt().coerceAtLeast(1),
                    (frame.height * scale).toInt().coerceAtLeast(1),
                    true
                )
                if (scaled !== frame) frame.recycle()
                return scaled
            } catch (e: Exception) {
                return null
            } finally {
                runCatching { retriever.release() }
            }
        }

        /** Samples a grid of pixels; true for an effectively black frame. */
        private fun isNearBlack(bitmap: Bitmap): Boolean {
            val stepX = maxOf(1, bitmap.width / 16)
            val stepY = maxOf(1, bitmap.height / 16)
            val pixels = ArrayList<Int>(256)
            var y = stepY / 2
            while (y < bitmap.height) {
                var x = stepX / 2
                while (x < bitmap.width) {
                    pixels.add(bitmap.getPixel(x, y))
                    x += stepX
                }
                y += stepY
            }
            return MediaSupport.isNearBlackFrame(pixels.toIntArray())
        }

        private fun frameAt(
            retriever: MediaMetadataRetriever,
            timeUs: Long,
            dstW: Int,
            dstH: Int
        ): Bitmap? =
            if (dstW > 0 && dstH > 0 &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1
            ) {
                retriever.getScaledFrameAtTime(
                    timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, dstW, dstH
                )
            } else {
                retriever.getFrameAtTime(
                    timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                )
            }
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val PREFS = "file_manager"
        private const val KEY_SHOW_HIDDEN = "show_hidden"
        private const val KEY_SORT_MODE = "sort_mode"
        private const val KEY_SORT_DESC = "sort_descending"
        private const val KEY_SEARCH_RECURSIVE = "search_recursive"
        private const val KEY_CURRENT_DIR = "current_dir"
        private const val SEARCH_DEBOUNCE_MS = 350L
        private const val PROGRESS_THROTTLE_MS = 120L
        private const val THUMB_MAX_PX = 128
        private const val THUMB_CACHE_KB = 12 * 1024
        private const val CATEGORY_CACHE_ENTRIES = 512
        private const val SNIFF_HEADER_BYTES = 512
        private const val HIDDEN_ICON_ALPHA = 0.55f
        private const val SHARE_CACHE_DIR = "file-manager-share"
    }
}
