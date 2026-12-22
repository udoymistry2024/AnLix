package com.anlix.shell.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.anlix.shell.R
import com.anlix.shell.model.HostInstalledChecker
import com.anlix.shell.model.LinuxPackage
import com.anlix.shell.model.PackageCategory
import com.anlix.shell.model.PackageCompat
import com.anlix.shell.model.PackageRepository
import com.anlix.shell.runtime.UbuntuRuntime
import com.anlix.shell.service.InstallQueueOps
import com.anlix.shell.service.PackageInstallationManager
import com.anlix.shell.util.PackageProgressParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

class LibrariesActivity : AppCompatActivity() {

    private lateinit var runtime: UbuntuRuntime
    private lateinit var adapter: PackagesAdapter

    private val allPackages = mutableListOf<LinuxPackage>()

    /** id -> package, so install events never linear-scan the catalog. */
    private var packagesById: Map<String, LinuxPackage> = emptyMap()
    private var selectedCategory: PackageCategory = PackageCategory.ALL
    private var searchQuery: String = ""

    private val searchHandler = Handler(Looper.getMainLooper())
    private val pendingSearch = Runnable { applyFilters() }

    /** A scan was requested while an install was running; run it after. */
    private var scanPendingAfterInstall = false

    companion object {
        /** Installed-state scan freshness window, shared with Downloads. */
        private const val SCAN_TTL_MS = 15 * 60_000L
        private const val SEARCH_DEBOUNCE_MS = 150L
        private const val STATE_SEARCH_QUERY = "state_search_query"
        private const val STATE_CATEGORY = "state_category"

        /**
         * Single-flight across activity instances: rotation creates a new
         * activity while the old scan may still be finishing, and two
         * concurrent scans would race the same cache keys.
         */
        private val scanInFlight = AtomicBoolean(false)
    }

    private lateinit var rvPackages: RecyclerView
    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: ImageView
    private lateinit var layoutCategories: LinearLayout
    private lateinit var tvPackageCount: TextView
    private lateinit var pbScanning: ProgressBar
    private lateinit var tvScanningLabel: TextView
    private lateinit var layoutEmpty: LinearLayout
    private lateinit var btnQueue: View
    private lateinit var tvQueueBadge: TextView

