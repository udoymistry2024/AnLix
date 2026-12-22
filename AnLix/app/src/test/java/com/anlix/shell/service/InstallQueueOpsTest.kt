package com.anlix.shell.service

import com.anlix.shell.model.LinuxPackage
import com.anlix.shell.model.PackageCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

class InstallQueueOpsTest {

    private fun pkg(id: String) = LinuxPackage(
        id = id,
        name = id.replaceFirstChar { it.uppercase() },
        category = PackageCategory.DEV_TOOLS,
        version = "1.0",
        description = "",
        installCommand = "sudo apt-get install -y $id",
        checkInstalledCommand = "command -v $id"
    )

    private fun queueOf(vararg ids: String) = ArrayDeque(ids.map { pkg(it) })

    @Test
    fun `queued status matches the label the UI renders`() {
        assertEquals("Queued (Pending #1 in line)", InstallQueueOps.queuedStatus(1))
        assertEquals("Queued (Pending #3 in line)", InstallQueueOps.queuedStatus(3))
    }

    @Test
    fun `isQueued recognises both queue wordings and rejects progress text`() {
        assertTrue(InstallQueueOps.isQueued("Queued (Pending #2 in line)"))
        assertTrue(InstallQueueOps.isQueued("Still pending, waiting for apt lock"))
        assertFalse(InstallQueueOps.isQueued("Downloading python3-numpy..."))
        assertFalse(InstallQueueOps.isQueued("Ready to install"))
    }

    @Test
    fun `remove drops only the requested package`() {
        val queue = queueOf("numpy", "pandas", "scipy")
        assertTrue(InstallQueueOps.remove(queue, "pandas"))
        assertEquals(listOf("numpy", "scipy"), queue.map { it.id })
        assertFalse(InstallQueueOps.remove(queue, "pandas"))
    }

    @Test
    fun `renumber keeps pending numbers contiguous after a removal`() {
        val queue = queueOf("numpy", "pandas", "scipy", "matplotlib")
        InstallQueueOps.remove(queue, "numpy")
        val remaining = InstallQueueOps.renumber(queue)
        assertEquals(3, remaining.size)
        assertEquals("Queued (Pending #1 in line)", remaining[0].statusText)
        assertEquals("Queued (Pending #2 in line)", remaining[1].statusText)
        assertEquals("Queued (Pending #3 in line)", remaining[2].statusText)
    }

    @Test
    fun `mutation starts at the unpack threshold`() {
        assertFalse(InstallQueueOps.isMutatingDpkg("Downloading dependencies...", 64))
        assertTrue(InstallQueueOps.isMutatingDpkg("Downloading dependencies...", 65))
        assertTrue(InstallQueueOps.isMutatingDpkg("Unpacking python3-numpy...", 12))
        assertTrue(InstallQueueOps.isMutatingDpkg("Setting up curl (8.5.0-2)...", 20))
        assertFalse(InstallQueueOps.isMutatingDpkg("Resolving dependencies...", 10))
        assertFalse(InstallQueueOps.isMutatingDpkg("Updating repository lists...", 0))
    }

    @Test
    fun `cancelled text is recognised and other states are not`() {
        assertTrue(InstallQueueOps.isCancelled(InstallQueueOps.CANCELLED_STATUS))
        assertFalse(InstallQueueOps.isCancelled("Install failed (Exit code: 100)"))
    }

    @Test
    fun `restore interrupts running package and resumes queued in order`() {
        val (interrupted, resume) = InstallQueueOps.planRestore(
            runningId = "a",
            queuedIds = listOf("b", "c", "b", "a", "gone"),
            knownIds = setOf("a", "b", "c")
        )
        assertEquals("a", interrupted)
        assertEquals(listOf("b", "c"), resume)
    }

    @Test
    fun `restore with no running package resumes queue only`() {
        val (interrupted, resume) = InstallQueueOps.planRestore(
            runningId = null,
            queuedIds = listOf("x", "x", "y"),
            knownIds = setOf("x", "y")
        )
        assertEquals(null, interrupted)
        assertEquals(listOf("x", "y"), resume)
    }

    // --- Crash-loop guard ---------------------------------------------------

    private val now = 1_700_000_000_000L
    private val hour = 60L * 60 * 1000

    private fun ledgerOf(vararg records: InstallQueueOps.AttemptRecord) =
        records.associateBy { it.packageId }

    @Test
    fun `first interruption resumes queue only after delay with memory floor`() {
        val decision = InstallQueueOps.decideRestore(
            runningId = "torch",
            queuedIds = listOf("numpy", "pandas"),
            knownIds = setOf("torch", "numpy", "pandas"),
            ledger = emptyMap(),
            now = now,
            availMemMb = 2_000L
        )
        assertEquals("torch", decision.interruptedId)
        assertEquals(listOf("numpy", "pandas"), decision.resumeIds)
        assertEquals(emptyList<String>(), decision.pausedIds)
        assertFalse(decision.queuePaused)
        assertEquals(InstallQueueOps.RESTORE_RESUME_DELAY_MS, decision.resumeDelayMs)
        assertTrue(decision.resumeDelayMs in 20_000L..30_000L)
        assertEquals(InstallQueueOps.RESTORE_MIN_AVAIL_MEM_MB, decision.minAvailMemMb)
        assertEquals(1, decision.updatedLedger["torch"]?.interruptCount)
        assertEquals(now, decision.updatedLedger["torch"]?.lastInterruptedAt)
    }

