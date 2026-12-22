package com.anlix.shell

import com.anlix.shell.ide.RunCommandResolver
import com.anlix.shell.ide.extension.ExtensionFsGuard
import com.anlix.shell.ide.extension.ExtensionId
import com.anlix.shell.ide.extension.ExtensionManifest
import com.anlix.shell.ide.extension.ExtensionPermissions
import com.anlix.shell.model.HeavyClass
import com.anlix.shell.model.InstallGovernor
import com.anlix.shell.model.PackageCompat
import com.anlix.shell.runtime.RuntimeGuards
import com.anlix.shell.runtime.SpacePolicy
import com.anlix.shell.service.InstallQueueOps
import com.anlix.shell.service.QueueTabModel
import com.anlix.shell.service.PackageInstallationManager
import com.anlix.shell.terminal.TerminalBuffer
import com.anlix.shell.terminal.TerminalPaste
import com.anlix.shell.ui.DevBrowserGuards
import com.anlix.shell.ui.IdeFileGuard
import com.anlix.shell.util.InstallLogFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Regression tests for the 2026-12-20 full bug audit fix phase. */
class AuditRegressionTest {

    // C3 strict UTF-8
    @Test fun strictUtf8RejectsLatin1() {
        assertNull(IdeFileGuard.decodeUtf8Strict(byteArrayOf(0xE9.toByte())))
        assertEquals("হ্যালো", IdeFileGuard.decodeUtf8Strict("হ্যালো".toByteArray()))
    }

    // C4 atomic write through symlink keeps link, preserves exec
    @Test fun atomicWriteThroughSymlink() {
        val dir = Files.createTempDirectory("anlix-audit").toFile()
        try {
            val target = File(dir, "real.sh").apply { writeText("old"); setExecutable(true) }
            val link = File(dir, "link.sh")
            Files.createSymbolicLink(link.toPath(), target.toPath())
            IdeFileGuard.atomicWriteText(link, "new")
            assertTrue(Files.isSymbolicLink(link.toPath()))
            assertEquals("new", target.readText())
            assertTrue(target.canExecute())
        } finally { dir.deleteRecursively() }
    }

    // A1/C7 guarded delete does not follow symlink out
    @Test fun guardedDeleteDoesNotFollowSymlink() {
        val dir = Files.createTempDirectory("anlix-audit").toFile()
        val outside = Files.createTempDirectory("anlix-outside").toFile()
        try {
            val victim = File(outside, "victim.txt").apply { writeText("keep") }
            val tree = File(dir, "tree").apply { mkdirs() }
            Files.createSymbolicLink(File(tree, "escape").toPath(), outside.toPath())
            File(tree, "own.txt").writeText("x")
            assertTrue(RuntimeGuards.deleteTreeGuarded(tree))
            assertTrue(victim.exists())
            assertEquals("keep", victim.readText())
        } finally { dir.deleteRecursively(); outside.deleteRecursively() }
    }

    // C8 gradle no double run, shebang args, output collision
    @Test fun runCommandFixes() {
        val gradle = RunCommandResolver.planFor("/home/ubuntu/build.gradle", "", false)
        assertFalse(gradle.command.contains("||"))
        val py = RunCommandResolver.planFor("/home/ubuntu/a.py", "#!/usr/bin/env -S python3 -u", false)
        assertTrue(py.command, py.command.contains("'-u'"))
        assertFalse(py.command.contains("chmod"))
        val c = RunCommandResolver.planFor("/home/ubuntu/a.c", "", false)
        val cpp = RunCommandResolver.planFor("/home/ubuntu/a.cpp", "", false)
        assertFalse(c.command == cpp.command)
    }

    // B1 governor storage, B8 estimate parity, B9 single-env
    @Test fun governorStorageAndParity() {
        val byId = InstallGovernor.plan("torch", "PyTorch", null, "pkg-install-python torch", 8, 4000, 0)
        val byCmd = InstallGovernor.plan("", "", null, "pip install torch", 8, 4000, 0)
        assertEquals(HeavyClass.MEGA, byId.heavyClass)
        assertEquals(byId.estimatedMb, byCmd.estimatedMb)
        assertEquals("1", byId.env["ANLIX_GOV_SINGLE_ENV"])
        val heavy = InstallGovernor.plan("numpy", "NumPy", null, null, 8, 4000, 0)
        assertEquals("1", heavy.env["ANLIX_GOV_SINGLE_ENV"])
        assertEquals(
            PackageCompat.StorageDecision.STOP_TOO_LOW,
            PackageCompat.storageDecision(600L * 1024 * 1024, byId.minFreeBytes)
        )
    }

    // B4 error log keeps head+tail
    @Test fun errorLogPreviewKeepsTail() {
        val log = "command line\n" + "x".repeat(5000) + "\nREAL ERROR HERE"
        val preview = InstallLogFormat.preview(log, 1000)
        assertTrue(preview.contains("REAL ERROR HERE"))
        assertTrue(preview.length <= 1100)
    }

