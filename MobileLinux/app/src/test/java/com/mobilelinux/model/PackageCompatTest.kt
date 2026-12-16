package com.mobilelinux.model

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
}
