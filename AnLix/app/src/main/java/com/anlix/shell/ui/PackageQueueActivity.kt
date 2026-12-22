package com.anlix.shell.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.widget.ImageButton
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
import com.google.android.material.button.MaterialButton
import com.anlix.shell.R
import com.anlix.shell.model.LinuxPackage
import com.anlix.shell.model.PackageCompat
import com.anlix.shell.model.PackageRepository
import com.anlix.shell.service.PackageInstallationManager
import com.anlix.shell.service.PackageInstallationManager.InstallOperation
import com.anlix.shell.service.PackageInstallationManager.InstallPhase
import com.anlix.shell.service.PackageInstallationManager.InstalledRow
import com.anlix.shell.service.PackageInstallationManager.QueueEntry
import com.anlix.shell.service.PackageInstallationManager.QueueSnapshot
import com.anlix.shell.service.QueueTab
import com.anlix.shell.service.QueueTabModel
import com.anlix.shell.util.DebugReportExport
import com.anlix.shell.util.InstallLogFormat
import com.anlix.shell.util.TimeFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Downloads monitor, split into three tabs: what is installed, what is installing
 * or waiting in line, and what failed. Reads the snapshot the persistent installer
 * publishes, so it stays correct while the user is on other screens.
 */
class PackageQueueActivity : AppCompatActivity() {

    private companion object {
        // Failure reasons sit at the end of a log, so a preview keeps both ends and drops
        // the middle instead of cutting the error away.
        const val LOG_PREVIEW_CHARS = 4000
        const val STATE_SELECTED_TAB = "selected_tab"
    }

    private lateinit var installerManager: PackageInstallationManager
    private lateinit var inflater: LayoutInflater

    private lateinit var tabInstalled: MaterialButton
    private lateinit var tabInstalling: MaterialButton
    private lateinit var tabError: MaterialButton
    private lateinit var tvListHeader: TextView
    private lateinit var btnClearErrors: TextView
    private lateinit var layoutQueueRows: LinearLayout
    private lateinit var layoutQueueEmpty: LinearLayout
    private lateinit var ivQueueEmptyIcon: ImageView
    private lateinit var tvQueueEmptyTitle: TextView
    private lateinit var tvQueueEmptyMessage: TextView

    private var snapshot = QueueSnapshot.EMPTY
    private var selectedTab = QueueTab.INSTALLED
    private var tabPicked = false

    // What layoutQueueRows currently holds, so a progress tick on another tab never
    // re-inflates this screen's rows.
    private var renderedSignature: Pair<QueueTab, Any>? = null

    // Catalogue is built once, not rebuilt for every row lookup.
    private val catalogById: Map<String, LinuxPackage> by lazy {
        PackageRepository.getCuratedPackages().associateBy { it.id }
    }

    // Row views are reused across progress ticks instead of re-inflating the
    // whole list every time a percent changes.
    private val rowViewCache = mutableMapOf<String, View>()
    private val usedRowKeys = mutableSetOf<String>()

    private fun obtainRow(key: String, layoutRes: Int): View {
        usedRowKeys.add(key)
        val view = rowViewCache.getOrPut(key) {
            inflater.inflate(layoutRes, layoutQueueRows, false)
        }
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        return view
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_package_queue)

        installerManager = PackageInstallationManager.getInstance(this)
        inflater = LayoutInflater.from(this)

        val toolbar = findViewById<Toolbar>(R.id.queue_toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            title = "Downloads"
        }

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

