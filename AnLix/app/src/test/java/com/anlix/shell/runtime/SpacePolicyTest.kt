package com.anlix.shell.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpacePolicyTest {

    private val compressed = 164_766_524L

    @Test
    fun freshInstallNeedsStagingPlusExtractedTree() {
        val required = SpacePolicy.requiredBytes(compressed, backupExists = false)
        assertTrue(
            "expected roughly 1 GB of headroom, got ${required / (1024 * 1024)} MB",
            required > 1_000_000_000L && required < 1_600_000_000L
        )
    }

    @Test
    fun backupDoesNotDoubleFreeSpaceRequirement() {
        // Backup is deleted before extraction; old tree already on disk.
        val fresh = SpacePolicy.requiredBytes(compressed, backupExists = false)
        val upgrade = SpacePolicy.requiredBytes(compressed, backupExists = true)
        assertEquals(fresh, upgrade)
    }

    @Test
    fun validRootfsRetryNeedsOnlyHeadroom() {
        assertEquals(
            SpacePolicy.HEADROOM_BYTES,
            SpacePolicy.requiredBytes(compressed, false, rootfsAlreadyValid = true)
        )
        assertTrue(
            SpacePolicy.isSufficient(
                SpacePolicy.HEADROOM_BYTES, compressed, false,
                rootfsAlreadyValid = true
            )
        )
    }

    @Test
    fun sufficiencyMatchesTheRequirementExactly() {
        val required = SpacePolicy.requiredBytes(compressed, backupExists = false)
        assertFalse(SpacePolicy.isSufficient(required - 1L, compressed, false))
        assertTrue(SpacePolicy.isSufficient(required, compressed, false))
    }

    @Test
    fun unknownTarballSizeNeverYieldsNegativeSpace() {
        assertEquals(SpacePolicy.HEADROOM_BYTES, SpacePolicy.requiredBytes(0L, backupExists = true))
        assertEquals(0L, SpacePolicy.estimateContentBytes(-5L))
    }

    @Test
    fun insufficientMessageStatesBothNumbers() {
        val message = SpacePolicy.insufficientMessage(
            availableBytes = 400L * 1024 * 1024,
            compressedBytes = compressed,
            backupExists = false
        )
        assertTrue(message, message.contains("0.3 GB"))
        assertTrue(message, message.contains("stopped"))
    }

    @Test
    fun sizeFormattingIsLocaleIndependent() {
        assertEquals("1.0 GB", SpacePolicy.formatSize(1024L * 1024 * 1024))
        assertEquals("0.5 GB", SpacePolicy.formatSize(512L * 1024 * 1024))
        assertEquals("0.0 GB", SpacePolicy.formatSize(-1L))
    }
}