    private lateinit var installerManager: PackageInstallationManager

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_libraries)

        runtime = UbuntuRuntime.getInstance(this)
        installerManager = PackageInstallationManager.getInstance(this)

        // Rotation / process-death restore: search text and category chip
        // must survive instead of resetting the list under the user.
        if (savedInstanceState != null) {
            searchQuery = savedInstanceState.getString(STATE_SEARCH_QUERY) ?: ""
            selectedCategory = savedInstanceState.getString(STATE_CATEGORY)
                ?.let { name -> PackageCategory.values().firstOrNull { it.name == name } }
                ?: PackageCategory.ALL
        }

        // Ensure container wrappers are fresh
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                runtime.installCommandWrappers()
                runtime.patchJupyterTemplatesForMobile()
            } catch (ignored: Exception) {}
        }

        initViews()
        initToolbar()
        initWindowInsets()
        initCategories()
        initSearch()
        if (searchQuery.isNotEmpty()) {
            etSearch.setText(searchQuery)
            etSearch.setSelection(searchQuery.length)
            btnClearSearch.visibility = View.VISIBLE
        }
        initRecyclerView()

        // Keep the toolbar download badge in sync with the live queue
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
            installerManager.queueSnapshot.collect { snapshot ->
                renderQueueBadge(snapshot)
                // Restore failure logs recorded in history so "Copy Error Log"
                // works after process death, not only in the installing process.
                snapshot.history
                    .filter { it.phase == PackageInstallationManager.InstallPhase.FAILED &&
                        !it.errorLog.isNullOrBlank() }
                    .forEach { entry ->
                        val pkg = packagesById[entry.packageId]
                        if (pkg != null && !pkg.isInstalled && pkg.lastErrorLog.isNullOrBlank()) {
                            pkg.lastErrorLog = entry.errorLog
                        }
                    }
            }
            }
        }

        loadPackages()

        // Listen to persistent background install and uninstall events.
        // Started only after the adapter and package list exist, so replayed
        // events cannot touch an uninitialised adapter or an empty list.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
            installerManager.progressEvents.collect { update ->
                val pkg = packagesById[update.packageId]
                if (pkg != null) {
                    pkg.isInstalling = update.isInstalling
                    pkg.isInstalled = update.isInstalled
                    pkg.isUninstalling = update.isUninstalling
                    pkg.progressPercent = update.percent
                    pkg.statusText = update.stage
                    pkg.isActivated = update.isActivated
                    adapter.updateItem(pkg.id)
                }
                // A scan deferred because an install was running runs now
                // that the queue is idle, bypassing the TTL: installed
                // state just changed under it.
                if (scanPendingAfterInstall && !update.isInstalling &&
                    !update.isUninstalling && !installerManager.isAnyInstallInProgress()
                ) {
                    scanPendingAfterInstall = false
                    scanInstalledPackages(force = true)
                }
            }
            }
        }

        scanInstalledPackages()
    }

    override fun onResume() {
        super.onResume()

        // Sync real-time progress from persistent background installer
        try {
            installerManager.activeStates.forEach { (pkgId, update) ->
                // Terminal updates are stale by resume time (B2); the scan
                // and snapshot are the truth for finished packages.
                if (!update.isInstalling && !update.isUninstalling) return@forEach
                val pkg = packagesById[pkgId]
                if (pkg != null) {
                    pkg.isInstalling = update.isInstalling
                    pkg.isInstalled = update.isInstalled
                    pkg.isUninstalling = update.isUninstalling
                    pkg.progressPercent = update.percent
                    pkg.statusText = update.stage
                    pkg.isActivated = update.isActivated
                    if (::adapter.isInitialized) adapter.updateItem(pkg.id)
                }
            }
        } catch (ignored: Exception) {}

        syncDiskStateAsync()
        // Cheap when fresh: TTL + single-flight inside make this a no-op
        // unless the last scan is older than 15 minutes (or was deferred).
        scanInstalledPackages()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SEARCH_QUERY, searchQuery)
        outState.putString(STATE_CATEGORY, selectedCategory.name)
    }

    override fun onDestroy() {
        searchHandler.removeCallbacks(pendingSearch)
        super.onDestroy()
    }

    /**
     * Conda/desktop presence checks read files (isCondaActive reads .bashrc),
     * so they run on IO; only the resulting UI state is applied on Main.
     */
    private fun syncDiskStateAsync() {
        lifecycleScope.launch(Dispatchers.IO) {
            val isCondaPresent = runtime.isCondaInstalled()
            val isCondaActive = runtime.isCondaActive()
            val isDesktopPresent = runtime.isDesktopInstalled()
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                applyDiskState(isCondaPresent, isCondaActive, isDesktopPresent)
            }
        }
    }

    private fun applyDiskState(
        isCondaPresent: Boolean,
        isCondaActive: Boolean,
        isDesktopPresent: Boolean
    ) {
        var stateChanged = false
        allPackages.forEach { pkg ->
            if (pkg.id == "miniconda" && !pkg.isInstalling && !pkg.isUninstalling && !pkg.isActivating) {
                if (isCondaPresent && !pkg.isInstalled) {
                    pkg.isInstalled = true
                    pkg.isActivated = isCondaActive
                    pkg.statusText = if (isCondaActive) "Active & Ready (base)" else "Installed. Click Activate to enable."
                    stateChanged = true
                    val prefs = getSharedPreferences("packages_state_cache", Context.MODE_PRIVATE)
                    val currentSet = getCachedInstalledIds(prefs)
                    currentSet.add("miniconda")
                    prefs.edit().putStringSet("installed_ids", currentSet).putBoolean("conda_active", isCondaActive).apply()
                } else if (!isCondaPresent && pkg.isInstalled) {
                    pkg.isInstalled = false
                    pkg.isActivated = false
                    pkg.statusText = "Ready to install"
                    stateChanged = true
                    val prefs = getSharedPreferences("packages_state_cache", Context.MODE_PRIVATE)
                    val currentSet = getCachedInstalledIds(prefs)
                    currentSet.remove("miniconda")
                    prefs.edit().putStringSet("installed_ids", currentSet).putBoolean("conda_active", false).apply()
                } else if (isCondaPresent && pkg.isInstalled && pkg.isActivated != isCondaActive) {
                    pkg.isActivated = isCondaActive
                    pkg.statusText = if (isCondaActive) "Active & Ready (base)" else "Installed. Click Activate to enable."
                    stateChanged = true
                }

                // If Conda is physically present but not active, auto-activate in background
                if (isCondaPresent && !isCondaActive) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        try {
                            runtime.configureCondaEnvironment()
                            withContext(Dispatchers.Main) {
                                pkg.isActivated = true
                                pkg.statusText = "Active & Ready (base)"
                                val prefs = getSharedPreferences("packages_state_cache", Context.MODE_PRIVATE)
                                prefs.edit().putBoolean("conda_active", true).apply()
                                if (::adapter.isInitialized) adapter.updateItem(pkg.id)
                            }
                        } catch (ignored: Exception) {}
                    }
                }
            } else if (pkg.id == "xfce4-desktop" && !pkg.isInstalling && !pkg.isUninstalling) {
                if (isDesktopPresent && !pkg.isInstalled) {
                    pkg.isInstalled = true
                    pkg.statusText = "Installed and ready"
                    stateChanged = true
                } else if (!isDesktopPresent && pkg.isInstalled) {
                    pkg.isInstalled = false
                    pkg.statusText = "Ready to install"
                    stateChanged = true
                }
            }
        }
        if (stateChanged && ::adapter.isInitialized) {
            applyFilters()
        }
    }

    private fun initViews() {
        rvPackages = findViewById(R.id.rv_packages)
        etSearch = findViewById(R.id.et_search)
        btnClearSearch = findViewById(R.id.btn_clear_search)
        layoutCategories = findViewById(R.id.layout_categories)
        tvPackageCount = findViewById(R.id.tv_package_count)
        pbScanning = findViewById(R.id.pb_scanning)
        tvScanningLabel = findViewById(R.id.tv_scanning_label)
        layoutEmpty = findViewById(R.id.layout_empty)
        btnQueue = findViewById(R.id.btn_queue)
        tvQueueBadge = findViewById(R.id.tv_queue_badge)
    }

    private fun initToolbar() {
        val toolbar: Toolbar = findViewById(R.id.libraries_toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            title = "Libraries & Packages"
        }
        btnQueue.setOnClickListener {
            startActivity(Intent(this, PackageQueueActivity::class.java))
        }
        renderQueueBadge(installerManager.queueSnapshot.value)
    }

    private fun initWindowInsets() {
        val toolbar: Toolbar = findViewById(R.id.libraries_toolbar)

        // Top insets for status bar & display cutout / camera notch
        ViewCompat.setOnApplyWindowInsetsListener(toolbar) { v, insets ->
            val sysInsets = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePadding(
                top = sysInsets.top,
                left = sysInsets.left,
                right = sysInsets.right
            )
            insets
        }

        // Bottom insets for system navigation bar (Back, Home, Recents buttons or gesture bar)
        ViewCompat.setOnApplyWindowInsetsListener(rvPackages) { v, insets ->
            val navInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.updatePadding(
                left = navInsets.left,
                right = navInsets.right,
                bottom = navInsets.bottom + dpToPx(16)
            )
            insets
        }

        ViewCompat.setOnApplyWindowInsetsListener(layoutEmpty) { v, insets ->
            val navInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.updatePadding(
                left = navInsets.left,
                right = navInsets.right,
                bottom = navInsets.bottom + dpToPx(24)
            )
            insets
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return if (item.itemId == android.R.id.home) {
            onBackPressedDispatcher.onBackPressed()
            true
        } else super.onOptionsItemSelected(item)
    }

    private fun initCategories() {
        layoutCategories.removeAllViews()
        PackageCategory.values().forEach { category ->
            val chip = TextView(this).apply {
                text = category.displayName
                textSize = 13f
                setPadding(dpToPx(14), dpToPx(7), dpToPx(14), dpToPx(7))
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dpToPx(8)
                }
                layoutParams = params

                updateChipStyle(this, category == selectedCategory)

                setOnClickListener {
                    if (selectedCategory != category) {
                        selectedCategory = category
                        refreshCategoryChips()
                        applyFilters()
                    }
                }
            }
            layoutCategories.addView(chip)
        }
    }

    private fun refreshCategoryChips() {
        for (i in 0 until layoutCategories.childCount) {
            val chip = layoutCategories.getChildAt(i) as? TextView
            val category = PackageCategory.values().getOrNull(i)
            if (chip != null && category != null) {
                updateChipStyle(chip, category == selectedCategory)
            }
        }
    }

    private fun updateChipStyle(chip: TextView, isSelected: Boolean) {
        if (isSelected) {
            chip.setBackgroundResource(R.drawable.bg_chip_selected)
            chip.setTextColor(ContextCompat.getColor(this, R.color.colorOnPrimary))
            chip.setTypeface(null, android.graphics.Typeface.BOLD)
        } else {
            chip.setBackgroundResource(R.drawable.bg_chip_unselected)
            chip.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            chip.setTypeface(null, android.graphics.Typeface.NORMAL)
        }
    }

    private fun initSearch() {
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim() ?: ""
                btnClearSearch.visibility = if (searchQuery.isNotEmpty()) View.VISIBLE else View.GONE
                // Debounce: filtering 391 rows + diffing on every keystroke
                // is wasted work while the user is still typing.
                searchHandler.removeCallbacks(pendingSearch)
                searchHandler.postDelayed(pendingSearch, SEARCH_DEBOUNCE_MS)
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnClearSearch.setOnClickListener {
            etSearch.text?.clear()
            // Clearing is a finished action, not typing: apply immediately.
            searchHandler.removeCallbacks(pendingSearch)
            applyFilters()
        }
    }

    private fun initRecyclerView() {
        adapter = PackagesAdapter(
            onInstallClick = { pkg -> queueOrInstallPackage(pkg) },
            onLaunchClick = { pkg -> launchPackage(pkg) },
            onActivateClick = { pkg -> activateConda(pkg) },
            onCopyClick = { pkg -> copyPackageCommand(pkg) },
            onUninstallClick = { pkg -> confirmAndUninstallPackage(pkg) },
            onCancelClick = { pkg -> confirmCancelInstall(pkg) }
        )
        rvPackages.layoutManager = LinearLayoutManager(this)
        rvPackages.adapter = adapter
    }

    private fun getCachedInstalledIds(prefs: SharedPreferences): MutableSet<String> {
        return (prefs.getStringSet("installed_ids", emptySet()) ?: emptySet()).toMutableSet()
    }

    private fun loadPackages() {
        allPackages.clear()
        val curated = PackageRepository.getCuratedPackages()

        // Instant cache from SharedPreferences only: conda/desktop disk checks
        // are file IO and run afterwards in syncDiskStateAsync().
        val prefs = getSharedPreferences("packages_state_cache", Context.MODE_PRIVATE)
        val savedInstalled = getCachedInstalledIds(prefs)
        val condaActiveCached = prefs.getBoolean("conda_active", false)

        curated.forEach { pkg ->
            when {
                pkg.id == "miniconda" && savedInstalled.contains("miniconda") -> {
                    pkg.isInstalled = true
                    pkg.isActivated = condaActiveCached
                    pkg.statusText = if (condaActiveCached) {
                        "Active & Ready (base)"
                    } else {
                        "Installed. Click Activate to enable."
                    }
                }
                savedInstalled.contains(pkg.id) -> {
                    pkg.isInstalled = true
                    pkg.statusText = "Installed and ready"
                }
            }
        }

        allPackages.addAll(curated)
        packagesById = allPackages.associateBy { it.id }
        applyFilters()
        syncDiskStateAsync()
    }

    private fun applyFilters() {
        val filtered = allPackages.filter { pkg ->
            val matchesCategory = (selectedCategory == PackageCategory.ALL || pkg.category == selectedCategory)
            val matchesSearch = if (searchQuery.isEmpty()) {
                true
            } else {
                pkg.name.contains(searchQuery, ignoreCase = true) ||
                pkg.description.contains(searchQuery, ignoreCase = true) ||
                pkg.version.contains(searchQuery, ignoreCase = true) ||
                pkg.id.contains(searchQuery, ignoreCase = true)
            }
            matchesCategory && matchesSearch
        }

        adapter.submitList(filtered)
        tvPackageCount.text = "Showing ${filtered.size} packages"

        if (filtered.isEmpty()) {
            layoutEmpty.visibility = View.VISIBLE
            rvPackages.visibility = View.GONE
        } else {
            layoutEmpty.visibility = View.GONE
            rvPackages.visibility = View.VISIBLE
        }
    }

    /**
     * Refreshes installed state from the host filesystem
     * ([HostInstalledChecker]: bin listings + python site-packages + dpkg
     * status) instead of booting PRoot for a 391-package shell script.
     * The old batch script remains in PackageRepository as a fallback for
     * the Downloads screen, but this screen no longer spawns a process.
     *
     * Guards, in order:
     * - install/uninstall running: defer until the queue is idle (the
     *   progress collector re-triggers with force=true), because dpkg and
     *   site-packages are mid-write and a scan would read torn state;
     * - TTL + fingerprint: a scan younger than [SCAN_TTL_MS] is fresh
     *   enough only while the guest fingerprint (dpkg/bin/site-packages
     *   dir stamps) is unchanged. An install done outside the app —
     *   terminal or Bridge SSH pip — changes the fingerprint and forces
     *   a rescan on the next visit instead of a stale Install button;
     * - single-flight across activity instances (rotation).
     */
    private fun scanInstalledPackages(force: Boolean = false) {
        if (installerManager.isAnyInstallInProgress()) {
            scanPendingAfterInstall = true
            return
        }
        val prefs = getSharedPreferences("packages_state_cache", Context.MODE_PRIVATE)
        if (!scanInFlight.compareAndSet(false, true)) return

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val scanStartedAt = System.currentTimeMillis()
                val fingerprint = HostInstalledChecker.fingerprint(runtime.rootfsDir)
                val fresh = scanStartedAt -
                    prefs.getLong("last_catalog_scan_at", 0L) < SCAN_TTL_MS
                if (!force && fresh &&
                    prefs.getString("catalog_scan_fingerprint", null) == fingerprint
                ) {
                    return@launch
                }
                withContext(Dispatchers.Main) {
                    pbScanning.visibility = View.VISIBLE
                    tvScanningLabel.visibility = View.VISIBLE
                }
                val cachedAtStart = getCachedInstalledIds(prefs)
                val result = HostInstalledChecker.scan(runtime.rootfsDir, allPackages.toList())

                if (!result.rootfsPresent) {
                    // Setup not finished: every verdict is UNKNOWN. Keep the
                    // cache as-is and do not stamp the TTL, so the first
                    // visit after setup scans for real.
                    return@launch
                }

                // UNKNOWN verdicts keep their cached value (see checker).
                val finalInstalledIds = result.installedIds(cachedAtStart).toMutableSet()

                // Conda presence/activation are host file checks too.
                val realCondaInstalled = runtime.isCondaInstalled()
                if (realCondaInstalled) {
                    finalInstalledIds.add("miniconda")
                } else {
                    finalInstalledIds.remove("miniconda")
                }
                var isCondaActivated = realCondaInstalled && runtime.isCondaActive()
                if (realCondaInstalled && !isCondaActivated) {
                    // Auto-activate so the user never has to init manually.
                    runtime.configureCondaEnvironment()
                    isCondaActivated = true
                }

                // An install that finished while we scanned updated the
                // cache through the install manager; its newer value wins
                // over this scan's snapshot for the ids it touched.
                val cachedNow = getCachedInstalledIds(prefs)
                if (cachedNow != cachedAtStart) {
                    finalInstalledIds.addAll(cachedNow - cachedAtStart)
                    finalInstalledIds.removeAll(cachedAtStart - cachedNow)
                }

                // Only stamp/write if no newer scan already did.
                if (prefs.getLong("last_catalog_scan_at", 0L) <= scanStartedAt) {
                    prefs.edit()
                        .putStringSet("installed_ids", finalInstalledIds)
                        .putString("catalog_scan_fingerprint", fingerprint)
                        .putBoolean("conda_active", isCondaActivated)
                        // Shared with the Downloads screen, so opening it
                        // right after a scan here does not repeat the work.
                        .putLong("last_catalog_scan_at", scanStartedAt)
                        .apply()
                }

                // allPackages is rendered on Main; mutate it there, not on IO.
                withContext(Dispatchers.Main) {
                    allPackages.forEach { pkg ->
                        // Preserve status for packages currently installing,
                        // uninstalling, or activating.
                        if (pkg.isInstalling || pkg.isUninstalling || pkg.isActivating) {
                            return@forEach
                        }
                        if (pkg.id == "miniconda") {
                            pkg.isInstalled = realCondaInstalled
                            pkg.isActivated = isCondaActivated
                            pkg.statusText = when {
                                !realCondaInstalled -> "Ready to install"
                                isCondaActivated -> "Active & Ready (base)"
                                else -> "Installed. Click Activate to enable."
                            }
                        } else if (result.verdicts[pkg.id] !=
                            HostInstalledChecker.Verdict.UNKNOWN
                        ) {
                            val isInst = finalInstalledIds.contains(pkg.id)
                            pkg.isInstalled = isInst
                            pkg.statusText =
                                if (isInst) "Installed and ready" else "Ready to install"
                        }
                        // UNKNOWN: leave the cached state untouched.
                    }
                }
            } catch (ignored: Exception) {
                // A failed scan must not wipe the cached installed list.
            } finally {
                scanInFlight.set(false)
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    allPackages.forEach { pkg ->
                        if (pkg.isInstalling &&
                            (pkg.statusText.equals("Installed and ready", ignoreCase = true) ||
                                pkg.statusText.equals("Ready to install", ignoreCase = true))
                        ) {
                            pkg.statusText = "Installing ${pkg.name}..."
                        }
                    }
                    // DiffUtil in the adapter rebinds only flipped rows.
                    applyFilters()
                    pbScanning.visibility = View.GONE
                    tvScanningLabel.visibility = View.GONE
                }
            }
        }
    }

    /**
     * Entry point for package installation with persistent background manager
     */
    private fun queueOrInstallPackage(pkg: LinuxPackage) {
        if (pkg.isInstalled) {
            Toast.makeText(this, "${pkg.name} is already installed.", Toast.LENGTH_SHORT).show()
            return
        }
        if (pkg.isInstalling) {
            Toast.makeText(
                this,
                "${pkg.name} is already queued — tap Remove to drop it.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        installerManager.enqueueInstall(
            pkg,
            onStarted = {
                Toast.makeText(this, "Starting installation of ${pkg.name}...", Toast.LENGTH_SHORT).show()
            },
            onQueued = { queuePos ->
                Toast.makeText(this, "${pkg.name} added to queue (Position #$queuePos)", Toast.LENGTH_SHORT).show()
            }
        )
    }

    /**
     * Aborts an install. Dropping a queued entry is instant; stopping one that is
     * already running warns first because dpkg may be writing files right now.
     */
    private fun confirmCancelInstall(pkg: LinuxPackage) {
        if (InstallQueueOps.isQueued(pkg.statusText)) {
            if (installerManager.cancelInstall(pkg.id)) {
                Toast.makeText(this, "${pkg.name} removed from the queue.", Toast.LENGTH_SHORT).show()
            }
            return
        }

        InstallCancelDialog.confirm(this, pkg) {
            installerManager.cancelInstall(pkg.id)
            Toast.makeText(this, "Stopping ${pkg.name}...", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderQueueBadge(snapshot: PackageInstallationManager.QueueSnapshot) {
        val count = snapshot.activeCount
        tvQueueBadge.text = count.toString()
        tvQueueBadge.visibility = if (count > 0) View.VISIBLE else View.GONE
    }

    private fun launchPackage(pkg: LinuxPackage) {
        if (pkg.category == PackageCategory.DESKTOP_APPS || pkg.id == "xfce4-desktop") {
            startActivity(Intent(this, DesktopActivity::class.java))
            return
        }
        if (pkg.id == "jupyterlab") {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    runtime.patchJupyterTemplatesForMobile()
                } catch (ignored: Exception) {}
            }
        }
        val url = pkg.launchUrl
        if (!url.isNullOrEmpty()) {
            try {
                DevBrowserActivity.openUrl(this, url)
            } catch (e: Exception) {
                Toast.makeText(this, "Could not open browser: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Prompts user with a confirmation dialog to permanently uninstall/clean the package.
     */
    private fun confirmAndUninstallPackage(pkg: LinuxPackage) {
        UninstallConfirmDialog.confirm(
            this,
            pkg,
            isBusy = { installerManager.isAnyInstallInProgress() }
        ) {
            installerManager.enqueueUninstall(pkg)
        }
    }

    /**
     * Activates Conda base environment, runs conda init and hooks into .bashrc & .condarc
     */
    private fun activateConda(pkg: LinuxPackage) {
        if (pkg.isActivating) return
        if (installerManager.isAnyInstallInProgress()) {
            Toast.makeText(this, "Please wait for current installation to finish before activating Conda.", Toast.LENGTH_SHORT).show()
            return
        }

        pkg.isActivating = true
        pkg.statusText = "Verifying Conda installation..."
        adapter.updateItem(pkg.id)

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // Host check only: isCondaInstalled covers every candidate
                // path the old guest probe tested (plus condabin), so
                // booting PRoot just to confirm absence was wasted work.
                val isPresent = runtime.isCondaInstalled()

                if (!isPresent) {
                    withContext(Dispatchers.Main) {
                        pkg.isActivating = false
                        pkg.isInstalled = false
                        pkg.isActivated = false
                        pkg.statusText = "Ready to install"
                        adapter.updateItem(pkg.id)
                        Toast.makeText(
                            this@LibrariesActivity,
                            "Conda binary not found. Please tap 'Install' to install Conda first.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@launch
                }

                withContext(Dispatchers.Main) {
                    pkg.statusText = "Activating Conda base environment..."
                    adapter.updateItem(pkg.id)
                    Toast.makeText(this@LibrariesActivity, "Activating Conda base environment...", Toast.LENGTH_SHORT).show()
                }

                // Inject and verify .bashrc & .condarc & command wrappers via UbuntuRuntime
                runtime.configureCondaEnvironment()

                withContext(Dispatchers.Main) {
                    pkg.isActivating = false
                    pkg.isInstalled = true
                    pkg.isActivated = true
                    pkg.statusText = "Active & Ready (base)"

                    val prefs = getSharedPreferences("packages_state_cache", Context.MODE_PRIVATE)
                    val currentSet = getCachedInstalledIds(prefs)
                    currentSet.add("miniconda")
                    prefs.edit()
                        .putStringSet("installed_ids", currentSet)
                        .putBoolean("conda_active", true)
                        .apply()

                    adapter.updateItem(pkg.id)
                    Toast.makeText(
                        this@LibrariesActivity,
                        "Conda activated successfully! (base) environment is active.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    pkg.isActivating = false
                    pkg.statusText = "Activation error: ${e.message}"
                    adapter.updateItem(pkg.id)
                    Toast.makeText(
                        this@LibrariesActivity,
                        "Failed to activate Conda: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /**
     * Copies the package install command to clipboard. If installation previously failed,
     * offers a dialog allowing the user to copy either the install script or the error log.
     */
    private fun copyPackageCommand(pkg: LinuxPackage) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        if (!pkg.lastErrorLog.isNullOrBlank() && !pkg.isInstalled && !pkg.isInstalling) {
            CustomDialog.Builder(this)
                .setTitle("Package: ${pkg.name}")
                .setMessage("Installation previously encountered an error:\n\n${pkg.lastErrorLog}")
                .setPositiveButton("Copy Install Script") {
                    val clip = ClipData.newPlainText("Install Command", PackageRepository.getManualInstallCommand(pkg))
                    clipboard.setPrimaryClip(clip)
                    Toast.makeText(this, "Copied full manual install command for ${pkg.name} (prerequisites included)", Toast.LENGTH_LONG).show()
                }
                .setNegativeButton("Copy Error Log") {
                    val clip = ClipData.newPlainText("Error Log", pkg.lastErrorLog)
                    clipboard.setPrimaryClip(clip)
                    Toast.makeText(this, "Copied error log for ${pkg.name}", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("Close")
                .show()
        } else {
            val clip = ClipData.newPlainText("Install Command", PackageRepository.getManualInstallCommand(pkg))
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Copied full manual install command for ${pkg.name} (prerequisites included)", Toast.LENGTH_LONG).show()
        }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }
}
