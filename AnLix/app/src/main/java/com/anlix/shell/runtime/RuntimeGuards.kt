package com.anlix.shell.runtime

/**
 * Pure, Android-free guard logic for the runtime layer.
 *
 * Everything here exists because the inline version in [UbuntuRuntime] (or a
 * generated guest script) was wrong in a way that only showed up on a device:
 * chroot quoting that broke on a single quote, conda uninstall deleting the
 * whole PATH line, config files overwritten by competing writers, unbounded
 * command output, and tar extraction reporting success after failures.
 * Keeping the rules here makes them unit-testable without a phone.
 */
object RuntimeGuards {

    // ------------------------------------------------------------------
    // Canonical guest config contents (single writer, no overwrite wars)
    // ------------------------------------------------------------------

    /**
     * The one and only content of /etc/apt/apt.conf.d/99anlix.
     * Previously ensureBashConfigured() wrote a subset and
     * installCommandWrappers() wrote the full set, so whichever ran last
     * silently dropped APT::Sandbox::User / Acquire::Languages.
     */
    const val APT_CONF_99ANLIX: String =
        "DPkg::Lock::Timeout \"60\";\n" +
            "Acquire::ForceIPv4 \"true\";\n" +
            "APT::Get::Assume-Yes \"true\";\n" +
            "APT::Get::AllowUnauthenticated \"false\";\n" +
            "APT::Sandbox::User \"root\";\n" +
            "Acquire::Languages \"none\";\n" +
            // Crash round 2: one download stream per host, bounded retries
            // and timeouts. Parallel acquire + unbounded retries turned a
            // flaky mirror into a process/network burst on the phone.
            "Acquire::Queue-Mode \"access\";\n" +
            "Acquire::Retries \"2\";\n" +
            "Acquire::http::Timeout \"30\";\n" +
            "Acquire::https::Timeout \"30\";\n" +
            "Acquire::http::Pipeline-Depth \"0\";\n" +
            // Deliberately NO global APT::Install-Recommends "false":
            // several catalog entries (LibreOffice, Evince, Firefox, VLC)
            // omit --no-install-recommends and rely on Recommends for
            // fonts/plugins. Entries that are safe without Recommends
            // already pass --no-install-recommends explicitly.
            "Dpkg::Options {\n" +
            "    \"--force-confdef\";\n" +
            "    \"--force-confold\";\n" +
            "};\n"

    /**
     * The one and only content of /etc/pip.conf written by the runtime.
     * The shared cache-dir is load-bearing: with `--no-cache-dir` (the old
     * pkg-install-python behaviour) every conda env re-downloaded the same
     * wheel; one cache makes multi-env sync a local copy.
     */
    const val PIP_CONF: String =
        "[global]\n" +
            "break-system-packages = true\n" +
            "prefer-binary = true\n" +
            "no-compile = true\n" +
            "cache-dir = /home/ubuntu/.cache/pip\n" +
            "disable-pip-version-check = true\n" +
            "no-input = true\n" +
            "timeout = 60\n" +
            "retries = 3\n"

    /**
     * The one and only .condarc content (ubuntu + root). Previously three
     * writers embedded the same literal and drifted. always_copy avoids
     * PRoot hardlink (.l2s) breakage; auto_update_conda off stops a
     * surprise self-update transaction during another install.
     */
    const val CONDARC: String =
        "always_copy: true\n" +
            "auto_activate_base: true\n" +
            "notify_outdated_conda: false\n" +
            "auto_update_conda: false\n"

    /**
     * Shell prefix exporting a governor plan's env, e.g.
     * `export OMP_NUM_THREADS='2' …; `. Values are single-quote escaped,
     * so a plan value can never break out into the guest command.
     */
    fun governorEnvPrefix(plan: com.anlix.shell.model.GovernorPlan): String =
        governorEnvPrefix(plan.env)

    /** [governorEnvPrefix] for a raw env map (caller-filtered plans). */
    fun governorEnvPrefix(env: Map<String, String>): String {
        if (env.isEmpty()) return ""
        return env.entries.joinToString(
            separator = " ", prefix = "export ", postfix = "; "
        ) { (key, value) -> "$key=${ParityEnv.quoteValue(value)}" }
    }

    /** Hostname used consistently in /etc/hostname and /etc/hosts. */
    const val GUEST_HOSTNAME = "anlix"