        val scroll = findViewById<View>(R.id.queue_scroll)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            v.updatePadding(bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom)
            insets
        }

        tabInstalled = findViewById(R.id.tab_installed)
        tabInstalling = findViewById(R.id.tab_installing)
        tabError = findViewById(R.id.tab_error)
        tvListHeader = findViewById(R.id.tv_queue_list_header)
        btnClearErrors = findViewById(R.id.btn_clear_errors)
        layoutQueueRows = findViewById(R.id.layout_queue_rows)
        layoutQueueEmpty = findViewById(R.id.layout_queue_empty)
        ivQueueEmptyIcon = findViewById(R.id.iv_queue_empty_icon)
        tvQueueEmptyTitle = findViewById(R.id.tv_queue_empty_title)
        tvQueueEmptyMessage = findViewById(R.id.tv_queue_empty_message)

        savedInstanceState?.getString(STATE_SELECTED_TAB)?.let { saved ->
            runCatching { QueueTab.valueOf(saved) }.getOrNull()?.let {
                selectedTab = it
                // A restored tab wins over the smart default.
                tabPicked = true
            }
        }

        tabInstalled.setOnClickListener { selectTab(QueueTab.INSTALLED) }
        tabInstalling.setOnClickListener { selectTab(QueueTab.INSTALLING) }
        tabError.setOnClickListener { selectTab(QueueTab.ERROR) }
        btnClearErrors.setOnClickListener { confirmClearErrors() }
        findViewById<View>(R.id.btn_share_logs).setOnClickListener { shareLogs() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                installerManager.queueSnapshot.collect(::render)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        installerManager.refreshInstalledCache()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SELECTED_TAB, selectedTab.name)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return if (item.itemId == android.R.id.home) {
            onBackPressedDispatcher.onBackPressed()
            true
        } else super.onOptionsItemSelected(item)
    }

    private fun render(newSnapshot: QueueSnapshot) {
        snapshot = newSnapshot
        if (!tabPicked) {
            // Only on the first snapshot: an install fired on the Libraries screen
            // should land the user on the tab with the progress bar.
            selectedTab = QueueTabModel.defaultTab(newSnapshot)
            tabPicked = true
        }
        updateTabs()
        renderSelectedTab()
    }

    private fun selectTab(tab: QueueTab) {
        if (tab == selectedTab) return
        selectedTab = tab
        updateTabs()
        renderSelectedTab()
    }

    private fun updateTabs() {
        val counts = QueueTabModel.countsOf(snapshot)
        tabInstalled.text = "Installed (${counts.installed})"
        tabInstalling.text = "Installing (${counts.installing})"
        tabError.text = "Error (${counts.error})"
        stylePill(tabInstalled, selectedTab == QueueTab.INSTALLED)
        stylePill(tabInstalling, selectedTab == QueueTab.INSTALLING)
        stylePill(tabError, selectedTab == QueueTab.ERROR)
    }

    private fun stylePill(pill: MaterialButton, isActive: Boolean) {
        pill.strokeColor = ContextCompat.getColorStateList(
            this, if (isActive) R.color.ide_accent else R.color.border_color
        )
        pill.setTextColor(
            ContextCompat.getColor(this, if (isActive) R.color.ide_accent else R.color.text_secondary)
        )
    }

    private fun renderSelectedTab() {
        val installed = QueueTabModel.installedRows(snapshot)
        val installing = QueueTabModel.installingRows(snapshot)
        val errors = QueueTabModel.errorRows(snapshot)
        val visibleRows: Any = when (selectedTab) {
            // The mid-uninstall id is part of the Installed signature: "Removing…"
            // has to repaint even though the row itself is still in the set.
            QueueTab.INSTALLED -> installed to snapshot.uninstalling?.packageId
            // Paused state is part of the signature: the banner must appear
            // and disappear even when the row set itself does not change.
            QueueTab.INSTALLING -> installing to Triple(
                snapshot.queuePaused, snapshot.pausedReason, snapshot.pausedPackageIds
            )
            QueueTab.ERROR -> errors
        }
        if (renderedSignature == (selectedTab to visibleRows)) return
        renderedSignature = selectedTab to visibleRows

        tvListHeader.text = QueueTabModel.sectionHeaderFor(selectedTab)
        btnClearErrors.visibility =
            if (selectedTab == QueueTab.ERROR && errors.isNotEmpty()) View.VISIBLE else View.GONE

        layoutQueueRows.removeAllViews()
        usedRowKeys.clear()
        when (selectedTab) {
            QueueTab.INSTALLED -> renderInstalled(installed)
            QueueTab.INSTALLING -> renderInstalling(installing)
            QueueTab.ERROR -> renderErrors(errors)
        }
        rowViewCache.keys.retainAll(usedRowKeys)
    }

    private fun renderInstalled(rows: List<InstalledRow>) {
        if (rows.isEmpty()) {
            showEmptyState(
                R.drawable.ic_check_circle,
                "Nothing installed yet",
                "Tap Install in Libraries & Packages and it will appear here when it finishes."
            )
            return
        }
        layoutQueueEmpty.visibility = View.GONE
        rows.forEach { addInstalledRow(it) }
    }

    private fun renderInstalling(rows: List<QueueEntry>) {
        val paused = snapshot.queuePaused || snapshot.pausedPackageIds.isNotEmpty()
        if (rows.isEmpty() && !paused) {
            showEmptyState(
                R.drawable.ic_download,
                "Nothing downloading",
                "Installs and uninstalls you start will show their progress here."
            )
            return
        }
        layoutQueueEmpty.visibility = View.GONE
        if (paused) addPausedBanner()
        val hasRunning = rows.any { it.phase == InstallPhase.RUNNING }
        var waitingHeaderAdded = false
        rows.forEach { entry ->
            if (!waitingHeaderAdded && hasRunning && entry.phase == InstallPhase.QUEUED) {
                addSectionHeader("WAITING")
                waitingHeaderAdded = true
            }
            addEntryRow(entry, removable = false)
        }
    }

    /**
     * Crash-loop/memory guard banner: why the queue is held, and the two
     * ways out. Built in code because the queue layout is shared; simple
     * text and buttons, no new resources.
     */
    private fun addPausedBanner() {
        fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
        val pausedNames = snapshot.queued
            .filter { it.packageId in snapshot.pausedPackageIds }
            .map { it.name }
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        banner.addView(TextView(this).apply {
            text = "Install queue paused"
            textSize = 16f
            setTextColor(ContextCompat.getColor(this@PackageQueueActivity, R.color.text_primary))
        })
        banner.addView(TextView(this).apply {
            text = buildString {
                append(
                    snapshot.pausedReason
                        ?: "Installs were interrupted, so the queue is held until you resume it."
                )
                if (pausedNames.isNotEmpty()) {
                    append("\nPaused: ")
                    append(pausedNames.joinToString(", "))
                }
            }
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@PackageQueueActivity, R.color.text_secondary))
            setPadding(0, dp(4), 0, dp(8))
        })
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        buttons.addView(MaterialButton(this).apply {
            text = "Resume"
            setOnClickListener {
                if (installerManager.resumePausedQueue()) {
                    Toast.makeText(
                        this@PackageQueueActivity,
                        "Resuming install queue...",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })
        buttons.addView(MaterialButton(this).apply {
            text = "Discard"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
            setOnClickListener { confirmDiscardPaused(pausedNames) }
        })
        banner.addView(buttons)
        layoutQueueRows.addView(banner)
    }

    private fun confirmDiscardPaused(pausedNames: List<String>) {
        CustomDialog.Builder(this)
            .setTitle("Discard paused installs?")
            .setMessage(
                if (pausedNames.isEmpty()) {
                    "The paused packages will be removed from the queue. " +
                        "You can install them again later from Libraries."
                } else {
                    "Remove ${pausedNames.joinToString(", ")} from the queue? " +
                        "You can install them again later from Libraries."
                }
            )
            .setPositiveButton("Discard", destructive = true) {
                if (installerManager.discardPausedQueue()) {
                    Toast.makeText(this, "Paused installs discarded.", Toast.LENGTH_SHORT)
                        .show()
                }
            }
            .setNeutralButton("Keep")
            .show()
    }

    private fun renderErrors(rows: List<QueueEntry>) {
        if (rows.isEmpty()) {
            showEmptyState(
                R.drawable.ic_stop,
                "No errors",
                "Failed installs and uninstalls will be listed here with their logs."
            )
            return
        }
        layoutQueueEmpty.visibility = View.GONE
        rows.forEach { addEntryRow(it, removable = true) }
    }

    private fun showEmptyState(iconRes: Int, title: String, message: String) {
        layoutQueueEmpty.visibility = View.VISIBLE
        ivQueueEmptyIcon.setImageResource(iconRes)
        tvQueueEmptyTitle.text = title
        tvQueueEmptyMessage.text = message
    }

    private fun addSectionHeader(label: String) {
        val header = obtainRow("header:$label", R.layout.item_queue_section_header) as TextView
        header.text = label
        layoutQueueRows.addView(header)
    }

    private fun addInstalledRow(row: InstalledRow) {
        val view = obtainRow("installed:${row.packageId}", R.layout.item_queue_row)
        view.findViewById<ImageView>(R.id.iv_row_status)
            .setImageResource(R.drawable.ic_check_circle)
        view.findViewById<TextView>(R.id.tv_row_name).text = row.name
        val age = if (row.viaAnLix) {
            "via AnLix · ${TimeFormat.relativeTime(row.installedAt)}"
        } else {
            "already in Ubuntu"
        }
        view.findViewById<TextView>(R.id.tv_row_detail).text = "${row.categoryLabel} · $age"

        val btnAction = view.findViewById<TextView>(R.id.btn_row_action)
        // Reset state a reused view may carry from a previous bind.
        btnAction.isClickable = true
        btnAction.setBackgroundResource(R.drawable.bg_queue_action_cancel)
        btnAction.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
        btnAction.setOnClickListener(null)
        view.findViewById<View>(R.id.row_progress_group).visibility = View.GONE
        view.findViewById<View>(R.id.btn_row_log).visibility = View.GONE
        view.findViewById<View>(R.id.btn_row_remove).visibility = View.GONE
        val pkg = findPackage(row.packageId)
        when {
            // The row stays put while the uninstall runs; the id leaves the set when it succeeds.
            snapshot.uninstalling?.packageId == row.packageId -> {
                btnAction.visibility = View.VISIBLE
                btnAction.text = "Removing…"
                btnAction.isClickable = false
                btnAction.setBackgroundResource(R.drawable.bg_setup_action_chip)
                btnAction.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
            pkg == null || PackageCompat.isProtected(pkg.id) -> btnAction.visibility = View.GONE
            else -> {
                btnAction.visibility = View.VISIBLE
                btnAction.text = "Uninstall"
                btnAction.setOnClickListener { confirmUninstall(pkg) }
            }
        }
        layoutQueueRows.addView(view)
    }

    private fun confirmUninstall(pkg: LinuxPackage) {
        UninstallConfirmDialog.confirm(
            this,
            pkg,
            isBusy = { installerManager.isAnyInstallInProgress() }
        ) {
            installerManager.enqueueUninstall(pkg)
            selectTab(QueueTab.INSTALLING)
        }
    }

    private fun addEntryRow(entry: QueueEntry, removable: Boolean) {
        val row = obtainRow(
            "entry:${entry.operation}:${entry.packageId}", R.layout.item_queue_row)
        val ivStatus = row.findViewById<ImageView>(R.id.iv_row_status)
        val tvName = row.findViewById<TextView>(R.id.tv_row_name)
        val tvDetail = row.findViewById<TextView>(R.id.tv_row_detail)
        val pbProgress = row.findViewById<ProgressBar>(R.id.pb_row_progress)
        val tvPercent = row.findViewById<TextView>(R.id.tv_row_percent)
        val btnLog = row.findViewById<ImageButton>(R.id.btn_row_log)
        val btnRemove = row.findViewById<ImageButton>(R.id.btn_row_remove)
        val btnAction = row.findViewById<TextView>(R.id.btn_row_action)

        // Reset state a reused view may carry from a previous bind/phase.
        btnLog.visibility = View.GONE
        btnRemove.visibility = View.GONE
        btnAction.visibility = View.GONE
        btnAction.isClickable = true
        btnAction.setBackgroundResource(R.drawable.bg_queue_action_cancel)
        btnAction.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
        btnAction.setOnClickListener(null)

        ivStatus.setImageResource(statusIcon(entry.phase))
        tvName.text = entry.name
        tvDetail.text = detailText(entry)

        val isRunning = entry.phase == InstallPhase.RUNNING
        val percent = entry.percent
        val percentKnown = isRunning && percent >= 0
        // The bar and its number share a group, so a row that is not running reserves no space.
        row.findViewById<LinearLayout>(R.id.row_progress_group)
            .visibility = if (isRunning) View.VISIBLE else View.GONE
        pbProgress.isIndeterminate = !percentKnown
        tvPercent.visibility = if (percentKnown) View.VISIBLE else View.GONE
        if (percentKnown) {
            pbProgress.progress = percent.coerceIn(0, 100)
            tvPercent.text = "$percent%"
        }

        when (entry.phase) {
            InstallPhase.RUNNING -> {
                // Only installs can be aborted; an uninstall job has no cancel handle.
                val cancellable = entry.operation == InstallOperation.INSTALL
                btnAction.visibility = if (cancellable) View.VISIBLE else View.GONE
                if (cancellable) {
                    btnAction.text = "Cancel"
                    btnAction.setOnClickListener { confirmCancelRunning(entry) }
                }
            }
            InstallPhase.QUEUED -> {
                btnAction.visibility = View.VISIBLE
                btnAction.text = "Remove"
                btnAction.setOnClickListener { removeQueued(entry) }
            }
            InstallPhase.FAILED -> {
                btnAction.visibility = View.VISIBLE
                btnAction.text = "Retry"
                btnAction.setBackgroundResource(R.drawable.bg_setup_action_chip)
                btnAction.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                btnAction.setOnClickListener { retryOperation(entry) }
                if (!entry.errorLog.isNullOrBlank()) {
                    btnLog.visibility = View.VISIBLE
                    btnLog.setOnClickListener { showErrorLog(entry) }
                }
                if (removable) {
                    btnRemove.visibility = View.VISIBLE
                    btnRemove.setOnClickListener { installerManager.forgetError(entry) }
                }
            }
            InstallPhase.DONE, InstallPhase.CANCELLED -> {
                // Those belong to the Installed and Installing tabs, not here.
                btnAction.visibility = View.GONE
            }
        }

        layoutQueueRows.addView(row)
    }

    private fun confirmCancelRunning(entry: QueueEntry) {
        // Pass the live entry's stage/percent: the dpkg-unpack warning must
        // reflect the install actually running, not a catalogue object whose
        // status fields may be stale or blank.
        InstallCancelDialog.confirm(
            this, entry.name, entry.stage, entry.percent
        ) {
            installerManager.cancelInstall(entry.packageId)
            Toast.makeText(this, "Stopping ${entry.name}...", Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeQueued(entry: QueueEntry) {
        if (installerManager.cancelInstall(entry.packageId)) {
            Toast.makeText(this, "${entry.name} removed from the queue.", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Retry means "do the operation that failed again", so a failed uninstall is
     * retried as an uninstall and not silently turned into an install.
     */
    private fun retryOperation(entry: QueueEntry) {
        val pkg = findPackage(entry.packageId)
        if (pkg == null) {
            Toast.makeText(this, "${entry.name} is no longer in the catalogue.", Toast.LENGTH_SHORT).show()
            return
        }
        if (entry.operation == InstallOperation.UNINSTALL) {
            installerManager.enqueueUninstall(pkg)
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

    /** One tap bundles crash/exit/install logs into the system share sheet. */
    private fun shareLogs() {
        lifecycleScope.launch(Dispatchers.IO) {
            val report = DebugReportExport.buildBundle(this@PackageQueueActivity)
            withContext(Dispatchers.Main) {
                if (report == null || !DebugReportExport.share(this@PackageQueueActivity, report)) {
                    Toast.makeText(
                        this@PackageQueueActivity,
                        "Could not build the debug report",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun confirmClearErrors() {
        val count = QueueTabModel.countsOf(snapshot).error
        if (count == 0) return
        CustomDialog.Builder(this)
            .setTitle("Clear all errors?")
            .setMessage("Removes $count recorded failure${if (count == 1) "" else "s"} from this screen. Packages are not changed.")
            .setPositiveButton("Clear", destructive = true) { installerManager.clearErrors() }
            .setNeutralButton("Keep")
            .show()
    }

    private fun showErrorLog(entry: QueueEntry) {
        CustomDialog.Builder(this)
            .setTitle("${entry.name} · ${operationWord(entry.operation)} log")
            .setMessage(InstallLogFormat.preview(entry.errorLog.orEmpty(), LOG_PREVIEW_CHARS))
            .setPositiveButton("Copy Full Log") { copyLog(entry) }
            .setNeutralButton("Close")
            .show()
    }

    /** One tap puts the whole log on the clipboard, not just what the dialog can show. */
    private fun copyLog(entry: QueueEntry) {
        val log = InstallLogFormat.text(entry.errorLog.orEmpty())
        if (log.isBlank()) {
            Toast.makeText(this, "No log was captured for ${entry.name}.", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("${entry.name} log", log))
        Toast.makeText(this, "Full ${operationWord(entry.operation)} log copied.", Toast.LENGTH_SHORT).show()
    }

    private fun findPackage(packageId: String): LinuxPackage? = catalogById[packageId]

    private fun operationWord(operation: InstallOperation): String = when (operation) {
        InstallOperation.INSTALL -> "install"
        InstallOperation.UNINSTALL -> "uninstall"
    }

    private fun statusIcon(phase: InstallPhase): Int = when (phase) {
        InstallPhase.RUNNING -> R.drawable.ic_download
        InstallPhase.QUEUED -> R.drawable.ic_pending_circle
        InstallPhase.DONE -> R.drawable.ic_check_circle
        InstallPhase.FAILED -> R.drawable.ic_stop
        InstallPhase.CANCELLED -> R.drawable.ic_close
    }

    private fun detailText(entry: QueueEntry): String {
        val uninstall = entry.operation == InstallOperation.UNINSTALL
        // displayStage drops the percentage (it has its own column), shortens the
        // interrupted text, and never shows a stale success stage on a failure.
        val stage = QueueTabModel.displayStage(entry)
        return when (entry.phase) {
            InstallPhase.RUNNING -> stage.ifBlank {
                if (uninstall) "Starting uninstallation..." else "Starting installation..."
            }
            InstallPhase.QUEUED ->
                if (entry.packageId in snapshot.pausedPackageIds) {
                    "Paused — tap Resume above to continue"
                } else {
                    "Position #${entry.queuePosition} in line"
                }
            InstallPhase.DONE -> "Installed · ${TimeFormat.relativeTime(entry.finishedAt)}"
            InstallPhase.FAILED -> "$stage · ${TimeFormat.relativeTime(entry.finishedAt)}"
            InstallPhase.CANCELLED -> "Cancelled · ${TimeFormat.relativeTime(entry.finishedAt)}"
        }
    }
}
