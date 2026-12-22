package com.anlix.shell.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class FileManagerCoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun file(dir: File, name: String, content: String = "x", modified: Long? = null): File {
        val f = File(dir, name)
        f.parentFile?.mkdirs()
        f.writeText(content)
        if (modified != null) f.setLastModified(modified)
        return f
    }

    // ── Sensitive paths ───────────────────────────────────────────────────

    @Test
    fun systemTopLevelFoldersAreSensitive() {
        for (path in listOf(
            "/", "/usr", "/usr/bin/python3", "/etc/passwd", "/bin/sh",
            "/sbin/init", "/lib/x.so", "/lib64/x.so", "/boot/vmlinuz",
            "/proc/cpuinfo", "/sys/kernel", "/dev/null", "/run/lock",
            "/var/lib/dpkg/status"
        )) {
            assertTrue(path, FileManagerCore.isSensitiveGuestPath(path))
        }
    }

    @Test
    fun userAreasAreNotSensitive() {
        for (path in listOf(
            "/home", "/home/ubuntu/notes.txt", "/root/.bashrc", "/tmp/scratch",
            "/opt/myapp/run", "/mnt/kingston/file", "/sdcard/Download/a.apk",
            "/storage/1234-ABCD/photo.jpg", "/usr2/file", "/etcetera/file",
            "/home/ubuntu/usr-notes.txt"
        )) {
            assertFalse(path, FileManagerCore.isSensitiveGuestPath(path))
        }
    }

    @Test
    fun dotDotCannotDisguiseASystemPath() {
        assertTrue(FileManagerCore.isSensitiveGuestPath("/home/../etc/passwd"))
        assertTrue(FileManagerCore.isSensitiveGuestPath("/home/ubuntu/../../usr/bin"))
        assertFalse(FileManagerCore.isSensitiveGuestPath("/etc/../home/ubuntu"))
    }

    @Test
    fun sensitiveHostPathOnlyAppliesInsideRootfs() {
        val rootfs = tmp.newFolder("ubuntu-rootfs")
        val usrBin = File(rootfs, "usr/bin").apply { mkdirs() }
        val homeFile = file(File(rootfs, "home/ubuntu").apply { mkdirs() }, "a.txt")
        val outside = tmp.newFolder("sdcard")
        val outsideUsr = File(outside, "usr").apply { mkdirs() }

        assertTrue(FileManagerCore.isSensitiveHostPath(rootfs, rootfs))
        assertTrue(FileManagerCore.isSensitiveHostPath(usrBin, rootfs))
        assertTrue(FileManagerCore.isSensitiveHostPath(File(usrBin, "python3"), rootfs))
        assertFalse(FileManagerCore.isSensitiveHostPath(homeFile, rootfs))
        assertFalse(FileManagerCore.isSensitiveHostPath(File(rootfs, "home"), rootfs))
        assertFalse(FileManagerCore.isSensitiveHostPath(outsideUsr, rootfs))
        assertFalse(FileManagerCore.isSensitiveHostPath(outside, rootfs))
    }

    @Test
    fun symlinkIntoSystemFolderIsSensitive() {
        val rootfs = tmp.newFolder("rootfs")
        val etc = File(rootfs, "etc").apply { mkdirs() }
        file(etc, "passwd")
        val home = File(rootfs, "home/ubuntu").apply { mkdirs() }
        val link = File(home, "etc-link")
        assumeTrue(runCatching {
            Files.createSymbolicLink(link.toPath(), etc.toPath())
        }.isSuccess)
        assertTrue(FileManagerCore.isSensitiveHostPath(File(link, "passwd"), rootfs))
        assertFalse(FileManagerCore.isSensitiveHostPath(home, rootfs))
    }

    // ── Names ─────────────────────────────────────────────────────────────

    @Test
    fun validateNameRejectsUnusableNames() {
        assertNotNull(FileManagerCore.validateName(""))
        assertNotNull(FileManagerCore.validateName("   "))
        assertNotNull(FileManagerCore.validateName("."))
        assertNotNull(FileManagerCore.validateName(".."))
        assertNotNull(FileManagerCore.validateName("a/b"))
        assertNotNull(FileManagerCore.validateName("x".repeat(300)))
        assertNull(FileManagerCore.validateName("notes.txt"))
        assertNull(FileManagerCore.validateName(".bashrc"))
        assertNull(FileManagerCore.validateName("my file (1).tar.gz"))
    }

    @Test
    fun uniqueDestinationRenamesCopiesKeepingExtension() {
        val dir = tmp.newFolder("dest")
        file(dir, "notes.txt")
        assertEquals("notes (copy).txt", FileManagerCore.uniqueDestination(dir, "notes.txt").name)
        file(dir, "notes (copy).txt")
        assertEquals(
            "notes (copy 2).txt",
            FileManagerCore.uniqueDestination(dir, "notes.txt").name
        )
        assertEquals("fresh.txt", FileManagerCore.uniqueDestination(dir, "fresh.txt").name)
        file(dir, ".bashrc")
        assertEquals(".bashrc (copy)", FileManagerCore.uniqueDestination(dir, ".bashrc").name)
        File(dir, "folder").mkdirs()
        assertEquals("folder (copy)", FileManagerCore.uniqueDestination(dir, "folder").name)
    }

    @Test
    fun splitNameHandlesDotfilesAndDoubleExtensions() {
        assertEquals("archive.tar" to ".gz", FileManagerCore.splitName("archive.tar.gz"))
        assertEquals(".bashrc" to "", FileManagerCore.splitName(".bashrc"))
        assertEquals("README" to "", FileManagerCore.splitName("README"))
    }

    // ── Path logic ────────────────────────────────────────────────────────

    @Test
    fun displayPathUsesGuestNamesAndLongestRootWins() {
        val rootfs = File("/data/files/ubuntu-rootfs")
        val sdcard = File("/storage/emulated/0")
        val volume = File("/storage/1234-ABCD")
        val mappings = listOf(
            rootfs to "",
            sdcard to "/sdcard",
            File("/storage") to "/storage",
            volume to "/storage/1234-ABCD"
        )
        assertEquals("/", FileManagerCore.displayPath(rootfs, mappings))
        assertEquals(
            "/home/ubuntu/projects",
            FileManagerCore.displayPath(File(rootfs, "home/ubuntu/projects"), mappings)
        )
        assertEquals("/usr/bin", FileManagerCore.displayPath(File(rootfs, "usr/bin"), mappings))
        assertEquals(
            "/sdcard/Download",
            FileManagerCore.displayPath(File(sdcard, "Download"), mappings)
        )
        assertEquals(
            "/storage/1234-ABCD/DCIM",
            FileManagerCore.displayPath(File(volume, "DCIM"), mappings)
        )
        // A sibling sharing a name prefix is not inside the root.
        assertEquals(
            "/data/files/ubuntu-rootfs-old/x",
            FileManagerCore.displayPath(File("/data/files/ubuntu-rootfs-old/x"), mappings)
        )
    }

    @Test
    fun breadcrumbsTrailFromGuestRoot() {
        val rootfs = File("/data/files/ubuntu-rootfs")
        val mappings = listOf(rootfs to "")
        val trail = FileManagerCore.breadcrumbs(File(rootfs, "home/ubuntu/projects"), mappings)
        assertEquals(listOf("/", "home", "ubuntu", "projects"), trail.map { it.first })
        assertEquals(rootfs, trail.first().second)
        assertEquals(File(rootfs, "home/ubuntu/projects"), trail.last().second)

        val rootTrail = FileManagerCore.breadcrumbs(rootfs, mappings)
        assertEquals(listOf("/"), rootTrail.map { it.first })
    }

    @Test
    fun isSameOrInsideRespectsSegmentBoundaries() {
        val base = tmp.newFolder("base")
        val child = File(base, "a/b").apply { mkdirs() }
        val sibling = tmp.newFolder("base-old")
        assertTrue(FileManagerCore.isSameOrInside(base, base))
        assertTrue(FileManagerCore.isSameOrInside(child, base))
        assertFalse(FileManagerCore.isSameOrInside(sibling, base))
        assertFalse(FileManagerCore.isSameOrInside(base, child))
    }

    // ── Listing, sort, search ─────────────────────────────────────────────

    @Test
    fun listingHidesDotfilesUnlessAsked() {
        val dir = tmp.newFolder("list")
        file(dir, "visible.txt")
        file(dir, ".hidden")
        File(dir, ".config").mkdirs()
        File(dir, "folder").mkdirs()

        val shown = FileManagerCore.listEntries(dir, showHidden = false)!!
        assertEquals(listOf("folder", "visible.txt"), shown.map { it.name })
        val all = FileManagerCore.listEntries(dir, showHidden = true)!!
        assertEquals(
            setOf("visible.txt", ".hidden", ".config", "folder"),
            all.map { it.name }.toSet()
        )
        assertNull(FileManagerCore.listEntries(File(dir, "does-not-exist"), false))
    }

    @Test
    fun sortKeepsFoldersFirstInEveryMode() {
        val dir = tmp.newFolder("sort")
        file(dir, "big.bin", "x".repeat(5000), modified = 3000)
        file(dir, "small.bin", "x", modified = 1000)
        file(dir, "mid.bin", "x".repeat(500), modified = 2000)
        // Equal folder timestamps: date order between them must fall back
        // to name, not to filesystem creation timing.
        File(dir, "zeta-folder").apply { mkdirs(); setLastModified(500) }
        File(dir, "alpha-folder").apply { mkdirs(); setLastModified(500) }

        fun names(mode: SortMode, desc: Boolean = false) =
            FileManagerCore.listEntries(dir, false, mode, desc)!!.map { it.name }

        assertEquals(
            listOf("alpha-folder", "zeta-folder", "big.bin", "mid.bin", "small.bin"),
            names(SortMode.NAME)
        )
        assertEquals(
            listOf("alpha-folder", "zeta-folder", "small.bin", "mid.bin", "big.bin"),
            names(SortMode.SIZE)
        )
        assertEquals(
            listOf("zeta-folder", "alpha-folder", "big.bin", "mid.bin", "small.bin"),
            names(SortMode.SIZE, desc = true)
        )
        assertEquals(
            listOf("alpha-folder", "zeta-folder", "small.bin", "mid.bin", "big.bin"),
            names(SortMode.DATE)
        )
        assertEquals(
            listOf("zeta-folder", "alpha-folder", "big.bin", "mid.bin", "small.bin"),
            names(SortMode.DATE, desc = true)
        )
    }

    @Test
    fun searchCurrentFolderOnlyVersusRecursive() {
        val dir = tmp.newFolder("search")
        file(dir, "report.txt")
        val sub = File(dir, "projects").apply { mkdirs() }
        file(sub, "report-final.txt")
        val deep = File(sub, "deep").apply { mkdirs() }
        file(deep, "my-report.md")
        file(dir, "other.txt")

        val flat = FileManagerCore.search(dir, "report", recursive = false, showHidden = false)
        assertEquals(listOf("report.txt"), flat.entries.map { it.name })
        assertFalse(flat.truncated)

        val recursive = FileManagerCore.search(dir, "REPORT", recursive = true, showHidden = false)
        assertEquals(
            setOf("report.txt", "report-final.txt", "my-report.md"),
            recursive.entries.map { it.name }.toSet()
        )
    }

    @Test
    fun searchRespectsHiddenAndCaps() {
        val dir = tmp.newFolder("search-caps")
        file(dir, ".secret-report")
        repeat(20) { file(dir, "report-$it.txt") }

        val hiddenOff = FileManagerCore.search(dir, "report", true, showHidden = false)
        assertTrue(hiddenOff.entries.none { it.name.startsWith(".") })
        val hiddenOn = FileManagerCore.search(dir, "report", true, showHidden = true)
        assertTrue(hiddenOn.entries.any { it.name == ".secret-report" })

        val capped = FileManagerCore.search(
            dir, "report", recursive = true, showHidden = false, maxResults = 5
        )
        assertEquals(5, capped.entries.size)
        assertTrue(capped.truncated)
    }

    @Test
    fun searchDoesNotFollowSymlinkLoops() {
        val dir = tmp.newFolder("loop")
        file(dir, "target.txt")
        val sub = File(dir, "sub").apply { mkdirs() }
        file(sub, "nested.txt")
        assumeTrue(runCatching {
            Files.createSymbolicLink(File(sub, "back").toPath(), dir.toPath())
            Files.createSymbolicLink(File(dir, "self").toPath(), dir.toPath())
        }.isSuccess)

        val outcome = FileManagerCore.search(dir, "txt", recursive = true, showHidden = false)
        assertEquals(
            setOf("target.txt", "nested.txt"),
            outcome.entries.map { it.name }.toSet()
        )
        assertFalse(outcome.truncated)
    }

    @Test
    fun measureSizeCountsTreeButNotSymlinkTargets() {
        val dir = tmp.newFolder("measure")
        file(dir, "a.bin", "x".repeat(100))
        val sub = File(dir, "sub").apply { mkdirs() }
        file(sub, "b.bin", "y".repeat(50))
        val outside = tmp.newFolder("outside")
        file(outside, "huge.bin", "z".repeat(10_000))
        assumeTrue(runCatching {
            Files.createSymbolicLink(File(dir, "link").toPath(), outside.toPath())
        }.isSuccess)

        val size = FileManagerCore.measureSize(dir)
        assertEquals(150L, size.bytes)
        assertEquals(3, size.fileCount) // a, b and the link itself
        assertEquals(2, size.dirCount)
        assertFalse(size.truncated)
    }

    // ── Classification and formatting ─────────────────────────────────────

    @Test
    fun textAndImageClassification() {
        for (name in listOf(
            "notes.txt", "main.py", "app.kt", "config.yaml", ".bashrc",
            "Dockerfile", "Makefile", "data.json", "script.sh", "README.md"
        )) {
            assertTrue(name, FileManagerCore.isTextFile(name))
        }
        for (name in listOf("photo.png", "archive.zip", "app.apk", "movie.mp4", "lib.so")) {
            assertFalse(name, FileManagerCore.isTextFile(name))
        }
        for (name in listOf("a.png", "b.JPG", "c.webp", "d.gif")) {
            assertTrue(name, FileManagerCore.isImageFile(name))
        }
        assertFalse(FileManagerCore.isImageFile("icon.svg"))
        assertEquals("image/png", FileManagerCore.mimeTypeFor("a.png"))
        assertEquals("application/pdf", FileManagerCore.mimeTypeFor("a.pdf"))
        assertEquals("text/plain", FileManagerCore.mimeTypeFor("a.py"))
        assertEquals("application/octet-stream", FileManagerCore.mimeTypeFor("a.bin"))
    }

    @Test
    fun formatSizeIsHumanReadable() {
        assertEquals("0 B", FileManagerCore.formatSize(0))
        assertEquals("512 B", FileManagerCore.formatSize(512))
        assertEquals("1 KB", FileManagerCore.formatSize(1024))
        assertEquals("1.5 KB", FileManagerCore.formatSize(1536))
        assertEquals("10 MB", FileManagerCore.formatSize(10L * 1024 * 1024))
        assertEquals("2.5 GB", FileManagerCore.formatSize(2684354560L))
    }

    @Test
    fun permissionStringReflectsTypeAndBits() {
        val dir = tmp.newFolder("perms")
        val script = file(dir, "run.sh", "#!/bin/sh\n")
        script.setExecutable(true, false)
        val perms = FileManagerCore.permissionString(script)
        assertEquals(10, perms.length)
        assertEquals('-', perms[0])
        assertEquals('x', perms[3])
        assertEquals('d', FileManagerCore.permissionString(dir)[0])
    }
}
