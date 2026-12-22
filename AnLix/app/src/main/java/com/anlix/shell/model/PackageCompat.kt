package com.anlix.shell.model

/**
 * Shared package-store rules used by the catalog, shell wrappers, manager and UI.
 */
object PackageCompat {

    val MODULE_ALIASES: Map<String, String> = mapOf(
        "opencv-python" to "cv2",
        "opencv-contrib-python" to "cv2",
        "opencv-python-headless" to "cv2",
        "scikit-learn" to "sklearn",
        "scikit-image" to "skimage",
        "Pillow" to "PIL",
        "pillow" to "PIL",
        "beautifulsoup4" to "bs4",
        "PyYAML" to "yaml",
        "pyyaml" to "yaml",
        "sherlock-project" to "sherlock_project",
        "hashID" to "hashid",
        "hashid" to "hashid",
        "speedtest-cli" to "speedtest",
        "openai-whisper" to "whisper",
        "faiss-cpu" to "faiss",
        "Cython" to "Cython",
        "cython" to "Cython",
        "ai-edge-litert" to "ai_edge_litert",
        "yt-dlp" to "yt_dlp",
        "python-lsp-server" to "pylsp"
    )

    val PROTECTED_IDS: Set<String> = setOf(
        "python3-full",
        "perl",
        "curl",
        "wget",
        "iproute2",
        "ethtool",
        "tar",
        "gzip",
        "xz-utils",
        "sed",
        "grep",
        "diffutils",
        "which",
        "ca-certificates",
        "openssl",
        "ssh",
        "tzdata",
        "locales"
    )

    data class PyInvocation(
        val pipPackage: String,
        val aptPackage: String?,
        val moduleName: String
    )

    fun moduleFor(pipPackage: String): String {
        // A catalog entry may pin a version spec ('tokenizers>=0.23.1,<0.24.0');
        // the module name comes from the bare package name only.
        val bare = pipPackage.trim('\'', '"')
            .takeWhile { it !in "<>=!~;[" }
        return MODULE_ALIASES[bare] ?: bare.replace('-', '_')
    }

    fun isProtected(id: String): Boolean = id in PROTECTED_IDS

    /**
     * Toolchains other catalog entries build on. Uninstalling one can break
     * many installed packages (npm/yarn/typescript on nodejs, gem tools on
     * ruby, every native build on build-essential), so the manager warns
     * before removing them and derived uninstalls never purge their apt
     * targets as a side effect of removing something else.
     */
    val SHARED_TOOLCHAIN_IDS: Set<String> = setOf(
        "nodejs", "npm", "ruby", "gem", "rust", "cargo",
        "openjdk-21", "openjdk-17", "openjdk-11",
        "build-essential", "gcc", "gplusplus", "make", "golang"
    )

    fun isSharedToolchain(id: String): Boolean = id in SHARED_TOOLCHAIN_IDS

    /** Apt targets that must never be purged while uninstalling another entry. */
    val SHARED_APT_TARGETS: Set<String> = setOf(
        "nodejs", "npm", "ruby", "ruby-full", "rubygems", "rustc", "cargo",
        "build-essential", "gcc", "g++", "make", "golang-go", "git",
        "curl", "wget", "ca-certificates", "gnupg", "openssl", "perl",
        "python3", "python3-pip", "python3-dev", "unzip", "tar", "xz-utils"
    )

    // ---- Install / uninstall success gates ---------------------------------
    // Runtime sentinels from UbuntuRuntime.runCommand: -1 spawn failure,
    // -2 timeout, -3 cancelled. A gate may only report success on a real
    // exit 0 plus a post-check that ran and answered as expected; a check
    // that itself timed out or never spawned proves nothing either way.

    enum class InstallGate {
        SUCCESS, CANCELLED, SPAWN_FAILED,
        /** Installer exited non-zero (incl. timeout) although the check passes. */
        INSTALLER_FAILED_BUT_PRESENT,
        /** Installer exited 0 but the package is not actually present. */
        CHECK_FAILED,
        /** Installer and check both failed. */
        FAILED
    }

    fun installGate(installerExit: Int, checkExit: Int?): InstallGate = when {
        installerExit == -3 -> InstallGate.CANCELLED
        installerExit == -1 -> InstallGate.SPAWN_FAILED
        installerExit == 0 && checkExit == 0 -> InstallGate.SUCCESS
        installerExit == 0 -> InstallGate.CHECK_FAILED
        checkExit == 0 -> InstallGate.INSTALLER_FAILED_BUT_PRESENT
        else -> InstallGate.FAILED
    }

