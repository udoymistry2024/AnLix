package com.anlix.shell.model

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
            pandas.runtimeCheckCommand.contains("/usr/local/bin/pkg-check-python pandas")
        )
        assertTrue(pandas.runtimeCheckCommand.contains("|| ("))

        // Multi-module entries require every module, not just one.
        val fastapi = packages.first { it.id == "fastapi" }
        assertTrue(
            fastapi.runtimeCheckCommand.contains(
                "/usr/local/bin/pkg-check-python fastapi && /usr/local/bin/pkg-check-python uvicorn"
            )
        )

        // Check commands are wrapper-aware so /usr/local/bin smart wrappers
        // do not make uninstalled tools look installed (chain1).
        val nmap = packages.first { it.id == "nmap" }
        assertTrue(nmap.runtimeCheckCommand.contains("anlix_real_cmd nmap"))
        assertFalse(nmap.runtimeCheckCommand.contains("which nmap"))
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
            if (!Regex("""apt-get( -o \S+)? install""").containsMatchIn(pkg.installCommand)) continue
            val retries = PackageCompat.normalizeSimpleApt(pkg.installCommand) != null ||
                Regex("""apt-get( -o \S+)? update""").containsMatchIn(pkg.installCommand)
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


    @Test
    fun everyAptPathWaitsOnTheDpkgLock() {
        val aptGet = Regex("""apt-get(?: -o DPkg::Lock::Timeout=(\d+))?""")
        for (pkg in packages) {
            for (match in aptGet.findAll(pkg.installCommand)) {
                val timeout = match.groupValues[1].toIntOrNull()
                assertTrue(
                    "${pkg.id} install apt-get needs lock timeout >= 60: ${pkg.installCommand}",
                    timeout != null && timeout >= 60
                )
            }
            val uninstall = PackageRepository.getUninstallCommand(pkg)
            for (match in aptGet.findAll(uninstall)) {
                val timeout = match.groupValues[1].toIntOrNull()
                assertTrue(
                    "${pkg.id} uninstall apt-get needs lock timeout >= 30: $uninstall",
                    timeout != null && timeout >= 30
                )
            }
            val effective = PackageRepository.getEffectiveInstallCommand(pkg)
            for (match in aptGet.findAll(effective)) {
                val timeout = match.groupValues[1].toIntOrNull()
                assertTrue(
                    "${pkg.id} effective apt-get needs lock timeout >= 60: $effective",
                    timeout != null && timeout >= 60
                )
            }
        }
    }

    @Test
    fun nodeBootstrapNeverPipesNodeSourceIntoBash() {
        for (pkg in packages) {
            assertFalse("${pkg.id} must not use NodeSource setup script",
                pkg.installCommand.contains("deb.nodesource.com"))
            if (pkg.installCommand.contains("npm install -g") ||
                pkg.id in setOf("nodejs", "npm", "yarn", "pnpm", "typescript", "fx")
            ) {
                assertTrue("${pkg.id} must go through ensure-node",
                    pkg.installCommand.contains("ensure-node"))
            }
        }
    }

    @Test
    fun desktopChecksProbeRealBinariesNotOwnWrappers() {
        val vscode = packages.first { it.id == "vscode-gui" }
        assertFalse(vscode.checkInstalledCommand.contains("/usr/local/bin/code"))
        assertTrue(vscode.checkInstalledCommand.contains("/usr/share/code/code"))
        val libreoffice = packages.first { it.id == "libreoffice-suite" }
        assertTrue(libreoffice.checkInstalledCommand.contains("soffice.bin"))
        val vlc = packages.first { it.id == "vlc-gui" }
        assertTrue(vlc.checkInstalledCommand.contains("vlc.real"))
        assertTrue(vlc.checkInstalledCommand.contains("7f 45 4c 46"))
        assertFalse(vlc.installCommand.contains("chmod 777"))
        assertFalse(vlc.installCommand.contains("xhost + >"))
        assertTrue(vlc.installCommand.contains("chmod 1777 /tmp/.X11-unix"))
        assertTrue(vlc.installCommand.contains("xhost +SI:localuser:"))
        val firefox = packages.first { it.id == "firefox-gui" }
        assertTrue(firefox.checkInstalledCommand.contains("readlink -f /usr/bin/firefox"))
    }

    @Test
    fun explicitUninstallsAreTruthfulAndKeepUserData() {
        val rmUsrBin = Regex("""rm -[rf]+ [^;]*/usr/bin/(?!vlc\.real)""")
        for (pkg in packages.filter { !it.uninstallCommand.isNullOrBlank() }) {
            val uninstall = pkg.uninstallCommand!!
            assertFalse("${pkg.id} uninstall must not autoremove",
                uninstall.contains("autoremove"))
            assertFalse("${pkg.id} uninstall must not rm /usr/bin binaries: $uninstall",
                rmUsrBin.containsMatchIn(uninstall))
            assertFalse("${pkg.id} uninstall must keep user config/profile",
                Regex("""rm -rf [^;]*/home/ubuntu/\.(config|mozilla|cache|vscode)""")
                    .containsMatchIn(uninstall))
            // Ends in a post-check exit, not an echo that masks failure.
            assertTrue("${pkg.id} uninstall must end with post-check: $uninstall",
                uninstall.contains("still present after uninstall") &&
                    uninstall.trimEnd().endsWith("exit 0; fi"))
        }
    }

    @Test
    fun everyUninstallReportsFailureTruthfully() {
        for (pkg in packages) {
            val uninstall = PackageRepository.getUninstallCommand(pkg)
            assertTrue(
                "${pkg.id} uninstall has no failure exit: $uninstall",
                uninstall.contains("exit 1") ||
                    uninstall.contains("pkg-uninstall ") ||
                    uninstall.contains("pkg-uninstall-python ")
            )
            assertFalse("${pkg.id} uninstall must not autoremove",
                uninstall.contains("autoremove"))
        }
    }

    @Test
    fun opencodeIsNotOpenInterpreter() {
        // 2026-12-21 phone report: "OpenCode" ran Open Interpreter because
        // one catalog entry installed open-interpreter and symlinked it as
        // opencode. They are different tools and must stay separate.
        val opencode = packages.first { it.id == "opencode" }
        val interpreter = packages.first { it.id == "open-interpreter" }
        assertTrue(opencode.installCommand.contains("opencode-ai"))
        assertFalse(opencode.installCommand.contains("open-interpreter"))
        assertFalse(interpreter.installCommand.contains("/usr/local/bin/opencode"))
        assertFalse(interpreter.checkInstalledCommand.contains("opencode"))
        assertFalse(interpreter.name.contains("OpenCode"))
    }

    @Test
    fun npmNativeBinaryPackagesMaterializeRealArm64Binary() {
        // 2026-12-21 phone report: Claude Code and OpenCode installed as
        // dangling symlinks (bin/claude.exe -> .../.l2s.claude0001,
        // bin/opencode.exe -> .../.l2s.opencode0001, both missing). Their
        // postinstall hardlinks the platform binary, and PRoot
        // link2symlink turns that hardlink into a symlink whose backing
        // file can vanish. pnpm has the same postinstall-hardlink shape;
        // TypeScript 7 has no hardlink but its tsc symlink exists even
        // when the optional platform package was skipped.
        val native = mapOf(
            "claude-code" to ("@anthropic-ai/claude-code-linux-arm64" to "claude"),
            "opencode" to ("opencode-linux-arm64" to "opencode"),
            "pnpm" to ("@pnpm/exe.linux-arm64" to "pnpm"),
            "typescript" to ("@typescript/typescript-linux-arm64" to "tsc")
        )
        for ((id, platformAndBin) in native) {
            val (platform, bin) = platformAndBin
            val pkg = packages.first { it.id == id }
            val install = pkg.installCommand
            // No postinstall may run: that is what creates the hardlink.
            assertTrue("$id must install with --ignore-scripts: $install",
                install.contains("npm install -g --ignore-scripts"))
            // The platform package is installed explicitly at the exact
            // version the main package declares, not left to optional deps.
            assertTrue("$id must install $platform explicitly: $install",
                install.contains("$platform@\$ANLIX_PLATFORM_VERSION"))
            assertTrue("$id must read the declared platform version: $install",
                install.contains("optionalDependencies['$platform']"))
            // Success requires running the binary, not a symlink existing.
            assertTrue("$id install must run $bin --version: $install",
                install.contains("--version"))
            assertTrue("$id install must fail when --version fails: $install",
                install.contains("installed but --version failed") &&
                    install.contains("exit 1"))
            // The installed check must also run the binary: a dangling
            // symlink must never read as "installed".
            assertTrue("$id check must run $bin --version: ${pkg.checkInstalledCommand}",
                pkg.checkInstalledCommand.contains("$bin --version"))
            // Uninstall must drop the platform package too, not orphan it.
            val uninstall = PackageRepository.getUninstallCommand(pkg)
            assertTrue("$id uninstall must remove $platform: $uninstall",
                uninstall.contains(platform))
        }
        // Materialized entries copy the platform binary as a real file
        // and fall back to the integrity-verified registry tarball.
        for (id in listOf("claude-code", "opencode", "pnpm")) {
            val install = packages.first { it.id == id }.installCommand
            assertTrue("$id must copy the binary dereferenced: $install",
                install.contains("cp -L"))
            assertTrue("$id must reject a symlink as the final binary: $install",
                install.contains("[ -L \"\$ANLIX_DST\" ]"))
            assertTrue("$id must verify ELF magic: $install",
                install.contains("7f454c46"))
            assertTrue("$id must fall back to npm pack: $install",
                install.contains("npm pack --ignore-scripts"))
            assertTrue("$id must verify tarball integrity: $install",
                install.contains("dist.integrity"))
            // A broken previous install is removed first; npm would
            // otherwise no-op on the same version and keep broken files.
            assertTrue("$id must clean a broken previous install: $install",
                install.contains("is broken; reinstalling clean"))
        }
        // TypeScript's bin/tsc shim must not be overwritten with the
        // native binary; the platform package is verified in place.
        val typescript = packages.first { it.id == "typescript" }
        assertFalse("typescript must not materialize over its shim",
            typescript.installCommand.contains("cp -L"))
        assertTrue(typescript.installCommand.contains("lib/tsc"))
    }

    @Test
    fun opencodeInstallCleansStaleInterpreterSymlinkOnly() {
        // The old wrong entry left /usr/local/bin/opencode -> interpreter;
        // PATH found ~/.local/bin first but it was dangling, so execution
        // fell through to the interpreter and crashed. Install/repair must
        // remove that link only when it still points at the interpreter.
        val opencode = packages.first { it.id == "opencode" }
        assertTrue(opencode.installCommand.contains(
            "Removing stale /usr/local/bin/opencode -> interpreter symlink"))
        assertTrue(opencode.installCommand.contains(
            "test /usr/local/bin/opencode -ef /usr/local/bin/interpreter"))
        // The check must not accept the interpreter answering as opencode.
        assertTrue(opencode.checkInstalledCommand.contains(
            "! test /usr/local/bin/opencode -ef /usr/local/bin/interpreter"))
        assertTrue(opencode.checkInstalledCommand.contains("opencode --version"))
        val uninstall = PackageRepository.getUninstallCommand(opencode)
        assertTrue(uninstall.contains("opencode-linux-arm64"))
    }

    @Test
    fun npmJsOnlyPackagesSkipScriptsAndRunPostCheck() {
        // Audit of the remaining npm-global entries: yarn, fx and
        // gemini-cli are JS bundles with no platform binary and no
        // postinstall hardlink, so they need no materialization — but
        // scripts stay off (gemini's optional node-pty/keytar have no
        // linux-arm64 prebuilds) and the install must run the command.
        // (typescript-language-server is not npm -g: it installs into a
        // dedicated prefix with typescript@5; see its catalog test.)
        for (id in listOf("yarn", "fx", "gemini-cli")) {
            val pkg = packages.first { it.id == id }
            assertTrue("$id must install with --ignore-scripts: ${pkg.installCommand}",
                pkg.installCommand.contains("npm install -g --ignore-scripts"))
            assertFalse("$id is JS-only and must not claim a platform binary",
                pkg.installCommand.contains("linux-arm64"))
        }
        assertTrue(packages.first { it.id == "yarn" }.installCommand
            .contains("yarn --version"))
        assertTrue(packages.first { it.id == "gemini-cli" }.installCommand
            .contains("--version"))
        // Every npm-global entry in the catalog is covered by one of the
        // two shapes above; a new one must be audited, not slipped in.
        val npmGlobal = packages.filter { it.installCommand.contains("npm install -g") }
            .map { it.id }.toSet()
        assertEquals(
            setOf("yarn", "pnpm", "typescript", "gemini-cli", "claude-code", "opencode", "fx"),
            npmGlobal
        )
        for (pkg in packages.filter { it.installCommand.contains("npm install -g") }) {
            assertTrue("${pkg.id} must not run npm lifecycle scripts: ${pkg.installCommand}",
                pkg.installCommand.contains("--ignore-scripts"))
        }
    }

    @Test
    fun installerTailsDoNotMaskExitCodes() {
        for (id in listOf("gemini-cli", "claude-code", "open-interpreter", "meilisearch")) {
            val pkg = packages.first { it.id == id }
            assertFalse("$id install must not end in || true: ${pkg.installCommand}",
                pkg.installCommand.trimEnd().endsWith("|| true") ||
                    pkg.installCommand.trimEnd().endsWith("|| true)"))
        }
        for (pkg in packages.filter { it.installCommand.contains("go install") }) {
            assertFalse("${pkg.id} go install tail must not mask cp failure",
                pkg.installCommand.contains("2>/dev/null || true)"))
            assertTrue("${pkg.id} go install must verify the copied binary",
                pkg.installCommand.contains("test -x /usr/local/bin/"))
        }
    }

