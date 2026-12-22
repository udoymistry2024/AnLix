package com.anlix.shell.service

import com.anlix.shell.service.PackageInstallationManager.InstalledRow
import com.anlix.shell.service.PackageInstallationManager.InstallOperation
import com.anlix.shell.service.PackageInstallationManager.InstallPhase
import com.anlix.shell.service.PackageInstallationManager.QueueEntry
import com.anlix.shell.service.PackageInstallationManager.QueueSnapshot

/** The three tabs of the Downloads screen. */
enum class QueueTab { INSTALLED, INSTALLING, ERROR }

/**
 * Which row belongs to which Downloads tab. Deliberately free of Android types so
 * the tab behaviour stays unit-testable with plain JUnit.
 *
 * The three row sets are disjoint by construction: DONE belongs to Installed,
 * QUEUED/RUNNING to Installing, FAILED to Error, and CANCELLED is a user choice
 * rather than a failure, so it renders nowhere. A failure whose package and
 * operation are active again (the user tapped Retry) also leaves the Error tab
 * while the retry runs or waits, so one package never shows in two tabs at once.
 */
object QueueTabModel {

    const val ERROR_DISPLAY_LIMIT = 30

    /** The operation running right now, then everything waiting in line. */
    fun installingRows(snapshot: QueueSnapshot): List<QueueEntry> =
        listOfNotNull(snapshot.running, snapshot.uninstalling) +
            snapshot.queued.sortedBy { it.queuePosition }

    fun errorRows(snapshot: QueueSnapshot, limit: Int = ERROR_DISPLAY_LIMIT): List<QueueEntry> =
        visibleFailedRows(snapshot).take(limit)

    fun installedRows(snapshot: QueueSnapshot): List<InstalledRow> =
        snapshot.installed.sortedWith(
            compareByDescending<InstalledRow> { it.viaAnLix }.thenBy { it.name.lowercase() }
        )

    fun countsOf(snapshot: QueueSnapshot): TabCounts = TabCounts(
        installed = snapshot.installed.size,
        installing = installingRows(snapshot).size,
        error = visibleFailedRows(snapshot).size
    )

    /**
     * Lands the user on the tab with something to look at: a tap on Install should
     * open on the progress bar, an idle screen should open on a populated list.
     */
    fun defaultTab(snapshot: QueueSnapshot): QueueTab {
        val busy = snapshot.running != null || snapshot.uninstalling != null ||
            snapshot.queued.isNotEmpty()
        return if (busy) QueueTab.INSTALLING else QueueTab.INSTALLED
    }

    fun sectionHeaderFor(tab: QueueTab): String = when (tab) {
        QueueTab.INSTALLED -> "INSTALLED"
        QueueTab.INSTALLING -> "IN PROGRESS"
        QueueTab.ERROR -> "NEEDS ATTENTION"
    }

    /**
     * The stage text a row should actually show. A FAILED entry can carry a stale
     * success/progress stage from before the failure was recorded (old persisted
     * records show e.g. TorchVision "Installation complete" on the Error tab);
     * that reads as a contradiction, so it is replaced by the first real error
     * line from the log, or a plain "Install failed" when no log was captured.
     * The long interrupted stage is shortened for display only — the full text
     * stays in the entry and its log.
     */
    fun displayStage(entry: QueueEntry): String {
        val stage = splitStatus(entry.stage).first.trim()
        if (stage.startsWith(INTERRUPTED_PREFIX, ignoreCase = true)) {
            return INTERRUPTED_DISPLAY
        }
        if (entry.phase != InstallPhase.FAILED) return stage
        if (stage.isNotBlank() && !isSuccessLikeStage(stage)) return stage
        return firstErrorLine(entry.errorLog) ?: failureLabel(entry.operation)
    }

