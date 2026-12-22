package com.anlix.shell.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class FileOperationsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun write(dir: File, name: String, content: String): File {
        val f = File(dir, name)
        f.parentFile?.mkdirs()
        f.writeText(content)
        return f
    }

    // ── Create / rename ───────────────────────────────────────────────────

    @Test
    fun createFileAndFolderRejectDuplicatesAndBadNames() {
        val dir = tmp.newFolder("create")
        val created = FileOperations.createFile(dir, "notes.txt")
        assertTrue(created.isFile)
        try {
            FileOperations.createFile(dir, "notes.txt")
            fail("duplicate file must be refused")
        } catch (expected: IOException) {
        }
        val folder = FileOperations.createFolder(dir, "projects")
        assertTrue(folder.isDirectory)
        try {
            FileOperations.createFolder(dir, "a/b")
            fail("slash in name must be refused")
        } catch (expected: IOException) {
        }
    }

    @Test
    fun renameMovesWithinFolderAndRefusesClash() {
        val dir = tmp.newFolder("rename")
        val original = write(dir, "old.txt", "data")
        write(dir, "taken.txt", "other")
        val renamed = FileOperations.rename(original, "new.txt")
        assertEquals("new.txt", renamed.name)
        assertFalse(original.exists())
        assertEquals("data", renamed.readText())
        try {
            FileOperations.rename(renamed, "taken.txt")
            fail("rename onto an existing file must be refused")
        } catch (expected: IOException) {
        }
        // Same name is a no-op, not an error.
        assertEquals(renamed, FileOperations.rename(renamed, "new.txt"))
    }

    // ── Copy ──────────────────────────────────────────────────────────────

    @Test
    fun copyFileAndFolderTreeWithProgress() {
        val src = tmp.newFolder("src")
        val dest = tmp.newFolder("dest")
        write(src, "a.txt", "hello")
        val tree = File(src, "tree").apply { mkdirs() }
        write(tree, "b.txt", "world!")
        write(File(tree, "inner").apply { mkdirs() }, "c.txt", "deep")

        var lastDone = -1L
        var lastTotal = -1L
        val result = FileOperations.copyAll(
            listOf(File(src, "a.txt"), tree), dest,
            onProgress = { done, total, _ -> lastDone = done; lastTotal = total }
        )
        assertTrue(result.failures.toString(), result.isSuccess)
        assertEquals(2, result.succeeded)
        assertEquals("hello", File(dest, "a.txt").readText())
        assertEquals("deep", File(dest, "tree/inner/c.txt").readText())
        assertEquals(5L + 6L + 4L, lastTotal)
        assertEquals(lastTotal, lastDone)
        // Originals stay put on copy.
        assertTrue(File(src, "a.txt").exists())
    }

    @Test
    fun copyConflictPolicies() {
        val src = tmp.newFolder("conflict-src")
        val dest = tmp.newFolder("conflict-dest")
        write(src, "a.txt", "new content")
        write(dest, "a.txt", "old content")

        val failed = FileOperations.copyAll(
            listOf(File(src, "a.txt")), dest, ConflictPolicy.FAIL
        )
        assertEquals(0, failed.succeeded)
        assertEquals(1, failed.failures.size)
        assertEquals("old content", File(dest, "a.txt").readText())

        val keptBoth = FileOperations.copyAll(
            listOf(File(src, "a.txt")), dest, ConflictPolicy.KEEP_BOTH
        )
        assertTrue(keptBoth.isSuccess)
        assertEquals("old content", File(dest, "a.txt").readText())
        assertEquals("new content", File(dest, "a (copy).txt").readText())

        val replaced = FileOperations.copyAll(
            listOf(File(src, "a.txt")), dest, ConflictPolicy.REPLACE
        )
        assertTrue(replaced.isSuccess)
        assertEquals("new content", File(dest, "a.txt").readText())
    }

    @Test
    fun copyIntoItselfIsRefused() {
        val dir = tmp.newFolder("itself")
        val tree = File(dir, "tree").apply { mkdirs() }
        write(tree, "a.txt", "x")
        val result = FileOperations.copyAll(listOf(tree), File(tree, "inner").apply { mkdirs() })
        assertEquals(0, result.succeeded)
        assertEquals(1, result.failures.size)
        val sameDir = FileOperations.copyAll(listOf(tree), dir, ConflictPolicy.FAIL)
        assertEquals(0, sameDir.succeeded)
    }

    @Test
    fun copySameFolderKeepsBoth() {
        val dir = tmp.newFolder("same")
        write(dir, "a.txt", "data")
        val result = FileOperations.copyAll(
            listOf(File(dir, "a.txt")), dir, ConflictPolicy.KEEP_BOTH
        )
        assertTrue(result.isSuccess)
        assertEquals("data", File(dir, "a (copy).txt").readText())
    }

    @Test
    fun cancelledCopyLeavesNoPartialFile() {
        val src = tmp.newFolder("cancel-src")
        val dest = tmp.newFolder("cancel-dest")
        // Large enough to span several buffer chunks.
        val big = File(src, "big.bin")
        big.writeBytes(ByteArray(1024 * 1024) { 7 })

        var checks = 0
        val result = FileOperations.copyAll(
            listOf(big), dest,
            isCancelled = { ++checks > 3 }
        )
        assertTrue(result.cancelled)
        assertEquals(0, result.succeeded)
        assertFalse("partial copy must be removed", File(dest, "big.bin").exists())
        assertTrue(big.exists())
    }

    @Test
    fun copyRecreatesSymlinkInsteadOfFollowingIt() {
        val src = tmp.newFolder("link-src")
        val dest = tmp.newFolder("link-dest")
        val target = write(src, "real.txt", "real")
        val link = File(src, "link.txt")
        assumeTrue(runCatching {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        }.isSuccess)

        val result = FileOperations.copyAll(listOf(link), dest)
        assertTrue(result.failures.toString(), result.isSuccess)
        val copied = File(dest, "link.txt")
        assertTrue(Files.isSymbolicLink(copied.toPath()))
        assertEquals("real", copied.readText())
    }

    @Test
    fun copyFolderWithSymlinkLoopTerminates() {
        val src = tmp.newFolder("loop-src")
        val dest = tmp.newFolder("loop-dest")
        val tree = File(src, "tree").apply { mkdirs() }
        write(tree, "a.txt", "x")
        assumeTrue(runCatching {
            Files.createSymbolicLink(File(tree, "back").toPath(), tree.toPath())
        }.isSuccess)

        val result = FileOperations.copyAll(listOf(tree), dest)
        assertTrue(result.failures.toString(), result.isSuccess)
        assertTrue(File(dest, "tree/a.txt").exists())
        assertTrue(Files.isSymbolicLink(File(dest, "tree/back").toPath()))
    }

    @Test
    fun copyPreservesExecutableBit() {
        val src = tmp.newFolder("exec-src")
        val dest = tmp.newFolder("exec-dest")
        val script = write(src, "run.sh", "#!/bin/sh\n")
        script.setExecutable(true, false)
        val result = FileOperations.copyAll(listOf(script), dest)
        assertTrue(result.isSuccess)
        assertTrue(File(dest, "run.sh").canExecute())
    }

    // ── Move ──────────────────────────────────────────────────────────────

    @Test
    fun moveRelocatesAndRemovesOriginal() {
        val src = tmp.newFolder("move-src")
        val dest = tmp.newFolder("move-dest")
        write(src, "a.txt", "data")
        val tree = File(src, "tree").apply { mkdirs() }
        write(tree, "b.txt", "nested")

        val result = FileOperations.moveAll(listOf(File(src, "a.txt"), tree), dest)
        assertTrue(result.failures.toString(), result.isSuccess)
        assertEquals(2, result.succeeded)
        assertFalse(File(src, "a.txt").exists())
        assertFalse(tree.exists())
        assertEquals("data", File(dest, "a.txt").readText())
        assertEquals("nested", File(dest, "tree/b.txt").readText())
    }

    @Test
    fun moveIntoOwnSubfolderIsRefused() {
        val dir = tmp.newFolder("move-itself")
        val tree = File(dir, "tree").apply { mkdirs() }
        val inner = File(tree, "inner").apply { mkdirs() }
        val result = FileOperations.moveAll(listOf(tree), inner)
        assertEquals(0, result.succeeded)
        assertTrue(tree.exists())
    }

    @Test
    fun moveSameFolderIsReportedNotSilentlyDone() {
        val dir = tmp.newFolder("move-same")
        write(dir, "a.txt", "data")
        val result = FileOperations.moveAll(listOf(File(dir, "a.txt")), dir)
        assertEquals(0, result.succeeded)
        assertEquals(1, result.failures.size)
        assertTrue(File(dir, "a.txt").exists())
    }

    // ── Delete ────────────────────────────────────────────────────────────

    @Test
    fun deleteRemovesTreeButNotSymlinkTargets() {
        val dir = tmp.newFolder("delete")
        val tree = File(dir, "tree").apply { mkdirs() }
        write(tree, "a.txt", "x")
        write(File(tree, "inner").apply { mkdirs() }, "b.txt", "y")
        val outside = tmp.newFolder("delete-outside")
        val precious = write(outside, "precious.txt", "keep me")
        assumeTrue(runCatching {
            Files.createSymbolicLink(File(tree, "link").toPath(), outside.toPath())
        }.isSuccess)

        val result = FileOperations.deleteAll(listOf(tree))
        assertTrue(result.failures.toString(), result.isSuccess)
        assertFalse(tree.exists())
        assertTrue("symlink target must survive", precious.exists())
        assertEquals("keep me", precious.readText())
    }

    @Test
    fun deleteReportsMissingAsSuccessAndCountsItems() {
        val dir = tmp.newFolder("delete-count")
        write(dir, "a.txt", "x")
        write(dir, "b.txt", "y")
        val result = FileOperations.deleteAll(
            listOf(File(dir, "a.txt"), File(dir, "b.txt"), File(dir, "gone.txt"))
        )
        assertTrue(result.isSuccess)
        assertEquals(3, result.succeeded)
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun cancelledDeleteStopsEarly() {
        val dir = tmp.newFolder("delete-cancel")
        repeat(5) { write(dir, "f$it.txt", "x") }
        var checks = 0
        val result = FileOperations.deleteAll(
            dir.listFiles()!!.toList(),
            isCancelled = { ++checks > 2 }
        )
        assertTrue(result.cancelled)
        assertTrue(dir.listFiles()!!.isNotEmpty())
    }

    @Test
    fun oneFailureDoesNotAbortTheBatch() {
        val src = tmp.newFolder("batch-src")
        val dest = tmp.newFolder("batch-dest")
        write(src, "good.txt", "ok")
        val result = FileOperations.copyAll(
            listOf(File(src, "missing.txt"), File(src, "good.txt")), dest
        )
        assertEquals(1, result.succeeded)
        assertEquals(1, result.failures.size)
        assertEquals("ok", File(dest, "good.txt").readText())
    }
}
