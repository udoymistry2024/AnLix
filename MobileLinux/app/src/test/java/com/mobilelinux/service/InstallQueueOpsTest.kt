package com.mobilelinux.service

import com.mobilelinux.model.LinuxPackage
import com.mobilelinux.model.PackageCategory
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
}
