package com.mobilelinux.service

import com.mobilelinux.service.PackageInstallationManager.InstalledRow
import com.mobilelinux.service.PackageInstallationManager.InstallPhase
import com.mobilelinux.service.PackageInstallationManager.QueueEntry
import com.mobilelinux.service.PackageInstallationManager.QueueSnapshot

/** The three tabs of the Downloads screen. */
enum class QueueTab { INSTALLED, INSTALLING, ERROR }

/**
 * Which row belongs to which Downloads tab. Deliberately free of Android types so
 * the tab behaviour stays unit-testable with plain JUnit.
 *
 * The three row sets are disjoint by construction: DONE belongs to Installed,
 * QUEUED/RUNNING to Installing, FAILED to Error, and CANCELLED is a user choice
 * rather than a failure, so it renders nowhere.
 */
object QueueTabModel {

    const val ERROR_DISPLAY_LIMIT = 30

    /** The operation running right now, then everything waiting in line. */
    fun installingRows(snapshot: QueueSnapshot): List<QueueEntry> =
        listOfNotNull(snapshot.running, snapshot.uninstalling) +
            snapshot.queued.sortedBy { it.queuePosition }

    fun errorRows(snapshot: QueueSnapshot, limit: Int = ERROR_DISPLAY_LIMIT): List<QueueEntry> =
        failedRows(snapshot.history).take(limit)

    fun installedRows(snapshot: QueueSnapshot): List<InstalledRow> =
        snapshot.installed.sortedWith(
            compareByDescending<InstalledRow> { it.viaAnLix }.thenBy { it.name.lowercase() }
        )

    fun countsOf(snapshot: QueueSnapshot): TabCounts = TabCounts(
        installed = snapshot.installed.size,
        installing = installingRows(snapshot).size,
        error = failedRows(snapshot.history).size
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
}

data class TabCounts(val installed: Int, val installing: Int, val error: Int)
