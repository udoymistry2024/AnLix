package com.anlix.shell.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GuestLogMirrorTest {

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = Files.createTempDirectory("anlix-mirror-test").toFile()
        GuestLogMirror.setInstallHistoryProvider(null)
    }

    @After
    fun tearDown() {
        GuestLogMirror.setInstallHistoryProvider(null)
        filesDir.deleteRecursively()
    }

    /** Minimal fake rootfs: mirror must stay a no-op until usr/ exists. */
    private fun fakeRootfs() {
        File(filesDir, "ubuntu-rootfs/usr").mkdirs()
        File(filesDir, "ubuntu-rootfs/home/ubuntu").mkdirs()
    }

    private fun mirrorFile(name: String): File =
        File(GuestLogMirror.mirrorDir(filesDir), name)

    // -- Pure decisions ----------------------------------------------------

    @Test
    fun mirrorDirIsGuestHomeAnlixLogs() {
        val dir = GuestLogMirror.mirrorDir(File("/data/files"))
        assertEquals(
            "/data/files/ubuntu-rootfs/home/ubuntu/anlix-logs",
            dir.path.replace(File.separatorChar, '/')
        )
        assertEquals("/home/ubuntu/anlix-logs", GuestLogMirror.GUEST_DIR)
    }

    @Test
    fun managedCapIsSixMebibytes() {
        assertEquals(6L * 1024L * 1024L, GuestLogMirror.MAX_MANAGED_BYTES)
    }

    @Test
    fun rotationDecisionRespectsCapAndEmptyFile() {
        assertFalse(GuestLogMirror.shouldRotate(0, 10, 100))
        assertFalse(GuestLogMirror.shouldRotate(90, 10, 100))
        assertTrue(GuestLogMirror.shouldRotate(91, 10, 100))
        assertTrue(GuestLogMirror.shouldRotate(100, 1, 100))
    }

    @Test
    fun managedAndStrayNamesAreClassified() {
        assertTrue(GuestLogMirror.isManagedName("anlix.log"))
        assertTrue(GuestLogMirror.isManagedName("install.log.1"))
        assertTrue(GuestLogMirror.isManagedName("README.txt"))
        assertFalse(GuestLogMirror.isManagedName("install.log.2"))
        assertFalse(GuestLogMirror.isManagedName("notes.txt"))

        assertTrue(GuestLogMirror.isStrayRotation("anlix.log.2"))
        assertTrue(GuestLogMirror.isStrayRotation("install.log.17"))
        assertFalse(GuestLogMirror.isStrayRotation("install.log.1"))
        assertFalse(GuestLogMirror.isStrayRotation("install.log.bak"))
        assertFalse(GuestLogMirror.isStrayRotation("other.log.2"))
    }

    @Test
    fun tailTextKeepsLineAlignedTail() {
        assertEquals("abc", GuestLogMirror.tailText("abc", 10))
        assertEquals("", GuestLogMirror.tailText("abc", 0))
        assertEquals("line3\n", GuestLogMirror.tailText("line1\nline2\nline3\n", 8))
    }

    @Test
    fun installLinesDropProgressFramesAndRedactSecrets() {
        val lines = GuestLogMirror.sanitizeInstallLines(
            "Progress (2): 14.4/14.4 MB  2.7 MB/s\r" +
                "Downloading token=supersecretvalue from https://x.test/?key=abc123\n" +
                "E: Unable to locate package foo"
        )
        assertEquals(2, lines.size)
        assertFalse(lines.joinToString().contains("supersecretvalue"))
        assertFalse(lines.joinToString().contains("abc123"))
        assertTrue(lines.joinToString().contains("[redacted]"))
        assertTrue(lines.last().startsWith("E: Unable"))
    }

    @Test
    fun installBlockRedactsAndStripsAnsi() {
        val block = GuestLogMirror.sanitizeInstallBlock(
            "\u001B[31mfailed password=hunter2\u001B[0m"
        )
        assertFalse(block.contains("hunter2"))
        assertFalse(block.contains("\u001B"))
        assertTrue(block.contains("[redacted]"))
    }

    @Test
    fun headersAndTerminalRecordsRedactCommandSecrets() {
        val header = GuestLogMirror.installHeader(
            "install", "foo", "Foo", "curl https://x.test/?token=abc123", now = 0L
        )
        assertFalse(header.contains("abc123"))
        assertTrue(header.contains("install Foo (foo)"))

        val terminal = GuestLogMirror.terminalRecord(
            "INSTALL", "foo", "Foo", "FAILED", "Install failed (exit 1)",
            "api_key=zzz999", now = 0L
        )
        assertFalse(terminal.contains("zzz999"))
        assertTrue(terminal.contains("result: install Foo (foo) failed"))
        assertTrue(terminal.contains("Error log:"))
    }

    // -- Filesystem behaviour ----------------------------------------------

    @Test
    fun noMirrorBeforeRootfsExists() {
        GuestLogMirror.appendEventTo(filesDir, "12:00:00 [INFO] setup: hi")
        GuestLogMirror.appendInstallLineTo(filesDir, "foo", "hello")
        assertFalse(File(filesDir, "ubuntu-rootfs").exists())
    }

    @Test
    fun appendsCreateGuestReadableMirrorWithReadme() {
        fakeRootfs()
        GuestLogMirror.setInstallHistoryProvider { "" }
        GuestLogMirror.appendEventTo(filesDir, "12:00:00 [INFO] bridge: up", now = 0L)
        GuestLogMirror.appendInstallLineTo(filesDir, "foo", "Unpacking foo ...")

        val event = mirrorFile(GuestLogMirror.EVENT_FILE).readText()
        assertTrue(event, event.contains("[INFO] bridge: up"))
        val install = mirrorFile(GuestLogMirror.INSTALL_FILE).readText()
        assertTrue(install, install.contains("[foo] Unpacking foo"))
        assertTrue(mirrorFile(GuestLogMirror.README_FILE).readText()
            .contains("tail -F ~/anlix-logs/install.log"))
    }

    @Test
    fun legacyLogsMigrateOnceAndGuestDeletionDoesNotRemigrate() {
        fakeRootfs()
        val logDir = File(filesDir, "logs").apply { mkdirs() }
        File(logDir, "anlix-2026-12-20.log")
            .writeText("10:00:00 [ERROR] install: old failure token=oldsecret\n")
        GuestLogMirror.setInstallHistoryProvider {
            "--- install Foo (foo) failed ---\nE: old install error password=oldpw\n"
        }

        GuestLogMirror.migrateLegacy(filesDir)
        GuestLogMirror.migrateLegacy(filesDir)

        val event = mirrorFile(GuestLogMirror.EVENT_FILE).readText()
        assertEquals(1, event.split("old failure").size - 1)
        assertFalse(event.contains("oldsecret"))
        val install = mirrorFile(GuestLogMirror.INSTALL_FILE).readText()
        assertEquals(1, install.split("old install error").size - 1)
        assertFalse(install.contains("oldpw"))

        // Guest deletes the mirror: next line recreates the file, but the
        // host-side marker stops legacy logs being copied a second time.
        mirrorFile(GuestLogMirror.EVENT_FILE).delete()
        GuestLogMirror.appendEventTo(filesDir, "12:00:01 [INFO] bridge: back", now = 0L)
        val recreated = mirrorFile(GuestLogMirror.EVENT_FILE).readText()
        assertTrue(recreated.contains("bridge: back"))
        assertFalse(recreated.contains("old failure"))
    }

    @Test
    fun rootfsReinstallRemigratesIntoNewTree() {
        fakeRootfs()
        val stampFile = File(filesDir, "ubuntu-rootfs/.rootfs_extracted")
            .apply { writeText(""); setLastModified(1_000_000L) }
        val logDir = File(filesDir, "logs").apply { mkdirs() }
        File(logDir, "anlix-2026-12-20.log")
            .writeText("10:00:00 [ERROR] install: before reinstall\n")
        GuestLogMirror.setInstallHistoryProvider { "legacy install error\n" }
        GuestLogMirror.migrateLegacy(filesDir)
        assertTrue(
            mirrorFile(GuestLogMirror.EVENT_FILE).readText().contains("before reinstall")
        )

        // Reinstall: new rootfs tree (mirror wiped with the old one, new
        // extraction stamp). Legacy logs must land in the new tree too.
        GuestLogMirror.mirrorDir(filesDir).deleteRecursively()
        stampFile.setLastModified(2_000_000L)
        GuestLogMirror.migrateLegacy(filesDir)
        assertTrue(
            mirrorFile(GuestLogMirror.EVENT_FILE).readText().contains("before reinstall")
        )
        assertTrue(
            mirrorFile(GuestLogMirror.INSTALL_FILE).readText()
                .contains("legacy install error")
        )
    }

    @Test
    fun installMigrationWaitsForProvider() {
        fakeRootfs()
        GuestLogMirror.migrateLegacy(filesDir)
        assertFalse(mirrorFile(GuestLogMirror.INSTALL_FILE).exists())

        GuestLogMirror.setInstallHistoryProvider { "legacy error line\n" }
        GuestLogMirror.migrateLegacy(filesDir)
        assertTrue(
            mirrorFile(GuestLogMirror.INSTALL_FILE).readText()
                .contains("legacy error line")
        )
    }

    @Test
    fun symlinkSquattersAreReplacedNeverFollowed() {
        fakeRootfs()
        GuestLogMirror.setInstallHistoryProvider { "" }
        val secret = File(filesDir, "authorized_keys").apply { writeText("ssh-ed25519 AAAA\n") }
        val dir = GuestLogMirror.mirrorDir(filesDir).apply { mkdirs() }
        Files.createSymbolicLink(
            File(dir, GuestLogMirror.INSTALL_FILE).toPath(), secret.toPath()
        )

        GuestLogMirror.appendInstallLineTo(filesDir, "foo", "hello guest")

        assertEquals("ssh-ed25519 AAAA\n", secret.readText())
        val install = mirrorFile(GuestLogMirror.INSTALL_FILE)
        assertFalse(Files.isSymbolicLink(install.toPath()))
        assertTrue(install.readText().contains("hello guest"))
    }

    @Test
    fun directorySquatterAndSymlinkedMirrorDirAreHealed() {
        fakeRootfs()
        GuestLogMirror.setInstallHistoryProvider { "" }
        val dir = GuestLogMirror.mirrorDir(filesDir).apply { mkdirs() }
        File(dir, GuestLogMirror.EVENT_FILE).apply {
            mkdirs()
            File(this, "junk.txt").writeText("junk")
        }
        GuestLogMirror.appendEventTo(filesDir, "12:00:00 [INFO] x: y", now = 0L)
        assertTrue(mirrorFile(GuestLogMirror.EVENT_FILE).isFile)

        // Whole anlix-logs replaced by a symlink elsewhere: link is dropped,
        // target untouched, real directory recreated.
        val elsewhere = File(filesDir, "elsewhere").apply {
            mkdirs()
            File(this, "keep.txt").writeText("keep")
        }
        dir.deleteRecursively()
        Files.createSymbolicLink(dir.toPath(), elsewhere.toPath())
        GuestLogMirror.appendEventTo(filesDir, "12:00:02 [INFO] x: z", now = 0L)
        assertFalse(Files.isSymbolicLink(dir.toPath()))
        assertEquals("keep", File(elsewhere, "keep.txt").readText())
        assertTrue(mirrorFile(GuestLogMirror.EVENT_FILE).readText().contains("x: z"))
    }

    @Test
    fun symlinkedGuestHomeAbortsMirror() {
        File(filesDir, "ubuntu-rootfs/usr").mkdirs()
        File(filesDir, "ubuntu-rootfs/home").mkdirs()
        val target = File(filesDir, "target-home").apply { mkdirs() }
        Files.createSymbolicLink(
            File(filesDir, "ubuntu-rootfs/home/ubuntu").toPath(), target.toPath()
        )
        GuestLogMirror.appendEventTo(filesDir, "12:00:00 [INFO] x: y", now = 0L)
        assertFalse(File(target, "anlix-logs").exists())
    }

    @Test
    fun rotationKeepsOnePreviousFileAndPrunesStrays() {
        fakeRootfs()
        GuestLogMirror.setInstallHistoryProvider { "" }
        val dir = GuestLogMirror.mirrorDir(filesDir).apply { mkdirs() }
        // Pre-fill install.log just under the cap, plus a stray rotation.
        val filler = ByteArray(GuestLogMirror.MAX_INSTALL_BYTES.toInt() - 10) { 'a'.code.toByte() }
        File(dir, GuestLogMirror.INSTALL_FILE).writeBytes(filler)
        File(dir, "install.log.2").writeText("stray")
        File(dir, "guest-notes.txt").writeText("mine")

        GuestLogMirror.appendInstallLineTo(filesDir, "foo", "new line after rotation")

        val current = mirrorFile(GuestLogMirror.INSTALL_FILE)
        assertTrue(current.readText().contains("new line after rotation"))
        assertTrue(mirrorFile("${GuestLogMirror.INSTALL_FILE}.1").length() > 0)
        assertFalse(File(dir, "install.log.2").exists())
        // Unrelated guest files are not the mirror's to delete.
        assertEquals("mine", File(dir, "guest-notes.txt").readText())
        val managedTotal = dir.listFiles()
            .filter { GuestLogMirror.isManagedName(it.name) }
            .sumOf { it.length() }
        assertTrue(
            "managed total $managedTotal over cap",
            managedTotal <= GuestLogMirror.MAX_MANAGED_BYTES
        )
    }

    @Test
    fun oversizedBlockKeepsTailWithinCap() {
        fakeRootfs()
        GuestLogMirror.setInstallHistoryProvider { "" }
        val huge = "x".repeat(GuestLogMirror.MAX_INSTALL_BYTES.toInt() + 50_000) +
            "\nE: final failure reason"
        GuestLogMirror.appendInstallBlockTo(filesDir, huge)
        val install = mirrorFile(GuestLogMirror.INSTALL_FILE)
        assertTrue(install.length() <= GuestLogMirror.MAX_INSTALL_BYTES)
        assertTrue(install.readText().contains("E: final failure reason"))
    }
}
