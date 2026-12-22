package com.anlix.shell.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageCompatTest {

    @Test
    fun wrapperGuardIsNotParsedAsAnInvocation() {
        val command = "if [ -x /usr/local/bin/pkg-install-python ]; then " +
            "/usr/local/bin/pkg-install-python sherlock-project - sherlock_project; fi"
        val invocations = PackageCompat.parsePkgInstallPythonInvocations(command)
        assertEquals(1, invocations.size)
        assertEquals("sherlock-project", invocations[0].pipPackage)
        assertNull(invocations[0].aptPackage)
        assertEquals("sherlock_project", invocations[0].moduleName)
    }

    @Test
    fun everyWrapperInvocationIsReadForMultiCommandEntries() {
        val command = "/usr/local/bin/pkg-install-python fastapi - fastapi; " +
            "/usr/local/bin/pkg-install-python uvicorn - uvicorn"
        val invocations = PackageCompat.parsePkgInstallPythonInvocations(command)
        assertEquals(listOf("fastapi", "uvicorn"), invocations.map { it.pipPackage })
        assertEquals(listOf("fastapi", "uvicorn"), invocations.map { it.moduleName })
    }

    @Test
    fun missingModuleFallsBackToAliases() {
        val invocations = PackageCompat.parsePkgInstallPythonInvocations(
            "/usr/local/bin/pkg-install-python opencv-python-headless"
        )
        assertEquals(1, invocations.size)
        assertEquals("cv2", invocations[0].moduleName)
        assertNull(invocations[0].aptPackage)
    }

    @Test
    fun moduleAliasesCoverKnownMismatches() {
        assertEquals("cv2", PackageCompat.moduleFor("opencv-python-headless"))
        assertEquals("sklearn", PackageCompat.moduleFor("scikit-learn"))
        assertEquals("PIL", PackageCompat.moduleFor("Pillow"))
        assertEquals("bs4", PackageCompat.moduleFor("beautifulsoup4"))
        assertEquals("yaml", PackageCompat.moduleFor("PyYAML"))
        assertEquals("sherlock_project", PackageCompat.moduleFor("sherlock-project"))
        assertEquals("hashid", PackageCompat.moduleFor("hashID"))
        assertEquals("speedtest", PackageCompat.moduleFor("speedtest-cli"))
        assertEquals("whisper", PackageCompat.moduleFor("openai-whisper"))
        assertEquals("faiss", PackageCompat.moduleFor("faiss-cpu"))
        assertEquals("ai_edge_litert", PackageCompat.moduleFor("ai-edge-litert"))
        assertEquals("yt_dlp", PackageCompat.moduleFor("yt-dlp"))
        assertEquals("some_pkg", PackageCompat.moduleFor("some-pkg"))
    }

    @Test
    fun simpleAptShapesNormalizeOnlyWhenThereIsNoThirdFallback() {
        assertEquals(
            "nmap",
            PackageCompat.normalizeSimpleApt(
                "sudo apt-get install -y nmap || ((sudo apt-get update || true) && sudo apt-get install -y nmap)"
            )
        )
        assertEquals(
            "python3-full python3-pip python3-dev",
            PackageCompat.normalizeSimpleApt(
                "sudo apt-get install -y python3-full python3-pip python3-dev || ((sudo apt-get update || true) && sudo apt-get install -y python3-full python3-pip python3-dev)"
            )
        )
        assertNull(
            PackageCompat.normalizeSimpleApt(
                "sudo apt-get install -y nuclei || ((sudo apt-get update || true) && sudo apt-get install -y nuclei) || " +
                    "((sudo apt-get install -y golang-go) && go install github.com/projectdiscovery/nuclei/v3/cmd/nuclei@latest)"
            )
        )
    }

    @Test
    fun npmAndGemParsersIgnoreFlagsAndTrailers() {
        assertEquals(
            listOf("yarn", "typescript"),
            PackageCompat.parseNpmGlobalPackages("sudo npm install -g yarn typescript; command -v tsc || true")
        )
        assertEquals("zsteg", PackageCompat.parseGemName("sudo gem install --no-document zsteg"))
        assertEquals("wpscan", PackageCompat.parseGemName("sudo gem install --no-document wpscan"))
    }

    @Test
    fun aptTargetsStopAtShellTrailers() {
        assertEquals(
            listOf("nodejs"),
            PackageCompat.parseAptInstallTargets(
                "(curl -fsSL https://deb.nodesource.com/setup_22.x | sudo -E bash -) && " +
                    "sudo apt-get install -y nodejs; fi) && sudo npm install -g yarn"
            )
        )
    }

    @Test
    fun protectedPackagesAreGuarded() {
        assertEquals(18, PackageCompat.PROTECTED_IDS.size)
        assertTrue(PackageCompat.isProtected("curl"))
        assertTrue(PackageCompat.isProtected("python3-full"))
        assertFalse(PackageCompat.isProtected("nmap"))
    }

    @Test
    fun debianFrontendPrefixStillNormalizes() {
        assertEquals(
            "tshark",
            PackageCompat.normalizeSimpleApt(
                "DEBIAN_FRONTEND=noninteractive sudo apt-get install -y tshark || " +
                    "((sudo apt-get update || true) && DEBIAN_FRONTEND=noninteractive sudo apt-get install -y tshark)"
            )
        )
    }

    @Test
    fun checkCommandsIgnoreSmartWrappers() {
        assertEquals(
            "anlix_real_cmd git",
            PackageCompat.realCommandCheck("which git")
        )
        assertEquals(
            "anlix_real_cmd sherlock || anlix_real_cmd sherlock-project",
            PackageCompat.realCommandCheck("command -v sherlock || command -v sherlock-project")
        )
        val wrapped = PackageCompat.wrapCheckCommand("which git")
        assertTrue(wrapped.startsWith("anlix_real_cmd()"))
        assertTrue(wrapped.contains("is not installed yet. Installing"))
        assertTrue(wrapped.endsWith("anlix_real_cmd git"))
        // Non-probe commands are untouched.
        assertEquals("test -x /usr/bin/vlc", PackageCompat.realCommandCheck("test -x /usr/bin/vlc"))
        // Marker must match RuntimeGuards' header and the batch script.
        assertTrue(wrapped.contains("anlix-smart-wrapper:"))
    }

    @Test
    fun installGateRequiresExitZeroAndCheckPass() {
        assertEquals(PackageCompat.InstallGate.SUCCESS, PackageCompat.installGate(0, 0))
        assertEquals(PackageCompat.InstallGate.CHECK_FAILED, PackageCompat.installGate(0, 1))
        // Timeout with a passing check is not success.
        assertEquals(
            PackageCompat.InstallGate.INSTALLER_FAILED_BUT_PRESENT,
            PackageCompat.installGate(-2, 0)
        )
        assertEquals(
            PackageCompat.InstallGate.INSTALLER_FAILED_BUT_PRESENT,
            PackageCompat.installGate(100, 0)
        )
        assertEquals(PackageCompat.InstallGate.FAILED, PackageCompat.installGate(-2, 1))
        assertEquals(PackageCompat.InstallGate.SPAWN_FAILED, PackageCompat.installGate(-1, null))
        assertEquals(PackageCompat.InstallGate.CANCELLED, PackageCompat.installGate(-3, null))
        // A check that never answered cannot make an install succeed.
        assertEquals(PackageCompat.InstallGate.CHECK_FAILED, PackageCompat.installGate(0, -2))
    }

    @Test
    fun uninstallGateRequiresPurgeZeroAndCheckFail() {
        assertEquals(PackageCompat.UninstallGate.SUCCESS, PackageCompat.uninstallGate(0, 1))
        assertEquals(PackageCompat.UninstallGate.STILL_PRESENT, PackageCompat.uninstallGate(0, 0))
        assertEquals(
            PackageCompat.UninstallGate.PURGE_FAILED_BUT_ABSENT,
            PackageCompat.uninstallGate(100, 1)
        )
        assertEquals(PackageCompat.UninstallGate.FAILED, PackageCompat.uninstallGate(100, 0))
        assertEquals(
            PackageCompat.UninstallGate.CHECK_INCONCLUSIVE,
            PackageCompat.uninstallGate(0, -2)
        )
        assertEquals(
            PackageCompat.UninstallGate.CHECK_INCONCLUSIVE,
            PackageCompat.uninstallGate(0, null)
        )
        assertEquals(PackageCompat.UninstallGate.SPAWN_FAILED, PackageCompat.uninstallGate(-1, null))
        assertEquals(PackageCompat.UninstallGate.CANCELLED, PackageCompat.uninstallGate(-3, null))
    }

    @Test
    fun queueAndStoragePreflightBoundaries() {
        assertTrue(PackageCompat.canEnqueueInstall(0))
        assertTrue(PackageCompat.canEnqueueInstall(PackageCompat.MAX_QUEUED_INSTALLS - 1))
        assertFalse(PackageCompat.canEnqueueInstall(PackageCompat.MAX_QUEUED_INSTALLS))
        assertEquals(
            PackageCompat.StorageDecision.STOP_TOO_LOW,
            PackageCompat.storageDecision(PackageCompat.STORAGE_STOP_BYTES - 1)
        )
        assertEquals(
            PackageCompat.StorageDecision.WARN_LOW,
            PackageCompat.storageDecision(PackageCompat.STORAGE_STOP_BYTES)
        )
        assertEquals(
            PackageCompat.StorageDecision.OK,
            PackageCompat.storageDecision(PackageCompat.STORAGE_WARN_BYTES)
        )
    }

    @Test
    fun aptLockTimeoutIsAddedAndRaised() {
        assertEquals(
            "sudo apt-get -o DPkg::Lock::Timeout=60 install -y nmap",
            PackageCompat.withAptLockTimeout("sudo apt-get install -y nmap", 60)
        )
        assertEquals(
            "sudo apt-get -o DPkg::Lock::Timeout=30 purge -y nmap",
            PackageCompat.withAptLockTimeout(
                "sudo apt-get -o DPkg::Lock::Timeout=10 purge -y nmap", 30
            )
        )
        // A larger existing timeout is kept, and nothing is duplicated.
        val command = "sudo apt-get -o DPkg::Lock::Timeout=120 install -y code"
        assertEquals(command, PackageCompat.withAptLockTimeout(command, 60))
    }

    @Test
    fun aptParsersUnderstandLockTimeoutShape() {
        assertEquals(
            "nmap",
            PackageCompat.normalizeSimpleApt(
                "sudo apt-get -o DPkg::Lock::Timeout=60 install -y nmap || " +
                    "((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && " +
                    "sudo apt-get -o DPkg::Lock::Timeout=60 install -y nmap)"
            )
        )
        assertEquals(
            listOf("nodejs"),
            PackageCompat.parseAptInstallTargets(
                "sudo apt-get -o DPkg::Lock::Timeout=60 install -y nodejs; fi"
            )
        )
    }

    @Test
    fun sharedToolchainsAreListed() {
        for (id in listOf(
            "nodejs", "npm", "ruby", "rust", "cargo",
            "openjdk-21", "openjdk-17", "openjdk-11", "build-essential"
        )) {
            assertTrue("$id must be a shared toolchain", PackageCompat.isSharedToolchain(id))
        }
        assertFalse(PackageCompat.isSharedToolchain("nmap"))
    }
}
