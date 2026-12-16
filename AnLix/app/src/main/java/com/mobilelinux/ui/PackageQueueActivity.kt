package com.mobilelinux.ui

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
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mobilelinux.R
import com.mobilelinux.model.LinuxPackage
import com.mobilelinux.model.PackageCompat
import com.mobilelinux.model.PackageRepository
import com.mobilelinux.service.PackageInstallationManager
import com.mobilelinux.service.PackageInstallationManager.InstallOperation
import com.mobilelinux.service.PackageInstallationManager.InstallPhase
import com.mobilelinux.service.PackageInstallationManager.InstalledRow
import com.mobilelinux.service.PackageInstallationManager.QueueEntry
import com.mobilelinux.service.PackageInstallationManager.QueueSnapshot
import com.mobilelinux.service.QueueTab
import com.mobilelinux.service.QueueTabModel
import com.mobilelinux.util.InstallLogFormat
import com.mobilelinux.util.TimeFormat
import kotlinx.coroutines.launch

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

        lifecycleScope.launch {
            installerManager.queueSnapshot.collect(::render)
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
            QueueTab.INSTALLING -> installing
            QueueTab.ERROR -> errors
        }
        if (renderedSignature == (selectedTab to visibleRows)) return
        renderedSignature = selectedTab to visibleRows

        tvListHeader.text = QueueTabModel.sectionHeaderFor(selectedTab)
        btnClearErrors.visibility =
            if (selectedTab == QueueTab.ERROR && errors.isNotEmpty()) View.VISIBLE else View.GONE

        layoutQueueRows.removeAllViews()
        when (selectedTab) {
            QueueTab.INSTALLED -> renderInstalled(installed)
            QueueTab.INSTALLING -> renderInstalling(installing)
            QueueTab.ERROR -> renderErrors(errors)
        }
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
        if (rows.isEmpty()) {
            showEmptyState(
                R.drawable.ic_download,
                "Nothing downloading",
                "Installs and uninstalls you start will show their progress here."
            )
            return
        }
        layoutQueueEmpty.visibility = View.GONE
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
        val header = inflater.inflate(R.layout.item_queue_section_header, layoutQueueRows, false) as TextView
        header.text = label
        layoutQueueRows.addView(header)
    }

    private fun addInstalledRow(row: InstalledRow) {
        val view = inflater.inflate(R.layout.item_queue_row, layoutQueueRows, false)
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
        val row = inflater.inflate(R.layout.item_queue_row, layoutQueueRows, false)
        val ivStatus = row.findViewById<ImageView>(R.id.iv_row_status)
        val tvName = row.findViewById<TextView>(R.id.tv_row_name)
        val tvDetail = row.findViewById<TextView>(R.id.tv_row_detail)
        val pbProgress = row.findViewById<ProgressBar>(R.id.pb_row_progress)
        val tvPercent = row.findViewById<TextView>(R.id.tv_row_percent)
        val btnLog = row.findViewById<ImageButton>(R.id.btn_row_log)
        val btnCopy = row.findViewById<ImageButton>(R.id.btn_row_copy)
        val btnRemove = row.findViewById<ImageButton>(R.id.btn_row_remove)
        val btnAction = row.findViewById<TextView>(R.id.btn_row_action)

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
                    btnCopy.visibility = View.VISIBLE
                    btnCopy.setOnClickListener { copyLog(entry) }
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
        val pkg = findPackage(entry.packageId)
        if (pkg == null) {
            installerManager.cancelInstall(entry.packageId)
            return
        }
        InstallCancelDialog.confirm(this, pkg) {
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

    private fun confirmClearErrors() {
        val count = QueueTabModel.countsOf(snapshot).error
        if (count == 0) return
        MaterialAlertDialogBuilder(this)
            .setTitle("Clear all errors?")
            .setMessage("Removes $count recorded failure${if (count == 1) "" else "s"} from this screen. Packages are not changed.")
            .setPositiveButton("Clear") { _, _ -> installerManager.clearErrors() }
            .setNegativeButton("Keep", null)
            .show()
    }

    private fun showErrorLog(entry: QueueEntry) {
        MaterialAlertDialogBuilder(this)
            .setTitle("${entry.name} · ${operationWord(entry.operation)} log")
            .setMessage(InstallLogFormat.preview(entry.errorLog.orEmpty(), LOG_PREVIEW_CHARS))
            .setPositiveButton("Copy Full Log") { _, _ -> copyLog(entry) }
            .setNegativeButton("Close", null)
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

    private fun findPackage(packageId: String): LinuxPackage? =
        PackageRepository.getCuratedPackages().firstOrNull { it.id == packageId }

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
        // The percentage has its own column, so it is dropped from the stage label.
        val stage = QueueTabModel.splitStatus(entry.stage).first
        return when (entry.phase) {
            InstallPhase.RUNNING -> stage.ifBlank {
                if (uninstall) "Starting uninstallation..." else "Starting installation..."
            }
            InstallPhase.QUEUED -> "Position #${entry.queuePosition} in line"
            InstallPhase.DONE -> "Installed · ${TimeFormat.relativeTime(entry.finishedAt)}"
            InstallPhase.FAILED -> "${stage.ifBlank { if (uninstall) "Uninstall failed" else "Install failed" }} · ${TimeFormat.relativeTime(entry.finishedAt)}"
            InstallPhase.CANCELLED -> "Cancelled · ${TimeFormat.relativeTime(entry.finishedAt)}"
        }
    }
}