@Test
    fun rawPipInstallsRetryIgnoreInstalledForDebianOwnedDeps() {
        // 2026-12-21 phone report: open-interpreter died on
        // "Cannot uninstall urllib3 2.0.7, RECORD file not found" and
        // jupyterlab on the same error for idna 3.6. Debian-owned Python
        // libs have no pip RECORD, so any raw-pip entry must retry with
        // --ignore-installed (layers into /usr/local, apt copy untouched)
        // instead of depending on a conda pip that may not exist.
        for (id in listOf(
            "open-interpreter", "aider-chat", "deepseek-harness",
            "chatdev", "qwen-agent", "jupyterlab"
        )) {
            val pkg = packages.first { it.id == id }
            assertTrue(
                "$id must retry pip with --ignore-installed: ${pkg.installCommand}",
                pkg.installCommand.contains("--ignore-installed")
            )
            assertFalse(
                "$id must not call the conda pip unguarded (exit 127 mask)",
                pkg.installCommand.contains("|| /home/ubuntu/miniforge3/bin/pip install")
            )
        }
    }

    @Test
    fun tokenizersPinnedBelowOneForTransformers() {
        // 2026-12-21 phone check: tokenizers broken, transformers at risk.
        // tokenizers 1.0 (2026-12-15) imports alone, but transformers 5.x
        // requires >=0.23.1,<0.24.0 and refuses to import against 1.x, so
        // the unpinned catalog entry silently broke transformers. Every
        // install path must pin the 0.23 line, use a prebuilt wheel only
        // (Rust sdist build on-device), and retry --ignore-installed for
        // Debian-owned deps with no pip RECORD.
        val pkg = packages.first { it.id == "tokenizers" }
        val spec = "'tokenizers>=0.23.1,<0.24.0'"
        assertTrue(pkg.installCommand.contains("pkg-install-python $spec - tokenizers"))
        assertFalse(
            "unpinned tokenizers installs 1.x: ${pkg.installCommand}",
            pkg.installCommand.contains("pkg-install-python tokenizers ") ||
                pkg.installCommand.contains("install --no-cache-dir tokenizers") ||
                pkg.installCommand.contains("install --break-system-packages --no-cache-dir tokenizers")
        )
        assertTrue(pkg.installCommand.contains("--only-binary=:all: $spec"))
        assertTrue(pkg.installCommand.contains("--ignore-installed"))
        // A stray 1.x must count as not installed so reinstall repairs it.
        assertTrue(pkg.checkInstalledCommand.contains("(0,23,1)<=v<(0,24,0)"))
        assertFalse(pkg.checkInstalledCommand.contains("import tokenizers'"))
        // The version spec must not leak into uninstall derivation.
        val invocation = PackageCompat.parsePkgInstallPythonInvocations(pkg.installCommand).single()
        assertEquals("tokenizers", invocation.pipPackage)
        assertEquals("tokenizers", invocation.moduleName)
        assertEquals("tokenizers", PackageCompat.moduleFor(spec))
        val uninstall = PackageRepository.getUninstallCommand(pkg)
        assertTrue(uninstall.contains("pkg-uninstall-python tokenizers - tokenizers"))
        assertFalse("spec leaked into uninstall: $uninstall", uninstall.contains(">=0.23.1"))
    }

    @Test
    fun httpxUsesPrebuiltArm64AndGoInstallsNeverSwitchToolchain() {
        // 2026-12-21 phone report: httpx go install segfaulted (exit 139,
        // PRoot tracee) when the module forced Go to download and exec a
        // newer toolchain. httpx ships an official linux_arm64 binary;
        // every remaining go install must pin GOTOOLCHAIN=local so a
        // too-new module fails cleanly instead of crashing the tracee.
        val httpx = packages.first { it.id == "httpx-pd" }
        assertTrue(httpx.installCommand.contains("httpx_1.13.1_linux_arm64.zip"))
        assertTrue(httpx.installCommand.contains("sha256sum -c"))
        assertFalse(
            "httpx must not compile on-device: ${httpx.installCommand}",
            httpx.installCommand.contains("go install")
        )
        for (pkg in packages.filter { it.installCommand.contains("go install") }) {
            assertTrue(
                "${pkg.id} go install must pin GOTOOLCHAIN=local",
                pkg.installCommand.contains("GOTOOLCHAIN=local")
            )
        }
    }

    @Test
    fun checksDoNotSpawnNpmOrProbeFilesAsBinaries() {
        // tsserver.js: the TypeScript language server is only usable
        // when its typescript@5 tsserver.js exists beside the binary.
        val allowedTestF = listOf(
            "commix.py", "Responder.py", "bash_completion", "zmq.h", "zoneinfo",
            "lib/tsserver.js"
        )
        for (pkg in packages) {
            assertFalse("${pkg.id} check must not spawn npm config",
                pkg.checkInstalledCommand.contains("npm config"))
            if (pkg.checkInstalledCommand.contains("test -f")) {
                assertTrue(
                    "${pkg.id} test -f only for data files: ${pkg.checkInstalledCommand}",
                    allowedTestF.any { pkg.checkInstalledCommand.contains(it) }
                )
            }
        }
        for (id in listOf("ca-certificates", "tzdata", "bash-completion", "zeromq", "build-essential")) {
            val pkg = packages.first { it.id == id }
            assertTrue("$id check must consult dpkg status",
                pkg.checkInstalledCommand.contains("dpkg-query"))
        }
    }

    @Test
    fun batchCheckNeverExecutesPythonImports() {
        val script = PackageRepository.getFastBatchCheckScript()
        val body = script.substringAfter("<< 'BATCH_EOF'\n").substringBefore("\nBATCH_EOF")
        assertFalse("batch entries must not run python imports", body.contains("python3 -c"))
        assertFalse("batch entries must not run python imports", body.contains("-c 'import"))
        assertTrue("import checks collapse to the ALL_PY marker", body.contains(": import "))
        // Same smart-wrapper marker as PackageCompat.REAL_CMD_FUNCTION.
        assertTrue(script.contains("grep -qsE 'anlix-smart-wrapper:|is not installed yet. Installing'"))
        // Non-import alternatives survive next to the marker.
        val sherlock = body.lines().first { it.startsWith("sherlock:") }
        assertTrue(sherlock.contains("anlix_real_cmd"))
        assertTrue(sherlock.contains("|| : import sherlock_project"))
        val torch = body.lines().first { it.startsWith("torch:") }
        assertEquals("torch:: import torch", torch)
    }

    @Test
    fun sharedToolchainUninstallsAreNarrow() {
        val npm = PackageRepository.getUninstallCommand(packages.first { it.id == "npm" })
        assertTrue(npm.contains("purge -y npm"))
        assertFalse("npm uninstall must not purge nodejs", npm.contains("purge -y nodejs"))
        val rust = PackageRepository.getUninstallCommand(packages.first { it.id == "rust" })
        assertTrue(rust.contains("purge -y rustc"))
        assertFalse("rust uninstall must not purge cargo", rust.contains("purge -y cargo"))
        assertFalse(rust.contains("rm -rf /home/ubuntu/.cargo "))
        val cargo = PackageRepository.getUninstallCommand(packages.first { it.id == "cargo" })
        assertTrue(cargo.contains("purge -y cargo"))
        assertFalse("cargo uninstall must not purge rustc", cargo.contains("purge -y rustc"))
        // Derived apt uninstalls never purge shared targets as a side effect.
        for (pkg in packages) {
            val uninstall = PackageRepository.getUninstallCommand(pkg)
            if (pkg.id !in PackageCompat.SHARED_TOOLCHAIN_IDS &&
                pkg.id !in PackageCompat.PROTECTED_IDS
            ) {
                assertFalse(
                    "${pkg.id} uninstall must not purge nodejs: $uninstall",
                    Regex("""purge -y [^;]*\bnodejs\b""").containsMatchIn(uninstall)
                )
            }
        }
    }

    /** Names that must appear in an uninstall for it to be about this entry. */
    @Test
    fun batchCheckJoinsPythonProbeWithNewlinesAndIgnoresWrappers() {
        val script = PackageRepository.getFastBatchCheckScript()
        assertTrue(script.contains("anlix_real_cmd()"))
        assertTrue(script.contains("is not installed yet. Installing"))
        assertFalse(script.contains("\"\$ALL_PY \$("))
        // Import checks keep their non-import fallback instead of failing fast.
        assertTrue(script.contains("all_found"))
    }

    @Test
    fun noRecipeDeletesAptLocksOrFetchesOverHttp() {
        for (pkg in packages) {
            assertFalse(pkg.id, pkg.installCommand.contains("rm -f /var/lib/apt/lists/lock"))
            assertFalse(pkg.id, pkg.installCommand.contains("http://packages."))
            val uninstall = PackageRepository.getUninstallCommand(pkg)
            assertFalse(pkg.id, uninstall.contains("rm -f /var/lib/apt/lists/lock"))
        }
        val manual = PackageRepository.getManualInstallCommand(packages.first { it.id == "nmap" })
        assertFalse(manual.contains("rm -f /var/lib/apt/lists/lock"))
    }

    /**
     * Embedded entries (build 8): one-click ESP32/ESP8266/Arduino
     * toolchains. Each core entry must bootstrap arduino-cli itself,
     * install from the vendor index, and post-check with `core list`;
     * descriptions must route flashing through `anlix flash` because the
     * guest cannot see /dev/ttyUSB.
     */
    @Test
    fun embeddedToolchainEntriesAreCompleteAndHonest() {
        val byId = packages.associateBy { it.id }
        for (id in listOf(
            "arduino-cli", "esp32-arduino-core", "esp8266-arduino-core",
            "arduino-avr-core", "esptool", "platformio"
        )) {
            assertTrue("$id missing from catalog", id in byId)
        }
        val esp32 = byId.getValue("esp32-arduino-core")
        assertTrue(esp32.installCommand.contains("arduino-cli_latest_Linux_ARM64"))
        assertTrue(esp32.installCommand.contains("core install esp32:esp32"))
        assertTrue(esp32.installCommand.contains("package_esp32_index.json"))
        assertTrue(esp32.installCommand.contains("core list"))
        assertTrue(esp32.description.contains("anlix flash esp32"))
        assertTrue(esp32.checkInstalledCommand.contains("packages/esp32/hardware/esp32"))

        val esp8266 = byId.getValue("esp8266-arduino-core")
        assertTrue(esp8266.installCommand.contains("core install esp8266:esp8266"))
        assertTrue(esp8266.installCommand.contains("package_esp8266com_index.json"))
        assertTrue(esp8266.description.contains("anlix flash esp8266"))

        val avr = byId.getValue("arduino-avr-core")
        assertTrue(avr.installCommand.contains("core install arduino:avr"))
        assertTrue(avr.description.contains("anlix flash arduino"))

        // No entry may promise direct upload from inside Ubuntu.
        for (id in listOf("esp32-arduino-core", "esp8266-arduino-core", "platformio")) {
            val description = byId.getValue(id).description
            assertFalse(
                "$id must not promise guest-side upload",
                description.contains("pio upload") && !description.contains("cannot")
            )
        }
        assertTrue(byId.getValue("platformio").description.contains("anlix flash"))
        assertTrue(byId.getValue("esptool").installCommand.contains("pkg-install-python esptool"))
    }

    @Test
    fun gemAndZshEntriesMatchWhatTheyInstall() {
        val gem = packages.first { it.id == "gem" }
        assertTrue(gem.installCommand.contains("install -y ruby-rubygems"))
        assertFalse(gem.installCommand.contains("ruby-full"))
        val zsh = packages.first { it.id == "zsh" }
        assertFalse(zsh.name.contains("Oh-My-Zsh"))
    }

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


    @Test
    fun pythonUninstallNeverPurgesNonexistentPythonDashName() {
        // Regression (pandas, 2026-12-22): purging "python3-pandas
        // python-pandas" failed wholesale because python-pandas does not
        // exist, then hand-deletion corrupted dpkg state.
        for (pkg in packages) {
            val uninstall = PackageRepository.getUninstallCommand(pkg)
            assertFalse(
                "${pkg.id} uninstall purges a python-<name> target: $uninstall",
                Regex("""purge -y [^;]*\bpython-[a-z0-9]""").containsMatchIn(uninstall)
            )
            assertFalse(
                "${pkg.id} uninstall hand-deletes dpkg files: $uninstall",
                uninstall.contains("rm -rf /usr/lib/python")
            )
            assertFalse(
                "${pkg.id} install hand-deletes dpkg files",
                pkg.installCommand.contains("rm -rf /usr/lib/python")
            )
        }
        val pandas = packages.first { it.id == "pandas" }
        val uninstall = PackageRepository.getUninstallCommand(pandas)
        assertTrue(uninstall.contains("pkg-uninstall-python pandas python3-pandas pandas"))
        assertTrue(uninstall.contains("dpkg-query"))
    }

    @Test
    fun pythonWrapperScriptsRepairAndProtectDpkg() {
        val runtime = listOf(
            java.io.File("src/main/java/com/anlix/shell/runtime/UbuntuRuntime.kt"),
            java.io.File("app/src/main/java/com/anlix/shell/runtime/UbuntuRuntime.kt")
        ).first { it.isFile }.readText()
        // Uninstall: dpkg-filtered purge, refuse hand-deletion, pip only
        // removes pip-owned copies.
        assertTrue(runtime.contains("STILL_APT"))
        assertTrue(runtime.contains("refusing to delete dpkg-owned files by hand"))
        assertTrue(runtime.contains("is apt-owned; leaving it to dpkg"))
        assertFalse(runtime.contains("python-\$PIP_PKG"))
        assertFalse(runtime.contains("rm -rf /usr/lib/python"))
        // Install: numpy-2 apt skip, reinstall + pip-layer repair,
        // force-reinstall for present-but-broken copies, real import
        // verification for ABI modules.
        assertTrue(runtime.contains("SKIP_APT"))
        assertTrue(runtime.contains("--reinstall"))
        assertTrue(runtime.contains("ANLIX_PIP_REPAIR"))
        assertTrue(runtime.contains("--force-reinstall --no-deps"))
        assertTrue(runtime.contains("anlix_abi_sensitive"))
        assertTrue(runtime.contains("ABI_CHECK"))
    }


    @Test
    fun everyCatalogCommandIsValidShell() {
        // Stage-gate audit: every install/uninstall/check command in the
        // catalog must at least parse as bash. A syntax error here means
        // the Install button can never work for that entry.
        val failures = mutableListOf<String>()
        for (pkg in packages) {
            val commands = listOf(
                "install" to pkg.installCommand,
                "check" to pkg.runtimeCheckCommand,
                "uninstall" to PackageRepository.getUninstallCommand(pkg)
            )
            for ((kind, command) in commands) {
                val process = ProcessBuilder("bash", "-n")
                    .redirectErrorStream(true).start()
                process.outputStream.use { it.write(command.toByteArray()) }
                val output = process.inputStream.readBytes().decodeToString()
                if (process.waitFor() != 0) {
                    failures += "${pkg.id}/$kind: ${output.take(160)}"
                }
            }
        }
        assertTrue("shell syntax failures:\n" + failures.joinToString("\n"),
            failures.isEmpty())
    }

    @Test
    fun aptTargetsMissingFromNobleArm64HaveFallback() {
        // Verified against Ubuntu 24.04 noble arm64 index 2026-12-22.
        // These names do not exist there; the entry must reach the tool
        // another way (download/go/pip) or Install can never succeed.
        val missingFromNoble = setOf(
            "subfinder", "nuclei", "amass", "wpscan", "dex2jar", "jadx",
            "julia", "dart", "zig", "google-cloud-cli", "lazygit", "curlie",
            "terraform", "packer", "kubectl", "helm", "k9s", "awscli",
            "scc", "procs", "consul", "vault", "grafana", "usql", "k6",
            "vegeta", "fastfetch", "du-dust", "rubygems",
            "python3-spacy", "python3-pyarrow", "python3-numba"
        )
        for (pkg in packages) {
            val aptTargets = PackageCompat.parseAptInstallTargets(pkg.installCommand)
            val missing = aptTargets.filter { it in missingFromNoble }
            if (missing.isEmpty()) continue
            val cmd = pkg.installCommand
            val hasFallback = listOf(
                "curl", "wget", "go install", "pip", "npm", "cargo install",
                "gem install", "git clone", "pkg-install-python", "https://"
            ).any { cmd.contains(it) }
            assertTrue(
                "${pkg.id} apt target(s) $missing missing from noble arm64 " +
                    "and no fallback in: $cmd",
                hasFallback
            )
        }
        // The gem entry used to apt-install the nonexistent 'rubygems'.
        val gem = packages.first { it.id == "gem" }
        assertTrue(gem.installCommand.contains("ruby-rubygems"))
        assertFalse(gem.installCommand.contains("install -y rubygems"))
    }

    private companion object {
        val FETCH_URL = Regex("""https?://[^\s"'()<>]+""")

        val CLONE_TARGET = Regex("""git clone\s+--depth\s+\d+\s+(\S+)\s+(\S+)""")

        // Every URL below was probed on 2026-12-17 (embedded/ESP index
        // and arduino-cli URLs probed 2026-12-21, aarch64 toolchains
        // confirmed present in both ESP package indexes); repo/distro base paths answer 404 by
        // design and are reachable through their Release/Packages files instead.
        val VERIFIED_FETCH_SOURCES = setOf(
            "https://antigravity.google/cli/install.sh",
            "https://binaries.cockroachdb.com/cockroach-v26.4.0.linux-arm64.tgz",
            "https://bun.sh/install",
            "https://codeload.github.com/commixproject/commix/tar.gz/master",
            "https://codeload.github.com/commixproject/commix/tar.gz/refs/heads/master",
            "https://arduino.esp8266.com/stable/package_esp8266com_index.json",
            "https://deb.nodesource.com/setup_22.x",
            "https://downloads.arduino.cc/arduino-cli/arduino-cli_latest_Linux_ARM64.tar.gz",
            "https://espressif.github.io/arduino-esp32/package_esp32_index.json",
            "https://dl.grafana.com/oss/release/grafana-13.4.0.linux-arm64.tar.gz",
            "https://dl.k8s.io/release/",
            "https://dl.k8s.io/release/stable.txt",
            "https://download.mozilla.org/?product=firefox-latest&os=linux64&lang=en-US",
            "https://download.mozilla.org/?product=firefox-latest&os=linux64-aarch64&lang=en-US",
            "https://github.com/bootandy/dust/releases/download/v1.2.8/dust-v1.2.8-aarch64-unknown-linux-gnu.tar.gz",
            "https://github.com/conda-forge/miniforge/releases/latest/download/Miniforge3-Linux-aarch64.sh",
            "https://github.com/dalance/procs/releases/download/v0.14.12/procs-v0.14.12-aarch64-linux.zip",
            "https://github.com/derailed/k9s/releases/download/v0.60.0/k9s_Linux_arm64.tar.gz",
            "https://github.com/projectdiscovery/httpx/releases/download/v1.13.1/httpx_1.13.1_linux_arm64.zip",
            "https://github.com/fastfetch-cli/fastfetch/releases/download/2.72.0/fastfetch-linux-aarch64.tar.gz",
            "https://github.com/grafana/k6/releases/download/v2.4.0/k6-v2.4.0-linux-arm64.tar.gz",
            "https://github.com/laramies/theHarvester/archive/refs/tags/4.11.1.tar.gz",
            "https://github.com/lgandx/Responder.git",
            "https://github.com/madwind76/HashPump.git",
            "https://github.com/pxb1988/dex2jar/releases/download/v2.4/dex-tools-v2.4.zip",
            "https://github.com/skylot/jadx/releases/download/v1.5.7/jadx-1.5.7.zip",
            "https://github.com/tsenart/vegeta/releases/download/v12.13.0/vegeta_12.13.0_linux_arm64.tar.gz",
            "https://install.meilisearch.com",
            "https://install.surrealdb.com",
            "https://julialang-s3.julialang.org/bin/linux/aarch64/1.13/julia-1.13.5-linux-aarch64.tar.gz",
            "https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x0ab215679c571d1c8325275b9bdb3d89ce49ec21",
            "https://mirrors.edge.kernel.org/linuxmint-packages/pool/main/w/webapp-manager/webapp-manager_1.4.10_all.deb",
            "https://packages.cloud.google.com/apt",
            "https://packages.cloud.google.com/apt/doc/apt-key.gpg",
            "https://packages.microsoft.com/keys/microsoft.asc",
            "https://packages.microsoft.com/repos/code",
            "https://ppa.launchpadcontent.net/mozillateam/ppa/ubuntu",
            "https://raw.githubusercontent.com/helm/helm/main/scripts/get-helm-3",
            "https://repo.anaconda.com/miniconda/Miniconda3-latest-Linux-aarch64.sh",
            "https://releases.hashicorp.com/consul/2.1.1/consul_2.1.1_linux_arm64.zip",
            "https://releases.hashicorp.com/packer/1.16.3/packer_1.16.3_linux_arm64.zip",
            "https://releases.hashicorp.com/terraform/1.17.3/terraform_1.17.3_linux_arm64.zip",
            "https://releases.hashicorp.com/vault/2.2.2/vault_2.2.2_linux_arm64.zip",
            "https://sdk.cloud.google.com",
            "https://sh.rustup.rs",
            "https://storage.googleapis.com/dart-archive/channels/stable/release/latest/sdk/dartsdk-linux-arm64-release.zip",
            "https://update.code.visualstudio.com/latest/linux-deb-arm64/stable",
            "https://update.code.visualstudio.com/latest/linux-deb-armhf/stable",
            "https://update.code.visualstudio.com/latest/linux-deb-x64/stable",
            "https://ziglang.org/download/0.17.1/zig-aarch64-linux-0.17.1.tar.xz"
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