    /**
     * Repairs persisted history in place-value terms: FAILED entries whose stage
     * is blank or success-like get the honest display stage stored, everything
     * else (including the full interrupted text) is left exactly as recorded.
     */
    fun sanitizeHistory(entries: List<QueueEntry>): List<QueueEntry> =
        entries.map { entry ->
            if (entry.phase == InstallPhase.FAILED &&
                (entry.stage.isBlank() || isSuccessLikeStage(splitStatus(entry.stage).first.trim()))
            ) {
                entry.copy(stage = displayStage(entry))
            } else {
                entry
            }
        }

    const val INTERRUPTED_DISPLAY = "Interrupted — app closed"

    private const val INTERRUPTED_PREFIX = "Interrupted"
    private const val MAX_ERROR_LINE_CHARS = 140

    // Stages that describe a finished or still-progressing success. On a FAILED
    // row they are leftovers from before the failure, never the outcome.
    private val SUCCESS_LIKE_PREFIXES = listOf(
        "installation complete",
        "installed and ready",
        "uninstall complete",
        "removal complete",
        "unpacking",
        "removed",
        // In-progress stages left on a FAILED row when the process died
        // mid-install (e.g. "Starting installation..." in Error tab).
        "starting installation",
        "starting uninstallation",
        "installing",
        "downloading",
        "queued",
        "paused",
        "preparing",
        "fetching",
        "resolving",
        "building",
        "compiling"
    )

    private fun isSuccessLikeStage(stage: String): Boolean {
        val lower = stage.lowercase()
        return SUCCESS_LIKE_PREFIXES.any { lower.startsWith(it) } || "complete" in lower
    }

    private fun failureLabel(operation: InstallOperation): String =
        if (operation == InstallOperation.UNINSTALL) "Uninstall failed" else "Install failed"

    /**
     * First log line that actually names the failure (apt's "E:"/"Err:" or an
     * error/failed mention), mirroring how the installer picks a failure reason.
     * A random first line ("Reading package lists…") would explain nothing.
     */
    private fun firstErrorLine(errorLog: String?): String? {
        if (errorLog.isNullOrBlank()) return null
        val lines = errorLog.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("[AnLix]") }
            .toList()
        val hit = lines.firstOrNull {
            it.startsWith("E:") || it.startsWith("Err:") ||
                it.contains("error", ignoreCase = true) ||
                it.contains("failed", ignoreCase = true)
        } ?: return null
        return hit.take(MAX_ERROR_LINE_CHARS)
    }

    /**
     * Progress lines reach the row as "Downloading numpy… (42%)". The number is pulled out
     * so the row can render it in its own column: a long stage name must never ellipsize the
     * percentage away.
     */
    fun splitStatus(status: String): Pair<String, Int?> {
        val match = TRAILING_PERCENT.find(status) ?: return status to null
        val percent = match.groupValues[1].toIntOrNull()?.takeIf { it in 0..100 }
            ?: return status to null
        return status.removeSuffix(match.value).trimEnd() to percent
    }

    private val TRAILING_PERCENT = Regex("""\s*\((\d{1,3})%\)$""")

    private fun failedRows(history: List<QueueEntry>): List<QueueEntry> =
        history.filter { it.phase == InstallPhase.FAILED }
            .sortedByDescending { it.finishedAt ?: it.startedAt }

    /**
     * Failures the Error tab should show: a package+operation that is running,
     * uninstalling or queued again is a retry in flight, so its old failure is
     * hidden (and uncounted) until the retry itself finishes. Keyed by operation
     * too — retrying an install must not hide an unrelated uninstall failure.
     */
    private fun visibleFailedRows(snapshot: QueueSnapshot): List<QueueEntry> {
        val active = buildSet {
            snapshot.running?.let { add(it.packageId to it.operation) }
            snapshot.uninstalling?.let { add(it.packageId to it.operation) }
            snapshot.queued.forEach { add(it.packageId to it.operation) }
        }
        if (active.isEmpty()) return failedRows(snapshot.history)
        return failedRows(snapshot.history)
            .filterNot { (it.packageId to it.operation) in active }
    }
}

data class TabCounts(val installed: Int, val installing: Int, val error: Int)