    private val HOSTS_MANAGED_LINES = listOf(
        "127.0.0.1 localhost localhost.localdomain $GUEST_HOSTNAME ubuntu",
        "127.0.1.1 $GUEST_HOSTNAME",
        "::1 localhost ip6-localhost ip6-loopback",
        "fe00::0 ip6-localnet",
        "ff00::0 ip6-mcastprefix",
        "ff02::1 ip6-allnodes",
        "ff02::2 ip6-allrouters"
    )

    private val HOSTS_MANAGED_NAMES = setOf(
        "localhost", "localhost.localdomain", GUEST_HOSTNAME, "ubuntu",
        "ip6-localhost", "ip6-loopback", "ip6-localnet", "ip6-mcastprefix",
        "ip6-allnodes", "ip6-allrouters"
    )

    /**
     * Merges the managed loopback entries into an existing /etc/hosts,
     * preserving any custom lines the user added. Previously three writers
     * (setup, ensureBashConfigured, syncDnsConfiguration) each overwrote the
     * whole file with a different hostname ("anlix" vs "ubuntu").
     */
    fun mergeHosts(existing: String): String {
        val custom = existing.lines().filter { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@filter false
            if (trimmed.startsWith("#")) return@filter true
            val names = trimmed.split(Regex("\\s+")).drop(1)
            // Drop lines that only carry managed names; keep anything custom.
            names.isEmpty() || names.any { it !in HOSTS_MANAGED_NAMES }
        }
        return (HOSTS_MANAGED_LINES + custom).joinToString("\n") + "\n"
    }

    // ------------------------------------------------------------------
    // Chroot command construction (A5)
    // ------------------------------------------------------------------

    /**
     * Builds the `su -c` script for a rooted chroot session.
     *
     * Every interpolated path/value is single-quote escaped via
     * [ParityEnv.quoteValue], and the guest command is passed as ONE quoted
     * argument to `bash -c`, so a command or working directory containing a
     * single quote or spaces can neither break the script nor inject extra
     * host-side (root) commands. Mounts are guarded with `mountpoint -q` so
     * repeated sessions do not stack bind mounts, and /dev + /dev/pts are
     * bound like the PRoot path does.
     */
    fun buildChrootScript(
        rootfsPath: String,
        volumesPath: String,
        sdcardPath: String,
        guestEnvForSh: String,
        workingDir: String,
        execCmd: String?
    ): String {
        fun q(value: String) = ParityEnv.quoteValue(value)
        fun bindMount(source: String, target: String): String =
            "mountpoint -q ${q(target)} 2>/dev/null || " +
                "mount --bind ${q(source)} ${q(target)} 2>/dev/null || true; "

        val inner = if (execCmd != null) {
            "cd ${q(workingDir)} && $execCmd"
        } else {
            "cd ${q(workingDir)} && exec /bin/bash /usr/local/bin/anlix-shell.sh ${q(workingDir)}"
        }
        val nonInteractive = if (execCmd != null) {
            " DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=a PIP_NO_INPUT=1"
        } else {
            ""
        }

        return buildString {
            append("mkdir -p ")
            append(q("$rootfsPath/dev/shm")).append(' ')
            append(q("$rootfsPath/dev/pts")).append(' ')
            append(q("$rootfsPath/run/shm")).append(' ')
            append(q("$rootfsPath/storage")).append(' ')
            append(q("$rootfsPath${ParityEnv.GUEST_MOUNT_ROOT}")).append(' ')
            append(q("$rootfsPath/sdcard"))
            append(" 2>/dev/null; ")
            append(
                "mountpoint -q ${q("$rootfsPath/dev/shm")} 2>/dev/null || " +
                    "mount -t tmpfs -o rw,nosuid,nodev,mode=1777 tmpfs " +
                    "${q("$rootfsPath/dev/shm")} 2>/dev/null || true; "
            )
            for (path in listOf("/proc", "/sys", "/dev", "/dev/pts", "/storage")) {
                append(bindMount(path, "$rootfsPath$path"))
            }
            append(bindMount(volumesPath, "$rootfsPath${ParityEnv.GUEST_MOUNT_ROOT}"))
            append(bindMount(sdcardPath, "$rootfsPath/sdcard"))
            append("chroot ${q(rootfsPath)} ")
            append("/usr/bin/env -i ")
            append(guestEnvForSh)
            append(nonInteractive)
            append(" /usr/bin/bash -c ")
            append(q(inner))
        }
    }

