package com.mobilelinux.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageRepositoryTest {

    private val packages = PackageRepository.getCuratedPackages()

    @Test
    fun catalogEntriesHaveUniqueIdsAndRequiredCommands() {
        val ids = packages.map { it.id }
        assertEquals("duplicate catalog ids", ids.size, ids.toSet().size)
        for (pkg in packages) {
            assertTrue("blank id", pkg.id.isNotBlank())
            assertTrue("blank name for ${pkg.id}", pkg.name.isNotBlank())
            assertTrue("blank install command for ${pkg.id}", pkg.installCommand.isNotBlank())
            assertTrue("blank check command for ${pkg.id}", pkg.checkInstalledCommand.isNotBlank())
        }
    }

    @Test
    fun deadEntriesStayRemoved() {
        val ids = packages.map { it.id }.toSet()
        val dead = listOf("aircrack-ng", "fasm", "newsboat", "crackmapexec", "hash-identifier")
        for (id in dead) {
            assertFalse("$id is not arm64/upstream installable", id in ids)
        }
    }

    @Test
    fun protectedPackagesExistInCatalog() {
        val ids = packages.map { it.id }.toSet()
        for (id in PackageCompat.PROTECTED_IDS) {
            assertTrue("$id missing from catalog", id in ids)
        }
    }

    @Test
    fun pythonWrapperInvocationsAlwaysUseThreeExplicitArguments() {
        val invocationRegex = Regex("""/usr/local/bin/pkg-install-python\s+([^;|&]+)""")
        for (pkg in packages) {
            val rawInvocations = invocationRegex.findAll(pkg.installCommand)
                .map { it.groupValues[1].trim() }
                .filterNot { it.startsWith("]") }
                .toList()
            for (raw in rawInvocations) {
                val tokens = raw.split(Regex("""\s+""")).filter { it.isNotEmpty() }
                assertEquals(
                    "wrapper must be <pip> <apt|-> <module> in ${pkg.id}: $raw",
                    3,
                    tokens.size
                )
                val parsed = PackageCompat.parsePkgInstallPythonInvocations(
                    "/usr/local/bin/pkg-install-python $raw"
                )
                assertEquals("unparsable wrapper in ${pkg.id}: $raw", 1, parsed.size)
                val invocation = parsed.single()
                assertEquals(
                    "module mismatch for ${pkg.id}",
                    PackageCompat.moduleFor(invocation.pipPackage),
                    invocation.moduleName
                )
            }
        }
    }

    @Test
    fun pythonRuntimeCheckProbesAllInstallerEnvironments() {
        val pandas = packages.first { it.id == "pandas" }
        assertTrue(
            pandas.runtimeCheckCommand.startsWith("/usr/local/bin/pkg-check-python pandas")
        )
        assertTrue(pandas.runtimeCheckCommand.contains("|| ("))

        val fastapi = packages.first { it.id == "fastapi" }
        assertTrue(fastapi.runtimeCheckCommand.contains("/usr/local/bin/pkg-check-python fastapi"))
        assertTrue(fastapi.runtimeCheckCommand.contains("/usr/local/bin/pkg-check-python uvicorn"))

        val nmap = packages.first { it.id == "nmap" }
        assertEquals(nmap.checkInstalledCommand, nmap.runtimeCheckCommand)
    }

    @Test
    fun effectiveCommandUsesFastAptPathOnlyForSimpleShapes() {
        val nmap = packages.first { it.id == "nmap" }
        val effective = PackageRepository.getEffectiveInstallCommand(nmap)
        assertTrue(effective.startsWith("if [ -x /usr/local/bin/pkg-install ]"))
        assertTrue(effective.contains("/usr/local/bin/pkg-install nmap"))

        val nuclei = packages.first { it.id == "nuclei" }
        assertEquals(nuclei.installCommand, PackageRepository.getEffectiveInstallCommand(nuclei))
    }

    @Test
    fun manualInstallCommandCarriesPrerequisites() {
        val nmap = packages.first { it.id == "nmap" }
        val manual = PackageRepository.getManualInstallCommand(nmap)
        assertTrue(manual.contains("DEBIAN_FRONTEND=noninteractive"))
        assertTrue(manual.contains("/usr/sbin/policy-rc.d"))
        assertTrue(manual.contains("dpkg --configure -a"))
        assertTrue(manual.contains("/usr/local/bin/pkg-install nmap"))
        assertFalse(manual.contains("dpkg/updates"))
    }

    @Test
    fun npmAndGemEntriesBootstrapTheirToolchains() {
        for (pkg in packages) {
            if (pkg.installCommand.contains("npm install -g")) {
                assertTrue(
                    "${pkg.id} must bootstrap Node 22",
                    pkg.installCommand.contains("ensure-node")
                )
            }
            if (pkg.installCommand.contains("gem install")) {
                assertTrue(
                    "${pkg.id} must install gems without documentation prompts",
                    pkg.installCommand.contains("gem install --no-document")
                )
            }
        }
    }

    @Test
    fun python3FullUsesDpkgStatusCheck() {
        val pkg = packages.first { it.id == "python3-full" }
        assertTrue(pkg.checkInstalledCommand.contains("dpkg-query"))
        assertTrue(pkg.checkInstalledCommand.contains("install ok installed"))
    }

    @Test
    fun batchCheckUsesSingleFindSpecProbeAndExactMatching() {
        val script = PackageRepository.getFastBatchCheckScript()
        assertTrue(script.contains("/tmp/.anlix_py_check.py"))
        assertTrue(script.contains("importlib.util.find_spec"))
        assertTrue(script.contains("grep -Fxq \"PY:"))
        assertTrue(script.contains("type -P"))
        assertTrue(script.contains("miniconda"))
        assertTrue(script.contains("jupyterlab"))
        assertFalse(script.contains("tflite_runtime"))
        assertFalse(script.contains("== *\"PY:"))
        assertEquals(1, Regex("'notebook'").findAll(script).count())
    }

    /**
     * The Installed tab is built from the ids this script prints, so an id the
     * heredoc cannot carry (`:` splits the line) silently vanishes from the screen.
     */
    @Test
    fun everyCatalogIdIsReadableByTheBatchCheckScript() {
        val script = PackageRepository.getFastBatchCheckScript()
        val body = script.substringAfter("<< 'BATCH_EOF'\n").substringBefore("\nBATCH_EOF")
        val probed = body.lines().filter { it.isNotBlank() }.map { it.substringBefore(':') }

        assertEquals("one script line per catalog entry", packages.size, probed.size)
        assertEquals("batch check misses catalog ids", packages.map { it.id }.toSet(), probed.toSet())
        for (pkg in packages) {
            assertFalse("${pkg.id} would break the IFS=: read loop", pkg.id.contains(':'))
            assertFalse("${pkg.id} has whitespace in its id", pkg.id.any { it.isWhitespace() })
        }
    }

    @Test
    fun everyEntryHasMetadataAndProbesSomethingReal() {
        for (pkg in packages) {
            assertTrue("blank description for ${pkg.id}", pkg.description.isNotBlank())
            assertTrue("blank version for ${pkg.id}", pkg.version.isNotBlank())
            assertFalse("${pkg.id} must not be filed under ALL", pkg.category == PackageCategory.ALL)

            val check = pkg.checkInstalledCommand
            assertFalse("${pkg.id} has a trivially-true check", check.contains("|| true"))
            assertTrue(
                "${pkg.id} check does not probe: $check",
                listOf(
                    "command -v", "which ", "type -P", "dpkg-query", "dpkg -l", "test -x", "-x ",
                    "-f ", "-d ", "import ", "--version", "-version", "conda", "pip show", "pip3 show",
                    "npm ls", "gem list", "ls ", "pgrep", "grep", "python3 -m", "node -e"
                ).any { check.contains(it) }
            )
        }
    }

    /**
     * apt lists are empty until the guest has run apt-get update once, so an apt-only
     * install that does not retry after an update fails on a freshly booted system.
     */
    @Test
    fun aptOnlyInstallsRetryAfterAnUpdate() {
        for (pkg in packages.filterNot(::hasNonAptFallback)) {
            if (!pkg.installCommand.contains("apt-get install")) continue
            val retries = PackageCompat.normalizeSimpleApt(pkg.installCommand) != null ||
                pkg.installCommand.contains("apt-get update")
            assertTrue(
                "${pkg.id} must fall back to apt-get update: ${pkg.installCommand}",
                retries
            )
        }
    }

    /**
     * The uninstall gate re-runs the check command, so a purge that removes the wrong
     * package still reports success while the requested one stays on disk.
     */
    @Test
    fun everyUninstallCommandTargetsItsOwnPackage() {
        val removalVerbs = listOf("purge", "remove", "uninstall", "pkg-uninstall", "rm -rf", "rm -f", "conda remove")
        for (pkg in packages) {
            val uninstall = PackageRepository.getUninstallCommand(pkg)
            assertTrue("blank uninstall for ${pkg.id}", uninstall.isNotBlank())
            assertTrue(
                "${pkg.id} uninstall removes nothing: $uninstall",
                removalVerbs.any { uninstall.contains(it) }
            )
            val own = ownNamesOf(pkg)
            assertTrue(
                "${pkg.id} uninstall does not mention any of $own: $uninstall",
                own.any { uninstall.contains(it) }
            )
        }
    }

    /**
     * A deleted or renamed upstream is the one install failure that can be caught without a
     * device: every URL an install fetches is pinned here with the exact address that was
     * probed reachable against Ubuntu noble/arm64. Changing a source means re-probing it.
     */
    @Test
    fun networkFetchedInstallsStayOnVerifiedLiveSources() {
        for (pkg in packages) {
            for (raw in FETCH_URL.findAll(pkg.installCommand)) {
                val url = raw.value.trimEnd(',', ';', ':', '$')
                assertTrue(
                    "${pkg.id} fetches an unverified source: $url",
                    url in VERIFIED_FETCH_SOURCES
                )
            }
        }
    }

    /**
     * git clone refuses a non-empty target, so an install that failed mid-clone could never
     * be retried from the Error tab without manual shell surgery.
     */
    @Test
    fun sourceClonesStayRetryIdempotent() {
        for (pkg in packages) {
            val clone = CLONE_TARGET.find(pkg.installCommand) ?: continue
            val url = clone.groupValues[1]
            val target = clone.groupValues[2]
            assertTrue(
                "${pkg.id} must clear $target before cloning: ${pkg.installCommand}",
                pkg.installCommand.contains("rm -rf $target")
            )
            assertTrue("${pkg.id} clone url is not a repo: $url", url.endsWith(".git"))
        }
    }

    /** Names that must appear in an uninstall for it to be about this entry. */
    private fun ownNamesOf(pkg: LinuxPackage): Set<String> {
        val core = linkedSetOf<String>()
        core += pkg.id
        core += pkg.id.substringBefore('-')
        core += PackageCompat.parseAptInstallTargets(pkg.installCommand)
        core += PackageCompat.parsePkgInstallPythonInvocations(pkg.installCommand).map { it.pipPackage }
        core += PackageCompat.parseNpmGlobalPackages(pkg.installCommand)
        core += listOfNotNull(PackageCompat.parseGemName(pkg.installCommand))
        // Whatever the check command probes is, by definition, this package's own
        // binary or module name: `which firefox`, `/usr/bin/vlc`, `import sklearn`.
        val probed = PROBED_NAME.findAll(pkg.checkInstalledCommand)
            .map { it.value.substringAfterLast('/') }
            .filter { it.length > 2 && it !in CHECK_STOP_WORDS }
            .toSet()
        return core + probed
    }

    /** True when the entry can install without apt, so an unknown apt name is harmless. */
    private fun hasNonAptFallback(pkg: LinuxPackage): Boolean =
        NON_APT_FALLBACK.containsMatchIn(pkg.installCommand)

    private companion object {
        val FETCH_URL = Regex("""https?://[^\s"'()<>]+""")

        val CLONE_TARGET = Regex("""git clone\s+--depth\s+\d+\s+(\S+)\s+(\S+)""")

        // Every URL below was probed on 2026-11-02; repo/distro base paths answer 404 by
        // design and are reachable through their Release/Packages files instead.
        val VERIFIED_FETCH_SOURCES = setOf(
            "http://packages.linuxmint.com/pool/main/w/webapp-manager/webapp-manager_1.4.6_all.deb",
            "https://antigravity.google/cli/install.sh",
            "https://binaries.cockroachdb.com/cockroach-v23.2.3.linux-arm64.tgz",
            "https://bun.sh/install",
            "https://codeload.github.com/commixproject/commix/tar.gz/master",
            "https://codeload.github.com/commixproject/commix/tar.gz/refs/heads/master",
            "https://deb.nodesource.com/setup_22.x",
            "https://dl.grafana.com/oss/release/grafana-10.4.2.linux-arm64.tar.gz",
            "https://dl.k8s.io/release/",
            "https://dl.k8s.io/release/stable.txt",
            "https://download.mozilla.org/?product=firefox-latest&os=linux64&lang=en-US",
            "https://download.mozilla.org/?product=firefox-latest&os=linux64-aarch64&lang=en-US",
            "https://github.com/bootandy/dust/releases/download/v1.0.0/dust-v1.0.0-aarch64-unknown-linux-gnu.tar.gz",
            "https://github.com/conda-forge/miniforge/releases/latest/download/Miniforge3-Linux-aarch64.sh",
            "https://github.com/dalance/procs/releases/download/v0.14.12/procs-v0.14.12-aarch64-linux.zip",
            "https://github.com/derailed/k9s/releases/download/v0.32.4/k9s_Linux_arm64.tar.gz",
            "https://github.com/fastfetch-cli/fastfetch/releases/download/2.11.0/fastfetch-linux-aarch64.tar.gz",
            "https://github.com/grafana/k6/releases/download/v0.50.0/k6-v0.50.0-linux-arm64.tar.gz",
            "https://github.com/laramies/theHarvester/archive/refs/tags/4.9.2.tar.gz",
            "https://github.com/lgandx/Responder.git",
            "https://github.com/madwind76/HashPump.git",
            "https://github.com/pxb1988/dex2jar/releases/download/v2.4/dex-tools-v2.4.zip",
            "https://github.com/skylot/jadx/releases/download/v1.5.0/jadx-1.5.0.zip",
            "https://github.com/tsenart/vegeta/releases/download/v12.12.0/vegeta_12.12.0_linux_arm64.tar.gz",
            "https://install.meilisearch.com",
            "https://install.surrealdb.com",
            "https://julialang-s3.julialang.org/bin/linux/aarch64/1.10/julia-1.10.4-linux-aarch64.tar.gz",
            "https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x0ab215679c571d1c8325275b9bdb3d89ce49ec21",
            "https://mirrors.edge.kernel.org/linuxmint-packages/pool/main/w/webapp-manager/webapp-manager_1.4.6_all.deb",
            "https://packages.cloud.google.com/apt",
            "https://packages.cloud.google.com/apt/doc/apt-key.gpg",
            "https://packages.microsoft.com/keys/microsoft.asc",
            "https://packages.microsoft.com/repos/code",
            "https://ppa.launchpadcontent.net/mozillateam/ppa/ubuntu",
            "https://raw.githubusercontent.com/helm/helm/main/scripts/get-helm-3",
            "https://repo.anaconda.com/miniconda/Miniconda3-latest-Linux-aarch64.sh",
            "https://releases.hashicorp.com/consul/1.18.1/consul_1.18.1_linux_arm64.zip",
            "https://releases.hashicorp.com/packer/1.10.3/packer_1.10.3_linux_arm64.zip",
            "https://releases.hashicorp.com/terraform/1.8.5/terraform_1.8.5_linux_arm64.zip",
            "https://releases.hashicorp.com/vault/1.16.2/vault_1.16.2_linux_arm64.zip",
            "https://sdk.cloud.google.com",
            "https://sh.rustup.rs",
            "https://storage.googleapis.com/dart-archive/channels/stable/release/latest/sdk/dartsdk-linux-arm64-release.zip",
            "https://update.code.visualstudio.com/latest/linux-deb-arm64/stable",
            "https://update.code.visualstudio.com/latest/linux-deb-armhf/stable",
            "https://update.code.visualstudio.com/latest/linux-deb-x64/stable",
            "https://ziglang.org/download/0.12.0/zig-linux-aarch64-0.12.0.tar.xz"
        )

        val NON_APT_FALLBACK = Regex(
            "curl|wget|git clone|go install|cargo install|snap |add-apt-repository|\\.deb|" +
                "tar |unzip|pip3? install|npm install|gem install|python3 -m pip"
        )

        val PROBED_NAME = Regex("""[A-Za-z0-9][A-Za-z0-9._+-]*""")

        // Words a check command shares with every entry; they prove nothing.
        val CHECK_STOP_WORDS = setOf(
            "bin", "usr", "local", "lib", "dev", "etc", "null", "shared", "query", "status",
            "install", "installed", "ok", "version", "help", "show", "list", "grep", "awk",
            "python", "python3", "node", "true", "false", "name", "format", "exit", "parseInt"
        )
    }
}