    enum class UninstallGate {
        SUCCESS, CANCELLED, SPAWN_FAILED,
        /** Purge exited 0 but the package is still present. */
        STILL_PRESENT,
        /** Purge failed although the check no longer finds the package. */
        PURGE_FAILED_BUT_ABSENT,
        /** The post-check never produced an answer (sentinel exit). */
        CHECK_INCONCLUSIVE,
        FAILED
    }

    fun uninstallGate(purgeExit: Int, checkExit: Int?): UninstallGate = when {
        purgeExit == -3 -> UninstallGate.CANCELLED
        purgeExit == -1 -> UninstallGate.SPAWN_FAILED
        checkExit == null || checkExit in -3..-1 -> UninstallGate.CHECK_INCONCLUSIVE
        purgeExit == 0 && checkExit != 0 -> UninstallGate.SUCCESS
        purgeExit == 0 -> UninstallGate.STILL_PRESENT
        checkExit != 0 -> UninstallGate.PURGE_FAILED_BUT_ABSENT
        else -> UninstallGate.FAILED
    }

    // ---- Queue / storage preflight -----------------------------------------

    const val MAX_QUEUED_INSTALLS = 20

    fun canEnqueueInstall(queuedCount: Int): Boolean = queuedCount < MAX_QUEUED_INSTALLS

    enum class StorageDecision { OK, WARN_LOW, STOP_TOO_LOW }

    /** Below this an apt transaction is likely to die mid-unpack. */
    const val STORAGE_STOP_BYTES = 512L * 1024 * 1024
    const val STORAGE_WARN_BYTES = 2L * 1024 * 1024 * 1024

    fun storageDecision(freeBytes: Long): StorageDecision =
        storageDecision(freeBytes, STORAGE_STOP_BYTES)

    /**
     * Governor-aware decision (B1): a MEGA package needs its estimated
     * footprint free, not just the generic 512 MB floor — starting torch
     * with 600 MB free dies mid-unpack and half-configures dpkg.
     */
    fun storageDecision(freeBytes: Long, requiredBytes: Long): StorageDecision = when {
        freeBytes < maxOf(STORAGE_STOP_BYTES, requiredBytes) ->
            StorageDecision.STOP_TOO_LOW
        freeBytes < STORAGE_WARN_BYTES -> StorageDecision.WARN_LOW
        else -> StorageDecision.OK
    }

    /**
     * Gives every apt-get invocation in [command] a DPkg lock timeout of at
     * least [seconds], raising smaller existing values. Waiting on the flock
     * is the only safe response to a busy dpkg; deleting lock files is not.
     */
    fun withAptLockTimeout(command: String, seconds: Int): String {
        val raised = Regex("""DPkg::Lock::Timeout=(\d+)""").replace(command) { match ->
            val existing = match.groupValues[1].toInt()
            "DPkg::Lock::Timeout=${maxOf(existing, seconds)}"
        }
        return Regex("""\bapt-get(?!\s+-o\s+DPkg::Lock::Timeout=)""")
            .replace(raised, "apt-get -o DPkg::Lock::Timeout=$seconds")
    }

    fun parsePkgInstallPythonInvocations(command: String): List<PyInvocation> {
        val invocationRegex = Regex("""/usr/local/bin/pkg-install-python\s+([^;|&]+)""")
        return invocationRegex.findAll(command).mapNotNull { match ->
            val tokens = match.groupValues[1]
                .trim()
                .split(Regex("""\s+"""))
                .filter { it.isNotEmpty() }

            // Strip quotes and any version spec: uninstall derivation and
            // rm paths need the bare name, not 'tokenizers>=0.23.1,<0.24.0'.
            val pipPackage = tokens.firstOrNull()
                ?.takeUnless { it == "]" || it.startsWith("-") }
                ?.trim('\'', '"')
                ?.takeWhile { it !in "<>=!~;[" }
                ?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val aptPackage = tokens.getOrNull(1)
                ?.takeUnless { it == "-" || it.startsWith("-") }
            val moduleName = tokens.getOrNull(2)
                ?.takeUnless { it == "-" || it.startsWith("-") }
                ?: moduleFor(pipPackage)

            PyInvocation(pipPackage, aptPackage, moduleName)
        }.distinct().toList()
    }

    /**
     * Returns the apt target list only for the exact two-attempt command shape, so
     * packages with a third fallback (nuclei, awscli) keep their fallback intact.
     */
    fun normalizeSimpleApt(command: String): String? {
        val trimmed = command.trim()
        val match = SIMPLE_APT_REGEX.matchEntire(trimmed) ?: return null
        return match.groupValues[1].trim()
    }