    // ------------------------------------------------------------------
    // Conda removal from shell rc files (A14, chain 4)
    // ------------------------------------------------------------------

    private val CONDA_DIR_NAMES = listOf("miniforge3", "miniconda3", "anaconda3")

    /**
     * Removes conda from a .bashrc / bash.bashrc without destroying the
     * shell. The main `export PATH=...` line legitimately contains conda
     * directories; deleting every line mentioning miniforge3 (the old
     * behaviour) removed PATH entirely. Here PATH lines keep their
     * non-conda entries, and only dedicated conda lines/blocks are dropped.
     */
    fun stripCondaFromRc(content: String): String {
        var text = content
        text = text.replace(
            Regex("(?s)# >>> conda initialize >>>.*?# <<< conda initialize <<<\\s*"), ""
        )
        text = text.replace(
            Regex("(?s)# >>> AnLix: Auto-activate Conda environment >>>.*?# <<< AnLix: Auto-activate Conda environment <<<\\s*"),
            ""
        )
        text = text.replace(
            Regex("(?s)# AnLix: Auto-activate Conda environment.*?\\bfi\\s*\\bfi\\s*"), ""
        )
        text = text.replace(
            Regex("(?s)# AnLix: Auto-activate Conda environment.*?\\bfi\\s*"), ""
        )

        val out = mutableListOf<String>()
        for (line in text.lines()) {
            val trimmed = line.trim()
            val mentionsConda = CONDA_DIR_NAMES.any { trimmed.contains(it) }
            if (!mentionsConda) {
                out.add(line)
                continue
            }
            val stripped = stripCondaPathEntries(line)
            if (stripped != null) out.add(stripped)
            // else: a dedicated conda line (activate/alias/source) — drop it.
        }
        return dropOrphanedFi(out).joinToString("\n")
    }

    /**
     * If [line] is a PATH assignment, returns it with conda directories
     * removed from the value (or null when nothing but conda was in it).
     * Returns null for non-PATH lines.
     */
    fun stripCondaPathEntries(line: String): String? {
        val match = Regex("""^(\s*(?:export\s+)?PATH=)(["']?)(.*)\2\s*$""").find(line)
            ?: return null
        val prefix = match.groupValues[1]
        val quote = match.groupValues[2]
        val value = match.groupValues[3]
        val kept = value.split(':').filter { entry ->
            entry.isNotEmpty() && CONDA_DIR_NAMES.none { entry.contains(it) }
        }
        if (kept.isEmpty()) return null
        return prefix + quote + kept.joinToString(":") + quote
    }

    /** Drops `fi` lines that have no matching `if` above them. */
    fun dropOrphanedFi(lines: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (line in lines) {
            if (line.trim() == "fi") {
                val ifCount = out.count {
                    val t = it.trim()
                    t.startsWith("if ") || t.startsWith("if [") || t.startsWith("if [[")
                }
                val fiCount = out.count { it.trim() == "fi" }
                if (fiCount < ifCount) out.add(line)
            } else {
                out.add(line)
            }
        }
        return out
    }

    // ------------------------------------------------------------------
    // Smart-wrapper marker (A20, chain 1)
    // ------------------------------------------------------------------

    /**
     * Marker written into every auto-install ("smart") wrapper in
     * /usr/local/bin. Package detection must treat a file carrying this
     * marker as "not installed" — `which git` finding the wrapper is what
     * made the store report uninstalled packages as installed.
     */
    const val SMART_WRAPPER_MARKER = "# anlix-smart-wrapper:"

    fun smartWrapperHeader(cmdName: String, pkgName: String): String =
        "$SMART_WRAPPER_MARKER cmd=$cmdName pkg=$pkgName\n" +
            "# Auto-install stub generated by AnLix. Its presence does NOT mean\n" +
            "# '$pkgName' is installed; package checks must ignore this file.\n"

    /** True when [content] is an AnLix auto-install stub, not the real tool. */
    fun isSmartWrapperContent(content: String): Boolean =
        content.lineSequence().take(5).any { it.startsWith(SMART_WRAPPER_MARKER) }

    // ------------------------------------------------------------------
    // Bounded command output (A19)
    // ------------------------------------------------------------------

    /** Default cap for runCommand's retained output (tail is kept). */
    const val MAX_COMMAND_OUTPUT_CHARS = 512 * 1024

