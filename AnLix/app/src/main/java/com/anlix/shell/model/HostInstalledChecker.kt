package com.anlix.shell.model

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermission

/**
 * Host-side installed-state check for the whole catalog.
 *
 * The old scan started a PRoot process and ran a generated shell script that
 * probed every package inside the guest (one process, but still a full guest
 * boot + ~391 shell evaluations + one python start per interpreter). This
 * checker answers the same question by reading the rootfs directly from the
 * Android host: a handful of directory listings (bin dirs, python
 * site-packages) plus one parse of /var/lib/dpkg/status. No process is
 * spawned at all.
 *
 * Semantics intentionally mirror the old batch script
 * ([PackageRepository.getFastBatchCheckScript]):
 * - `which` / `command -v` searches the same PATH, in the same order, and a
 *   smart wrapper in /usr/local/bin (marker `anlix-smart-wrapper:` or the
 *   legacy "is not installed yet. Installing" line) only counts when the
 *   real binary exists in /usr/bin, /bin, /usr/sbin or /sbin.
 * - `import <module>` counts when the module is present in ANY python
 *   environment the batch script probed (system, user site, conda bases and
 *   conda envs), matching its ALL_PY union.
 * - `test -f/-x/-e/-d <path>` and `[ -f/-x <path> ]` check the guest path.
 *   One deliberate improvement over the batch script: a smart wrapper found
 *   via `test -x /usr/local/bin/<name>` no longer counts as installed (the
 *   batch script only rewrote `which` probes, so that shape was a
 *   false-positive).
 * - A package whose install command is a plain apt install of a fixed target
 *   list also counts as installed when dpkg says every target is
 *   `install ok installed`, even if its probe binary was renamed/removed.
 *
 * Checks the host cannot decide (e.g. `node --version >= 22` with a node
 * binary of unknown provenance, a java version with no matching
 * /usr/lib/jvm entry or dpkg package) return [Verdict.UNKNOWN]; the caller
 * keeps the cached value for those instead of guessing.
 *
 * Absolute symlinks inside the rootfs are never followed onto the Android
 * host filesystem: guest paths are resolved component by component and an
 * absolute link target is re-rooted inside the rootfs (NOFOLLOW semantics).
 */
object HostInstalledChecker {

    enum class Verdict { INSTALLED, NOT_INSTALLED, UNKNOWN }

    data class Result(
        val verdicts: Map<String, Verdict>,
        /** False when the rootfs is not set up yet; every verdict is UNKNOWN. */
        val rootfsPresent: Boolean,
        val dpkgInstalledCount: Int,
        val pythonModuleCount: Int,
        val binEntryCount: Int
    ) {
        val unknownIds: List<String>
            get() = verdicts.filterValues { it == Verdict.UNKNOWN }.keys.toList()

        /** Installed ids, keeping the cached value for UNKNOWN verdicts. */
        fun installedIds(cached: Set<String>): Set<String> =
            verdicts.entries.mapNotNull { (id, verdict) ->
                when (verdict) {
                    Verdict.INSTALLED -> id
                    Verdict.NOT_INSTALLED -> null
                    Verdict.UNKNOWN -> id.takeIf { it in cached }
                }
            }.toSet()
    }

    /** Same PATH (and order) the batch script exported inside the guest. */
    private val GUEST_PATH = listOf(
        "/home/ubuntu/.local/bin",
        "/root/.local/bin",
        "/home/ubuntu/go/bin",
        "/root/go/bin",
        "/home/ubuntu/.cargo/bin",
        "/root/.cargo/bin",
        "/home/ubuntu/miniforge3/bin",
        "/home/ubuntu/miniforge3/condabin",
        "/home/ubuntu/miniconda3/bin",
        "/root/miniforge3/bin",
        "/root/miniconda3/bin",
        "/usr/local/sbin",
        "/usr/local/bin",
        "/usr/sbin",
        "/usr/bin",
        "/sbin",
        "/bin"
    )

    private val CONDA_BASES = listOf(
        "/home/ubuntu/miniforge3",
        "/home/ubuntu/miniconda3",
        "/home/ubuntu/anaconda3",
        "/root/miniforge3",
        "/root/miniconda3",
        "/root/anaconda3",
        "/opt/conda",
        "/opt/anaconda3"
    )

    private val WRAPPER_MARKERS = listOf("anlix-smart-wrapper:", "is not installed yet. Installing")

