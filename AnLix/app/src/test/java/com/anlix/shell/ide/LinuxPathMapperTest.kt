package com.anlix.shell.ide

import org.junit.Assert.assertEquals
import org.junit.Test

class LinuxPathMapperTest {

    private val mappings = listOf(
        "/data/rootfs" to "",
        "/sdcard/AnLix" to "/sdcard/AnLix",
        "/storage/emulated/0" to "/sdcard",
        "/data/volumes" to "/mnt"
    )

    @Test
    fun mapsPathsBelowRoots() {
        assertEquals("/home/ubuntu/main.py", LinuxPathMapper.map("/data/rootfs/home/ubuntu/main.py", mappings))
        assertEquals("/sdcard/AnLix/proj/a.py", LinuxPathMapper.map("/sdcard/AnLix/proj/a.py", mappings))
        assertEquals("/sdcard/Download/x.txt", LinuxPathMapper.map("/storage/emulated/0/Download/x.txt", mappings))
        assertEquals("/mnt/usb/file", LinuxPathMapper.map("/data/volumes/usb/file", mappings))
    }

    @Test
    fun siblingPrefixesDoNotMatch() {
        // /sdcard/AnLix_extra is not inside the /sdcard/AnLix workspace.
        assertEquals(
            "/sdcard/AnLix_extra/secret.py",
            LinuxPathMapper.map("/sdcard/AnLix_extra/secret.py", mappings)
        )
        assertEquals("/data/rootfs2/x", LinuxPathMapper.map("/data/rootfs2/x", mappings))
    }

    @Test
    fun rootItselfMapsToGuestRoot() {
        assertEquals("/", LinuxPathMapper.map("/data/rootfs", mappings))
        assertEquals("/sdcard/AnLix", LinuxPathMapper.map("/sdcard/AnLix", mappings))
        assertEquals("/sdcard", LinuxPathMapper.map("/storage/emulated/0", mappings))
    }

    @Test
    fun longestRootWins() {
        val overlapping = listOf(
            "/storage/emulated/0" to "/sdcard",
            "/storage/emulated/0/AnLix" to "/sdcard/AnLix"
        )
        assertEquals(
            "/sdcard/AnLix/a.py",
            LinuxPathMapper.map("/storage/emulated/0/AnLix/a.py", overlapping)
        )
    }

    @Test
    fun unmappedPathIsReturnedUnchanged() {
        assertEquals("/etc/passwd", LinuxPathMapper.map("/etc/passwd", mappings))
    }
}