    // B5 ledger expiry, B6 restore order
    @Test fun ledgerExpiryAndRestoreOrder() {
        val now = 10L * 24 * 3600 * 1000
        val old = mapOf("a" to InstallQueueOps.AttemptRecord("a", 5, now - 48L * 3600 * 1000))
        val updated = InstallQueueOps.recordInterruption(old, "a", now)
        assertEquals(1, updated["a"]?.interruptCount)
        val decision = InstallQueueOps.decideRestore(
            runningId = null,
            queuedIds = listOf("b", "a", "c"),
            knownIds = setOf("a", "b", "c"),
            ledger = emptyMap(),
            now = now,
            previouslyPaused = true,
            previouslyPausedIds = setOf("a", "b")
        )
        assertEquals(listOf("b", "a", "c"), decision.pausedIds)
    }

    // E2 deny list, E5 zip/manifest, E1 permission known
    @Test fun extensionGuards() {
        val home = File("/data/rootfs/home/ubuntu")
        for (p in listOf(".jupyter/jupyter_server_config.py", ".vnc/passwd",
            ".config/autostart/x.desktop", ".config/systemd/user/x.service",
            ".bash_aliases", "credentials.json", ".git/hooks/pre-commit")) {
            assertTrue(p, ExtensionFsGuard.isDeniedPath(File(home, p)))
        }
        assertFalse(ExtensionFsGuard.isDeniedPath(File(home, "project/main.py")))
        assertTrue(ExtensionId.isSafeArchiveEntry("./main.js"))
        assertFalse(ExtensionId.isSafeArchiveEntry("../main.js"))
        assertTrue(ExtensionPermissions.isKnown(ExtensionPermissions.EDITOR_ACCESS))
        try {
            ExtensionManifest.fromJson("{\"id\":\"x\",\"pad\":\"" + "y".repeat(300_000) + "\"}")
            fail("oversized manifest accepted")
        } catch (expected: Exception) { }
    }

    // D1/D5 redact + clipboard cap constant
    @Test fun secretRedaction() {
        val out = RuntimeGuards.redactSecrets(
            "open http://127.0.0.1:8888/lab?token=abc123secret password=hunter2"
        )
        assertFalse(out.contains("abc123secret"))
        assertFalse(out.contains("hunter2"))
        assertTrue(DevBrowserGuards.MAX_CLIPBOARD_CHARS in 1..1_000_000)
    }

    // Terminal paste + buffer caps
    @Test fun terminalPasteAndCaps() {
        val cleaned = TerminalPaste.sanitize("echo hi\u001B[31m\u0007\n\n", bracketed = false)
        assertFalse(cleaned.contains('\u001B'))
        assertFalse(cleaned.endsWith("\n"))
        val bracketed = TerminalPaste.sanitize("x\u001B[201~rm", bracketed = true)
        assertTrue(bracketed.startsWith("\u001B[200~"))
        assertEquals(1, bracketed.split("\u001B[201~").size - 1)
        assertTrue(TerminalPaste.chunks("x".repeat(20_000)).all { it.length <= 8192 })
        val buffer = TerminalBuffer(20, 5)
        buffer.processOutput(("a" + "\u0301".repeat(200)).toByteArray())
        val comb = buffer.combining[0][0] ?: ""
        assertTrue(comb.length <= TerminalBuffer.MAX_COMBINING_CHARS + 2)
    }

    // Phone evidence 2026-12-20: FAILED row must not say Starting...
    @Test fun failedRowStageSanitized() {
        assertEquals(
            "Install failed",
            InstallQueueOps.sanitizedHistoryStage(
                "FAILED", "Starting installation...", "INSTALL"
            )
        )
        val entry = PackageInstallationManager.QueueEntry(
            packageId = "claude-code", name = "Claude Code CLI",
            phase = PackageInstallationManager.InstallPhase.FAILED,
            percent = -1, stage = "Starting installation...",
            queuePosition = 0, startedAt = 0L, finishedAt = 1L,
            errorLog = null
        )
        assertEquals("Install failed", QueueTabModel.displayStage(entry))
        for (id in listOf("claude-code", "open-interpreter", "deepseek-harness")) {
            assertEquals(
                id, HeavyClass.HEAVY,
                InstallGovernor.classify(id, id, "DEV_TOOLS", null)
            )
        }
    }

    // Android ICU regex safety: JVM accepts [:...] POSIX-looking classes,
    // Android ICU throws PatternSyntaxException in <clinit> (2026-12-20
    // crash: InstallLogFormat eta[:\\s]*). Scan main sources.
    @Test fun noIcuUnsafeRegexPatterns() {
        val roots = listOf(
            java.io.File("src/main/java"),
            java.io.File("app/src/main/java")
        ).filter { it.isDirectory }
        assertTrue("main sources not found", roots.isNotEmpty())
        val bad = mutableListOf<String>()
        roots.forEach { base ->
            base.walkTopDown().filter { it.extension == "kt" }.forEach { file ->
                file.readLines().forEachIndexed { i, line ->
                    if (line.contains("Regex(") &&
                        (line.contains("[:") || line.contains("\\p{") ||
                            line.contains("(?<") || line.contains("\\Q"))
                    ) bad.add("${file.name}:${i + 1}: $line")
                }
            }
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
        // The exact crash pattern, fixed:
        assertEquals(
            listOf("eta 0:01 left"),
            com.anlix.shell.util.InstallLogFormat.lines("eta 0:01 left")
        )
    }

    // A4 space policy
    @Test fun spacePolicyRetry() {
        assertEquals(
            SpacePolicy.HEADROOM_BYTES,
            SpacePolicy.requiredBytes(164_766_524L, true, rootfsAlreadyValid = true)
        )
    }
}