    private val IMPORT_REGEX = Regex("""\bimport\s+([A-Za-z_][A-Za-z0-9_]*)""")
    private val WHICH_REGEX = Regex("""^(?:which|command\s+-v|type\s+-P)\s+([A-Za-z0-9][A-Za-z0-9_.+-]*)$""")
    private val TEST_REGEX = Regex("""^(?:test|\[)\s+-([fxeds])\s+(.+?)(?:\s+\])?$""")
    private val FOR_GLOB_REGEX = Regex(
        """^for\s+\w+\s+in\s+([^;]+);\s*do\s+\[\s+-([fxeds])\s+"?\$\w+"?\s+\]\s+&&\s+exit\s+0;\s*done;\s*exit\s+1$"""
    )
    // `ls <glob> >/dev/null 2>&1`: glob existence (arduino core boards.txt).
    // Preferred over a for-loop check, whose `exit` would kill the legacy
    // batch-check script mid-scan.
    private val LS_GLOB_REGEX = Regex("""^ls\s+(/\S+)$""")
    private val READLINK_REGEX = Regex(
        """^\[\s+"\$\(readlink\s+-f\s+(/[^)]+)\)"\s+(!=|=)\s+"([^"]+)"\s+\]$"""
    )
    private val ELF_MAGIC_REGEX = Regex(
        """^head\s+-c\s+4\s+(/\S+)\b.*\|\s*grep\s+-qs?\s+'7f 45 4c 46'$"""
    )
    private val DPKG_REGEX = Regex("""^dpkg-query\b.*?\s([a-z0-9][a-z0-9+.\-:]*)\s*(?:2>/dev/null\s*)?\|.*$""")
    private val GREP_FILE_REGEX = Regex("""^grep\s+-qs?\s+(?:'([^']*)'|"([^"]*)"|(\S+))\s+(/\S+)$""")
    private val JAVA_VERSION_REGEX = Regex("""^java\s+-version\b.*\|\s*grep\s+-qs?\s+'?(\d+)'?$""")
    private val NODE_VERSION_REGEX = Regex("""^node\s+-e\s+.*>=\s*(\d+).*$""")
    private val VENV_REGEX = Regex("""^(?:\S*/)?python3?\s+-m\s+venv\b.*$""")
    private val VERSION_PROBE_REGEX = Regex(
        """^(?:timeout\s+\d+\s+)?(/\S+|[A-Za-z0-9][A-Za-z0-9_.+-]*)\s+--?version\b.*$"""
    )
    // `test <path> -ef <path>`: same-file probe (opencode must not be the
    // interpreter). Decidable host-side by guest-resolved path equality.
    private val SAME_FILE_REGEX = Regex("""^test\s+(/\S+)\s+-ef\s+(/\S+)$""")
    private val DIST_INFO_REGEX =
        Regex("""^(.+?)-([0-9][^-]*)\.(?:dist-info|egg-info)$""")

    /**
     * Compiled-against-numpy modules and the first release that works
     * under numpy 2.x. An older copy (Ubuntu 24.04 apt pandas 2.1.4,
     * scipy 1.11.4, sklearn 1.3) is present on disk but its import dies
     * once a pip numpy 2.x shadows the apt numpy — counting it installed
     * left users with an Install button that "succeeded" into a broken
     * library, and counting a pip-installed newer copy as missing hid a
     * working one. Host-side version comparison answers both without
     * importing anything during the scan.
     */
    private val NUMPY2_MIN_VERSIONS = mapOf(
        "pandas" to listOf(2, 2),
        "scipy" to listOf(1, 13),
        "sklearn" to listOf(1, 5),
        "skimage" to listOf(0, 24),
        "matplotlib" to listOf(3, 9),
        "numba" to listOf(0, 60),
        "statsmodels" to listOf(0, 14, 2),
        "h5py" to listOf(3, 12),
        "pyarrow" to listOf(17, 0)
    )
    private val MODULE_FILE_REGEX = Regex("""^([A-Za-z_][A-Za-z0-9_]*)(?:\.[^.]+)?\.(?:py|so)$""")

    /**
     * Cheap change fingerprint of everything a scan reads: dpkg status,
     * PATH bin dirs, python package dirs, npm global root. External
     * installs (terminal, Bridge SSH, apt by hand) change a directory
     * mtime/entry count, so callers can invalidate their TTL cache the
     * moment the guest changes instead of showing a stale Install button
     * for up to 15 minutes. Stats only — no process, no imports.
     */
    fun fingerprint(rootfs: File): String {
        if (!File(rootfs, "usr").isDirectory) return "no-rootfs"
        val index = Index(rootfs, light = true)
        val sb = StringBuilder()
        fun stamp(guestPath: String) {
            val file = index.resolveGuestFile(guestPath)
            sb.append(guestPath).append(':')
                .append(file.lastModified()).append(':')
                .append(file.length()).append(':')
                .append(if (file.isDirectory) file.list()?.size ?: -1 else -1)
                .append(';')
        }
        stamp("/var/lib/dpkg/status")
        for (dir in GUEST_PATH) stamp(dir)
        for (dir in index.pythonPackageDirList()) stamp(dir)
        stamp("/usr/local/lib/node_modules")
        stamp("/home/ubuntu/.local/lib")
        return sb.toString().hashCode().toString(16) + ":" + sb.length
    }