    /**
     * Appends [chunk] to [current], keeping only the last [maxChars]
     * characters. A 30-minute install previously grew a StringBuilder
     * without bound and could OOM the app; the tail is what error
     * reporting actually reads.
     */
    private val PACKAGE_WRITER_REGEX = Regex(
        "\\b(apt-get|apt|dpkg)(?![-\\w])" +
            "|\\bpip3?\\s+install\\b|\\bpython3?\\s+-m\\s+pip\\s+install\\b" +
            "|\\bnpm\\s+(install|i|add)\\b[^|;&]*(-g|--global)" +
            "|\\b(conda|mamba)\\s+(install|create|update)\\b" +
            "|\\bgem\\s+install\\b|\\bcargo\\s+install\\b|\\bgo\\s+install\\b" +
            // AnLix's own installers. The catalog's primary Python path is
            // `pkg-install-python …`, which matched none of the patterns
            // above, so queued heavy installs were not serialised by the
            // package-writer mutex at all (crash round 2). Read-only
            // pkg-check-python deliberately does not match.
            "|\\bpkg-install-python\\b|\\bpkg-uninstall-python\\b" +
            "|\\bpkg-install\\b|\\bpkg-uninstall\\b" +
            "|\\binstall-conda\\b|\\binstall-jupyter\\b|\\binstall-tools\\b" +
            "|\\bconda-sync-packages\\b|\\bensure-pip\\b|\\bensure-node\\b"
    )

    /**
     * True when a guest command writes package state and must therefore
     * hold the single package-writer mutex. Read-only probes (pip show,
     * dpkg-query, apt-cache) deliberately do not match.
     */
    fun isPackageWriterCommand(command: String): Boolean =
        PACKAGE_WRITER_REGEX.containsMatchIn(command)

    /**
     * Descendant pids of [rootPid] from /proc/<pid>/stat contents keyed by
     * pid. comm may contain spaces and parentheses, so fields are read
     * after the last ')': state, ppid, ...
     */
    fun descendantPids(rootPid: Long, statByPid: Map<Long, String>): List<Int> {
        val childrenByParent = HashMap<Long, MutableList<Long>>()
        for ((pid, stat) in statByPid) {
            val afterComm = stat.substringAfterLast(") ").split(" ")
            val ppid = afterComm.getOrNull(1)?.toLongOrNull() ?: continue
            childrenByParent.getOrPut(ppid) { mutableListOf() }.add(pid)
        }
        val result = mutableListOf<Int>()
        val stack = ArrayDeque<Long>()
        stack.addAll(childrenByParent[rootPid].orEmpty())
        while (stack.isNotEmpty()) {
            val pid = stack.removeLast()
            result.add(pid.toInt())
            stack.addAll(childrenByParent[pid].orEmpty())
        }
        return result
    }

    private val SECRET_PATTERNS = listOf(
        Regex("(?i)(token|password|passwd|secret|api[_-]?key|access_token)(\\s*[=:]\\s*)[^\\s&\"']+"),
        Regex("(?i)([?&](?:token|password|key|secret|auth)=)[^&\\s\"']+")
    )

    /** Redacts credential values from log/error text (D1). */
    fun redactSecrets(text: String): String {
        var out = text
        // The URL pattern has no separator group; getOrElse keeps both
        // patterns on one replacement path without IndexOutOfBounds.
        for (p in SECRET_PATTERNS) out = p.replace(out) { m ->
            m.groupValues[1] + m.groupValues.getOrElse(2) { "" } + "[redacted]"
        }
        // Bare 64-hex Jupyter tokens.
        out = out.replace(Regex("\\b[0-9a-f]{64}\\b"), "[redacted-token]")
        return out
    }

    fun boundedAppend(current: String, chunk: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        val combined = current + chunk
        return if (combined.length <= maxChars) combined
        else combined.substring(combined.length - maxChars)
    }

    // ------------------------------------------------------------------
    // Rootfs checksum + tar extraction verdicts (A10)
    // ------------------------------------------------------------------

