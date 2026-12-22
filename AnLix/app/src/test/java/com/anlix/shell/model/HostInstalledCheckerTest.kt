package com.anlix.shell.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class HostInstalledCheckerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun rootfs(): File {
        val root = temp.newFolder("rootfs")
        File(root, "usr/bin").mkdirs()
        File(root, "usr/local/bin").mkdirs()
        return root
    }

    private fun pkg(
        id: String,
        check: String,
        install: String = "true"
    ): LinuxPackage = LinuxPackage(
        id = id,
        name = id,
        category = PackageCategory.UTILITIES,
        version = "1",
        description = "",
        installCommand = install,
        checkInstalledCommand = check
    )

    private fun execFile(root: File, guestPath: String, content: String = "#!/bin/sh\n") {
        val file = File(root, guestPath.removePrefix("/"))
        file.parentFile?.mkdirs()
        file.writeText(content)
        file.setExecutable(true, false)
    }

    private fun verdict(root: File, pkg: LinuxPackage): HostInstalledChecker.Verdict =
        HostInstalledChecker.scan(root, listOf(pkg)).verdicts.getValue(pkg.id)

    @Test
    fun whichFindsRealBinaryAndMissesAbsentOne() {
        val root = rootfs()
        execFile(root, "/usr/bin/nmap")
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("nmap", "which nmap"))
        )
        assertEquals(
            HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, pkg("hydra", "which hydra"))
        )
    }

    @Test
    fun nonExecutableFileDoesNotSatisfyWhich() {
        val root = rootfs()
        val file = File(root, "usr/bin/nmap")
        file.writeText("not a program")
        file.setExecutable(false, false)
        assertEquals(
            HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, pkg("nmap", "which nmap"))
        )
    }

    @Test
    fun smartWrapperAloneIsNotInstalled() {
        val root = rootfs()
        execFile(
            root, "/usr/local/bin/git",
            "#!/bin/bash\n# anlix-smart-wrapper: git git\necho installing\n"
        )
        assertEquals(
            HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, pkg("git", "which git"))
        )
        // The explicit path-test shape must not be fooled either.
        assertEquals(
            HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, pkg("git", "command -v git || test -x /usr/local/bin/git"))
        )
    }

    @Test
    fun smartWrapperWithRealBinaryBehindItIsInstalled() {
        val root = rootfs()
        execFile(
            root, "/usr/local/bin/git",
            "#!/bin/bash\necho \"'git' is not installed yet. Installing git...\"\n"
        )
        execFile(root, "/usr/bin/git")
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("git", "which git"))
        )
    }

    @Test
    fun legitimateLocalBinInstallCounts() {
        val root = rootfs()
        execFile(root, "/usr/local/bin/subfinder")
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(
                root,
                pkg("subfinder", "which subfinder || test -f /home/ubuntu/go/bin/subfinder")
            )
        )
    }

    @Test
    fun absoluteSymlinkIsResolvedInsideRootfsNotOnHost() {
        val root = rootfs()
        execFile(root, "/usr/bin/realtool")
        Files.createSymbolicLink(
            File(root, "usr/local/bin/realtool").toPath(),
            File("/usr/bin/realtool").toPath()
        )
        // /usr/bin/realtool does not exist on the test host; it only exists
        // inside the fake rootfs, so INSTALLED proves re-rooting worked.
        assertFalse(File("/usr/bin/realtool").exists())
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("realtool", "test -x /usr/local/bin/realtool"))
        )
    }

    @Test
    fun danglingAbsoluteSymlinkIsNotInstalled() {
        val root = rootfs()
        Files.createSymbolicLink(
            File(root, "usr/bin/ghost").toPath(),
            File("/usr/bin/ghost-target").toPath()
        )
        assertEquals(
            HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, pkg("ghost", "which ghost"))
        )
    }

    @Test
    fun pythonModuleFoundInCondaEnvSitePackages() {
        val root = rootfs()
        File(root, "home/ubuntu/miniforge3/envs/ml/lib/python3.11/site-packages/numpy")
            .mkdirs()
        File(root, "usr/local/lib/python3.12/dist-packages/requests").mkdirs()
        File(root, "usr/lib/python3/dist-packages/six.py").apply {
            parentFile?.mkdirs(); writeText("")
        }
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(
                root,
                pkg("numpy", "python3 -c 'import numpy' 2>/dev/null || " +
                    "([ -x /home/ubuntu/miniforge3/bin/python ] && " +
                    "/home/ubuntu/miniforge3/bin/python -c 'import numpy' 2>/dev/null)")
            )
        )
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("requests", "python3 -c 'import requests' 2>/dev/null"))
        )
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("six", "python3 -c 'import six'"))
        )
        assertEquals(
            HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, pkg("pandas", "python3 -c 'import pandas' 2>/dev/null"))
        )
    }

    @Test
    fun extensionModuleAndDistInfoNamesAreRecognised() {
        val root = rootfs()
        val site = File(root, "usr/local/lib/python3.12/dist-packages")
        site.mkdirs()
        File(site, "cv2.cpython-312-aarch64-linux-gnu.so").writeText("")
        File(site, "yt_dlp-2024.1.dist-info").mkdirs()
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("opencv-python", "python3 -c 'import cv2'"))
        )
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("yt-dlp", "python3 -c 'import yt_dlp'"))
        )
    }

    @Test
    fun dpkgStatusDecidesDpkgProbeAndSimpleAptInstalls() {
        val root = rootfs()
        val status = File(root, "var/lib/dpkg/status")
        status.parentFile?.mkdirs()
        status.writeText(
            """
            Package: python3-full
            Status: install ok installed
            Version: 3.12.1

            Package: removed-tool
            Status: deinstall ok config-files
            Version: 1.0

            Package: nmap
            Status: install ok installed
            Version: 7.94
            """.trimIndent()
        )
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(
                root,
                pkg(
                    "python3-full",
                    "dpkg-query -W -f='\${Status}' python3-full 2>/dev/null | " +
                        "grep -q 'install ok installed'"
                )
            )
        )
        // Binary missing but dpkg says the apt target is installed.
        val aptInstall = "sudo apt-get install -y nmap || " +
            "((sudo apt-get update || true) && sudo apt-get install -y nmap)"
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("nmap", "which nmap", install = aptInstall))
        )
        // config-files state is not installed.
        val removedInstall = "sudo apt-get install -y removed-tool || " +
            "((sudo apt-get update || true) && sudo apt-get install -y removed-tool)"
        assertEquals(
            HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, pkg("removed-tool", "which removed-tool", install = removedInstall))
        )
    }

    @Test
    fun andOrExpressionsFollowShellLogic() {
        val root = rootfs()
        execFile(root, "/usr/bin/make")
        assertEquals(
            HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, pkg("build", "which make && which gcc"))
        )
        execFile(root, "/usr/bin/gcc")
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("build", "which make && which gcc"))
        )
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("nc", "which nc || which netcat || which make"))
        )
    }

    @Test
    fun undecidableVersionProbeIsUnknownAndKeepsCache() {
        val root = rootfs()
        execFile(root, "/usr/local/bin/node")
        val node = pkg(
            "nodejs",
            "node -e 'process.exit(parseInt(process.versions.node, 10) >= 22 ? 0 : 1)' 2>/dev/null"
        )
        val result = HostInstalledChecker.scan(root, listOf(node))
        assertEquals(HostInstalledChecker.Verdict.UNKNOWN, result.verdicts["nodejs"])
        assertTrue("nodejs" in result.installedIds(setOf("nodejs")))
        assertFalse("nodejs" in result.installedIds(emptySet()))
    }

    @Test
    fun nodeAbsentIsNotInstalledAndNvmVersionCounts() {
        val root = rootfs()
        val node = pkg(
            "nodejs",
            "node -e 'process.exit(parseInt(process.versions.node, 10) >= 22 ? 0 : 1)' 2>/dev/null"
        )
        assertEquals(
            HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, node)
        )
        File(root, "home/ubuntu/.nvm/versions/node/v22.11.0/bin").mkdirs()
        execFile(root, "/home/ubuntu/.nvm/versions/node/v22.11.0/bin/node")
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, node)
        )
    }

    @Test
    fun javaVersionFromJvmDirAndUnknownOtherwise() {
        val root = rootfs()
        execFile(root, "/usr/bin/javac")
        execFile(root, "/usr/bin/java")
        val jdk21 = pkg("openjdk-21", "which javac && java -version 2>&1 | grep -q '21'")
        assertEquals(HostInstalledChecker.Verdict.UNKNOWN, verdict(root, jdk21))
        File(root, "usr/lib/jvm/java-21-openjdk-arm64").mkdirs()
        assertEquals(HostInstalledChecker.Verdict.INSTALLED, verdict(root, jdk21))
    }

    @Test
    fun npmPrefixProbeFindsKnownPrefixAndIsUnknownOtherwise() {
        val root = rootfs()
        val yarn = pkg(
            "yarn",
            "command -v yarn || [ -f \"\$(npm config get prefix 2>/dev/null)/bin/yarn\" ]"
        )
        assertEquals(HostInstalledChecker.Verdict.UNKNOWN, verdict(root, yarn))
        execFile(root, "/home/ubuntu/.npm-global/bin/yarn")
        assertEquals(HostInstalledChecker.Verdict.INSTALLED, verdict(root, yarn))
    }

    @Test
    fun jupyterlabCountsWithEitherModule() {
        val root = rootfs()
        File(root, "usr/local/lib/python3.12/dist-packages/notebook").mkdirs()
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("jupyterlab", "python3 -c 'import notebook'"))
        )
    }

    @Test
    fun wholeCatalogIsHostDecidableOnEmptyRootfs() {
        // Regression guard: every catalog check command must parse into a
        // host-side verdict on an empty rootfs (no UNKNOWNs): a check the
        // host cannot decide would silently freeze at its cached value.
        val root = rootfs()
        val catalog = PackageRepository.getCuratedPackages()
        assertTrue(catalog.size >= 385)
        val result = HostInstalledChecker.scan(root, catalog)
        assertTrue(result.rootfsPresent)
        assertEquals(emptySet<String>(), result.unknownIds.toSet())
    }

    @Test
    fun lsGlobCheckDecidesArduinoCorePresence() {
        val root = rootfs()
        val check = "ls /home/ubuntu/.arduino15/packages/esp32/hardware/esp32/*/boards.txt >/dev/null 2>&1"
        assertEquals(
            HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, pkg("esp32-arduino-core", check))
        )
        val boards = File(
            root,
            "home/ubuntu/.arduino15/packages/esp32/hardware/esp32/3.3.0/boards.txt"
        )
        boards.parentFile.mkdirs()
        boards.writeText("esp32.name=ESP32")
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("esp32-arduino-core", check))
        )
    }

    @Test
    fun npmNativeBinaryVersionChecksAreHostDecidable() {
        // 2026-12-21: claude/opencode were dangling .l2s symlinks. Their
        // catalog checks now run `<bin> --version` guest-side; host-side
        // the same check must still decide (never UNKNOWN/frozen), with a
        // dangling symlink reading NOT_INSTALLED and a real executable
        // reading INSTALLED.
        val root = rootfs()
        val catalog = PackageRepository.getCuratedPackages()
        fun catalogPkg(id: String) = catalog.first { it.id == id }

        assertEquals(HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, catalogPkg("claude-code")))
        assertEquals(HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, catalogPkg("opencode")))
        assertEquals(HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, catalogPkg("pnpm")))
        assertEquals(HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, catalogPkg("typescript")))

        // Dangling symlink chain like the phone finding:
        // ~/.local/bin/claude -> ../lib/node_modules/.../bin/claude.exe
        // -> .l2s.claude0001 (missing).
        val claudeExeDir = File(
            root,
            "home/ubuntu/.local/lib/node_modules/@anthropic-ai/claude-code/bin"
        )
        claudeExeDir.mkdirs()
        Files.createSymbolicLink(
            File(claudeExeDir, "claude.exe").toPath(),
            File(".l2s.claude0001").toPath()
        )
        val localBin = File(root, "home/ubuntu/.local/bin")
        localBin.mkdirs()
        Files.createSymbolicLink(
            File(localBin, "claude").toPath(),
            File("../lib/node_modules/@anthropic-ai/claude-code/bin/claude.exe").toPath()
        )
        assertEquals(HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, catalogPkg("claude-code")))

        // Materialized real binary at the end of the chain.
        File(claudeExeDir, "claude.exe").delete()
        execFile(
            root,
            "/home/ubuntu/.local/lib/node_modules/@anthropic-ai/claude-code/bin/claude.exe"
        )
        assertEquals(HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, catalogPkg("claude-code")))

        // opencode pointing at the interpreter is not opencode, even
        // though the interpreter itself is a real executable.
        execFile(root, "/usr/local/bin/interpreter")
        Files.createSymbolicLink(
            File(root, "usr/local/bin/opencode").toPath(),
            File("/usr/local/bin/interpreter").toPath()
        )
        assertEquals(HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, catalogPkg("opencode")))
        File(root, "usr/local/bin/opencode").delete()
        execFile(root, "/home/ubuntu/.local/bin/opencode")
        assertEquals(HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, catalogPkg("opencode")))

        execFile(root, "/usr/local/bin/pnpm")
        assertEquals(HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, catalogPkg("pnpm")))
        execFile(root, "/usr/local/bin/tsc")
        assertEquals(HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, catalogPkg("typescript")))
    }

    @Test
    fun missingRootfsIsUnknownNotWiped() {
        val root = temp.newFolder("empty")
        val result = HostInstalledChecker.scan(root, listOf(pkg("nmap", "which nmap")))
        assertFalse(result.rootfsPresent)
        assertEquals(HostInstalledChecker.Verdict.UNKNOWN, result.verdicts["nmap"])
        assertTrue("nmap" in result.installedIds(setOf("nmap")))
    }

    // ── pandas incident 2026-12-22: apt copy broken under numpy 2 ──────

    private fun pythonDist(
        root: File, guestDir: String, module: String, distInfo: String
    ) {
        File(root, "$guestDir/$module").mkdirs()
        File(root, "$guestDir/$distInfo").mkdirs()
    }

    @Test
    fun aptPandasBrokenUnderNumpy2IsNotInstalled() {
        val root = rootfs()
        // apt pandas 2.1.4 in dist-packages, pip numpy 2.5.5 in /usr/local
        // shadowing it: present on disk, import dies -> NOT installed, so
        // the Install button offers the repair path.
        pythonDist(root, "usr/lib/python3/dist-packages", "pandas",
            "pandas-2.1.4.dist-info")
        pythonDist(root, "usr/local/lib/python3.12/dist-packages", "numpy",
            "numpy-2.5.5.dist-info")
        assertEquals(
            HostInstalledChecker.Verdict.NOT_INSTALLED,
            verdict(root, pkg("pandas", "python3 -c 'import pandas'"))
        )
    }

    @Test
    fun pipPandasNewerUnderNumpy2IsInstalled() {
        val root = rootfs()
        // Externally installed (terminal/Bridge) pip pandas 3.1.2.
        pythonDist(root, "usr/local/lib/python3.12/dist-packages", "pandas",
            "pandas-3.1.2.dist-info")
        pythonDist(root, "usr/local/lib/python3.12/dist-packages", "numpy",
            "numpy-2.5.5.dist-info")
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("pandas", "python3 -c 'import pandas'"))
        )
    }

    @Test
    fun aptPandasWithAptNumpy1IsInstalled() {
        val root = rootfs()
        pythonDist(root, "usr/lib/python3/dist-packages", "pandas",
            "pandas-2.1.4.dist-info")
        pythonDist(root, "usr/lib/python3/dist-packages", "numpy",
            "numpy-1.26.4.dist-info")
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("pandas", "python3 -c 'import pandas'"))
        )
    }

    @Test
    fun condaSklearnNewerCountsDespiteBrokenAptCopy() {
        val root = rootfs()
        pythonDist(root, "usr/lib/python3/dist-packages", "sklearn",
            "scikit_learn-1.3.2.dist-info")
        pythonDist(root, "usr/local/lib/python3.12/dist-packages", "numpy",
            "numpy-2.5.5.dist-info")
        pythonDist(root, "home/ubuntu/miniforge3/lib/python3.13/site-packages",
            "sklearn", "scikit_learn-1.10.0.dist-info")
        pythonDist(root, "home/ubuntu/miniforge3/lib/python3.13/site-packages",
            "numpy", "numpy-2.5.5.dist-info")
        assertEquals(
            HostInstalledChecker.Verdict.INSTALLED,
            verdict(root, pkg("scikit-learn", "python3 -c 'import sklearn'"))
        )
    }

    @Test
    fun fingerprintChangesOnExternalInstall() {
        val root = rootfs()
        val before = HostInstalledChecker.fingerprint(root)
        pythonDist(root, "usr/local/lib/python3.12/dist-packages", "pandas",
            "pandas-3.1.2.dist-info")
        val after = HostInstalledChecker.fingerprint(root)
        assertFalse("external pip install must invalidate the TTL cache",
            before == after)
        assertEquals(after, HostInstalledChecker.fingerprint(root))
    }
}