    fun scan(rootfs: File, packages: List<LinuxPackage>): Result {
        if (!File(rootfs, "usr").isDirectory) {
            return Result(
                verdicts = packages.associate { it.id to Verdict.UNKNOWN },
                rootfsPresent = false,
                dpkgInstalledCount = 0,
                pythonModuleCount = 0,
                binEntryCount = 0
            )
        }
        val index = Index(rootfs)
        val verdicts = LinkedHashMap<String, Verdict>(packages.size)
        for (pkg in packages) {
            verdicts[pkg.id] = index.verdictFor(pkg)
        }
        return Result(
            verdicts = verdicts,
            rootfsPresent = true,
            dpkgInstalledCount = index.dpkgInstalled.size,
            pythonModuleCount = index.pythonModules.size,
            binEntryCount = index.binEntryCount
        )
    }

    /** One scan's worth of host filesystem index; built once, queried per package. */
    private class Index(
        private val rootfs: File,
        /** Fingerprint mode: skip module/dpkg collection, stats only. */
        private val light: Boolean = false
    ) {

        /** guest bin dir -> entry names present in it */
        private val binDirs: List<Pair<String, Set<String>>> = GUEST_PATH.map { dir ->
            dir to listGuestDirNames(dir)
        }
        val binEntryCount: Int = binDirs.sumOf { it.second.size }

        /** dpkg package name -> version, only `install ok installed` */
        val dpkgInstalled: Map<String, String> =
            if (light) emptyMap() else parseDpkgStatus()

        private val pythonPrefixes: List<String> by lazy { buildPythonPrefixes() }
        private val pythonPackageDirs: List<String> by lazy { buildPythonPackageDirs() }

        /** module -> (package dir, dist version) for every copy found. */
        private val moduleCopies = HashMap<String, MutableList<Pair<String, String?>>>()
        /** package dir -> numpy version installed in that same env. */
        private val numpyVersionByDir = HashMap<String, String>()

        val pythonModules: Set<String> =
            if (light) emptySet() else collectPythonModules()

        fun pythonPackageDirList(): List<String> = pythonPackageDirs
        fun resolveGuestFile(guestPath: String): File = resolveGuest(guestPath)

        private val jvmDirNames: Set<String> = listGuestDirNames("/usr/lib/jvm")
        private val venvPresent: Boolean = detectVenv()
        private val nvmNodeMajors: Set<Int> = detectNvmNodeMajors()

        private val executableCache = HashMap<String, Boolean>()
        private val wrapperCache = HashMap<String, Boolean>()

        fun verdictFor(pkg: LinuxPackage): Verdict {
            // Jupyter counts with either notebook or jupyterlab, in any env
            // (the batch script special-cased this too).
            if (pkg.id == "jupyterlab") {
                return if ("notebook" in pythonModules || "jupyterlab" in pythonModules) {
                    Verdict.INSTALLED
                } else {
                    Verdict.NOT_INSTALLED
                }
            }
            val verdict = evaluate(pkg.checkInstalledCommand)
            if (verdict == Verdict.INSTALLED) return verdict
            // Plain-apt installs: dpkg is authoritative for the target list.
            val aptTargets = PackageCompat.normalizeSimpleApt(pkg.installCommand)
                ?.split(Regex("""\s+"""))
                ?.map { it.substringBefore('=').substringBefore(':') }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            if (aptTargets.isNotEmpty() && aptTargets.all { it in dpkgInstalled }) {
                return Verdict.INSTALLED
            }
            return verdict
        }

        // ------------------------------------------------------------------
        // Shell expression evaluation (tri-state)
        // ------------------------------------------------------------------

        private fun evaluate(command: String): Verdict {
            val expr = command.replace('\n', ' ').trim()
            if (expr.isEmpty()) return Verdict.UNKNOWN
            return evaluateExpr(expr)
        }

        private fun evaluateExpr(expr: String): Verdict {
            var trimmed = stripOuterParens(expr.trim())
            if (trimmed.startsWith("for ")) {
                // for j in /usr/lib/jvm/java-21-openjdk-*/bin/javac; do
                //   [ -x "$j" ] && exit 0; done; exit 1
                // is a glob existence test the host can answer exactly.
                val match = FOR_GLOB_REGEX.matchEntire(trimmed)
                    ?: return Verdict.UNKNOWN
                val kind = match.groupValues[2][0]
                for (pattern in match.groupValues[1].trim().split(' ')) {
                    if (pattern.isEmpty()) continue
                    for (path in expandGuestGlob(pattern)) {
                        if (testPath(kind, path) == Verdict.INSTALLED) {
                            return Verdict.INSTALLED
                        }
                    }
                }
                return Verdict.NOT_INSTALLED
            }
            if (trimmed.startsWith("! ")) {
                return when (evaluateExpr(trimmed.substring(2))) {
                    Verdict.INSTALLED -> Verdict.NOT_INSTALLED
                    Verdict.NOT_INSTALLED -> Verdict.INSTALLED
                    Verdict.UNKNOWN -> Verdict.UNKNOWN
                }
            }
            val orParts = splitTopLevel(trimmed, "||")
            if (orParts.size > 1) {
                var sawUnknown = false
                for (part in orParts) {
                    when (evaluateExpr(part)) {
                        Verdict.INSTALLED -> return Verdict.INSTALLED
                        Verdict.UNKNOWN -> sawUnknown = true
                        Verdict.NOT_INSTALLED -> Unit
                    }
                }
                return if (sawUnknown) Verdict.UNKNOWN else Verdict.NOT_INSTALLED
            }
            val andParts = splitTopLevel(trimmed, "&&")
            if (andParts.size > 1) {
                var sawUnknown = false
                for (part in andParts) {
                    when (evaluateExpr(part)) {
                        Verdict.NOT_INSTALLED -> return Verdict.NOT_INSTALLED
                        Verdict.UNKNOWN -> sawUnknown = true
                        Verdict.INSTALLED -> Unit
                    }
                }
                return if (sawUnknown) Verdict.UNKNOWN else Verdict.INSTALLED
            }
            trimmed = stripOuterParens(trimmed)
            return evaluateAtom(trimmed)
        }

        private fun evaluateAtom(rawAtom: String): Verdict {
            val atom = rawAtom
                .replace(Regex("""\s+2>/dev/null"""), "")
                .replace(Regex("""\s+>/dev/null\s+2>&1"""), "")
                .replace(Regex("""\s+2>&1"""), "")
                .trim()
            if (atom.isEmpty() || atom == "true") return Verdict.INSTALLED
            if (atom == "false") return Verdict.NOT_INSTALLED
            if (atom.startsWith("exit ")) return Verdict.UNKNOWN

            WHICH_REGEX.matchEntire(atom)?.let { match ->
                return verdictOf(which(match.groupValues[1]))
            }

            TEST_REGEX.matchEntire(atom)?.let { match ->
                return testPath(match.groupValues[1][0], match.groupValues[2].trim())
            }

            LS_GLOB_REGEX.matchEntire(atom)?.let { match ->
                val pattern = match.groupValues[1]
                val paths = if ('*' in pattern || '?' in pattern) {
                    expandGuestGlob(pattern)
                } else {
                    listOf(pattern)
                }
                return verdictOf(
                    paths.any { testPath('e', it) == Verdict.INSTALLED }
                )
            }

            READLINK_REGEX.matchEntire(atom)?.let { match ->
                val resolved = resolveGuestPath(match.groupValues[1].trim())
                val equal = resolved == match.groupValues[3]
                return verdictOf(if (match.groupValues[2] == "!=") !equal else equal)
            }

            ELF_MAGIC_REGEX.matchEntire(atom)?.let { match ->
                val head = readGuestFileHead(match.groupValues[1], 4)
                return verdictOf(
                    head != null && head.length == 4 &&
                        head[0].code == 0x7F && head[1] == 'E' &&
                        head[2] == 'L' && head[3] == 'F'
                )
            }

            DPKG_REGEX.matchEntire(atom)?.let { match ->
                val name = match.groupValues[1].substringBefore(':')
                return verdictOf(name in dpkgInstalled)
            }

            JAVA_VERSION_REGEX.matchEntire(atom)?.let { match ->
                return javaVersionVerdict(match.groupValues[1])
            }

            NODE_VERSION_REGEX.matchEntire(atom)?.let { match ->
                return nodeVersionVerdict(match.groupValues[1].toIntOrNull() ?: 0)
            }

            if (VENV_REGEX.matches(atom)) {
                return when {
                    venvPresent -> Verdict.INSTALLED
                    !which("python3") && !which("python") -> Verdict.NOT_INSTALLED
                    // Every stdlib location was enumerated; no venv dir and
                    // no dpkg venv package means the probe would fail.
                    else -> Verdict.NOT_INSTALLED
                }
            }

            GREP_FILE_REGEX.matchEntire(atom)?.let { match ->
                val pattern = match.groupValues[1].ifEmpty { match.groupValues[2] }
                    .ifEmpty { match.groupValues[3] }
                val content = readGuestFileHead(match.groupValues[4], 256 * 1024)
                    ?: return Verdict.UNKNOWN
                return verdictOf(content.contains(pattern))
            }

            // python import probe (any interpreter path): module presence in
            // any enumerated environment decides, like the batch ALL_PY union.
            if (atom.contains("-c") && atom.contains("import ")) {
                val modules = IMPORT_REGEX.findAll(atom).map { it.groupValues[1] }.toList()
                if (modules.isNotEmpty()) {
                    return verdictOf(modules.all { moduleUsable(it) })
                }
            }

            SAME_FILE_REGEX.matchEntire(atom)?.let { match ->
                val left = match.groupValues[1]
                val right = match.groupValues[2]
                return verdictOf(
                    guestExists(left) && resolveGuestPath(left) == resolveGuestPath(right)
                )
            }

            VERSION_PROBE_REGEX.matchEntire(atom)?.let { match ->
                // e.g. `timeout 15 /home/ubuntu/.local/bin/claude --version`:
                // the guest-side check really runs the binary; host-side the
                // decidable part is that an executable exists at the
                // guest-resolved path. A dangling symlink (the PRoot .l2s
                // breakage) resolves to a missing file, so it correctly
                // reads NOT_INSTALLED instead of freezing at a cached value.
                val target = match.groupValues[1]
                return if (target.startsWith("/")) {
                    testPath('x', target)
                } else {
                    verdictOf(which(target))
                }
            }

            return Verdict.UNKNOWN
        }

        /**
         * Present is not the same as working for numpy-ABI modules: a
         * copy older than the numpy-2-compatible release, in an env
         * whose numpy is 2.x (same package dir, or a pip numpy in
         * /usr/local shadowing the apt stack), cannot import. Any one
         * usable copy in any env counts as installed.
         */
        private fun moduleUsable(module: String): Boolean {
            if (module !in pythonModules) return false
            val minVersion = NUMPY2_MIN_VERSIONS[module] ?: return true
            val copies = moduleCopies[module].orEmpty()
            if (copies.isEmpty()) return true
            val systemNumpy2 = numpyVersionByDir.any { (dir, version) ->
                (dir.startsWith("/usr/local/") || dir.startsWith("/usr/lib/")) &&
                    versionAtLeast(version, listOf(2, 0))
            }
            return copies.any { (dir, version) ->
                val numpyHere = numpyVersionByDir[dir]
                val numpy2Here = numpyHere != null &&
                    versionAtLeast(numpyHere, listOf(2, 0))
                val shadowedBySystemNumpy2 = systemNumpy2 &&
                    (dir.startsWith("/usr/lib/") || dir.startsWith("/usr/local/"))
                when {
                    !numpy2Here && !shadowedBySystemNumpy2 -> true
                    version == null -> false
                    else -> versionAtLeast(version, minVersion)
                }
            }
        }

        private fun versionAtLeast(version: String, minimum: List<Int>): Boolean {
            val parts = version.split('.').map { part ->
                part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
            }
            for (i in minimum.indices) {
                val actual = parts.getOrElse(i) { 0 }
                if (actual != minimum[i]) return actual > minimum[i]
            }
            return true
        }

        private fun verdictOf(value: Boolean): Verdict =
            if (value) Verdict.INSTALLED else Verdict.NOT_INSTALLED

        // ------------------------------------------------------------------
        // Probes
        // ------------------------------------------------------------------

        /**
         * Wrapper-aware `which`: first executable PATH entry wins; a smart
         * wrapper in /usr/local/bin only counts with a real binary behind it.
         */
        private fun which(name: String): Boolean {
            for ((dir, entries) in binDirs) {
                if (name !in entries) continue
                val guestPath = "$dir/$name"
                if (!isExecutableGuest(guestPath)) continue
                if (dir == "/usr/local/bin" && isSmartWrapper(guestPath)) {
                    return realBinaryExists(name)
                }
                return true
            }
            return false
        }

        private fun realBinaryExists(name: String): Boolean =
            listOf("/usr/bin", "/bin", "/usr/sbin", "/sbin").any { dir ->
                isExecutableGuest("$dir/$name")
            }

        private fun testPath(kind: Char, rawPath: String): Verdict {
            val path = rawPath.trim().trim('"', '\'')
            // [ -f "$(npm config get prefix)/bin/yarn" ]: the prefix is not
            // knowable host-side, but every realistic prefix is enumerable.
            if (path.contains("npm config get prefix")) {
                val name = path.substringAfterLast("/bin/").trim('"', '\'')
                if (name.isEmpty() || name.contains('/')) return Verdict.UNKNOWN
                val prefixes = listOf(
                    "/usr", "/usr/local",
                    "/home/ubuntu/.npm-global", "/root/.npm-global",
                    "/home/ubuntu/.local", "/root/.local"
                )
                if (prefixes.any { guestExists("$it/bin/$name") }) return Verdict.INSTALLED
                // A custom npm prefix could still hold it; keep the cache.
                return Verdict.UNKNOWN
            }
            if (!path.startsWith("/")) return Verdict.UNKNOWN
            // Smart wrappers must not satisfy an explicit path test either.
            val localBinName = path.removePrefix("/usr/local/bin/")
            if (localBinName != path && !localBinName.contains('/') && isSmartWrapper(path)) {
                return verdictOf(realBinaryExists(localBinName))
            }
            val resolved = resolveGuest(path)
            val exists = Files.exists(resolved.toPath(), LinkOption.NOFOLLOW_LINKS)
            return verdictOf(
                when (kind) {
                    'f' -> exists && resolved.isFile
                    'd' -> exists && resolved.isDirectory
                    'x' -> exists && isExecutableFile(resolved)
                    's' -> exists && resolved.isFile && resolved.length() > 0
                    else -> exists
                }
            )
        }

        private fun javaVersionVerdict(major: String): Verdict {
            val jvmMatch = jvmDirNames.any { dir ->
                dir == "java-$major-openjdk" || dir.startsWith("java-$major-") ||
                    dir.startsWith("java-1.$major") || dir == "jdk-$major" ||
                    dir.startsWith("jdk-$major.") || dir.startsWith("jdk$major")
            }
            val dpkgMatch = dpkgInstalled.keys.any { name ->
                name.startsWith("openjdk-$major-") || name == "openjdk-$major-jdk" ||
                    name.startsWith("temurin-$major-") || name.startsWith("zulu$major")
            }
            if (jvmMatch || dpkgMatch) return Verdict.INSTALLED
            if (!which("java") && !which("javac")) return Verdict.NOT_INSTALLED
            // A java of unknown provenance (sdkman, manual tarball): the
            // version cannot be read host-side, keep the cached value.
            return Verdict.UNKNOWN
        }

        private fun nodeVersionVerdict(minMajor: Int): Verdict {
            if (nvmNodeMajors.any { it >= minMajor }) return Verdict.INSTALLED
            val dpkgNodeVersion = dpkgInstalled["nodejs"]
            if (dpkgNodeVersion != null) {
                val major = dpkgNodeVersion.substringBefore('.').toIntOrNull()
                if (major != null && major >= minMajor) return Verdict.INSTALLED
            }
            if (!which("node")) return Verdict.NOT_INSTALLED
            // Node exists but its version is not host-readable (manual
            // install, or an older dpkg nodejs shadowed by a newer binary).
            return Verdict.UNKNOWN
        }

        // ------------------------------------------------------------------
        // Index building
        // ------------------------------------------------------------------

        private fun parseDpkgStatus(): Map<String, String> {
            val installed = HashMap<String, String>()
            val statusFile = resolveGuest("/var/lib/dpkg/status")
            if (statusFile.isFile) parseDpkgFile(statusFile, installed)
            val statusDir = resolveGuest("/var/lib/dpkg/status.d")
            if (statusDir.isDirectory) {
                statusDir.listFiles()?.forEach { file ->
                    if (file.isFile) parseDpkgFile(file, installed)
                }
            }
            return installed
        }

        private fun parseDpkgFile(file: File, into: MutableMap<String, String>) {
            try {
                var pkg: String? = null
                var status: String? = null
                var version: String? = null
                fun flush() {
                    val name = pkg
                    if (name != null && status == "install ok installed") {
                        into.putIfAbsent(name, version ?: "")
                    }
                    pkg = null; status = null; version = null
                }
                file.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        when {
                            line.isEmpty() -> flush()
                            line.startsWith("Package: ") -> pkg = line.substring(9).trim()
                            line.startsWith("Status: ") -> status = line.substring(8).trim()
                            line.startsWith("Version: ") -> version = line.substring(9).trim()
                        }
                    }
                }
                flush()
            } catch (ignored: Exception) {
                // A torn status file (apt mid-write) must not fail the scan;
                // whatever was parsed before the error still counts.
            }
        }

        private fun buildPythonPrefixes(): List<String> {
            val prefixes = mutableListOf(
                "/usr", "/usr/local",
                "/home/ubuntu/.local", "/root/.local"
            )
            prefixes.addAll(CONDA_BASES)
            for (base in CONDA_BASES) {
                for (env in listGuestDirNames("$base/envs")) {
                    prefixes.add("$base/envs/$env")
                }
            }
            for (home in listOf("/home/ubuntu", "/root")) {
                for (env in listGuestDirNames("$home/.conda/envs")) {
                    prefixes.add("$home/.conda/envs/$env")
                }
            }
            return prefixes
        }

        /** site-packages / dist-packages guest dirs across every prefix. */
        private fun buildPythonPackageDirs(): List<String> {
            val dirs = mutableListOf<String>()
            for (prefix in pythonPrefixes) {
                for (lib in listOf("lib", "lib64")) {
                    for (pyDir in listGuestDirNames("$prefix/$lib")) {
                        if (!pyDir.startsWith("python")) continue
                        dirs.add("$prefix/$lib/$pyDir/site-packages")
                        dirs.add("$prefix/$lib/$pyDir/dist-packages")
                    }
                }
            }
            return dirs
        }

        private fun collectPythonModules(): Set<String> {
            val modules = HashSet<String>()
            for (dir in pythonPackageDirs) {
                for (name in listGuestDirNames(dir)) {
                    when {
                        name == "__pycache__" || name.endsWith(".pth") -> Unit
                        name.endsWith(".dist-info") || name.endsWith(".egg-info") -> {
                            DIST_INFO_REGEX.matchEntire(name)?.let { match ->
                                val dist = match.groupValues[1]
                                val version = match.groupValues[2]
                                val module = dist.replace('-', '_')
                                modules.add(module)
                                moduleCopies.getOrPut(module) { mutableListOf() }
                                    .add(dir to version)
                                // scikit_learn dist-info is the sklearn module.
                                for ((pip, mod) in PackageCompat.MODULE_ALIASES) {
                                    if (pip.replace('-', '_')
                                            .equals(module, ignoreCase = true)
                                    ) {
                                        modules.add(mod)
                                        moduleCopies.getOrPut(mod) { mutableListOf() }
                                            .add(dir to version)
                                    }
                                }
                                if (module == "numpy") {
                                    numpyVersionByDir[dir] = version
                                }
                            }
                        }
                        else -> {
                            val fileModule = MODULE_FILE_REGEX.matchEntire(name)
                            if (fileModule != null) {
                                modules.add(fileModule.groupValues[1])
                            } else if (name.all { it.isLetterOrDigit() || it == '_' } &&
                                name.firstOrNull()?.isDigit() != true
                            ) {
                                // Package directory (incl. namespace packages)
                                // or a plain module file.
                                modules.add(name)
                            }
                        }
                    }
                }
            }
            return modules
        }

        private fun detectVenv(): Boolean {
            if (dpkgInstalled.keys.any { it == "python3-venv" || it.matches(Regex("""python3\.\d+-venv""")) }) {
                return true
            }
            // venv lives in the stdlib, next to site-packages.
            val stdlibDirs = pythonPackageDirs
                .map { it.removeSuffix("/site-packages").removeSuffix("/dist-packages") }
                .toSet()
            return stdlibDirs.any { guestExists("$it/venv") }
        }

        private fun detectNvmNodeMajors(): Set<Int> {
            val majors = HashSet<Int>()
            for (home in listOf("/home/ubuntu", "/root")) {
                for (dir in listGuestDirNames("$home/.nvm/versions/node")) {
                    val major = dir.removePrefix("v").substringBefore('.').toIntOrNull()
                    if (major != null) majors.add(major)
                }
            }
            return majors
        }

        // ------------------------------------------------------------------
        // Guest path handling (absolute symlinks never leave the rootfs)
        // ------------------------------------------------------------------

        private fun listGuestDirNames(guestDir: String): Set<String> {
            val dir = resolveGuest(guestDir)
            if (!dir.isDirectory) return emptySet()
            return try {
                dir.list()?.toSet() ?: emptySet()
            } catch (ignored: Exception) {
                emptySet()
            }
        }

        private fun guestExists(guestPath: String): Boolean =
            Files.exists(resolveGuest(guestPath).toPath(), LinkOption.NOFOLLOW_LINKS)

        private fun isExecutableGuest(guestPath: String): Boolean =
            executableCache.getOrPut(guestPath) {
                val resolved = resolveGuest(guestPath)
                Files.exists(resolved.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    isExecutableFile(resolved)
            }

        private fun isExecutableFile(file: File): Boolean {
            if (file.isDirectory) return false
            return try {
                val perms = Files.getPosixFilePermissions(file.toPath())
                PosixFilePermission.OWNER_EXECUTE in perms ||
                    PosixFilePermission.GROUP_EXECUTE in perms ||
                    PosixFilePermission.OTHERS_EXECUTE in perms
            } catch (ignored: Exception) {
                file.canExecute()
            }
        }

        private fun isSmartWrapper(guestPath: String): Boolean =
            wrapperCache.getOrPut(guestPath) {
                val head = readGuestFileHead(guestPath, 8192) ?: return@getOrPut false
                WRAPPER_MARKERS.any { head.contains(it) }
            }

        private fun readGuestFileHead(guestPath: String, maxBytes: Int): String? {
            val file = resolveGuest(guestPath)
            if (!file.isFile) return null
            return try {
                file.inputStream().use { input ->
                    val buffer = ByteArray(maxBytes)
                    var read = 0
                    while (read < maxBytes) {
                        val n = input.read(buffer, read, maxBytes - read)
                        if (n < 0) break
                        read += n
                    }
                    String(buffer, 0, read, Charsets.ISO_8859_1)
                }
            } catch (ignored: Exception) {
                null
            }
        }

        /** Expands a guest glob (one `*`/`?` segment at a time) to paths. */
        private fun expandGuestGlob(pattern: String): List<String> {
            var current = listOf("")
            for (component in pattern.split('/').filter { it.isNotEmpty() }) {
                current = if (component.contains('*') || component.contains('?')) {
                    val regex = Regex(
                        component.split('*').joinToString(".*") { part ->
                            part.split('?').joinToString(".") { Regex.escape(it) }
                        }
                    )
                    current.flatMap { dir ->
                        listGuestDirNames(dir.ifEmpty { "/" })
                            .filter { regex.matches(it) }
                            .map { "$dir/$it" }
                    }
                } else {
                    current.map { "$it/$component" }
                }
                if (current.isEmpty()) break
            }
            return current
        }

        /**
         * Canonical guest path after following symlinks the guest way
         * (absolute targets re-rooted), for `readlink -f` comparisons.
         */
        private fun resolveGuestPath(guestPath: String): String {
            val resolved = mutableListOf<String>()
            val remaining = ArrayDeque(guestPath.split('/').filter { it.isNotEmpty() })
            var hops = 0
            while (remaining.isNotEmpty()) {
                val component = remaining.removeFirst()
                when (component) {
                    "." -> Unit
                    ".." -> if (resolved.isNotEmpty()) resolved.removeAt(resolved.lastIndex)
                    else -> {
                        val candidateGuest = "/" + (resolved + component).joinToString("/")
                        val candidateHost = File(rootfs, candidateGuest.removePrefix("/"))
                        if (Files.isSymbolicLink(candidateHost.toPath()) && ++hops <= 40) {
                            val target = try {
                                Files.readSymbolicLink(candidateHost.toPath())
                            } catch (ignored: Exception) {
                                resolved.add(component)
                                continue
                            }
                            if (target.isAbsolute) resolved.clear()
                            for (part in target.toString().split('/')
                                .filter { it.isNotEmpty() }.asReversed()) {
                                remaining.addFirst(part)
                            }
                        } else {
                            resolved.add(component)
                        }
                    }
                }
            }
            return "/" + resolved.joinToString("/")
        }

        /**
         * Resolves a guest absolute path to a host file, following symlinks
         * the way the guest would: an absolute target is re-rooted inside
         * the rootfs instead of being followed onto the Android host, and a
         * relative target is taken from the link's guest directory.
         */
        private fun resolveGuest(guestPath: String): File {
            var current = rootfs
            val remaining = ArrayDeque(guestPath.split('/').filter { it.isNotEmpty() })
            var hops = 0
            while (remaining.isNotEmpty()) {
                val component = remaining.removeFirst()
                when (component) {
                    "." -> Unit
                    ".." -> {
                        val parent = current.parentFile
                        if (parent != null && current != rootfs) current = parent
                    }
                    else -> {
                        val candidate = File(current, component)
                        if (Files.isSymbolicLink(candidate.toPath())) {
                            if (++hops > 40) return candidate
                            val target = try {
                                Files.readSymbolicLink(candidate.toPath())
                            } catch (ignored: Exception) {
                                return candidate
                            }
                            val targetParts = target.toString().split('/')
                                .filter { it.isNotEmpty() }
                            if (target.isAbsolute) {
                                current = rootfs
                            }
                            // Relative: current is already the link's directory.
                            for (part in targetParts.asReversed()) {
                                remaining.addFirst(part)
                            }
                        } else {
                            current = candidate
                        }
                    }
                }
            }
            return current
        }

        // ------------------------------------------------------------------
        // Expression splitting helpers
        // ------------------------------------------------------------------

        /** Splits on [operator] at paren depth 0, outside quotes. */
        private fun splitTopLevel(expr: String, operator: String): List<String> {
            val parts = mutableListOf<String>()
            var depth = 0
            var quote: Char? = null
            var start = 0
            var i = 0
            while (i < expr.length) {
                val c = expr[i]
                when {
                    quote != null -> if (c == quote) quote = null
                    c == '\'' || c == '"' -> quote = c
                    c == '(' -> depth++
                    c == ')' -> depth--
                    depth == 0 && expr.startsWith(operator, i) -> {
                        parts.add(expr.substring(start, i).trim())
                        i += operator.length
                        start = i
                        continue
                    }
                }
                i++
            }
            parts.add(expr.substring(start).trim())
            return parts.filter { it.isNotEmpty() }
        }

        private fun stripOuterParens(expr: String): String {
            var result = expr.trim()
            while (result.length >= 2 && result.first() == '(' && result.last() == ')') {
                // Only strip when the first '(' matches the final ')'.
                var depth = 0
                var quote: Char? = null
                var wraps = true
                for (i in result.indices) {
                    val c = result[i]
                    when {
                        quote != null -> if (c == quote) quote = null
                        c == '\'' || c == '"' -> quote = c
                        c == '(' -> depth++
                        c == ')' -> {
                            depth--
                            if (depth == 0 && i != result.lastIndex) {
                                wraps = false
                                break
                            }
                        }
                    }
                }
                if (!wraps || depth != 0) break
                result = result.substring(1, result.lastIndex).trim()
            }
            return result
        }
    }
}