    /**
     * Parses a `sha256sum`-format file and returns the expected hash for
     * [fileName], or null when the file has no usable entry for it.
     */
    fun parseSha256File(content: String, fileName: String): String? {
        for (line in content.lines()) {
            val parts = line.trim().split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) continue
            val hash = parts[0].lowercase()
            val name = parts[1].trim().removePrefix("*").substringAfterLast('/')
            if (name == fileName && hash.matches(Regex("[0-9a-f]{64}"))) return hash
        }
        return null
    }

    /**
     * Whether a tar extraction with [failedEntries] failures out of
     * [totalEntries] may be promoted. Any failure of a critical path
     * (shell, dynamic linker, dpkg) or a failure rate above 1% means the
     * tree is not trustworthy; a handful of optional-file failures is
     * tolerated but must be reported by the caller.
     */
    fun extractionAcceptable(
        failedEntries: Int,
        totalEntries: Int,
        criticalFailed: Boolean
    ): Boolean {
        if (criticalFailed) return false
        if (totalEntries <= 0) return false
        if (failedEntries <= 0) return true
        return failedEntries * 100 <= totalEntries
    }

    /** Guest paths whose extraction failure makes the rootfs unusable. */
    fun isCriticalRootfsPath(entryName: String): Boolean {
        val name = entryName.removePrefix("./").removePrefix("/")
        return name == "usr/bin/bash" || name == "bin/bash" ||
            name.startsWith("usr/lib/") && name.contains("ld-linux") ||
            name.startsWith("lib/") && name.contains("ld-linux") ||
            name == "usr/bin/dpkg" || name == "etc/passwd"
    }

    // ------------------------------------------------------------------
    // Local-service auth tokens (A17)
    // ------------------------------------------------------------------

    /** Guest-relative paths of the app-generated local auth secrets. */
    const val JUPYTER_TOKEN_GUEST_PATH = "/etc/anlix/jupyter-token"
    const val VNC_PASSWORD_GUEST_PATH = "/etc/anlix/vnc-password"

    /** A Jupyter token is 64 lowercase hex chars (32 random bytes). */
    fun isValidJupyterToken(value: String?): Boolean =
        value != null && value.trim().matches(Regex("[0-9a-f]{64}"))

    /** VNC (RFB) passwords are at most 8 printable, space-free chars. */
    fun isValidVncPassword(value: String?): Boolean =
        value != null && value.trim().matches(Regex("[A-Za-z0-9]{8}"))

    /**
     * Builds the Jupyter server/notebook config with a real token.
     * The token is hex-only, so embedding it in the Python config cannot
     * break out of the quoted string.
     */
    fun jupyterConfigContent(token: String): String {
        require(isValidJupyterToken(token)) { "invalid jupyter token" }
        return listOf(
            "# AnLix Built-in Configuration for Jupyter Server & Notebook",
            "# Auth token: app-generated, stored in $JUPYTER_TOKEN_GUEST_PATH.",
            "# Other apps on this phone cannot use the loopback server without it.",
            "c = get_config()",
            "c.ServerApp.allow_root = True",
            "c.NotebookApp.allow_root = True",
            "c.ServerApp.ip = '127.0.0.1'",
            "c.NotebookApp.ip = '127.0.0.1'",
            "c.ServerApp.port = 8888",
            "c.NotebookApp.port = 8888",
            "c.ServerApp.open_browser = True",
            "c.NotebookApp.open_browser = True",
            "c.ServerApp.browser = '/usr/local/bin/xdg-open %s'",
            "c.NotebookApp.browser = '/usr/local/bin/xdg-open %s'",
            "c.ServerApp.token = '$token'",
            "c.NotebookApp.token = '$token'",
            "c.IdentityProvider.token = '$token'",
            "c.ServerApp.root_dir = '/home/ubuntu'",
            "c.NotebookApp.root_dir = '/home/ubuntu'",
            "c.IPKernelApp.ip = '127.0.0.1'",
            "c.JupyterNotebookApp.expose_app_in_browser = True",
            "c.LabApp.expose_app_in_browser = True",
            "c.JupyterNotebookApp.custom_css = True",
            "c.ServerApp.tornado_settings = {'headers': {'Cache-Control': 'no-cache, no-store, must-revalidate', 'Pragma': 'no-cache'}}",
            "c.NotebookApp.tornado_settings = {'headers': {'Cache-Control': 'no-cache, no-store, must-revalidate', 'Pragma': 'no-cache'}}",
            ""
        ).joinToString("\n")
    }

    // ------------------------------------------------------------------
    // Rooted-chroot delete guard (mountpoints)
    // ------------------------------------------------------------------

    /**
     * Parses /proc/mounts text and returns every mountpoint at or under
     * [rootPath], deepest first (the order unmounting must happen in).
     * Mountpoint fields escape space/tab/newline/backslash as octal
     * (\040 etc.), which is undone here. In rooted chroot mode the guest
     * bind-mounts /proc, /sys, /dev, /storage and /sdcard *inside* the
     * rootfs: recursively deleting through one of those would erase the
     * phone's real storage, so deletion must refuse (or unmount first)
     * whenever this list is non-empty.
     */
    fun mountPointsUnder(mountsText: String, rootPath: String): List<String> {
        val root = rootPath.trimEnd('/')
        if (root.isEmpty()) return emptyList()
        val points = mutableListOf<String>()
        for (line in mountsText.lineSequence()) {
            val fields = line.split(' ')
            if (fields.size < 2) continue
            val mountPoint = unescapeMountField(fields[1])
            if (mountPoint == root || mountPoint.startsWith("$root/")) {
                points.add(mountPoint)
            }
        }
        return points.distinct().sortedByDescending { it.count { ch -> ch == '/' } }
    }

    private fun unescapeMountField(field: String): String {
        if (!field.contains('\\')) return field
        val out = StringBuilder(field.length)
        var i = 0
        while (i < field.length) {
            val c = field[i]
            if (c == '\\' && i + 3 < field.length &&
                field[i + 1] in '0'..'7' && field[i + 2] in '0'..'7' && field[i + 3] in '0'..'7'
            ) {
                val code = (field[i + 1] - '0') * 64 + (field[i + 2] - '0') * 8 + (field[i + 3] - '0')
                out.append(code.toChar())
                i += 4
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    /** Reads the process mount table; empty string when unreadable. */
    fun readProcMounts(): String = try {
        java.io.File("/proc/mounts").readText()
    } catch (e: Exception) {
        ""
    }

    /**
     * Best-effort unmount of [mountPoints] (deepest first) via `su`, for the
     * rooted-chroot case where the mounts were created as root. Returns the
     * mountpoints still present afterwards; an empty result means deletion
     * may proceed. Never throws: a missing/denied `su` simply leaves the
     * mounts in place and the caller must abort the delete.
     */
    fun tryUnmountAll(mountPoints: List<String>): List<String> {
        if (mountPoints.isEmpty()) return emptyList()
        for (point in mountPoints) {
            try {
                val proc = ProcessBuilder(
                    "su", "-c", "umount ${ParityEnv.quoteValue(point)}"
                ).redirectErrorStream(true).start()
                proc.inputStream.readBytes()
                proc.waitFor()
            } catch (e: Exception) {
                // No su / denied: leave it mounted; verification below decides.
            }
        }
        return mountPoints.filter { point ->
            mountPointsUnder(readProcMounts(), point).contains(point)
        }
    }

    /**
     * Recursively deletes [root] without ever descending into a mounted
     * filesystem or following symlinks. A subdirectory whose device id
     * differs from [root]'s is a mountpoint (bind mounts of /proc, /sdcard,
     * ...) and aborts the whole delete; the caller must also have checked
     * [mountPointsUnder] first, because a same-device bind mount is only
     * visible in the mount table. Returns true only when [root] is gone.
     */
    fun deleteTreeGuarded(root: java.io.File): Boolean {
        if (!root.exists() && !java.nio.file.Files.isSymbolicLink(root.toPath())) return true
        val rootDev = deviceId(root.toPath())
        var ok = true
        try {
            java.nio.file.Files.walk(root.toPath()).use { stream ->
                val paths = stream.sorted(java.util.Comparator.reverseOrder())
                    .collect(java.util.stream.Collectors.toList())
                // Refuse up front if any directory is on another device:
                // deleting part of the tree first would leave a half-wiped
                // rootfs behind a still-mounted subtree.
                if (rootDev != null) {
                    for (path in paths) {
                        if (path == root.toPath()) continue
                        if (java.nio.file.Files.isDirectory(path) &&
                            !java.nio.file.Files.isSymbolicLink(path)
                        ) {
                            val dev = deviceId(path)
                            if (dev != null && dev != rootDev) return false
                        }
                    }
                }
                for (path in paths) {
                    try {
                        java.nio.file.Files.deleteIfExists(path)
                    } catch (e: Exception) {
                        ok = false
                    }
                }
            }
        } catch (e: Exception) {
            ok = false
        }
        return ok && !root.exists() &&
            !java.nio.file.Files.isSymbolicLink(root.toPath())
    }

    private fun deviceId(path: java.nio.file.Path): Any? = try {
        java.nio.file.Files.getAttribute(path, "unix:dev")
    } catch (e: Exception) {
        null
    }
}
