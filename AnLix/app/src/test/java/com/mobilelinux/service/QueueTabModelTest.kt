package com.mobilelinux.service

import com.mobilelinux.service.PackageInstallationManager.InstallOperation
import com.mobilelinux.service.PackageInstallationManager.InstallOperation.INSTALL
import com.mobilelinux.service.PackageInstallationManager.InstallOperation.UNINSTALL
import com.mobilelinux.service.PackageInstallationManager.InstallPhase
import com.mobilelinux.service.PackageInstallationManager.InstalledRow
import com.mobilelinux.service.PackageInstallationManager.QueueEntry
import com.mobilelinux.service.PackageInstallationManager.QueueSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueTabModelTest {

    private fun entry(
        id: String,
        phase: InstallPhase,
        position: Int = 0,
        finishedAt: Long? = null,
        operation: InstallOperation = INSTALL,
        name: String = id.replaceFirstChar { it.uppercase() }
    ) = QueueEntry(
        packageId = id,
        name = name,
        phase = phase,
        percent = if (phase == InstallPhase.DONE) 100 else -1,
        stage = phase.name.lowercase(),
        queuePosition = position,
        startedAt = (finishedAt ?: 0L) - 1000L,
        finishedAt = finishedAt,
        errorLog = if (phase == InstallPhase.FAILED) "E: unable to locate package $id" else null,
        operation = operation
    )

    private fun row(id: String, viaAnLix: Boolean, name: String = id) =
        InstalledRow(id, name, "Developer Tools", viaAnLix, if (viaAnLix) 5_000L else null)

    private fun snapshot(
        running: QueueEntry? = null,
        uninstalling: QueueEntry? = null,
        queued: List<QueueEntry> = emptyList(),
        history: List<QueueEntry> = emptyList(),
        installed: List<InstalledRow> = emptyList()
    ) = QueueSnapshot(running, queued, history, uninstalling, installed)

    @Test
    fun `installing tab puts the running operation first and keeps line order`() {
        val snap = snapshot(
            running = entry("numpy", InstallPhase.RUNNING),
            queued = listOf(
                entry("pandas", InstallPhase.QUEUED, position = 1),
                entry("scipy", InstallPhase.QUEUED, position = 2)
            )
        )
        val rows = QueueTabModel.installingRows(snap)
        assertEquals(listOf("numpy", "pandas", "scipy"), rows.map { it.packageId })
    }

    @Test
    fun `installing tab sorts a scrambled queue by its position in line`() {
        val snap = snapshot(
            queued = listOf(
                entry("scipy", InstallPhase.QUEUED, position = 3),
                entry("numpy", InstallPhase.QUEUED, position = 1),
                entry("pandas", InstallPhase.QUEUED, position = 2)
            )
        )
        assertEquals(
            listOf("numpy", "pandas", "scipy"),
            QueueTabModel.installingRows(snap).map { it.packageId }
        )
    }

    @Test
    fun `a running uninstall shows in the installing tab`() {
        val snap = snapshot(uninstalling = entry("curl", InstallPhase.RUNNING, operation = UNINSTALL))
        val rows = QueueTabModel.installingRows(snap)
        assertEquals(1, rows.size)
        assertEquals(UNINSTALL, rows.first().operation)
    }

    @Test
    fun `installing tab is empty while nothing runs or waits`() {
        val snap = snapshot(
            history = listOf(entry("numpy", InstallPhase.DONE, finishedAt = 10L))
        )
        assertTrue(QueueTabModel.installingRows(snap).isEmpty())
    }

    @Test
    fun `install failures reach the error tab`() {
        val snap = snapshot(
            history = listOf(entry("numpy", InstallPhase.FAILED, finishedAt = 20L))
        )
        val rows = QueueTabModel.errorRows(snap)
        assertEquals(listOf("numpy"), rows.map { it.packageId })
        assertEquals(INSTALL, rows.first().operation)
    }

    @Test
    fun `uninstall failures reach the error tab`() {
        val snap = snapshot(
            history = listOf(
                entry("curl", InstallPhase.FAILED, finishedAt = 30L, operation = UNINSTALL)
            )
        )
        val rows = QueueTabModel.errorRows(snap)
        assertEquals(listOf("curl"), rows.map { it.packageId })
        assertEquals(UNINSTALL, rows.first().operation)
    }

    @Test
    fun `error tab skips done queued running and cancelled rows`() {
        val snap = snapshot(
            history = listOf(
                entry("a", InstallPhase.DONE, finishedAt = 50L),
                entry("b", InstallPhase.CANCELLED, finishedAt = 40L),
                entry("c", InstallPhase.RUNNING, finishedAt = 30L),
                entry("d", InstallPhase.QUEUED, finishedAt = 20L),
                entry("e", InstallPhase.FAILED, finishedAt = 10L)
            )
        )
        assertEquals(listOf("e"), QueueTabModel.errorRows(snap).map { it.packageId })
    }

    @Test
    fun `error tab is newest first and capped at the display limit`() {
        val history = (1..40).map { entry("pkg$it", InstallPhase.FAILED, finishedAt = it.toLong()) }
        val snap = snapshot(history = history)
        val rows = QueueTabModel.errorRows(snap)
        assertEquals(QueueTabModel.ERROR_DISPLAY_LIMIT, rows.size)
        assertEquals("pkg40", rows.first().packageId)
        assertEquals("pkg11", rows.last().packageId)
    }

    @Test
    fun `install and uninstall failures for one package both stay`() {
        val snap = snapshot(
            history = listOf(
                entry("numpy", InstallPhase.FAILED, finishedAt = 10L, operation = UNINSTALL),
                entry("numpy", InstallPhase.FAILED, finishedAt = 20L, operation = INSTALL)
            )
        )
        val rows = QueueTabModel.errorRows(snap)
        assertEquals(2, rows.size)
        assertEquals(listOf(20L, 10L), rows.map { it.finishedAt })
    }

    @Test
    fun `installed rows come from the installed set not from finished history`() {
        val snap = snapshot(
            history = listOf(entry("curl", InstallPhase.DONE, finishedAt = 10L)),
            installed = listOf(row("numpy", viaAnLix = true))
        )
        val rows = QueueTabModel.installedRows(snap)
        assertEquals(listOf("numpy"), rows.map { it.packageId })
    }

    @Test
    fun `via anlix rows sort before preinstalled and alphabetically inside each group`() {
        val snap = snapshot(
                installed = listOf(
                    row("zlib", viaAnLix = false),
                    row("aruba", viaAnLix = false),
                    row("tomcat", viaAnLix = true),
                    row("gcc", viaAnLix = true)
                )
            )
        assertEquals(
            listOf("gcc", "tomcat", "aruba", "zlib"),
            QueueTabModel.installedRows(snap).map { it.packageId }
        )
    }

    @Test
    fun `counts match the three row sets`() {
        val snap = snapshot(
            running = entry("numpy", InstallPhase.RUNNING),
            queued = listOf(entry("pandas", InstallPhase.QUEUED, position = 1)),
            history = listOf(
                entry("curl", InstallPhase.FAILED, finishedAt = 10L),
                entry("wget", InstallPhase.DONE, finishedAt = 20L),
                entry("htop", InstallPhase.CANCELLED, finishedAt = 30L)
            ),
            installed = listOf(row("wget", viaAnLix = true), row("python3", viaAnLix = false))
        )
        val counts = QueueTabModel.countsOf(snap)
        assertEquals(2, counts.installed)
        assertEquals(2, counts.installing)
        assertEquals(1, counts.error)
    }

    @Test
    fun `counts are zero for an untouched snapshot`() {
        val counts = QueueTabModel.countsOf(QueueSnapshot.EMPTY)
        assertEquals(0, counts.installed)
        assertEquals(0, counts.installing)
        assertEquals(0, counts.error)
    }

    @Test
    fun `default tab is installing while busy and installed otherwise`() {
        assertEquals(
            QueueTab.INSTALLING,
            QueueTabModel.defaultTab(snapshot(running = entry("numpy", InstallPhase.RUNNING)))
        )
        assertEquals(
            QueueTab.INSTALLING,
            QueueTabModel.defaultTab(
                snapshot(uninstalling = entry("curl", InstallPhase.RUNNING, operation = UNINSTALL))
            )
        )
        assertEquals(
            QueueTab.INSTALLING,
            QueueTabModel.defaultTab(
                snapshot(queued = listOf(entry("pandas", InstallPhase.QUEUED, position = 1)))
            )
        )
        assertEquals(
            QueueTab.INSTALLED,
            QueueTabModel.defaultTab(
                snapshot(history = listOf(entry("curl", InstallPhase.FAILED, finishedAt = 10L)))
            )
        )
        assertEquals(QueueTab.INSTALLED, QueueTabModel.defaultTab(QueueSnapshot.EMPTY))
    }

    @Test
    fun `stage percent is split out so the row can render it on its own`() {
        assertEquals(
            "Downloading google_ai_generativelanguage-0.6.6-py3-none-any.whl..." to 37,
            QueueTabModel.splitStatus(
                "Downloading google_ai_generativelanguage-0.6.6-py3-none-any.whl... (37%)"
            )
        )
        assertEquals(
            "Purging nmap" to 4,
            QueueTabModel.splitStatus("Purging nmap (4%)")
        )
        assertEquals(
            "Installation complete" to 100,
            QueueTabModel.splitStatus("Installation complete (100%)")
        )
        assertEquals(
            "Starting installation..." to null,
            QueueTabModel.splitStatus("Starting installation...")
        )
        // A percentage must be the last thing on the line, and a real one.
        assertEquals(
            "weird (7%) tail" to null,
            QueueTabModel.splitStatus("weird (7%) tail")
        )
        assertEquals("out of range (909%)", QueueTabModel.splitStatus("out of range (909%)").first)
        assertNull(QueueTabModel.splitStatus("out of range (909%)").second)
    }

    @Test
    fun `section headers are uppercase and stable per tab`() {
        assertEquals("INSTALLED", QueueTabModel.sectionHeaderFor(QueueTab.INSTALLED))
        assertEquals("IN PROGRESS", QueueTabModel.sectionHeaderFor(QueueTab.INSTALLING))
        assertEquals("NEEDS ATTENTION", QueueTabModel.sectionHeaderFor(QueueTab.ERROR))
        QueueTab.values().forEach { tab ->
            assertEquals(QueueTabModel.sectionHeaderFor(tab), QueueTabModel.sectionHeaderFor(tab).uppercase())
        }
    }
}
