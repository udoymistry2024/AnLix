package com.anlix.shell.ide.extension

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ExtensionFsGuardTest {

    private val home = "/data/files/ubuntu-rootfs/home/ubuntu"

    @Test
    fun ipcTriggerFilesAreDenied() {
        assertTrue(ExtensionFsGuard.isDeniedPath(File("$home/.anlix_req.abc123")))
        assertTrue(ExtensionFsGuard.isDeniedPath(File("$home/.anlix_resp.abc123")))
        assertTrue(ExtensionFsGuard.isDeniedPath(File("$home/.open_url")))
        assertTrue(ExtensionFsGuard.isDeniedPath(File("$home/.open_url.tmp")))
        assertTrue(ExtensionFsGuard.isDeniedPath(File("$home/sub/dir/.anlix_req.x")))
    }

    @Test
    fun credentialStoresAreDeniedAtAnyDepth() {
        assertTrue(ExtensionFsGuard.isDeniedPath(File("$home/.ssh/id_ed25519")))
        assertTrue(ExtensionFsGuard.isDeniedPath(File("$home/.gnupg/private-keys-v1.d/k.key")))
        assertTrue(ExtensionFsGuard.isDeniedPath(File("$home/.aws/credentials")))
        assertTrue(ExtensionFsGuard.isDeniedPath(File("$home/project/.ssh/config")))
    }

    @Test
    fun ordinaryWorkspaceFilesAreAllowed() {
        assertFalse(ExtensionFsGuard.isDeniedPath(File("$home/project/main.py")))
        assertFalse(ExtensionFsGuard.isDeniedPath(File("$home/notes/open_url_notes.txt")))
        assertFalse(ExtensionFsGuard.isDeniedPath(File("$home/.config/app/settings.json")))
    }

    @Test
    fun capOutputTruncatesWithMarker() {
        val text = "x".repeat(100)
        assertEquals(text, ExtensionFsGuard.capOutput(text, 100))
        val capped = ExtensionFsGuard.capOutput(text, 10)
        assertTrue(capped.startsWith("x".repeat(10)))
        assertTrue(capped.contains("truncated"))
    }

    @Test
    fun appendCappedStopsAtLimit() {
        val builder = StringBuilder()
        assertTrue(ExtensionFsGuard.appendCapped(builder, "hello", 20))
        assertFalse(ExtensionFsGuard.appendCapped(builder, "y".repeat(50), 20))
        assertTrue(builder.length <= 20)
        // Once capped, further lines are refused without growing.
        val length = builder.length
        assertFalse(ExtensionFsGuard.appendCapped(builder, "more", 20))
        assertEquals(length, builder.length)
    }
}