    @Test
    fun `first interruption with low memory pauses instead of resuming`() {
        val decision = InstallQueueOps.decideRestore(
            runningId = "torch",
            queuedIds = listOf("numpy"),
            knownIds = setOf("torch", "numpy"),
            ledger = emptyMap(),
            now = now,
            availMemMb = 400L
        )
        assertTrue(decision.queuePaused)
        assertEquals(emptyList<String>(), decision.resumeIds)
        assertEquals(listOf("numpy"), decision.pausedIds)
        assertTrue(decision.pausedReason!!.contains("400 MB"))
        assertEquals(0L, decision.resumeDelayMs)
    }

    @Test
    fun `second interruption of same package pauses that package`() {
        val decision = InstallQueueOps.decideRestore(
            runningId = "torch",
            queuedIds = listOf("numpy"),
            knownIds = setOf("torch", "numpy"),
            ledger = ledgerOf(InstallQueueOps.AttemptRecord("torch", 1, now - hour)),
            now = now,
            availMemMb = 2_000L
        )
        assertEquals(2, decision.updatedLedger["torch"]?.interruptCount)
        assertTrue("torch" in decision.pausedIds)
        assertFalse("torch" in decision.resumeIds)
        assertTrue(decision.pausedReason!!.isNotBlank())
    }

    @Test
    fun `two interruptions within 24h pause the whole queue`() {
        val decision = InstallQueueOps.decideRestore(
            runningId = "opencv",
            queuedIds = listOf("numpy", "pandas"),
            knownIds = setOf("opencv", "numpy", "pandas", "torch"),
            ledger = ledgerOf(InstallQueueOps.AttemptRecord("torch", 1, now - 2 * hour)),
            now = now,
            availMemMb = 2_000L
        )
        assertTrue(decision.queuePaused)
        assertEquals(emptyList<String>(), decision.resumeIds)
        assertEquals(listOf("numpy", "pandas"), decision.pausedIds)
        assertTrue(decision.pausedReason!!.contains("interrupted repeatedly"))
    }

    @Test
    fun `old interruption outside the window does not pause the queue`() {
        val decision = InstallQueueOps.decideRestore(
            runningId = "opencv",
            queuedIds = listOf("numpy"),
            knownIds = setOf("opencv", "numpy", "torch"),
            ledger = ledgerOf(
                InstallQueueOps.AttemptRecord("torch", 1, now - 25 * hour)
            ),
            now = now,
            availMemMb = 2_000L
        )
        assertFalse(decision.queuePaused)
        assertEquals(listOf("numpy"), decision.resumeIds)
    }

    @Test
    fun `previously paused packages stay paused across a restart`() {
        val decision = InstallQueueOps.decideRestore(
            runningId = null,
            queuedIds = listOf("numpy", "pandas"),
            knownIds = setOf("numpy", "pandas", "torch"),
            ledger = emptyMap(),
            now = now,
            availMemMb = 2_000L,
            previouslyPaused = true,
            previouslyPausedReason = "held earlier",
            previouslyPausedIds = setOf("torch")
        )
        assertTrue(decision.queuePaused)
        assertEquals("held earlier", decision.pausedReason)
        assertEquals(emptyList<String>(), decision.resumeIds)
        assertEquals(listOf("torch", "numpy", "pandas"), decision.pausedIds)
    }

    @Test
    fun `manual retry and success clear the interruption count`() {
        val ledger = ledgerOf(
            InstallQueueOps.AttemptRecord("torch", 2, now),
            InstallQueueOps.AttemptRecord("numpy", 1, now)
        )
        val afterRetry = InstallQueueOps.ledgerAfterManualRetry(ledger, "torch")
        assertFalse("torch" in afterRetry)
        assertEquals(1, afterRetry["numpy"]?.interruptCount)
        val afterSuccess = InstallQueueOps.ledgerAfterSuccess(ledger, "numpy")
        assertFalse("numpy" in afterSuccess)
        assertEquals(2, afterSuccess["torch"]?.interruptCount)
        // Clearing an absent package is a no-op, not an error.
        assertEquals(ledger, InstallQueueOps.ledgerAfterManualRetry(ledger, "gone"))
    }

    @Test
    fun `failed history stage never reads as success`() {
        assertEquals(
            "Install failed",
            InstallQueueOps.sanitizedHistoryStage("FAILED", "Installation complete", "INSTALL")
        )
        assertEquals(
            "Install failed",
            InstallQueueOps.sanitizedHistoryStage("FAILED", "Installed and ready", "INSTALL")
        )
        assertEquals(
            "Install failed",
            InstallQueueOps.sanitizedHistoryStage("FAILED", "", "INSTALL")
        )
        assertEquals(
            "Uninstall failed",
            InstallQueueOps.sanitizedHistoryStage("FAILED", null, "UNINSTALL")
        )
        // A real failure reason is kept verbatim.
        assertEquals(
            "Install failed (exit 100): No space left on device",
            InstallQueueOps.sanitizedHistoryStage(
                "FAILED", "Install failed (exit 100): No space left on device", "INSTALL"
            )
        )
        assertEquals(
            "Installation complete",
            InstallQueueOps.sanitizedHistoryStage("DONE", "", "INSTALL")
        )
        assertEquals(
            "Cancelled",
            InstallQueueOps.sanitizedHistoryStage("CANCELLED", "Installation complete", "INSTALL")
        )
    }

    @Test
    fun `heartbeat persistence is throttled`() {
        assertTrue(InstallQueueOps.shouldPersistHeartbeat(0L, now))
        assertFalse(InstallQueueOps.shouldPersistHeartbeat(now, now + 5_000L))
        assertTrue(InstallQueueOps.shouldPersistHeartbeat(now, now + 10_000L))
    }

    @Test
    fun `restore drops unknown running package`() {
        val (interrupted, resume) = InstallQueueOps.planRestore(
            runningId = "gone",
            queuedIds = listOf("gone"),
            knownIds = setOf("a")
        )
        assertEquals(null, interrupted)
        assertEquals(emptyList<String>(), resume)
    }
}
