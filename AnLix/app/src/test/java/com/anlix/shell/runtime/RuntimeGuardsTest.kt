package com.anlix.shell.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeGuardsTest {

    // A5: chroot quoting must survive quotes/spaces and never inject.
    @Test
    fun chrootScriptQuotesCommandAndWorkingDir() {
        val script = RuntimeGuards.buildChrootScript(
            rootfsPath = "/data/root fs",
            volumesPath = "/data/volumes",
            sdcardPath = "/sdcard",
            guestEnvForSh = "HOME=/home/ubuntu",
            workingDir = "/home/ubuntu/my project",
            execCmd = "echo 'hi'; rm -rf /"
        )
        // The whole guest command is one single-quoted bash -c argument,
        // with its own single quotes escaped POSIX-style.
        assertTrue(script.contains("""/usr/bin/bash -c 'cd '\''/home/ubuntu/my project'\'' && echo '\''hi'\''; rm -rf /'"""))
        // Rootfs path with a space stays quoted everywhere it is used.
        assertTrue(script.contains("chroot '/data/root fs'"))
        // Mounts are idempotent and /dev/pts is bound.
        assertTrue(script.contains("mountpoint -q"))
        assertTrue(script.contains("/dev/pts"))
    }

    @Test
    fun chrootScriptInteractiveShell() {
        val script = RuntimeGuards.buildChrootScript(
            rootfsPath = "/data/rootfs",
            volumesPath = "/data/volumes",
            sdcardPath = "/sdcard",
            guestEnvForSh = "HOME=/home/ubuntu",
            workingDir = "/home/ubuntu",
            execCmd = null
        )
        assertTrue(script.contains("exec /bin/bash /usr/local/bin/anlix-shell.sh"))
        assertFalse(script.contains("DEBIAN_FRONTEND"))
    }

    // A14 / chain 4: conda uninstall must not delete the PATH line.
    @Test
    fun stripCondaKeepsPathWithoutCondaEntries() {
        val rc = """
            export PATH="/home/ubuntu/.local/bin:/home/ubuntu/miniforge3/bin:/home/ubuntu/miniforge3/condabin:/root/miniconda3/bin:/usr/local/bin:/usr/bin:/bin"
            alias ll='ls -la'
            # >>> conda initialize >>>
            export PATH="/home/ubuntu/miniforge3/bin:${'$'}PATH"
            # <<< conda initialize <<<
        """.trimIndent()
        val out = RuntimeGuards.stripCondaFromRc(rc)
        assertTrue(out.contains("""export PATH="/home/ubuntu/.local/bin:/usr/local/bin:/usr/bin:/bin""""))
        assertTrue(out.contains("alias ll='ls -la'"))
        assertFalse(out.contains("miniforge3"))
        assertFalse(out.contains("conda initialize"))
    }

    @Test
    fun stripCondaPathEntriesHandlesUnquotedAndAllConda() {
        assertEquals(
            "export PATH=/usr/bin:/bin:\$PATH",
            RuntimeGuards.stripCondaPathEntries("export PATH=/home/ubuntu/miniforge3/bin:/usr/bin:/bin:\$PATH")
        )
        assertNull(
            RuntimeGuards.stripCondaPathEntries("export PATH=\"/home/ubuntu/miniforge3/bin\"")
        )
        assertNull(RuntimeGuards.stripCondaPathEntries("alias conda='/home/ubuntu/miniforge3/bin/conda'"))
    }

    // A13: hosts merge keeps custom lines, one canonical hostname.
    @Test
    fun mergeHostsPreservesCustomEntries() {
        val merged = RuntimeGuards.mergeHosts(
            "127.0.0.1 localhost\n127.0.1.1 ubuntu\n192.168.1.5 myprinter\n# my comment\n"
        )
        assertTrue(merged.contains("127.0.1.1 anlix"))
        assertTrue(merged.contains("192.168.1.5 myprinter"))
        assertTrue(merged.contains("# my comment"))
        // No stale duplicate loopback line from the old writers.
        assertEquals(1, merged.lines().count { it.startsWith("127.0.0.1 ") })
    }

    @Test
    fun canonicalAptConfKeepsSandboxAndLanguages() {
        assertTrue(RuntimeGuards.APT_CONF_99ANLIX.contains("APT::Sandbox::User \"root\";"))
        assertTrue(RuntimeGuards.APT_CONF_99ANLIX.contains("Acquire::Languages \"none\";"))
        assertTrue(RuntimeGuards.PIP_CONF.contains("prefer-binary = true"))
    }

    // A20 / chain 1: smart wrappers are recognisable as not-installed.
    @Test
    fun smartWrapperMarkerIsDetected() {
        val wrapper = "#!/bin/bash\n" + RuntimeGuards.smartWrapperHeader("git", "git") + "echo hi\n"
        assertTrue(RuntimeGuards.isSmartWrapperContent(wrapper))
        assertFalse(RuntimeGuards.isSmartWrapperContent("#!/bin/bash\necho real git\n"))
    }

    // A19: output is bounded, tail kept.
    @Test
    fun boundedAppendKeepsTail() {
        assertEquals("cdef", RuntimeGuards.boundedAppend("ab", "cdef", 4))
        assertEquals("abcdef", RuntimeGuards.boundedAppend("ab", "cdef", 100))
        assertEquals("", RuntimeGuards.boundedAppend("ab", "cdef", 0))
    }

    // A10: sha256 file parsing + extraction verdict.
    @Test
    fun parseSha256FileFindsEntry() {
        val hash = "a".repeat(64)
        val content = "$hash  ubuntu-24.04-arm64-minimal.tar.xz\n"
        assertEquals(hash, RuntimeGuards.parseSha256File(content, "ubuntu-24.04-arm64-minimal.tar.xz"))
        assertNull(RuntimeGuards.parseSha256File(content, "other.tar.xz"))
        assertNull(RuntimeGuards.parseSha256File("not a hash  file", "file"))
    }

    @Test
    fun extractionVerdictRejectsCriticalAndMassFailures() {
        assertTrue(RuntimeGuards.extractionAcceptable(0, 35000, false))
        assertTrue(RuntimeGuards.extractionAcceptable(10, 35000, false))
        assertFalse(RuntimeGuards.extractionAcceptable(1, 35000, true))
        assertFalse(RuntimeGuards.extractionAcceptable(1000, 35000, false))
        assertFalse(RuntimeGuards.extractionAcceptable(0, 0, false))
        assertTrue(RuntimeGuards.isCriticalRootfsPath("usr/bin/bash"))
        assertFalse(RuntimeGuards.isCriticalRootfsPath("usr/share/doc/readme"))
    }

    // A17: token validation + config carries the token, never empty auth.
    @Test
    fun jupyterConfigCarriesToken() {
        val token = "0123456789abcdef".repeat(4)
        assertTrue(RuntimeGuards.isValidJupyterToken(token))
        assertFalse(RuntimeGuards.isValidJupyterToken(""))
        assertFalse(RuntimeGuards.isValidJupyterToken("'; rm -rf / #"))
        val config = RuntimeGuards.jupyterConfigContent(token)
        assertTrue(config.contains("c.ServerApp.token = '$token'"))
        assertFalse(config.contains("token = ''"))
        assertTrue(RuntimeGuards.isValidVncPassword("Ab3dEf7h"))
        assertFalse(RuntimeGuards.isValidVncPassword("short"))
        assertFalse(RuntimeGuards.isValidVncPassword("has space"))
    }

    @Test
    fun packageWriterDetectionCoversWritersNotProbes() {
        assertTrue(RuntimeGuards.isPackageWriterCommand("sudo apt-get install -y curl"))
        assertTrue(RuntimeGuards.isPackageWriterCommand("dpkg --configure -a"))
        assertTrue(RuntimeGuards.isPackageWriterCommand("pip install requests"))
        assertTrue(RuntimeGuards.isPackageWriterCommand("python3 -m pip install numpy"))
        assertTrue(RuntimeGuards.isPackageWriterCommand("npm install -g typescript"))
        assertTrue(RuntimeGuards.isPackageWriterCommand("conda install -y scipy"))
        assertFalse(RuntimeGuards.isPackageWriterCommand("pip show requests"))
        assertFalse(RuntimeGuards.isPackageWriterCommand("dpkg-query -W curl"))
        assertFalse(RuntimeGuards.isPackageWriterCommand("command -v git"))
        assertFalse(RuntimeGuards.isPackageWriterCommand("npm list -g --depth=0"))
    }

    // Crash round 2: governed apt/pip/conda config, single canonical copy.
    @Test
    fun governedConfigContents() {
        val apt = RuntimeGuards.APT_CONF_99ANLIX
        assertTrue(apt.contains("Acquire::Queue-Mode \"access\";"))
        assertTrue(apt.contains("Acquire::Retries \"2\";"))
        assertTrue(apt.contains("Acquire::http::Timeout \"30\";"))
        assertTrue(apt.contains("Acquire::https::Timeout \"30\";"))
        // No global Install-Recommends=false: LibreOffice/Evince/Firefox
        // catalog entries rely on Recommends (see RuntimeGuards comment).
        assertFalse(apt.contains("APT::Install-Recommends"))

        val pip = RuntimeGuards.PIP_CONF
        assertTrue(pip.contains("cache-dir = /home/ubuntu/.cache/pip"))
        assertTrue(pip.contains("disable-pip-version-check = true"))
        assertTrue(pip.contains("timeout = 60"))
        assertTrue(pip.contains("retries = 3"))

        val condarc = RuntimeGuards.CONDARC
        assertTrue(condarc.contains("always_copy: true"))
        assertTrue(condarc.contains("auto_activate_base: true"))
        assertTrue(condarc.contains("auto_update_conda: false"))
    }

    @Test
    fun packageWriterDetectionCoversAnlixInstallers() {
        // The catalog's primary Python path matched no writer pattern
        // before round 2, so heavy installs were never serialised.
        assertTrue(
            RuntimeGuards.isPackageWriterCommand(
                "/usr/local/bin/pkg-install-python torch - torch"
            )
        )
        assertTrue(RuntimeGuards.isPackageWriterCommand("/usr/local/bin/pkg-install curl"))
        assertTrue(RuntimeGuards.isPackageWriterCommand("/usr/local/bin/install-conda"))
        assertTrue(RuntimeGuards.isPackageWriterCommand("/usr/local/bin/install-jupyter"))
        assertTrue(
            RuntimeGuards.isPackageWriterCommand(
                "/usr/local/bin/pkg-uninstall-python numpy python3-numpy numpy"
            )
        )
        // Read-only check stays a probe.
        assertFalse(
            RuntimeGuards.isPackageWriterCommand("/usr/local/bin/pkg-check-python torch")
        )
    }

    @Test
    fun governorEnvPrefixExportsQuotedValues() {
        val plan = com.anlix.shell.model.InstallGovernor.plan(
            "torch", "PyTorch", null, null,
            cores = 8, availMemMb = 4096, freeBytes = 0
        )
        val prefix = RuntimeGuards.governorEnvPrefix(plan)
        assertTrue(prefix.startsWith("export "))
        assertTrue(prefix.endsWith("; "))
        assertTrue(prefix.contains("ANLIX_GOV_SINGLE_ENV=1"))
        assertTrue(prefix.contains("PIP_CACHE_DIR=/home/ubuntu/.cache/pip"))
        assertTrue(prefix.contains("OMP_NUM_THREADS="))
        assertEquals("", RuntimeGuards.governorEnvPrefix(emptyMap()))
        // A hostile value cannot break out of the export.
        val hostile = RuntimeGuards.governorEnvPrefix(mapOf("X" to "a'; rm -rf / #"))
        assertTrue(hostile.contains("'a'\\''; rm -rf / #'"))
    }

    @Test
    fun descendantPidsWalksProcTree() {
        fun stat(pid: Long, ppid: Long, comm: String = "proc") =
            "$pid ($comm) S $ppid 0 0"
        val stats = mapOf(
            10L to stat(10, 1, "proot"),
            11L to stat(11, 10, "bash"),
            12L to stat(12, 11, "apt-get"),
            13L to stat(13, 12, "dpkg (worker)"),
            20L to stat(20, 1, "other")
        )
        assertEquals(
            setOf(11, 12, 13),
            RuntimeGuards.descendantPids(10, stats).toSet()
        )
        assertEquals(emptyList<Int>(), RuntimeGuards.descendantPids(99, stats))
    }
}
