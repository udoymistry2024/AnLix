package com.anlix.shell.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MountGuardTest {

    private val rootfs = "/data/user/0/com.anlix.shell/files/ubuntu-rootfs"

    private val mounts = """
        /dev/block/dm-1 /data ext4 rw 0 0
        proc $rootfs/proc proc rw 0 0
        sysfs $rootfs/sys sysfs rw 0 0
        /dev $rootfs/dev tmpfs rw 0 0
        devpts $rootfs/dev/pts devpts rw 0 0
        /storage/emulated/0 $rootfs/sdcard fuse rw 0 0
        tmpfs /data/user/0/com.anlix.shell/files/ubuntu-rootfs-old/dev/shm tmpfs rw 0 0
        proc /proc proc rw 0 0
    """.trimIndent()

    @Test
    fun findsMountsUnderRootfsDeepestFirst() {
        val points = RuntimeGuards.mountPointsUnder(mounts, rootfs)
        assertEquals(
            listOf(
                "$rootfs/dev/pts",
                "$rootfs/proc",
                "$rootfs/sys",
                "$rootfs/dev",
                "$rootfs/sdcard"
            ).sortedByDescending { it.count { ch -> ch == '/' } },
            points
        )
        // Sibling tree with a shared name prefix is not "under" the rootfs.
        assertFalse(points.any { it.contains("ubuntu-rootfs-old") })
    }

    @Test
    fun unescapesOctalInMountPoints() {
        val text = "tmpfs /data/my\\040dir/rootfs/dev/shm tmpfs rw 0 0"
        assertEquals(
            listOf("/data/my dir/rootfs/dev/shm"),
            RuntimeGuards.mountPointsUnder(text, "/data/my dir/rootfs")
        )
    }

    @Test
    fun noMountsMeansDeleteMayProceed() {
        assertTrue(RuntimeGuards.mountPointsUnder("proc /proc proc rw 0 0", rootfs).isEmpty())
        assertTrue(RuntimeGuards.mountPointsUnder("", rootfs).isEmpty())
    }

    @Test
    fun guardedDeleteRemovesTreeWithoutFollowingSymlinks() {
        val base = Files.createTempDirectory("anlix-guard-test").toFile()
        try {
            val outside = File(base, "outside.txt").apply { writeText("keep me") }
            val tree = File(base, "rootfs").apply { mkdirs() }
            File(tree, "home/ubuntu").mkdirs()
            File(tree, "home/ubuntu/file.txt").writeText("data")
            Files.createSymbolicLink(
                File(tree, "home/ubuntu/link").toPath(), outside.toPath()
            )
            assertTrue(RuntimeGuards.deleteTreeGuarded(tree))
            assertFalse(tree.exists())
            // The symlink target outside the tree is untouched.
            assertEquals("keep me", outside.readText())
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun guardedDeleteOfMissingTreeIsSuccess() {
        assertTrue(RuntimeGuards.deleteTreeGuarded(File("/nonexistent/anlix-xyz")))
    }
}
