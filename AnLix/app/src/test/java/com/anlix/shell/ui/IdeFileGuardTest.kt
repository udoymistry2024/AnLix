package com.anlix.shell.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class IdeFileGuardTest {

    @Test
    fun textFilesAreNotBinary() {
        val dir = Files.createTempDirectory("anlix-ide-test").toFile()
        try {
            val text = File(dir, "main.py").apply {
                writeText("print('হ্যালো 🌍')\n# comment\twith tab\n")
            }
            assertFalse(IdeFileGuard.looksBinary(text))
            val empty = File(dir, "empty.txt").apply { writeText("") }
            assertFalse(IdeFileGuard.looksBinary(empty))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun nulBytesMeanBinary() {
        val dir = Files.createTempDirectory("anlix-ide-test").toFile()
        try {
            val bin = File(dir, "app.bin")
            bin.writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(),
                'F'.code.toByte(), 0, 1, 2, 3))
            assertTrue(IdeFileGuard.looksBinary(bin))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun atomicWriteReplacesContentAndLeavesNoTemp() {
        val dir = Files.createTempDirectory("anlix-ide-test").toFile()
        try {
            val file = File(dir, "code.kt").apply { writeText("old") }
            IdeFileGuard.atomicWriteText(file, "new content")
            assertEquals("new content", file.readText())
            val leftovers = dir.listFiles()?.filter { it.name.startsWith(".anlix-tmp-") }
            assertTrue(leftovers.isNullOrEmpty())
            // Creating a brand-new file works too.
            val fresh = File(dir, "fresh.txt")
            IdeFileGuard.atomicWriteText(fresh, "hello")
            assertEquals("hello", fresh.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