    fun parseNpmGlobalPackages(command: String): List<String> {
        val raw = command
            .substringAfter("npm install -g", "")
            .substringBefore(";")
            .substringBefore("&&")
            .substringBefore("||")
            .trim()
        if (raw.isEmpty()) return emptyList()
        return raw.split(Regex("""\s+"""))
            .map { it.trim().trimEnd(';', ')', '&', '|') }
            .filter { it.isNotEmpty() && !it.startsWith("-") && it != "sudo" }
    }

    fun parseGemName(command: String): String? {
        val raw = command.substringAfter("gem install", "").trim()
        if (raw.isEmpty()) return null
        return raw.split(Regex("""\s+"""))
            .map { it.trim().trimEnd(';', ')', '&', '|') }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("-") && it !in setOf("&&", "||", ";") }
    }

    /**
     * Extracts apt install targets from any command shape (simple two-attempt,
     * wrapper prelude, ensure-node fallback, multi-package lines).
     */
    fun parseAptInstallTargets(command: String): List<String> {
        val keyword = Regex("""apt-get\s+(?:-o\s+\S+\s+)*install\s+(?:-[^\s]+\s+)*""")
        val targets = linkedSetOf<String>()
        for (match in keyword.findAll(command)) {
            val rest = command.substring(match.range.last + 1)
            for (rawToken in rest.split(Regex("""\s+"""))) {
                val token = rawToken.trim()
                if (token.isEmpty()) continue
                val clean = token.trimEnd(';', ')', '&', '|')
                val targetLike = clean.isNotEmpty() &&
                    !clean.startsWith("-") &&
                    !clean.startsWith("$") &&
                    clean.all { it.isLetterOrDigit() || it in "-.+:_" }
                if (targetLike) {
                    targets.add(clean)
                }
                if (!targetLike || clean != token) break
            }
        }
        return targets.toList()
    }

    private val SIMPLE_APT_REGEX = Regex(
        """^(?:DEBIAN_FRONTEND=\S+\s+)?sudo apt-get (?:-o DPkg::Lock::Timeout=\d+ )?install -y\s+(.+?)\s*\|\|\s*\(\(sudo apt-get (?:-o DPkg::Lock::Timeout=\d+ )?update\s*\|\|\s*true\)\s*&&\s*(?:DEBIAN_FRONTEND=\S+\s+)?sudo apt-get (?:-o DPkg::Lock::Timeout=\d+ )?install -y\s+\1\)\s*$"""
    )

    /**
     * Shell function that answers "is this command really installed?" without
     * being fooled by the on-demand smart wrappers in /usr/local/bin (chain1):
     * a wrapper script exists before its package does, so plain `which git`
     * reports git as installed on a fresh rootfs. A /usr/local/bin entry that
     * is a smart wrapper only counts when the real binary it would delegate
     * to also exists. Legitimate /usr/local/bin installs (pip scripts, Go
     * binaries, curl-installed tools) are not wrapper scripts and still count.
     */
    // The marker alternation must stay identical in the batch-check script
    // (PackageRepository.getFastBatchCheckScript): RuntimeGuards writes
    // "# anlix-smart-wrapper:" as the header, older wrappers only carry the
    // "is not installed yet. Installing" line.
    const val REAL_CMD_FUNCTION: String =
        "anlix_real_cmd() { " +
            "local p; p=\$(type -P \"\$1\" 2>/dev/null); [ -n \"\$p\" ] && [ -x \"\$p\" ] || return 1; " +
            "if [ \"\$p\" = \"/usr/local/bin/\$1\" ] && grep -qsE 'anlix-smart-wrapper:|is not installed yet. Installing' \"\$p\"; then " +
            "[ -x \"/usr/bin/\$1\" ] || [ -x \"/usr/bin/\$1.tiny\" ] || [ -x \"/bin/\$1\" ] || [ -x \"/usr/sbin/\$1\" ] || [ -x \"/sbin/\$1\" ]; " +
            "else return 0; fi; }"

    private val WHICH_REGEX = Regex("""\b(?:which|command -v|type -P)\s+([A-Za-z0-9][A-Za-z0-9_.+-]*)""")

    /** Rewrites which/command -v/type -P probes to the wrapper-aware check. */
    fun realCommandCheck(command: String): String =
        WHICH_REGEX.replace(command) { "anlix_real_cmd ${it.groupValues[1]}" }

    /** [realCommandCheck] with the function definition prepended, for standalone shells. */
    fun wrapCheckCommand(command: String): String =
        REAL_CMD_FUNCTION + "; " + realCommandCheck(command)
}
