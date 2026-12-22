package com.anlix.shell.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.system.Os
import android.util.Log
import com.anlix.shell.model.InstallGovernor
import com.anlix.shell.model.PackageCompat
import com.anlix.shell.util.AnLixLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.Collections
import java.util.TimeZone
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Core runtime manager for the Ubuntu Linux environment.
 * Handles proot/chroot process lifecycle, session creation, and setup.
 */
class UbuntuRuntime(private val context: Context) {

    private val TAG = "UbuntuRuntime"
    private val assetExtractor = AssetExtractor(context)

    val rootfsDir: File get() = assetExtractor.rootfsDir
    val scriptsDir: File get() = assetExtractor.scriptsDir
    val prootBinary: File get() = assetExtractor.prootBinary

    val isRooted: Boolean
        get() {
            return try {
                val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
                val rootPref = prefs.getBoolean("pref_root_mode", false)
                rootPref && RootDetector.isRooted() && RootDetector.canExecuteAsRoot()
            } catch (e: Exception) {
                false
            }
        }
    val deviceAbi: String by lazy { RootDetector.getDeviceAbi() }

    init {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (isReady()) {
                    patchJupyterTemplatesForMobile(rootfsDir)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Notice: auto-patch templates on init: ${e.message}")
            }
        }
    }

    /**
     * Returns true if Ubuntu environment is ready to use.
     */
    fun isReady(): Boolean = assetExtractor.isSetupComplete()

    // Serialised: SetupForegroundService and a UI retry can both reach performSetup,
    // and two concurrent extractions would race on the staging and backup slots.
    private val setupMutex = kotlinx.coroutines.sync.Mutex()

    /** Serializes every package-writing guest command (see PACKAGE_WRITER_REGEX). */
    private val packageWriterMutex = kotlinx.coroutines.sync.Mutex()

    /** Spawn vs stale-artifact cleanup must not interleave. */
    private val spawnLock = Any()

    /**
     * Full setup pipeline: extract binaries, extract rootfs, configure.
     * Callbacks report progress (0.0 to 1.0) and status messages.
     */
    suspend fun performSetup(
        onProgress: (Float, String) -> Unit,
        onError: (String) -> Unit
    ): Boolean = setupMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                // Step 0: Free-space preflight. Extraction of a ~1 GB tree onto a full
                // /data partition dies halfway and leaves an unusable rootfs behind, so
                // stop before touching anything and say why.
                val assetBytes = assetExtractor.rootfsAssetLength()
                if (assetBytes > 0L) {
                    val stat = android.os.StatFs(assetExtractor.filesDir.absolutePath)
                    val available = stat.availableBytes
                    val backupExists = assetExtractor.hasBackupRootfs()
                    val rootfsValid = assetExtractor.hasValidRootfs()
                    if (!SpacePolicy.isSufficient(available, assetBytes, backupExists, rootfsValid)) {
                        val reason = SpacePolicy.insufficientMessage(
                            available, assetBytes, backupExists, rootfsValid
                        )
                        Log.e(TAG, reason)
                        AnLixLog.write(context, "setup", "ERROR", reason)
                        onError(reason)
                        return@withContext false
                    }
                }

                // Step 1: Extract proot binary (10%)
                onProgress(0.0f, "Preparing proot runtime...")
                val prootOk = assetExtractor.extractProot { p, msg ->
                    onProgress(p * 0.1f, msg)
                }
                if (!prootOk) {
                    AnLixLog.write(
                        context, "setup", "ERROR",
                        "proot binary missing or unusable at ${assetExtractor.prootBinary.absolutePath}"
                    )
                    onError("proot runtime is missing from this build — Linux cannot start")
                    return@withContext false
                }

                // Step 2: Extract scripts (15%)
                onProgress(0.1f, "Extracting scripts...")
                val scriptsOk = assetExtractor.extractScripts { p, msg ->
                    onProgress(0.1f + p * 0.05f, msg)
                }
                if (!scriptsOk) {
                    onError("Failed to extract scripts")
                    return@withContext false
                }

                // Step 3: Extract Ubuntu rootfs (large, 15-85%)
                onProgress(0.15f, "Extracting Ubuntu 24.04 rootfs...")
                val rootfsOk = assetExtractor.extractRootfs { p, msg ->
                    onProgress(0.15f + p * 0.70f, msg)
                }
                if (!rootfsOk) {
                    AnLixLog.write(context, "setup", "ERROR", "Rootfs extraction failed (staging/backup swap did not complete)")
                    onError("Failed to extract Ubuntu rootfs")
                    return@withContext false
                }

                // Step 4: Run configuration (85-95%)
                onProgress(0.85f, "Configuring Ubuntu environment...")
                val setupResult = runSetupScript { p, msg ->
                    onProgress(0.85f + p * 0.10f, msg)
                }
                if (setupResult.isFailure) {
                    val err = setupResult.exceptionOrNull()?.message ?: "Unknown configuration error"
                    Log.e(TAG, "Configuration failed: $err", setupResult.exceptionOrNull())
                    AnLixLog.write(context, "setup", "ERROR", "Configuration failed: $err")
                    onError("Configuration failed: $err")
                    return@withContext false
                }

                // Step 5: Pre-seed the apt package index. The minimal rootfs ships an
                // empty /var/lib/apt/lists, so without this every first install pays
                // for two round-trips and looks like it is hanging.
                onProgress(0.93f, "Refreshing package index...")
                seedAptIndex()

                // Step 6: Initialize shared AnLix folder in File Manager & mark complete
                try {
                    com.anlix.shell.util.StorageHelper.setupSharedStorage(context)
                } catch (ignored: Exception) {}
                // Smoke test: actually run a guest command before declaring
                // setup complete. A rootfs that extracts but cannot execute
                // (broken proot, missing loader) previously passed setup and
                // left the user staring at a dead terminal.
                onProgress(0.97f, "Verifying Ubuntu environment...")
                val smoke = runCommand(
                    "echo anlix-smoke-ok && /usr/bin/bash --version | head -n 1",
                    timeoutSeconds = 60L,
                    repairAptOnFailure = false
                )
                if (smoke.first != 0 || !smoke.second.contains("anlix-smoke-ok")) {
                    val reason = "Ubuntu smoke test failed (exit ${smoke.first}): ${smoke.second.take(300)}"
                    Log.e(TAG, reason)
                    AnLixLog.write(context, "setup", "ERROR", reason)
                    onError("Ubuntu environment failed verification — please retry setup")
                    return@withContext false
                }

                assetExtractor.markSetupComplete()
                onProgress(1.0f, "Ubuntu 24.04 ready!")
                Log.i(TAG, "Ubuntu setup complete. Mode: ${if (isRooted) "chroot/root" else "proot/rootless"}")
                true

            } catch (e: Exception) {
                Log.e(TAG, "Setup failed unexpectedly: ${e.message}", e)
                onError("Setup error: ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }
    }

    /**
     * True when the phone currently has an internet-capable network. Apt work is
     * skipped when it does not, and the marker stays unwritten so a later session
     * retries instead of concluding the tools are already there.
     */
    private fun hasInternet(): Boolean = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            val capabilities = cm?.getNetworkCapabilities(cm.activeNetwork)
            capabilities?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        } else {
            @Suppress("DEPRECATION")
            cm?.activeNetworkInfo?.isConnectedOrConnecting == true
        }
    } catch (e: Exception) {
        Log.w(TAG, "Connectivity check notice: ${e.message}")
        true
    }

    /**
     * Downloads the package index once, at the end of setup. The minimal rootfs ships
     * /var/lib/apt/lists empty, so every first install would otherwise pay for two
     * round-trips and look like it hung. Best-effort by design: failing here only
     * makes the next `apt install` slower, never broken.
     */
    private suspend fun seedAptIndex() {
        val marker = File(rootfsDir, APT_INDEX_MARKER)
        if (marker.exists()) return
        if (!hasInternet()) {
            Log.d(TAG, "No network connection; deferred apt index pre-seed")
            return
        }
        try {
            ensureRealDirectory(File(rootfsDir, "etc/anlix"))
            val result = runCommand(
                "apt-get -o DPkg::Lock::Timeout=15 -o Acquire::ForceIPv4=true " +
                        "-o Acquire::Retries=2 update",
                timeoutSeconds = APT_INDEX_TIMEOUT_SECONDS
            )
            if (result.first == 0) {
                safeWriteFile(marker, "1")
                Log.i(TAG, "apt package index pre-seeded ✓")
            } else {
                Log.w(TAG, "apt index pre-seed exit ${result.first}: ${result.second.take(300)}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "apt index pre-seed notice: ${e.message}")
        }
    }

    // =========================================================================
    // Safe File I/O Utilities — handles dangling symlinks, permission issues,
    // and edge cases on Android 14/15/16 FUSE/ext4 filesystems.
    // =========================================================================

    /**
     * Safely writes content to a file. Handles:
     * - Dangling symlinks (deletes them before writing)
     * - Missing parent directories (creates them recursively)
     * - Stale files left from previous incomplete setup
     * - Permission issues (silently handled)
     *
     * @throws Exception only if absolutely unable to write after all fallbacks
     */
    private fun safeWriteFile(file: File, content: String) {
        // Step 1: Ensure parent directory exists and is a real directory
        val parent = file.parentFile
        if (parent != null) {
            ensureRealDirectory(parent)
        }

        // Step 2: Write atomically via a temp file in the same directory +
        // rename. The old delete-then-write left a window where a crash (or
        // a concurrent reader) saw a missing/truncated config, and writing
        // through a pre-existing symlink could redirect the write outside
        // the rootfs. Rename replaces the symlink itself, never its target.
        val tmp = File(parent, ".${file.name}.tmp.${System.nanoTime()}")
        try {
            tmp.writeText(content)
            if (!tmp.renameTo(file)) {
                // Rename can fail across filesystems or over an existing
                // directory; fall back to delete + rename, then direct write.
                safeDelete(file)
                if (!tmp.renameTo(file)) {
                    file.writeText(content)
                    safeDelete(tmp)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Atomic write failed for ${file.name}, trying direct: ${e.message}")
            safeDelete(tmp)
            safeDelete(file)
            file.writeText(content)
        }
    }

    /**
     * Safely reads a file's content, handling dangling symlinks and missing files.
     * Returns empty string if the file can't be read for any reason.
     */
    private fun safeReadFile(file: File): String {
        return try {
            // Check if it's a symlink first
            val path = file.toPath()
            if (Files.isSymbolicLink(path)) {
                // It's a symlink — check if target exists
                val target = Files.readSymbolicLink(path)
                val resolvedTarget = if (target.isAbsolute) target else path.parent.resolve(target)
                if (!Files.exists(resolvedTarget)) {
                    // Dangling symlink — delete it and return empty
                    Log.w(TAG, "Dangling symlink: ${file.name} -> $target, removing")
                    safeDelete(file)
                    return ""
                }
            }
            if (file.exists() && file.isFile && file.canRead()) {
                file.readText()
            } else {
                ""
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cannot read ${file.name}: ${e.message}")
            ""
        }
    }

    /**
     * Ensures a path is a real directory (not a symlink pointing to one).
     * If it's a dangling symlink or a file, removes it and creates a directory.
     */
    private fun ensureRealDirectory(dir: File) {
        try {
            val path = dir.toPath()
            if (Files.isSymbolicLink(path)) {
                // It's a symlink — remove it and create a real directory
                Files.deleteIfExists(path)
            }
        } catch (ignored: Exception) {}

        if (!dir.exists()) {
            dir.mkdirs()
        } else if (!dir.isDirectory) {
            // It's a file where we need a directory — remove and create
            try {
                dir.delete()
                dir.mkdirs()
            } catch (ignored: Exception) {}
        }
    }

    /**
     * Safely deletes a file or symlink, handling all edge cases.
     */
    private fun safeDelete(file: File) {
        try {
            Files.deleteIfExists(file.toPath())
        } catch (e: Exception) {
            try { file.delete() } catch (ignored: Exception) {}
        }
    }

    /**
     * Ensures a dedicated host-backed shared memory directory exists in internal storage
     * and that rootfs mount points (/dev/shm, /run/shm, /tmp) exist with full permissions.
     * This provides standard POSIX shared memory (sem_open, shm_open) required by
     * Python's multiprocessing module, ProcessPoolExecutor, Miniconda, PyTorch, and databases.
     */
    fun ensureSharedMemoryReady(): File {
        val shmDir = File(context.filesDir, "shm")
        if (!shmDir.exists()) {
            shmDir.mkdirs()
        }
        try {
            shmDir.setReadable(true, false)
            shmDir.setWritable(true, false)
            shmDir.setExecutable(true, false)
        } catch (ignored: Exception) {}

        // Ensure guest rootfs directories exist with sticky/open permissions
        try {
            val devDir = File(rootfsDir, "dev")
            ensureRealDirectory(devDir)
            val devShm = File(devDir, "shm")
            ensureRealDirectory(devShm)
            devShm.setReadable(true, false)
            devShm.setWritable(true, false)
            devShm.setExecutable(true, false)

            val runDir = File(rootfsDir, "run")
            ensureRealDirectory(runDir)
            val runShm = File(runDir, "shm")
            ensureRealDirectory(runShm)
            runShm.setReadable(true, false)
            runShm.setWritable(true, false)
            runShm.setExecutable(true, false)

            val tmpDir = File(rootfsDir, "tmp")
            ensureRealDirectory(tmpDir)
            tmpDir.setReadable(true, false)
            tmpDir.setWritable(true, false)
            tmpDir.setExecutable(true, false)
        } catch (e: Exception) {
            Log.w(TAG, "Notice while ensuring guest shm directories: ${e.message}")
        }

        return shmDir
    }


    // =========================================================================
    // Setup Script — Pure Kotlin implementation
    // =========================================================================

    /**
     * Configures Ubuntu environment directly (DNS, hosts, users, bashrc, apt sources).
     * Pure Kotlin implementation — no dependency on host /bin/bash or external binaries.
     *
     * Each step is individually wrapped in try-catch so a non-critical failure
     * (e.g., can't set locale) doesn't abort the entire setup.
     */
    private suspend fun runSetupScript(onProgress: (Float, String) -> Unit): Result<Unit> =
        withContext(Dispatchers.IO) {
            val errors = mutableListOf<String>()

            try {
                onProgress(0.05f, "Creating directories...")
                val etcDir = File(rootfsDir, "etc")
                ensureRealDirectory(etcDir)
                Log.d(TAG, "Setup: etc dir ready at ${etcDir.absolutePath}")

                // 1. DNS (/etc/resolv.conf)
                onProgress(0.10f, "Configuring DNS...")
                try {
                    val resolvConf = File(etcDir, "resolv.conf")
                    safeWriteFile(
                        resolvConf,
                        "nameserver 8.8.8.8\nnameserver 8.8.4.4\nnameserver 1.1.1.1\n"
                    )
                    resolvConf.setReadable(true, false)
                    Log.d(TAG, "Setup: resolv.conf ✓")
                } catch (e: Exception) {
                    Log.e(TAG, "Setup: resolv.conf FAILED: ${e.message}", e)
                    errors.add("resolv.conf: ${e.message}")
                }

                // 2. Hosts (/etc/hosts)
                onProgress(0.15f, "Configuring hosts file...")
                try {
                    val hostsFile = File(etcDir, "hosts")
                    safeWriteFile(
                        hostsFile,
                        RuntimeGuards.mergeHosts(safeReadFile(hostsFile))
                    )
                    hostsFile.setReadable(true, false)
                    Log.d(TAG, "Setup: hosts ✓")
                } catch (e: Exception) {
                    Log.e(TAG, "Setup: hosts FAILED: ${e.message}", e)
                    errors.add("hosts: ${e.message}")
                }

                // 3. Hostname (/etc/hostname)
                onProgress(0.20f, "Configuring hostname...")
                try {
                    val hostnameFile = File(etcDir, "hostname")
                    safeWriteFile(hostnameFile, "anlix\n")
                    hostnameFile.setReadable(true, false)
                    Log.d(TAG, "Setup: hostname ✓")
                } catch (e: Exception) {
                    Log.e(TAG, "Setup: hostname FAILED: ${e.message}", e)
                    errors.add("hostname: ${e.message}")
                }

                // 4. User & Group (/etc/passwd, /etc/group)
                onProgress(0.25f, "Configuring users...")
                try {
                    val passwd = File(etcDir, "passwd")
                    val passwdContent = safeReadFile(passwd)
                    val sb = StringBuilder(passwdContent)
                    if (!passwdContent.endsWith("\n") && passwdContent.isNotEmpty()) sb.append("\n")
                    if (!passwdContent.contains("root:")) {
                        sb.append("root:x:0:0:root:/root:/bin/bash\n")
                    }
                    if (!passwdContent.contains("ubuntu:")) {
                        sb.append("ubuntu:x:1000:1000:Ubuntu User:/home/ubuntu:/bin/bash\n")
                    }
                    safeWriteFile(passwd, sb.toString())
                    passwd.setReadable(true, false)
                    Log.d(TAG, "Setup: passwd ✓")
                } catch (e: Exception) {
                    Log.e(TAG, "Setup: passwd FAILED: ${e.message}", e)
                    errors.add("passwd: ${e.message}")
                }

                try {
                    val group = File(etcDir, "group")
                    val groupContent = safeReadFile(group)
                    val sb = StringBuilder(groupContent)
                    if (!groupContent.endsWith("\n") && groupContent.isNotEmpty()) sb.append("\n")
                    if (!groupContent.contains("root:")) sb.append("root:x:0:\n")
                    if (!groupContent.contains("ubuntu:")) sb.append("ubuntu:x:1000:\n")
                    if (!groupContent.contains("sudo:")) sb.append("sudo:x:27:ubuntu\n")
                    if (!groupContent.contains("adm:")) sb.append("adm:x:4:ubuntu\n")
                    safeWriteFile(group, sb.toString())
                    group.setReadable(true, false)
                    Log.d(TAG, "Setup: group ✓")
                } catch (e: Exception) {
                    Log.e(TAG, "Setup: group FAILED: ${e.message}", e)
                    errors.add("group: ${e.message}")
                }

                // 5. Sudoers (/etc/sudoers.d/anlix)
                onProgress(0.35f, "Configuring permissions...")
                try {
                    val sudoersDir = File(etcDir, "sudoers.d")
                    ensureRealDirectory(sudoersDir)
                    val sudoersFile = File(sudoersDir, "anlix")
                    safeWriteFile(
                        sudoersFile,
                        "ALL ALL=(ALL:ALL) NOPASSWD: ALL\nroot ALL=(ALL:ALL) NOPASSWD: ALL\nubuntu ALL=(ALL:ALL) NOPASSWD: ALL\n"
                    )
                    sudoersFile.setReadable(true, false)
                    Log.d(TAG, "Setup: sudoers ✓")
                } catch (e: Exception) {
                    Log.e(TAG, "Setup: sudoers FAILED: ${e.message}", e)
                    errors.add("sudoers: ${e.message}")
                }

                // 6. Install command wrappers in /usr/local/bin: sudo, su, whoami, who, id
                onProgress(0.45f, "Installing shell wrappers...")
                installCommandWrappers()

                // 7. APT sources (/etc/apt/sources.list)
                onProgress(0.55f, "Configuring APT package sources...")
                try {
                    val aptDir = File(etcDir, "apt")
                    ensureRealDirectory(aptDir)
                    val sourcesListD = File(aptDir, "sources.list.d")
                    if (sourcesListD.exists()) {
                        File(sourcesListD, "ubuntu.sources").delete()
                    }

                    val sourcesList = File(aptDir, "sources.list")
                    safeWriteFile(
                        sourcesList,
                        """
                        deb http://ports.ubuntu.com/ubuntu-ports noble main restricted universe multiverse
                        deb http://ports.ubuntu.com/ubuntu-ports noble-updates main restricted universe multiverse
                        deb http://ports.ubuntu.com/ubuntu-ports noble-security main restricted universe multiverse
                        deb http://ports.ubuntu.com/ubuntu-ports noble-backports main restricted universe multiverse
                        """.trimIndent() + "\n"
                    )
                    sourcesList.setReadable(true, false)
                    Log.d(TAG, "Setup: apt sources ✓")
                } catch (e: Exception) {
                    Log.e(TAG, "Setup: apt sources FAILED: ${e.message}", e)
                    errors.add("apt: ${e.message}")
                }

                // 8. /etc/profile.d/anlix.sh
                onProgress(0.65f, "Configuring environment profiles...")
                try {
                    val profileDir = File(etcDir, "profile.d")
                    ensureRealDirectory(profileDir)
                    val profileFile = File(profileDir, "anlix.sh")
                    safeWriteFile(
                        profileFile,
                        """
                        export TERM=xterm-256color
                        export COLORTERM=truecolor
                        export LANG=C.UTF-8
                        export LC_ALL=C.UTF-8
                        export ANDROID_HOST=true
                        """.trimIndent() + "\n"
                    )
                    profileFile.setReadable(true, false)
                    Log.d(TAG, "Setup: profile.d ✓")
                } catch (e: Exception) {
                    Log.e(TAG, "Setup: profile.d FAILED: ${e.message}", e)
                    errors.add("profile: ${e.message}")
                }

                // 9. Locale files
                onProgress(0.70f, "Configuring locale...")
                try {
                    val localeGen = File(etcDir, "locale.gen")
                    safeWriteFile(localeGen, "C.UTF-8 UTF-8\nen_US.UTF-8 UTF-8\n")
                    val localeConf = File(etcDir, "locale.conf")
                    safeWriteFile(localeConf, "LANG=C.UTF-8\nLC_ALL=C.UTF-8\n")
                    Log.d(TAG, "Setup: locale ✓")
                } catch (e: Exception) {
                    Log.w(TAG, "Setup: locale FAILED (non-critical): ${e.message}")
                }

                // 10. /home/ubuntu & /root bash environments
                onProgress(0.80f, "Setting up bash environment...")
                installBashEnvironments()
                installJupyterAndNetlinkFixes()

                // 11. Ensure essential mount points and directories exist
                onProgress(0.90f, "Creating mount points & shared memory...")
                listOf("tmp", "proc", "sys", "dev", "dev/pts", "dev/shm", "run", "run/shm", "run/user/1000", "root", "home", "home/ubuntu", "sdcard", "storage", "mnt").forEach { dir ->
                    try {
                        ensureRealDirectory(File(rootfsDir, dir))
                    } catch (e: Exception) {
                        Log.w(TAG, "Setup: mkdir $dir failed: ${e.message}")
                    }
                }
                ensureSharedMemoryReady()
                Log.d(TAG, "Setup: mount points & shm ready ✓")

                // 12. Set permissions for /tmp, /dev/shm, /run/shm (writable by all)
                onProgress(0.95f, "Setting permissions...")
                listOf("tmp", "dev/shm", "run/shm", "run/user/1000").forEach { dirName ->
                    try {
                        val d = File(rootfsDir, dirName)
                        d.setReadable(true, false)
                        d.setWritable(true, false)
                        d.setExecutable(true, false)
                    } catch (ignored: Exception) {}
                }

                onProgress(1.0f, "Configuration complete!")

                // Check for critical failures
                if (errors.isNotEmpty()) {
                    val criticalErrors = errors.filter { err ->
                        // These are critical — setup cannot succeed without them
                        err.startsWith("resolv.conf:") || err.startsWith("bashrc:")
                    }
                    if (criticalErrors.isNotEmpty()) {
                        Log.e(TAG, "Setup completed with critical errors: $criticalErrors")
                        throw RuntimeException("Critical setup failures: ${criticalErrors.joinToString("; ")}")
                    }
                    // Non-critical errors: log but continue. Persist them so
                    // they are visible in diagnostics, not only in logcat.
                    Log.w(TAG, "Setup completed with ${errors.size} non-critical warning(s): $errors")
                    AnLixLog.write(context, "setup", "WARN", "non-critical: ${errors.joinToString("; ")}")
                }

                Log.i(TAG, "Setup configuration completed successfully!")

            } catch (e: Exception) {
                Log.e(TAG, "Setup configuration failed: ${e.message}", e)
                return@withContext Result.failure(e)
            }

            Result.success(Unit)
        }

    /**
     * Ensures /root/.bashrc and /root/.profile are properly written without
     * any blocking checks, so prompt and welcome banner always appear.
     */
    /**
     * Ensures /root/.bashrc, /root/.profile, and /root/anlix-shell.sh
     * are properly written with interactive PTY support and shared folder symlinks.
     */
    private val isBashConfiguredOnce = AtomicBoolean(false)
    private val bashConfigLock = Any()

    fun resetBashConfiguredFlag() {
        isBashConfiguredOnce.set(false)
    }

    private fun ensureBashConfigured(force: Boolean = false) {
        if (isBashConfiguredOnce.get() && !force) return
        // Serialise: two sessions starting together both rewrote the same
        // config files (passwd/group/hosts/99anlix) concurrently.
        synchronized(bashConfigLock) {
            if (isBashConfiguredOnce.get() && !force) return
            ensureBashConfiguredLocked()
        }
    }

    private fun ensureBashConfiguredLocked() {
        try {
            ensureSharedMemoryReady()
            val etcDir = File(rootfsDir, "etc")
            ensureRealDirectory(etcDir)

            // 1. Ensure /etc/passwd has both root (UID 0) and ubuntu (UID 1000)
            try {
                val passwdFile = File(etcDir, "passwd")
                val existing = if (passwdFile.exists()) passwdFile.readText() else ""
                val sb = StringBuilder(existing)
                if (!existing.endsWith("\n") && existing.isNotEmpty()) {
                    sb.append("\n")
                }
                if (!existing.contains("root:")) {
                    sb.append("root:x:0:0:root:/root:/bin/bash\n")
                }
                if (!existing.contains("ubuntu:")) {
                    sb.append("ubuntu:x:1000:1000:Ubuntu User:/home/ubuntu:/bin/bash\n")
                }
                val updatedPasswd = sb.toString()
                if (updatedPasswd != existing) {
                    safeWriteFile(passwdFile, updatedPasswd)
                    passwdFile.setReadable(true, false)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Passwd config notice: ${e.message}")
            }

            // 2. Ensure /etc/group has root, ubuntu, sudo, adm, and Android supplementary GIDs
            try {
                val groupFile = File(etcDir, "group")
                val existing = if (groupFile.exists()) groupFile.readText() else ""
                val sb = StringBuilder(existing)
                if (!existing.endsWith("\n") && existing.isNotEmpty()) {
                    sb.append("\n")
                }
                if (!existing.contains("root:")) {
                    sb.append("root:x:0:\n")
                }
                if (!existing.contains("ubuntu:")) {
                    sb.append("ubuntu:x:1000:\n")
                }
                if (!existing.contains("sudo:")) {
                    sb.append("sudo:x:27:ubuntu\n")
                }
                if (!existing.contains("adm:")) {
                    sb.append("adm:x:4:ubuntu\n")
                }

                // Add Android supplementary GIDs to avoid "groups: cannot find name for group ID" warnings
                val androidGids = mutableSetOf(1000, 1015, 1028, 1077, 1078, 1079, 2001, 3003, 9997, 20522, 50522)
                try {
                    val status = File("/proc/self/status").readLines()
                    for (line in status) {
                        if (line.startsWith("Groups:") || line.startsWith("Gid:")) {
                            line.substringAfter(":").trim().split(Regex("\\s+")).forEach {
                                it.toIntOrNull()?.let { gid -> androidGids.add(gid) }
                            }
                        }
                    }
                } catch (ignored: Exception) {}

                for (gid in androidGids) {
                    if (!existing.contains(":$gid:")) {
                        sb.append("aid_$gid:x:$gid:ubuntu,root\n")
                    }
                }

                val updatedGroup = sb.toString()
                if (updatedGroup != existing) {
                    safeWriteFile(groupFile, updatedGroup)
                    groupFile.setReadable(true, false)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Group config notice: ${e.message}")
            }

            // 3. Sudoers permissions (/etc/sudoers.d/anlix)
            try {
                val sudoersDir = File(etcDir, "sudoers.d")
                ensureRealDirectory(sudoersDir)
                val sudoersFile = File(sudoersDir, "anlix")
                safeWriteFile(
                    sudoersFile,
                    "ALL ALL=(ALL:ALL) NOPASSWD: ALL\nroot ALL=(ALL:ALL) NOPASSWD: ALL\nubuntu ALL=(ALL:ALL) NOPASSWD: ALL\n"
                )
                sudoersFile.setReadable(true, false)
            } catch (e: Exception) {
                Log.w(TAG, "Sudoers notice: ${e.message}")
            }

            // 4. Install command wrappers in /usr/local/bin: sudo, su, whoami, who, id
            installCommandWrappers()

            // 5. Setup /home/ubuntu & /root environments (.bashrc, .profile, shell launcher)
            installBashEnvironments()

            // 6. Ensure system-wide C.UTF-8 locale to eliminate setlocale warnings
            try {
                val defaultDir = File(etcDir, "default")
                ensureRealDirectory(defaultDir)
                val defaultLocale = File(defaultDir, "locale")
                safeWriteFile(defaultLocale, "LANG=C.UTF-8\nLC_ALL=C.UTF-8\n")
                defaultLocale.setReadable(true, false)

                val envFile = File(etcDir, "environment")
                safeWriteFile(envFile, "LANG=C.UTF-8\nLC_ALL=C.UTF-8\nPATH=\"/home/ubuntu/.local/bin:/root/.local/bin:/home/ubuntu/go/bin:/root/go/bin:/home/ubuntu/.cargo/bin:/root/.cargo/bin:/home/ubuntu/miniforge3/bin:/home/ubuntu/miniforge3/condabin:/root/miniconda3/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games\"\n")
                envFile.setReadable(true, false)

                val localeConf = File(etcDir, "locale.conf")
                safeWriteFile(localeConf, "LANG=C.UTF-8\nLC_ALL=C.UTF-8\n")
                localeConf.setReadable(true, false)

                val profileD = File(etcDir, "profile.d")
                ensureRealDirectory(profileD)
                val localeProfile = File(profileD, "00-locale.sh")
                safeWriteFile(localeProfile, "export LANG=C.UTF-8\nexport LC_ALL=C.UTF-8\n")
                localeProfile.setReadable(true, false)

                val pathsProfile = File(profileD, "01-paths.sh")
                safeWriteFile(pathsProfile, "export PATH=\"/home/ubuntu/.local/bin:/root/.local/bin:/home/ubuntu/go/bin:/root/go/bin:/home/ubuntu/.cargo/bin:/root/.cargo/bin:\$PATH\"\n")
                pathsProfile.setReadable(true, false)

                val colorsProfile = File(profileD, "02-colors.sh")
                val colorsContent = listOf(
                    "# AnLix Clean Terminal Colors",
                    "# Prevent ugly bright green/black background on other-writable (ow) and sticky (tw/st) folders",
                    "if command -v dircolors >/dev/null 2>&1; then",
                    "    eval \"\$(dircolors -b 2>/dev/null)\"",
                    "fi",
                    "if [ -n \"\$LS_COLORS\" ]; then",
                    "    export LS_COLORS=\"\$(echo \"\$LS_COLORS\" | sed 's/ow=[0-9;]*/ow=01;34/g; s/tw=[0-9;]*/tw=01;34/g; s/st=[0-9;]*/st=01;34/g'):ow=01;34:tw=01;34:st=01;34:\"",
                    "else",
                    "    export LS_COLORS=\"rs=0:di=01;34:ln=01;36:mh=00:pi=40;33:so=01;35:do=01;35:bd=40;33;01:cd=40;33;01:or=40;31;01:mi=00:su=37;41:sg=30;43:ca=00:tw=01;34:ow=01;34:st=01;34:ex=01;32:\"",
                    "fi\n"
                ).joinToString("\n")
                safeWriteFile(colorsProfile, colorsContent)
                colorsProfile.setReadable(true, false)

                val bashBashrc = File(etcDir, "bash.bashrc")
                val pathExportLine = "export PATH=\"/home/ubuntu/.local/bin:/root/.local/bin:/home/ubuntu/go/bin:/root/go/bin:/home/ubuntu/.cargo/bin:/root/.cargo/bin:/home/ubuntu/miniforge3/bin:/home/ubuntu/miniforge3/condabin:/root/miniconda3/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games:\$PATH\"\n"
                val cmdNotFoundContent = "\n# AnLix Smart Command Not Found Handler for Python libraries & Conda\n" +
                    "command_not_found_handle() {\n" +
                    "    local cmd=\"\$1\"\n" +
                    "    local arg=\"\$2\"\n" +
                    "    if [ \"\$cmd\" = \"conda\" ] || [ \"\$cmd\" = \"mamba\" ]; then\n" +
                    "        echo \"conda: command not found (Miniconda / Miniforge not installed yet. You can install it from Libraries & Packages)\" >&2\n" +
                    "        return 127\n" +
                    "    fi\n" +
                    "    local py=\"\"\n" +
                    "    if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/python\" ]; then\n" +
                    "        py=\"\$CONDA_PREFIX/bin/python\"\n" +
                    "    elif [ -x /home/ubuntu/miniforge3/bin/python ]; then\n" +
                    "        py=\"/home/ubuntu/miniforge3/bin/python\"\n" +
                    "    elif [ -x /root/miniconda3/bin/python ]; then\n" +
                    "        py=\"/root/miniconda3/bin/python\"\n" +
                    "    elif command -v python3 >/dev/null 2>&1; then\n" +
                    "        py=\"\$(command -v python3)\"\n" +
                    "    fi\n" +
                    "    if [ -n \"\$py\" ]; then\n" +
                    "        local mod=\"\${cmd//-/_}\"\n" +
                    "        if \"\$py\" -c \"import \$mod\" >/dev/null 2>&1; then\n" +
                    "            local ver\n" +
                    "            ver=\"\$(\"\$py\" -c \"import \$mod as _m; print(getattr(_m, '__version__', 'installed'))\" 2>/dev/null)\"\n" +
                    "            if [ \"\$arg\" = \"--version\" ] || [ \"\$arg\" = \"-v\" ] || [ \"\$arg\" = \"-V\" ]; then\n" +
                    "                echo \"\$cmd \$ver\"\n" +
                    "                return 0\n" +
                    "            fi\n" +
                    "            echo -e \"\\033[1;36m[AnLix]\\033[0m '\$cmd' is an installed Python library (v\$ver).\"\n" +
                    "            echo -e \"To use it in Python:\"\n" +
                    "            echo -e \"  \\033[1;33m\$py -c 'import \$mod'\\033[0m\"\n" +
                    "            echo -e \"  OR start Python interactive shell: \\033[1;32m\$py\\033[0m\"\n" +
                    "            return 0\n" +
                    "        fi\n" +
                    "    fi\n" +
                    "    echo \"bash: \$cmd: command not found\" >&2\n" +
                    "    return 127\n" +
                    "}\n"

                if (bashBashrc.exists()) {
                    var content = bashBashrc.readText()
                    var modified = false
                    if (!content.contains("/home/ubuntu/.local/bin")) {
                        content = "$content\n$pathExportLine"
                        modified = true
                    }
                    if (!content.contains("ow=01;34")) {
                        content = "$content\n$colorsContent"
                        modified = true
                    }
                    if (!content.contains("command_not_found_handle")) {
                        content = "$content\n$cmdNotFoundContent"
                        modified = true
                    }
                    if (modified) {
                        safeWriteFile(bashBashrc, content)
                    }
                } else {
                    safeWriteFile(bashBashrc, "$pathExportLine\n$colorsContent\n$cmdNotFoundContent")
                }
                bashBashrc.setReadable(true, false)
            } catch (e: Exception) {
                Log.w(TAG, "Locale config notice: ${e.message}")
            }

            // 7. Install ZeroMQ netlink fix and built-in Jupyter / IPython configurations
            installJupyterAndNetlinkFixes()

            // 8. Configure APT globally to eliminate lock collisions, force IPv4, and auto-assume yes
            try {
                val aptConfD = File(etcDir, "apt/apt.conf.d")
                ensureRealDirectory(aptConfD)
                val mlAptConf = File(aptConfD, "99anlix")
                // Canonical content (RuntimeGuards): this writer previously
                // dropped APT::Sandbox::User/Acquire::Languages that
                // installCommandWrappers had written (overwrite war).
                safeWriteFile(mlAptConf, RuntimeGuards.APT_CONF_99ANLIX)
                mlAptConf.setReadable(true, false)
            } catch (e: Exception) {
                Log.w(TAG, "Apt config notice: ${e.message}")
            }

            // 8. Ensure valid /etc/hosts with localhost and ubuntu mappings
            try {
                val hostsFile = File(etcDir, "hosts")
                safeWriteFile(hostsFile, RuntimeGuards.mergeHosts(safeReadFile(hostsFile)))
                hostsFile.setReadable(true, false)
            } catch (e: Exception) {
                Log.w(TAG, "Hosts notice: ${e.message}")
            }

            // 9. Ensure valid 32-character machine-id exists for DBus & desktop
            try {
                val machineIdFile = File(etcDir, "machine-id")
                if (!machineIdFile.exists() || machineIdFile.length() < 32) {
                    val uuid = java.util.UUID.randomUUID().toString().replace("-", "")
                    safeWriteFile(machineIdFile, "$uuid\n")
                    machineIdFile.setReadable(true, false)
                }
                val dbusDir = File(rootfsDir, "var/lib/dbus")
                ensureRealDirectory(dbusDir)
                val dbusMachineId = File(dbusDir, "machine-id")
                if (!dbusMachineId.exists()) {
                    safeWriteFile(dbusMachineId, machineIdFile.readText())
                    dbusMachineId.setReadable(true, false)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Machine-id notice: ${e.message}")
            }
            isBashConfiguredOnce.set(true)
        } catch (e: Exception) {
            Log.w(TAG, "Notice: ensureBashConfigured: ${e.message}")
        }
    }

    /**
     * Cleans up any stale PRoot temporary files, dead IPC sockets, semaphores,
     * and lock files from previous crashed, forcefully stopped, or aborted sessions.
     * Guarantees that subsequent PRoot launches never hang on dead socket locks.
     */
    /**
     * Processes spawned by [createSessionProcess]. Stale-artifact cleanup
     * must never delete proot_tmp/shm files out from under a live session
     * (chain 7: app-start cleanup racing the first terminal).
     */
    private val liveSessionProcesses: MutableSet<Process> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Process, Boolean>()))

    private fun hasLiveSessionProcess(): Boolean {
        synchronized(liveSessionProcesses) {
            liveSessionProcesses.removeAll { !it.isAlive }
            return liveSessionProcesses.isNotEmpty()
        }
    }

    fun cleanupStaleProotArtifacts() {
        synchronized(spawnLock) { cleanupStaleProotArtifactsLocked() }
    }

    /**
     * Session registry for cross-process cleanup safety: each app process
     * that spawns a guest session leaves `filesDir/locks/session-registry-<pid>`
     * (content: spawn timestamp). [hasLiveSessionProcess] only sees this
     * process's children; without the registry, process B starting up would
     * wipe proot_tmp/shm/guest-/tmp locks out from under process A's live
     * install. Liveness is decided by /proc (a heartbeat file alone goes
     * stale during a long session); the timestamp is only a fallback when
     * /proc/<pid>/cmdline is unreadable. Dead pids' files are pruned.
     */
    private fun registerSessionHeartbeat() {
        try {
            val lockDir = File(context.filesDir, "locks")
            lockDir.mkdirs()
            File(lockDir, "session-registry-${android.os.Process.myPid()}")
                .writeText(System.currentTimeMillis().toString())
        } catch (ignored: Exception) {}
    }

    private fun otherProcessSessionActive(): Boolean {
        val lockDir = File(context.filesDir, "locks")
        val files = lockDir.listFiles { f -> f.name.startsWith("session-registry-") }
            ?: return false
        val myPid = android.os.Process.myPid()
        var active = false
        for (file in files) {
            val pid = file.name.removePrefix("session-registry-").toIntOrNull() ?: continue
            if (pid == myPid) continue
            if (!File("/proc/$pid").exists()) {
                try { file.delete() } catch (ignored: Exception) {}
                continue
            }
            val cmdline = try {
                File("/proc/$pid/cmdline").readBytes()
                    .toString(Charsets.UTF_8).replace('\u0000', ' ')
            } catch (e: Exception) {
                ""
            }
            val heartbeatFresh =
                System.currentTimeMillis() - file.lastModified() < 30L * 60L * 1000L
            // Same-app process (cmdline carries the package name), or an
            // unreadable cmdline with a fresh heartbeat: assume live.
            // A recycled pid belonging to another app is not our session.
            if (cmdline.contains(context.packageName) ||
                (cmdline.isBlank() && heartbeatFresh)
            ) {
                active = true
            }
        }
        return active
    }

    private fun cleanupStaleProotArtifactsLocked() {
        if (hasLiveSessionProcess()) {
            Log.d(TAG, "Skipping stale-artifact cleanup: a session is live")
            return
        }
        if (otherProcessSessionActive()) {
            // proot_tmp/shm/guest-/tmp are shared, not per-process: there
            // is no "own" subset that is safe to delete while another app
            // process has a session. Skip the whole sweep; the owning
            // process (or the next cold start) cleans up.
            Log.d(TAG, "Skipping stale-artifact cleanup: another AnLix process is active")
            return
        }
        try {
            // 1. Wipe dedicated proot_tmp directory where PRoot creates sockets & SysV IPC files
            val prootTmpDir = File(context.cacheDir, "proot_tmp")
            if (prootTmpDir.exists()) {
                RuntimeGuards.deleteTreeGuarded(prootTmpDir)
            }
            prootTmpDir.mkdirs()
            try {
                prootTmpDir.setReadable(true, false)
                prootTmpDir.setWritable(true, false)
                prootTmpDir.setExecutable(true, false)
            } catch (ignored: Exception) {}

            // 2. Clean any orphaned proot sockets / lock files directly in cacheDir
            context.cacheDir.listFiles()?.forEach { file ->
                if (file.name.startsWith("proot") ||
                    file.name.endsWith(".sock") ||
                    file.name.endsWith(".lock") ||
                    file.name.endsWith(".ipc") ||
                    file.name.contains("socket", ignoreCase = true)
                ) {
                    try { RuntimeGuards.deleteTreeGuarded(file) } catch (ignored: Exception) {}
                }
            }

            // 3. Clean stale semaphores, shared memory segments, and locks from host-backed shm
            val shmDir = File(context.filesDir, "shm")
            if (shmDir.exists() && shmDir.isDirectory) {
                shmDir.listFiles()?.forEach { file ->
                    if (file.name.startsWith("sem.") ||
                        file.name.startsWith("shm.") ||
                        file.name.endsWith(".lock") ||
                        file.name.startsWith(com.anlix.shell.util.RootfsIpcPaths.URL_TRIGGER) ||
                        file.name.startsWith(com.anlix.shell.util.RootfsIpcPaths.REQUEST_PREFIX) ||
                        file.name.startsWith(com.anlix.shell.util.RootfsIpcPaths.RESPONSE_PREFIX)
                    ) {
                        try { file.delete() } catch (ignored: Exception) {}
                    }
                }
            }

            // 4. Clean guest rootfs /tmp of stale X11, proot, and session locks
            val guestTmp = File(rootfsDir, "tmp")
            if (guestTmp.exists() && guestTmp.isDirectory) {
                guestTmp.listFiles()?.forEach { file ->
                    if (file.name.startsWith(".X") ||
                        file.name.endsWith(".lock") ||
                        file.name.endsWith(".pid") ||
                        file.name.startsWith(com.anlix.shell.util.RootfsIpcPaths.URL_TRIGGER) ||
                        file.name.startsWith(com.anlix.shell.util.RootfsIpcPaths.REQUEST_PREFIX) ||
                        file.name.startsWith(com.anlix.shell.util.RootfsIpcPaths.RESPONSE_PREFIX) ||
                        file.name == ".X11-unix"
                    ) {
                        try { RuntimeGuards.deleteTreeGuarded(file) } catch (ignored: Exception) {}
                    }
                }
            }

            // 5. Clean APT and DPKG locks
            cleanupAptLocks()

            // 6. Ensure false-positive Conda/Mamba wrappers are deleted if Conda is not installed
            if (!isCondaInstalled()) {
                val usrLocalBin = File(rootfsDir, "usr/local/bin")
                if (usrLocalBin.exists()) {
                    val cw = File(usrLocalBin, "conda")
                    if (cw.exists()) cw.delete()
                    val mw = File(usrLocalBin, "mamba")
                    if (mw.exists()) mw.delete()
                }
            }

            Log.d(TAG, "Stale PRoot artifacts and IPC locks cleaned successfully")
        } catch (e: Exception) {
            Log.w(TAG, "Notice while cleaning stale PRoot artifacts: ${e.message}")
        }
    }

    /**
     * Apt/dpkg lock files are flock-based: the file existing means nothing,
     * only a held flock does, and deleting the file while a process holds
     * the flock lets a second apt start and corrupts dpkg state. So this
     * deliberately deletes nothing — every apt path instead waits via
     * DPkg::Lock::Timeout. Kept as a named step so call sites that used to
     * "clean locks" before an install stay explicit about the policy.
     */
    fun cleanupAptLocks() {
        if (isAptBusy()) {
            Log.w(TAG, "apt/dpkg is running; installs will wait on DPkg::Lock::Timeout")
        }
    }

    /**
     * True while a guest apt/dpkg is genuinely running. The command line of a guest
     * process does not contain "proot" — proot execs it in place — so matching on
     * proot used to report "idle" for a live installer and let lock files be deleted
     * from under it.
     */
    fun isAptBusy(): Boolean {
        return try {
            val process = Runtime.getRuntime().exec(
                arrayOf(
                    "sh", "-c",
                    "ps -A -o ARGS 2>/dev/null | " +
                        "grep -E '(^|[ /])(apt-get|apt|dpkg|unattended-upgr)([ /]|$)' | grep -v grep"
                )
            )
            // Read on a side thread: readText() before waitFor meant the
            // timeout could never fire if ps wedged.
            val outputRef = java.util.concurrent.atomic.AtomicReference("")
            val readerThread = Thread {
                runCatching {
                    outputRef.set(process.inputStream.bufferedReader().use { it.readText() })
                }
            }.apply { isDaemon = true; start() }
            val finished = process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            readerThread.join(500)
            outputRef.get().isNotBlank()
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Dynamically synchronizes host Android network DNS servers and fallback public nameservers
     * into Ubuntu rootfs /etc/resolv.conf and /etc/hosts.
     * Prevents "Temporary failure in name resolution" when connected to Wi-Fi routers or mobile data.
     */
    /**
     * Cache key of the last successful DNS sync: ConnectivityManager DNS
     * list + resolv.conf/hosts lengths. syncDnsConfiguration runs before
     * every session, and the old version spawned a `getprop` process and
     * rewrote resolv.conf every single time even when nothing changed.
     */
    @Volatile
    private var lastDnsCacheKey: String? = null

    private val fallbackDnsServers = listOf(
        "1.1.1.1",          // Cloudflare
        "8.8.8.8",          // Google
        "1.0.0.1",          // Cloudflare secondary
        "8.8.4.4",          // Google secondary
        "9.9.9.9",          // Quad9
        "208.67.222.222"    // OpenDNS
    )

    fun syncDnsConfiguration() {
        try {
            val etcDir = File(rootfsDir, "etc")
            if (!etcDir.exists()) return

            // 1. Extract active DNS from Android ConnectivityManager (Current Wi-Fi / Mobile DNS).
            // This is a binder call, not a process, so it is cheap enough
            // to run on every call and use as the cache key.
            val cmDns = LinkedHashSet<String>()
            try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                    val activeNetwork = cm?.activeNetwork
                    val linkProperties = cm?.getLinkProperties(activeNetwork)
                    linkProperties?.dnsServers?.forEach { inetAddr ->
                        val host = inetAddr.hostAddress
                        // Prioritize IPv4 DNS addresses
                        if (!host.isNullOrBlank() && !host.contains(":") && !host.startsWith("127.")) {
                            cmDns.add(host)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "DNS from ConnectivityManager notice: ${e.message}")
            }

            val resolvConf = File(etcDir, "resolv.conf")
            val hostsFile = File(etcDir, "hosts")
            val cmFingerprint = cmDns.joinToString(",")

            // Fast path: same network DNS as last sync and the files we
            // wrote are still there at the same size — no getprop process,
            // no rewrite. (getprop-only changes while ConnectivityManager
            // DNS stays identical are picked up on the next network change
            // or process restart; ConnectivityManager is authoritative on
            // modern Android.)
            if (lastDnsCacheKey != null &&
                lastDnsCacheKey == "$cmFingerprint|${resolvConf.length()}|${hostsFile.length()}" &&
                resolvConf.isFile && !Files.isSymbolicLink(resolvConf.toPath())
            ) {
                return
            }

            // Disk path (e.g. first call after process restart): if
            // resolv.conf already carries the current DNS + fallbacks and
            // hosts is already merged, there is nothing to do.
            if (resolvConf.isFile && !Files.isSymbolicLink(resolvConf.toPath())) {
                val existingResolv = safeReadFile(resolvConf)
                val nameservers = existingResolv.lineSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("nameserver ") }
                    .map { it.removePrefix("nameserver ").trim() }
                    .toSet()
                val existingHosts = safeReadFile(hostsFile)
                if (nameservers.containsAll(cmDns) &&
                    nameservers.containsAll(fallbackDnsServers) &&
                    existingResolv.contains("options timeout:2") &&
                    RuntimeGuards.mergeHosts(existingHosts) == existingHosts
                ) {
                    lastDnsCacheKey =
                        "$cmFingerprint|${resolvConf.length()}|${hostsFile.length()}"
                    return
                }
            }

            val dnsList = LinkedHashSet(cmDns)

            // 2. Extract DNS from Android getprop (net.dns1, net.dns2, net.wlan.dns, etc.)
            try {
                val process = Runtime.getRuntime().exec("getprop")
                val reader = java.io.BufferedReader(java.io.InputStreamReader(process.inputStream))
                // getprop is normally instant; never let it wedge session
                // creation if the property service stalls.
                Thread {
                    try {
                        if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                            process.destroyForcibly()
                        }
                    } catch (ignored: Exception) {
                    }
                }.apply { isDaemon = true; start() }
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: break
                    if (l.contains("[net.dns") || l.contains("[net.eth") || l.contains("[net.wlan")) {
                        val match = Regex("\\[(net\\.[^\\]]+)\\]:\\s*\\[([^\\]]+)\\]").find(l)
                        if (match != null) {
                            val value = match.groupValues[2].trim()
                            if (value.isNotEmpty() && !value.contains(":") && !value.startsWith("127.")) {
                                dnsList.add(value)
                            }
                        }
                    }
                }
                process.waitFor()
            } catch (ignored: Exception) {}

            // 3. Ultra-reliable global public fallback nameservers
            dnsList.addAll(fallbackDnsServers)

            // 4. Safely write /etc/resolv.conf
            try {
                if (Files.isSymbolicLink(resolvConf.toPath())) {
                    resolvConf.delete()
                }
            } catch (ignored: Exception) {}
            val sb = java.lang.StringBuilder()
            sb.append("# Generated by AnLix DNS Manager\n")
            sb.append("options timeout:2 attempts:2 rotate ndots:1\n")
            for (dns in dnsList) {
                sb.append("nameserver $dns\n")
            }
            safeWriteFile(resolvConf, sb.toString())
            resolvConf.setReadable(true, false)

            // 5. Safely ensure /etc/hosts has local loopbacks
            val existingHosts = safeReadFile(hostsFile)
            val mergedHosts = RuntimeGuards.mergeHosts(existingHosts)
            if (mergedHosts != existingHosts) {
                safeWriteFile(hostsFile, mergedHosts)
                hostsFile.setReadable(true, false)
            }
            lastDnsCacheKey = "$cmFingerprint|${resolvConf.length()}|${hostsFile.length()}"
            Log.d(TAG, "DNS configuration synchronized with ${dnsList.size} nameservers")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to sync DNS: ${e.message}", e)
        }
    }

    /**
     * Creates a new terminal session process.
     * Returns the started [Process] connected to a PTY.
     *
     * @param sessionId Unique session identifier
     * @param cols Terminal column count
     * @param rows Terminal row count
     * @param execCommand Command to run (null = bash login shell)
     */
    fun createSessionProcess(
        sessionId: String,
        cols: Int = 80,
        rows: Int = 24,
        execCommand: String? = null,
        initialWorkingDir: String? = null,
        mergeStderr: Boolean = true
    ): Process {
        Log.d(TAG, "Creating session: $sessionId, mode=${if (isRooted) "chroot" else "proot"}")

        // Synchronize active DNS before running command or terminal session
        syncDnsConfiguration()

        // Keep guest clock in the phone's timezone (cheap no-op once linked)
        ensureTimezoneLinked()

        // Only clean stale proot locks / sockets before the very first session (to wipe crash remnants)
        // If sessions are already active, skip to avoid deleting IPC locks of active sessions
        if (!isBashConfiguredOnce.get()) {
            cleanupStaleProotArtifacts()
        }

        // Ensure .bashrc, .profile, and shell launcher are in place (cached in-memory after first run)
        ensureBashConfigured()

        // Guarantee anlix-shell.sh on disk is updated with TARGET_DIR support
        try {
            val usrLocalBin = File(rootfsDir, "usr/local/bin")
            val shellLauncher = File(usrLocalBin, "anlix-shell.sh")
            val currentLauncher = if (shellLauncher.exists()) shellLauncher.readText() else ""
            if (!currentLauncher.contains("TARGET_DIR")) {
                safeWriteFile(shellLauncher, getShellLauncher())
                shellLauncher.setReadable(true, false)
                shellLauncher.setExecutable(true, false)
            }
        } catch (ignored: Exception) {}

        // Auto-install essential terminal tools in background if online & interactive session
        if (execCommand == null) {
            installEssentialToolsInBackground()
        }

        val cmd = if (isRooted) {
            buildChrootCommand(sessionId, cols, rows, execCommand, initialWorkingDir)
        } else {
            buildProotCommand(sessionId, cols, rows, execCommand, initialWorkingDir)
        }

        Log.d(TAG, "Command: ${RuntimeGuards.redactSecrets(cmd.joinToString(" ")).take(200)}")

        val env = buildEnvironment(cols, rows)
        Log.d(TAG, "Environment: $env")

        registerSessionHeartbeat()
        val process = synchronized(spawnLock) {
            ProcessBuilder(cmd)
            .apply {
                environment().putAll(env)
                directory(context.filesDir)
                // Terminal sessions merge stderr into stdout so all output
                // appears in the terminal. Machine-readable consumers (the
                // Python kernel's JSON-lines protocol) must pass
                // mergeStderr = false: a single stderr warning merged into
                // stdout corrupts the protocol and hangs the notebook cell
                // (chain 2). With mergeStderr = false the caller MUST drain
                // process.errorStream or the child can block on a full pipe.
                redirectErrorStream(mergeStderr)
            }
            .start()
            .also { liveSessionProcesses.add(it) }
        }
        return process
    }

    private fun buildProotCommand(
        sessionId: String,
        cols: Int,
        rows: Int,
        execCmd: String?,
        initialWorkingDir: String? = null
    ): List<String> {
        val shmDir = ensureSharedMemoryReady()
        val workingDir = initialWorkingDir?.takeIf { it.isNotBlank() } ?: "/home/ubuntu"

        val cmd = mutableListOf(
            prootBinary.absolutePath,
            "--rootfs=${rootfsDir.absolutePath}",
            "--root-id",
            "--sysvipc",
            "--kill-on-exit",
            "--link2symlink"
        )
        cmd.addAll(prootBindArgs(shmDir))
        cmd.add("--cwd=$workingDir")

        // Container environment: default to normal user 'ubuntu'
        cmd.add("/usr/bin/env")
        cmd.add("-i")
        cmd.addAll(
            ParityEnv.guestEnvArgs(
                timezoneId = TimeZone.getDefault().id,
                cols = cols,
                rows = rows,
                sessionId = sessionId,
                workingDir = workingDir,
                mode = "proot",
                editor = guestEditorPath(),
                pager = guestPagerPath()
            )
        )
        val netlinkShim = File(rootfsDir, "usr/local/lib/libfixgetifaddrs.so")
        if (netlinkShim.exists()) {
            cmd.add("LD_PRELOAD=/usr/local/lib/libfixgetifaddrs.so")
        }
        if (execCmd != null) {
            cmd.add("DEBIAN_FRONTEND=noninteractive")
            cmd.add("NEEDRESTART_MODE=a")
            cmd.add("PIP_NO_INPUT=1")
        }

        if (execCmd != null) {
            cmd.addAll(listOf("/usr/bin/bash", "-c", execCmd))
        } else {
            // Run interactive shell launcher
            cmd.add("/bin/bash")
            cmd.add("/usr/local/bin/anlix-shell.sh")
            cmd.add(workingDir)
        }
        return cmd
    }

    /**
     * Host → guest bind arguments. Every binding is conditional: an untrusted_app cannot
     * read sysfs or secondary volumes on every OEM build, and a denied binding is worse
     * than a skipped one. /storage carries SD cards and USB-OTG volumes; /mnt carries the
     * volumes AnLix imported on the user's behalf.
     */
    private fun prootBindArgs(shmDir: File): List<String> {
        val binds = mutableListOf(
            "--bind=/proc",
            "--bind=/dev",
            "--bind=${shmDir.absolutePath}:/dev/shm",
            "--bind=${shmDir.absolutePath}:/run/shm"
        )

        // Bind standard file descriptors if available
        try {
            if (!File("/dev/fd").exists() && File("/proc/self/fd").exists()) {
                binds.add("--bind=/proc/self/fd:/dev/fd")
            }
            listOf("0" to "stdin", "1" to "stdout", "2" to "stderr").forEach { (fd, name) ->
                if (!File("/dev/$name").exists() && File("/proc/self/fd/$fd").exists()) {
                    binds.add("--bind=/proc/self/fd/$fd:/dev/$name")
                }
            }
        } catch (ignored: Exception) {}

        // Bind device nodes if accessible
        listOf("/dev/pts", "/dev/urandom", "/dev/random", "/dev/null", "/dev/zero", "/dev/full").forEach { devPath ->
            try {
                val f = File(devPath)
                if (f.exists()) {
                    binds.add("--bind=$devPath")
                }
            } catch (ignored: Exception) {}
        }
        try {
            if (!File("/dev/random").exists() && File("/dev/urandom").exists()) {
                binds.add("--bind=/dev/urandom:/dev/random")
            }
        } catch (ignored: Exception) {}

        try {
            if (File("/sys/devices").exists() && File("/sys/class").exists()) {
                binds.add("--bind=/sys")
            }
        } catch (ignored: Exception) {}

        try {
            if (File("/storage").exists()) {
                binds.add("--bind=/storage")
            }
        } catch (ignored: Exception) {}

        try {
            val volumesDir = externalVolumesDir()
            if (volumesDir.exists() || volumesDir.mkdirs()) {
                binds.add("--bind=${volumesDir.absolutePath}:${ParityEnv.GUEST_MOUNT_ROOT}")
            }
        } catch (ignored: Exception) {}

        // Bind real shared storage as /sdcard when the user granted all-files
        // access, otherwise fall back to the app-specific external directory.
        try {
            val sdcardBase = com.anlix.shell.util.StorageHelper.getSdcardMountDir(context)
            if (sdcardBase.exists()) {
                binds.add("--bind=${sdcardBase.absolutePath}:/sdcard")
            }
        } catch (ignored: Exception) {}

        return binds
    }

    /**
     * Host staging directory for externally mounted volumes (USB-OTG stick, SD card) that
     * Android will not let this app read in place. Mirrored into the guest as /mnt.
     */
    fun externalVolumesDir(): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, ParityEnv.VOLUME_BIND_NAME)

    /**
     * Publishes what Android can see to the guest as /etc/anlix/volumes.json.
     * Inside the container `lsblk` and `df` cannot see a volume that is not bound, so
     * the honest list is handed over as data instead of pretending to have measured it.
     */
    fun writeVolumesJson(volumes: List<com.anlix.shell.storage.VolumeDescriptor>) {
        try {
            val dir = File(rootfsDir, "etc/anlix")
            if (!dir.exists() && !dir.mkdirs()) return
            safeWriteFile(File(dir, "volumes.json"), com.anlix.shell.storage.VolumeNaming.volumesJson(volumes))
        } catch (e: Exception) {
            com.anlix.shell.util.AnLixLog.write(context, "storage", "WARN", "volumes.json: ${e.message}")
        }
    }

    private fun guestEditorPath(): String? = ParityEnv.firstExisting(ParityEnv.EDITOR_CANDIDATES) { guestPath ->
        File(rootfsDir, guestPath.removePrefix("/")).exists()
    }

    private fun guestPagerPath(): String? = ParityEnv.firstExisting(ParityEnv.PAGER_CANDIDATES) { guestPath ->
        File(rootfsDir, guestPath.removePrefix("/")).exists()
    }

    private fun buildChrootCommand(
        sessionId: String,
        cols: Int,
        rows: Int,
        execCmd: String?,
        initialWorkingDir: String? = null
    ): List<String> {
        ensureSharedMemoryReady()
        val workingDir = initialWorkingDir?.takeIf { it.isNotBlank() } ?: "/home/ubuntu"
        val volumesDir = externalVolumesDir()
        if (!volumesDir.exists()) volumesDir.mkdirs()
        // Quoting, idempotent mounts and /dev/pts binding live in
        // RuntimeGuards so they are unit-tested; the previous inline
        // version interpolated execCmd/workingDir into a single-quoted
        // string, so any quote broke (or injected into) the root shell.
        val script = RuntimeGuards.buildChrootScript(
            rootfsPath = rootfsDir.absolutePath,
            volumesPath = volumesDir.absolutePath,
            sdcardPath = com.anlix.shell.util.StorageHelper.getSdcardMountDir(context).absolutePath,
            guestEnvForSh = ParityEnv.guestEnvForSh(
                timezoneId = TimeZone.getDefault().id,
                cols = cols,
                rows = rows,
                sessionId = sessionId,
                workingDir = workingDir,
                mode = "chroot",
                editor = guestEditorPath(),
                pager = guestPagerPath()
            ),
            workingDir = workingDir,
            execCmd = execCmd
        )
        return listOf("su", "-c", script)
    }

    /**
     * Points the guest clock at the phone's timezone. The stock rootfs ships
     * /etc/localtime -> /usr/share/zoneinfo/Etc/UTC and the guest env exported no TZ,
     * so `date` inside Ubuntu always read UTC no matter where the user lives.
     */
    fun ensureTimezoneLinked() {
        try {
            val etcDir = File(rootfsDir, "etc")
            if (!etcDir.exists()) return

            val preferred = ParityEnv.zoneinfoPath(TimeZone.getDefault().id)
            val resolved = if (File(rootfsDir, preferred.removePrefix("/")).exists()) preferred
            else ParityEnv.zoneinfoPath(ParityEnv.FALLBACK_TIMEZONE)
            val zoneId = resolved.removePrefix(ParityEnv.ZONEINFO_ROOT + "/")
            val content = ParityEnv.timezoneFileContent(zoneId)

            val localtime = File(etcDir, "localtime")
            val timezoneFile = File(etcDir, "timezone")
            val alreadyLinked = try {
                localtime.exists() && !Files.isRegularFile(localtime.toPath()) &&
                    Files.readSymbolicLink(localtime.toPath()).toString() == resolved
            } catch (e: Exception) {
                false
            }
            if (alreadyLinked && timezoneFile.exists() && runCatching { timezoneFile.readText() }.getOrNull() == content) return

            safeDelete(localtime)
            val linked = try {
                Os.symlink(resolved, localtime.absolutePath)
                true
            } catch (e: Exception) {
                Log.d(TAG, "Timezone symlink unsupported (${e.message}) — copying zone file")
                false
            }
            if (!linked) {
                try {
                    File(rootfsDir, resolved.removePrefix("/")).copyTo(localtime, overwrite = true)
                } catch (e: Exception) {
                    Log.w(TAG, "Timezone copy failed: ${e.message}")
                }
            }
            safeWriteFile(timezoneFile, content)
            Log.i(TAG, "Guest timezone set to $zoneId")
        } catch (e: Exception) {
            Log.w(TAG, "Timezone sync notice: ${e.message}")
        }
    }

    private fun buildEnvironment(cols: Int, rows: Int): Map<String, String> {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val prootTmpDir = File(context.cacheDir, "proot_tmp")
        if (!prootTmpDir.exists()) {
            prootTmpDir.mkdirs()
        }
        val env = mutableMapOf<String, String>()

        env["TERM"] = "xterm-256color"
        env["COLORTERM"] = "truecolor"
        env["COLUMNS"] = cols.toString()
        env["LINES"] = rows.toString()
        env["HOME"] = context.filesDir.absolutePath
        env["TMPDIR"] = prootTmpDir.absolutePath
        env["PROOT_TMP_DIR"] = prootTmpDir.absolutePath

        // Only set loader paths if the files actually exist
        val loader = File(nativeLibDir, "libproot-loader.so")
        if (loader.exists()) {
            env["PROOT_LOADER"] = loader.absolutePath
        }
        val loader32 = File(nativeLibDir, "libproot-loader32.so")
        if (loader32.exists()) {
            env["PROOT_LOADER_32"] = loader32.absolutePath
        }

        // proot uses libtalloc.so — must be findable via LD_LIBRARY_PATH
        env["LD_LIBRARY_PATH"] = "$nativeLibDir:${System.getenv("LD_LIBRARY_PATH") ?: ""}"

        // Disable seccomp filter — often causes crashes on Android 12+ kernels
        env["PROOT_NO_SECCOMP"] = "1"

        // CRITICAL for Android 15/16: Ignore missing/denied bindings (e.g. /sys, restricted mounts)
        env["PROOT_IGNORE_MISSING_BINDINGS"] = "1"
        env["PROOT_FORCE_ROOTFS_FALLBACK"] = "1"

        return env
    }

    /**
     * Runs a command inside the Ubuntu environment and returns output.
     * Used for setup tasks and one-off commands.
     * Includes timeout protection to prevent indefinite hangs.
     */
    private val COMMAND_TIMEOUT_SECONDS = 600L  // 10 minutes
    private val MAX_OUTPUT_LINE_CHARS = 8192

    suspend fun runCommand(
        command: String,
        timeoutSeconds: Long = COMMAND_TIMEOUT_SECONDS,
        repairAptOnFailure: Boolean = true,
        onOutputLine: ((String) -> Unit)? = null
    ): Pair<Int, String> {
        // One package writer at a time, whoever asked: install queue,
        // essential tools, desktop repair, extension commands. The repair
        // path inside runCommandInternal bypasses this (it already holds
        // the lock via its caller) by calling the internal function.
        return if (RuntimeGuards.isPackageWriterCommand(command)) {
            packageWriterMutex.withLock {
                // The mutex only serialises this process. A second app
                // process (install service vs UI) has its own mutex and
                // could run apt/pip concurrently into the same rootfs, so
                // writers also take a cross-process file lock.
                withPackageWriterFileLock(timeoutSeconds) {
                    runCommandInternal(command, timeoutSeconds, repairAptOnFailure, onOutputLine)
                } ?: Pair(
                    -4,
                    "[AnLix] Another AnLix process is installing packages; " +
                        "timed out waiting for the package-writer lock. " +
                        "Wait for that install to finish and retry."
                )
            }
        } else {
            runCommandInternal(command, timeoutSeconds, repairAptOnFailure, onOutputLine)
        }
    }

    /**
     * Cross-process package-writer lock: `filesDir/locks/package-writer.lock`
     * held via [java.nio.channels.FileChannel.tryLock] polling. Returns null
     * on timeout (caller reports failure rather than racing another writer).
     * The lock is released by the OS if the holding process dies, so a crash
     * cannot wedge future installs. [java.nio.channels.OverlappingFileLockException]
     * means another channel *in this JVM* (a second UbuntuRuntime instance)
     * holds it — that is "busy", not an error, so polling continues.
     */
    private suspend fun <T> withPackageWriterFileLock(
        timeoutSeconds: Long,
        block: suspend () -> T
    ): T? {
        val lockDir = File(context.filesDir, "locks")
        val channel = try {
            lockDir.mkdirs()
            java.io.RandomAccessFile(File(lockDir, "package-writer.lock"), "rw").channel
        } catch (e: Exception) {
            // Cannot even open the lock file (storage gone?): fall back to
            // the in-process mutex alone rather than blocking all installs.
            Log.w(TAG, "package-writer lock unavailable: ${e.message}")
            return block()
        }
        var fileLock: java.nio.channels.FileLock? = null
        try {
            val waitMs = minOf(maxOf(timeoutSeconds, 300L), 1800L) * 1000L
            val deadline = System.currentTimeMillis() + waitMs
            while (fileLock == null) {
                fileLock = try {
                    channel.tryLock()
                } catch (e: java.nio.channels.OverlappingFileLockException) {
                    null
                } catch (e: Exception) {
                    Log.w(TAG, "package-writer tryLock failed: ${e.message}")
                    return block()
                }
                if (fileLock != null) break
                if (System.currentTimeMillis() >= deadline) {
                    Log.w(TAG, "package-writer lock wait timed out after ${waitMs / 1000}s")
                    return null
                }
                delay(250L)
            }
            return block()
        } finally {
            try { fileLock?.release() } catch (ignored: Exception) {}
            try { channel.close() } catch (ignored: Exception) {}
        }
    }

    /**
     * Governor env prefix for a package-writer command, derived from the
     * command text (the catalog id is not known here). Keys the caller
     * already set explicitly (ANLIX_GOV_*) are never overridden: the queue
     * layer may know the real package and have planned more precisely.
     */
    private fun governorPrefixFor(command: String): String {
        if (!RuntimeGuards.isPackageWriterCommand(command)) return ""
        val availMemMb = try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE)
                as? android.app.ActivityManager
            val info = android.app.ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            if (info.availMem > 0) info.availMem / (1024L * 1024L) else 0L
        } catch (e: Exception) {
            0L
        }
        val freeBytes = try {
            android.os.StatFs(context.filesDir.absolutePath).availableBytes
        } catch (e: Exception) {
            0L
        }
        val plan = InstallGovernor.plan(
            packageId = "",
            name = "",
            category = null,
            installCommand = command,
            cores = Runtime.getRuntime().availableProcessors(),
            availMemMb = availMemMb,
            freeBytes = freeBytes
        )
        val env = plan.env.filterKeys { key ->
            !key.startsWith("ANLIX_GOV_") || !command.contains("$key=")
        }
        return RuntimeGuards.governorEnvPrefix(env)
    }

    private suspend fun runCommandInternal(
        command: String,
        timeoutSeconds: Long = COMMAND_TIMEOUT_SECONDS,
        repairAptOnFailure: Boolean = true,
        onOutputLine: ((String) -> Unit)? = null
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        // Governor caps (thread limits, shared pip cache, single-env for
        // heavy packages) ride in front of every package-writer command,
        // including ones that bypass the install queue.
        val fullCmd = "export DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=a UCF_FORCE_CONFFOLD=1 PIP_NO_INPUT=1; " +
            governorPrefixFor(command) + command
        val process = try {
            createSessionProcess(
                sessionId = "cmd_${System.currentTimeMillis()}",
                execCommand = fullCmd
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to spawn process for command: ${RuntimeGuards.redactSecrets(command).take(160)}", e)
            AnLixLog.write(context, "runCommand", "ERROR", "spawn failed: ${command.take(160)} — ${e.message}")
            return@withContext Pair(-1, e.message ?: "Failed to spawn process")
        }

        try {
            process.outputStream.close()
        } catch (ignored: Exception) {}

        // Retained output is bounded (tail kept): a long install previously
        // grew this without limit and could OOM the app. onOutputLine still
        // receives every line as it arrives.
        val fullOutput = java.lang.StringBuilder()
        var outputTruncated = false
        // Daemon thread, NOT an async child: withContext would wait for its
        // children, and a background guest child holding the stdout pipe
        // open would hang runCommand forever after the shell exited (A3).
        val readerThread = Thread {
            run {
            try {
                val reader = process.inputStream.bufferedReader(Charsets.UTF_8)
                val buffer = CharArray(4096)
                val lineSb = java.lang.StringBuilder()
                var charsRead: Int
                while (reader.read(buffer).also { charsRead = it } != -1) {
                    synchronized(fullOutput) {
                        fullOutput.append(buffer, 0, charsRead)
                        // Trim in batches: deleting the excess on every 4K
                        // chunk memmoves the whole retained tail each time,
                        // which is pure CPU/GC during a verbose install.
                        val excess = fullOutput.length - RuntimeGuards.MAX_COMMAND_OUTPUT_CHARS
                        if (excess > 64 * 1024) {
                            fullOutput.delete(0, excess)
                            outputTruncated = true
                        }
                    }
                    if (onOutputLine != null) {
                        for (i in 0 until charsRead) {
                            val c = buffer[i]
                            if (c == '\n' || c == '\r') {
                                if (lineSb.isNotEmpty()) {
                                    val segment = lineSb.toString().trim()
                                    if (segment.isNotEmpty()) {
                                        onOutputLine.invoke(segment)
                                    }
                                    lineSb.setLength(0)
                                }
                            } else if (lineSb.length < MAX_OUTPUT_LINE_CHARS) {
                                // A guest spewing megabytes without a newline
                                // must not grow this without bound.
                                lineSb.append(c)
                            }
                        }
                    }
                }
                if (lineSb.isNotEmpty()) {
                    val segment = lineSb.toString().trim()
                    if (segment.isNotEmpty()) {
                        onOutputLine?.invoke(segment)
                    }
                }
            } catch (ignored: Exception) {}
            }
        }.apply { isDaemon = true; name = "AnLixCmdReader"; start() }

        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000L
        var completed = false
        var cancelled = false
        while (true) {
            if (!isActive) {
                cancelled = true
                break
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            if (process.waitFor(minOf(500L, remaining), java.util.concurrent.TimeUnit.MILLISECONDS)) {
                completed = true
                break
            }
        }

        if (cancelled) {
            Log.w(TAG, "Command cancelled: ${RuntimeGuards.redactSecrets(command).take(80)}")
            AnLixLog.write(context, "runCommand", "WARN", "cancelled: ${command.take(160)}")
            terminateGracefully(process)
            try { process.inputStream.close() } catch (ignored: Exception) {}
            val out = synchronized(fullOutput) {
                (if (outputTruncated) "[AnLix] earlier output truncated\n" else "") + fullOutput.toString()
            }
            if (repairAptOnFailure && isAptWork(command)) {
                // This coroutine is already cancelled, so the repair has to live in a
                // scope of its own or dpkg stays half-configured until the next boot.
                // It re-enters through runCommand, so it queues behind the
                // package-writer mutex instead of racing the next install.
                CoroutineScope(Dispatchers.IO).launch { repairAptState() }
            }
            return@withContext Pair(-3, out + "\n[AnLix] Command cancelled")
        }

        if (!completed) {
            Log.w(TAG, "Command timed out after ${timeoutSeconds}s: ${RuntimeGuards.redactSecrets(command).take(80)}")
            AnLixLog.write(context, "runCommand", "WARN", "timeout ${timeoutSeconds}s: ${command.take(160)}")
            terminateGracefully(process)
            try { process.inputStream.close() } catch (ignored: Exception) {}
            val out = synchronized(fullOutput) {
                (if (outputTruncated) "[AnLix] earlier output truncated\n" else "") + fullOutput.toString()
            }
            if (repairAptOnFailure && isAptWork(command)) repairAptStateLocked()
            Pair(-2, out + "\n[AnLix] Command timed out after ${timeoutSeconds}s")
        } else {
            // Bounded join: a background child holding the pipe must not
            // hang the caller; the daemon reader dies with the pipe.
            readerThread.join(1000L)
            try { process.inputStream.close() } catch (ignored: Exception) {}
            val out = synchronized(fullOutput) {
                (if (outputTruncated) "[AnLix] earlier output truncated\n" else "") + fullOutput.toString()
            }
            Pair(process.exitValue(), out)
        }
    }

    /**
     * An interrupted apt/dpkg leaves packages unpacked but unconfigured, which makes
     * every later install fail with "dpkg was interrupted". Reconfigure first, then
     * drop locks that nothing is holding any more.
     */
    private suspend fun repairAptState() {
        Log.i(TAG, "Repairing interrupted apt/dpkg state...")
        try {
            // Internal: callers on the timeout path already hold the writer
            // mutex; the detached cancel path re-acquires it via runCommand
            // in the launch above... except this function is that path too,
            // so route through runCommand and let the mutex order it. The
            // timeout path calls repairAptStateLocked instead.
            runCommand(
                "dpkg --configure -a --force-confold 2>&1 | tail -20 || true",
                timeoutSeconds = 180L,
                repairAptOnFailure = false
            )
        } catch (e: Exception) {
            Log.w(TAG, "dpkg repair notice: ${e.message}")
        }
        cleanupAptLocks()
    }

    /** Repair for callers already holding the package-writer mutex. */
    private suspend fun repairAptStateLocked() {
        Log.i(TAG, "Repairing interrupted apt/dpkg state (writer lock held)...")
        try {
            runCommandInternal(
                "dpkg --configure -a --force-confold 2>&1 | tail -20 || true",
                timeoutSeconds = 180L,
                repairAptOnFailure = false
            )
        } catch (e: Exception) {
            Log.w(TAG, "dpkg repair notice: ${e.message}")
        }
        cleanupAptLocks()
    }

    /** Guest commands whose interruption can corrupt dpkg state. */
    private fun isAptWork(command: String): Boolean = APT_WORK_REGEX.containsMatchIn(command)

    /**
     * SIGTERM before SIGKILL. proot runs with --kill-on-exit, so a polite term lets it
     * reap the guest tree; an instant kill is what truncates a .deb mid-unpack.
     */
    private fun terminateGracefully(process: Process) {
        com.anlix.shell.util.ProcessTree.killTree(process, graceMs = 2_000L)
    }

    /** All descendant pids of [rootPid] from /proc parent links. */
    private fun descendantPids(rootPid: Long): List<Int> {
        val statByPid = HashMap<Long, String>()
        File("/proc").listFiles()?.forEach { dir ->
            val pid = dir.name.toLongOrNull() ?: return@forEach
            runCatching { File(dir, "stat").readText() }.getOrNull()
                ?.let { statByPid[pid] = it }
        }
        return RuntimeGuards.descendantPids(rootPid, statByPid)
    }

    /**
     * How many child processes this app currently has. Android 12+ kills
     * apps whose forked (phantom) children exceed a system budget, and a
     * PRoot guest tree spends that budget fast; installers log this so a
     * crash report shows how close to the edge the app was.
     */
    fun childProcessCount(): Int = runCatching {
        val myPid = android.os.Process.myPid().toLong()
        descendantPids(myPid).size
    }.getOrDefault(-1)

    // AtomicBoolean compareAndSet: @Volatile check-then-set let two threads
    // both enter and rewrite the same wrapper/config files concurrently.
    private val isInstallingWrappers = AtomicBoolean(false)
    private val isInstallingBashEnvs = AtomicBoolean(false)
    private val isConfiguringConda = AtomicBoolean(false)

    /**
     * Bump when any wrapper/config script content below changes. The marker
     * file etc/anlix/.wrappers_v<N> stores a fingerprint of the dynamic
     * inputs (conda/VLC/LibreOffice/Firefox presence, conda env bins,
     * secret file stamps); while it matches, installCommandWrappers is a
     * few stat calls instead of 150+ file rewrites. Deleting the marker,
     * bumping this version, or calling with force=true re-runs everything —
     * and even then [writeFileIfChanged] only rewrites files whose content
     * actually differs.
     */
    // v2 (crash round 2): governed pkg-install/pkg-install-python/
    // pkg-check-python scripts + apt/pip conf. Without the bump, existing
    // rootfs installs would keep the old multi-env/no-cache scripts.
    // v5: tokenizers pin support — pkg-install-python accepts a version
    // spec, pkg-check-python rejects tokenizers 1.x (breaks transformers).
    // v6: pkg-install/uninstall-python dpkg safety (purge only dpkg-known
    // targets, never hand-delete dpkg files, numpy-2 ABI repair).
    // v7: python-lsp-server -> pylsp module alias in the pkg-install/
    // uninstall-python scripts (Code IDE language server entry).
    private val wrappersVersion = 7

    private fun writeFileIfChanged(file: File, content: String) {
        try {
            if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
                val bytes = content.toByteArray(Charsets.UTF_8)
                if (file.length() == bytes.size.toLong() &&
                    file.readBytes().contentEquals(bytes)
                ) {
                    return
                }
            }
        } catch (ignored: Exception) {
        }
        safeWriteFile(file, content)
    }

    private fun wrappersFingerprint(): String {
        fun present(rel: String): Int =
            if (Files.exists(File(rootfsDir, rel).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) 1 else 0
        fun stamp(rel: String): String {
            val f = File(rootfsDir, rel)
            return "${f.length()}:${f.lastModified()}"
        }
        val condaBins = mutableListOf<String>()
        for (base in listOf("home/ubuntu/miniforge3", "root/miniconda3")) {
            if (File(rootfsDir, "$base/bin").isDirectory) condaBins.add("$base/bin")
            File(rootfsDir, "$base/envs").listFiles()
                ?.filter { File(it, "bin").isDirectory }
                ?.forEach { condaBins.add("$base/envs/${it.name}/bin") }
        }
        return listOf(
            "v$wrappersVersion",
            "conda=${if (isCondaInstalled()) 1 else 0}",
            "vlc=${present("usr/bin/vlc") or present("usr/bin/vlc.real")}",
            "lo=${present("usr/bin/libreoffice") or present("usr/lib/libreoffice/program/soffice.bin") or present("usr/bin/soffice")}",
            "ff=${present("usr/lib/firefox/firefox") or present("opt/firefox/firefox") or present("usr/bin/firefox-esr") or present("usr/bin/firefox")}",
            "condaBins=${condaBins.sorted().joinToString(",")}",
            // Jupyter config embeds the token; a regenerated secret must
            // re-run the body. Stamp only, never the secret itself.
            "token=${stamp(RuntimeGuards.JUPYTER_TOKEN_GUEST_PATH.removePrefix("/"))}",
            "vnc=${stamp(RuntimeGuards.VNC_PASSWORD_GUEST_PATH.removePrefix("/"))}"
        ).joinToString("|")
    }

    private fun wrapperSentinelsPresent(): Boolean =
        listOf(
            "usr/local/bin/sudo", "usr/local/bin/pkg-install",
            "usr/local/bin/pkg-install-python", "usr/local/bin/git",
            "usr/local/bin/jupyter", "usr/local/bin/anlix",
            "usr/local/bin/xdg-open", "etc/pip.conf"
        ).all { rel ->
            Files.exists(File(rootfsDir, rel).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
        }

    /**
     * @param force bypass the version-marker guard (setup/install repair
     * paths). Content-identical files are still not rewritten.
     */
    fun installCommandWrappers(force: Boolean = false) {
        if (!isInstallingWrappers.compareAndSet(false, true)) return
        try {
            ensureLocalAuthSecrets()
            val marker = File(rootfsDir, "etc/anlix/.wrappers_v$wrappersVersion")
            if (!force && marker.isFile &&
                safeReadFile(marker).trim() == wrappersFingerprint() &&
                wrapperSentinelsPresent()
            ) {
                ensureParityBootstrap()
                return
            }
            val usrLocalBin = File(rootfsDir, "usr/local/bin")
            ensureRealDirectory(usrLocalBin)

            val sudoFile = File(usrLocalBin, "sudo")
            writeFileIfChanged(sudoFile, getSudoScript())
            sudoFile.setExecutable(true, false)
            sudoFile.setReadable(true, false)

            val suFile = File(usrLocalBin, "su")
            writeFileIfChanged(suFile, getSuScript())
            suFile.setExecutable(true, false)
            suFile.setReadable(true, false)

            val whoamiFile = File(usrLocalBin, "whoami")
            writeFileIfChanged(whoamiFile, getWhoamiScript())
            whoamiFile.setExecutable(true, false)
            whoamiFile.setReadable(true, false)

            val whoFile = File(usrLocalBin, "who")
            writeFileIfChanged(whoFile, getWhoScript())
            whoFile.setExecutable(true, false)
            whoFile.setReadable(true, false)

            val idFile = File(usrLocalBin, "id")
            writeFileIfChanged(idFile, getIdScript())
            idFile.setExecutable(true, false)
            idFile.setReadable(true, false)

            // Direct python wrapper: executes python3 directly
            val pythonFile = File(usrLocalBin, "python")
            writeFileIfChanged(pythonFile, getPythonWrapperScript())
            pythonFile.setExecutable(true, false)
            pythonFile.setReadable(true, false)

            // Fallback in /usr/bin/python for scripts with #!/usr/bin/python
            try {
                val usrBin = File(rootfsDir, "usr/bin")
                val usrBinPython = File(usrBin, "python")
                if (!usrBinPython.exists()) {
                    writeFileIfChanged(usrBinPython, "#!/bin/sh\nexec /usr/bin/python3 \"$@\"\n")
                    usrBinPython.setExecutable(true, false)
                    usrBinPython.setReadable(true, false)
                }
            } catch (ignored: Exception) {}

            // Pip wrapper: executes python3 -m pip or installs pip on-demand
            val pipFile = File(usrLocalBin, "pip")
            writeFileIfChanged(pipFile, getPipWrapperScript())
            pipFile.setExecutable(true, false)
            pipFile.setReadable(true, false)

            val pip3File = File(usrLocalBin, "pip3")
            writeFileIfChanged(pip3File, getPipWrapperScript())
            pip3File.setExecutable(true, false)
            pip3File.setReadable(true, false)


            // Configure pip default optimizations for mobile PRoot
            try {
                val etcDir = File(rootfsDir, "etc")
                etcDir.mkdirs()
                val pipConf = File(etcDir, "pip.conf")
                writeFileIfChanged(pipConf, RuntimeGuards.PIP_CONF)
                pipConf.setReadable(true, false)

                val aptConfD = File(rootfsDir, "etc/apt/apt.conf.d")
                aptConfD.mkdirs()
                val mlAptConf = File(aptConfD, "99anlix")
                writeFileIfChanged(mlAptConf, RuntimeGuards.APT_CONF_99ANLIX)
                mlAptConf.setReadable(true, false)

                // Block service auto-start during apt operations inside PRoot
                val policyRcFile = File(rootfsDir, "usr/sbin/policy-rc.d")
                policyRcFile.parentFile?.mkdirs()
                writeFileIfChanged(policyRcFile, "#!/bin/sh\nexit 101\n")
                policyRcFile.setExecutable(true, false)
                policyRcFile.setReadable(true, false)

                // Restore official Ubuntu ports APT sources in sources.list & clean obsolete files
                try {
                    val aptDir = File(rootfsDir, "etc/apt")
                    if (aptDir.exists()) {
                        val sourcesListD = File(aptDir, "sources.list.d")
                        val ubuntuSources = File(sourcesListD, "ubuntu.sources")
                        if (ubuntuSources.exists()) {
                            ubuntuSources.delete()
                        }

                        val sourcesList = File(aptDir, "sources.list")
                        val officialSources = """
                            deb http://ports.ubuntu.com/ubuntu-ports/ noble main restricted universe multiverse
                            deb http://ports.ubuntu.com/ubuntu-ports/ noble-updates main restricted universe multiverse
                            deb http://ports.ubuntu.com/ubuntu-ports/ noble-backports main restricted universe multiverse
                            deb http://ports.ubuntu.com/ubuntu-ports/ noble-security main restricted universe multiverse
                        """.trimIndent() + "\n"
                        writeFileIfChanged(sourcesList, officialSources)
                        sourcesList.setReadable(true, false)
                    }
                } catch (ignored: Exception) {}

                // Ensure offline get-pip.py is available in rootfs
                try {
                    val shareDir = File(rootfsDir, "usr/local/share/anlix")
                    ensureRealDirectory(shareDir)
                    val getPipTarget = File(shareDir, "get-pip.py")
                    if (!getPipTarget.exists() || getPipTarget.length() == 0L) {
                        context.assets.open("scripts/get-pip.py").use { input ->
                            getPipTarget.outputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                        getPipTarget.setReadable(true, false)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Notice provisioning get-pip.py: ${e.message}")
                }
            } catch (ignored: Exception) {}

            // Ensure ensure-pip CLI wrapper is installed and executable
            val ensurePipFile = File(usrLocalBin, "ensure-pip")
            writeFileIfChanged(ensurePipFile, getEnsurePipScript())
            ensurePipFile.setExecutable(true, false)
            ensurePipFile.setReadable(true, false)

            // Node.js 22 LTS bootstrap used by all npm package entries
            val ensureNodeFile = File(usrLocalBin, "ensure-node")
            writeFileIfChanged(ensureNodeFile, getEnsureNodeScript())
            ensureNodeFile.setExecutable(true, false)
            ensureNodeFile.setReadable(true, false)

            // Conda and Mamba CLI wrappers - ONLY present when Conda is physically installed on disk!
            val condaWrapperFile = File(usrLocalBin, "conda")
            val mambaWrapperFile = File(usrLocalBin, "mamba")
            if (isCondaInstalled()) {
                writeFileIfChanged(condaWrapperFile, getCondaWrapperScript())
                condaWrapperFile.setExecutable(true, false)
                condaWrapperFile.setReadable(true, false)

                writeFileIfChanged(mambaWrapperFile, getMambaWrapperScript())
                mambaWrapperFile.setExecutable(true, false)
                mambaWrapperFile.setReadable(true, false)
            } else {
                if (condaWrapperFile.exists()) condaWrapperFile.delete()
                if (mambaWrapperFile.exists()) mambaWrapperFile.delete()
            }

            // install-tools & pkg-install & pkg-uninstall utilities
            val installToolsFile = File(usrLocalBin, "install-tools")
            writeFileIfChanged(installToolsFile, getInstallToolsScript())
            installToolsFile.setExecutable(true, false)
            installToolsFile.setReadable(true, false)

            val pkgInstallFile = File(usrLocalBin, "pkg-install")
            writeFileIfChanged(pkgInstallFile, getPkgInstallScript())
            pkgInstallFile.setExecutable(true, false)
            pkgInstallFile.setReadable(true, false)

            val pkgUninstallFile = File(usrLocalBin, "pkg-uninstall")
            writeFileIfChanged(pkgUninstallFile, getPkgUninstallScript())
            pkgUninstallFile.setExecutable(true, false)
            pkgUninstallFile.setReadable(true, false)

            // Safe recursive cleaner and smart rm / force-rm / fix-permissions wrappers
            val rmPyFile = File(usrLocalBin, "anlix-rm.py")
            writeFileIfChanged(rmPyFile, getAnLixRmPyScript())
            rmPyFile.setExecutable(true, false)
            rmPyFile.setReadable(true, false)

            val rmFile = File(usrLocalBin, "rm")
            writeFileIfChanged(rmFile, getSmartRmScript())
            rmFile.setExecutable(true, false)
            rmFile.setReadable(true, false)

            val forceRmFile = File(usrLocalBin, "force-rm")
            writeFileIfChanged(forceRmFile, getForceRmScript())
            forceRmFile.setExecutable(true, false)
            forceRmFile.setReadable(true, false)

            val fixPermsFile = File(usrLocalBin, "fix-permissions")
            writeFileIfChanged(fixPermsFile, getFixPermissionsScript())
            fixPermsFile.setExecutable(true, false)
            fixPermsFile.setReadable(true, false)

            val fixPermsAlias = File(usrLocalBin, "fix-perms")
            writeFileIfChanged(fixPermsAlias, getFixPermissionsScript())
            fixPermsAlias.setExecutable(true, false)
            fixPermsAlias.setReadable(true, false)

            // Smart on-demand wrappers for essential tools. The minimal rootfs ships none of
            // these, and "command not found" is not an acceptable answer for a Linux install,
            // so the first invocation installs the package and re-runs the command.
            listOf(
                "nano" to "nano",
                "vi" to "vim-tiny",
                "vim" to "vim-tiny",
                "git" to "git",
                "htop" to "htop",
                "tree" to "tree",
                "unzip" to "unzip",
                "zip" to "zip",
                "less" to "less",
                "file" to "file",
                "man" to "man-db",
                "whatis" to "man-db",
                "apropos" to "man-db",
                "bzip2" to "bzip2",
                "jq" to "jq",
                "patch" to "patch",
                "rsync" to "rsync",
                "tmux" to "tmux",
                "gpg" to "gnupg",
                "netstat" to "net-tools",
                "ifconfig" to "net-tools",
                "route" to "net-tools",
                "dig" to "dnsutils",
                "nslookup" to "dnsutils",
                "cc" to "build-essential",
                "gcc" to "build-essential",
                "g++" to "build-essential",
                "make" to "build-essential",
                "pkg-config" to "pkg-config",
                "lsblk" to "util-linux",
                "findmnt" to "util-linux",
                "mkfs.exfat" to "exfatprogs",
                "mkntfs" to "ntfs-3g",
                "mcopy" to "mtools",
                "mdir" to "mtools",
                "lsusb" to "usbutils",
                "udisksctl" to "udisks2"
            ).forEach { (cmdName, pkgName) ->
                val toolFile = File(usrLocalBin, cmdName)
                writeFileIfChanged(toolFile, getSmartToolWrapperScript(cmdName, pkgName))
                toolFile.setExecutable(true, false)
                toolFile.setReadable(true, false)
            }

            val jupyterStartFile = File(usrLocalBin, "jupyter-start")
            writeFileIfChanged(jupyterStartFile, getJupyterStartScript())
            jupyterStartFile.setExecutable(true, false)
            jupyterStartFile.setReadable(true, false)

            val jupyterRestartFile = File(usrLocalBin, "jupyter-restart")
            writeFileIfChanged(jupyterRestartFile, getJupyterRestartScript())
            jupyterRestartFile.setExecutable(true, false)
            jupyterRestartFile.setReadable(true, false)

            val desktopStartFile = File(usrLocalBin, "desktop-start")
            writeFileIfChanged(desktopStartFile, getDesktopStartScript())
            desktopStartFile.setExecutable(true, false)
            desktopStartFile.setReadable(true, false)

            val startDesktopAlias = File(usrLocalBin, "start-desktop")
            writeFileIfChanged(startDesktopAlias, getDesktopStartScript())
            startDesktopAlias.setExecutable(true, false)
            startDesktopAlias.setReadable(true, false)

            val desktopStopFile = File(usrLocalBin, "desktop-stop")
            writeFileIfChanged(desktopStopFile, getDesktopStopScript())
            desktopStopFile.setExecutable(true, false)
            desktopStopFile.setReadable(true, false)

            val stopDesktopAlias = File(usrLocalBin, "stop-desktop")
            writeFileIfChanged(stopDesktopAlias, getDesktopStopScript())
            stopDesktopAlias.setExecutable(true, false)
            stopDesktopAlias.setReadable(true, false)

            // Desktop Application smart launchers & PRoot fixes (VLC root patch, LibreOffice oosplash bypass, Firefox sandbox)
            val vlcBin = File(rootfsDir, "usr/bin/vlc")
            val vlcReal = File(rootfsDir, "usr/bin/vlc.real")
            val vlcWrapper = File(usrLocalBin, "vlc")
            fun isElf(f: File): Boolean {
                if (!f.exists() || f.length() < 4) return false
                val h = ByteArray(4)
                try {
                    f.inputStream().use { it.read(h) }
                    return h.contentEquals(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
                } catch (e: Exception) {
                    return false
                }
            }

            if (vlcBin.exists() || vlcReal.exists()) {
                try {
                    if (isElf(vlcBin) && !isElf(vlcReal)) {
                        vlcBin.copyTo(vlcReal, overwrite = true)
                    }
                } catch (ignored: Exception) {}

                val vlcScript = "#!/bin/bash\n" +
                    "export DISPLAY=\"\${DISPLAY:-:1}\"\n" +
                    "export QT_X11_NO_MITSHM=1\n" +
                    "export QT_QPA_PLATFORM=xcb\n" +
                    "export LIBGL_ALWAYS_SOFTWARE=1\n" +
                    "export XDG_RUNTIME_DIR=\"\${XDG_RUNTIME_DIR:-/tmp}\"\n" +
                    "export NO_AT_BRIDGE=1\n" +
                    "unset GDK_SYNCHRONIZE\n" +
                    "\n" +
                    "REAL_VLC=\"/usr/bin/vlc.real\"\n" +
                    "if [ ! -f \"\$REAL_VLC\" ] || ! head -c 4 \"\$REAL_VLC\" 2>/dev/null | grep -q $\"\\x7FELF\"; then\n" +
                    "    REAL_VLC=\"/usr/bin/vlc\"\n" +
                    "fi\n" +
                    "\n" +
                    "VLC_ARGS=()\n" +
                    "has_intf=0\n" +
                    "is_info=0\n" +
                    "for arg in \"$@\"; do\n" +
                    "    case \"\$arg\" in\n" +
                    "        -I|--intf|--extraintf) has_intf=1 ;;\n" +
                    "        -h|--help|--version|-v) is_info=1 ;;\n" +
                    "    esac\n" +
                    "done\n" +
                    "if [ \$is_info -eq 0 ]; then\n" +
                    "    if [ \$has_intf -eq 0 ]; then\n" +
                    "        VLC_ARGS+=(\"-I\" \"qt\")\n" +
                    "    fi\n" +
                    "    VLC_ARGS+=(\"--no-dbus\" \"--avcodec-hw=none\" \"--vout=xcb_x11\")\n" +
                    "fi\n" +
                    "\n" +
                    "chmod 1777 /tmp/.X11-unix 2>/dev/null || true\n" +
                    "xhost +SI:localuser:ubuntu +SI:localuser:root >/dev/null 2>&1 || true\n" +
                    "\n" +
                    "if [ \"\$(id -u)\" = \"0\" ]; then\n" +
                    "    exec su - ubuntu -c \"export DISPLAY='\$DISPLAY'; export QT_X11_NO_MITSHM=1; export QT_QPA_PLATFORM=xcb; export XDG_RUNTIME_DIR=/tmp; export LIBGL_ALWAYS_SOFTWARE=1; export NO_AT_BRIDGE=1; unset GDK_SYNCHRONIZE; '\$REAL_VLC' \${VLC_ARGS[*]} $(printf '%q ' \\\"\\$@\\\")\"\n" +
                    "else\n" +
                    "    exec \"\$REAL_VLC\" \"\${VLC_ARGS[@]}\" \"$@\"\n" +
                    "fi\n"

                writeFileIfChanged(vlcWrapper, vlcScript)
                vlcWrapper.setExecutable(true, false)
                vlcWrapper.setReadable(true, false)

                if (isElf(vlcReal)) {
                    writeFileIfChanged(vlcBin, vlcScript)
                    vlcBin.setExecutable(true, false)
                    vlcBin.setReadable(true, false)
                }

                val vlcDesktop = File(rootfsDir, "usr/share/applications/vlc.desktop")
                if (vlcDesktop.exists()) {
                    try {
                        val content = vlcDesktop.readText()
                        val updated = content.replace(Regex("(?m)^Exec=.*vlc.*$"), "Exec=/usr/bin/vlc %U")
                        if (content != updated) {
                            writeFileIfChanged(vlcDesktop, updated)
                        }
                    } catch (ignored: Exception) {}
                }
            } else {
                if (vlcWrapper.exists()) vlcWrapper.delete()
            }

            val loBin = File(rootfsDir, "usr/bin/libreoffice")
            val sofficeBin = File(rootfsDir, "usr/lib/libreoffice/program/soffice.bin")
            val oosplashFile = File(rootfsDir, "usr/lib/libreoffice/program/oosplash")
            val oosplashOrig = File(rootfsDir, "usr/lib/libreoffice/program/oosplash.orig")
            val loWrapper = File(usrLocalBin, "libreoffice")
            val sofficeWrapper = File(usrLocalBin, "soffice")

            if (loBin.exists() || sofficeBin.exists() || File(rootfsDir, "usr/bin/soffice").exists()) {
                val prodDir = File(rootfsDir, "prod")
                ensureRealDirectory(prodDir)
                val prodVersion = File(prodDir, "version")
                if (!prodVersion.exists()) {
                    writeFileIfChanged(prodVersion, "Linux version 5.10.0 AnLix\n")
                }

                try {
                    if (oosplashFile.exists() && !oosplashOrig.exists()) {
                        val header = ByteArray(4)
                        oosplashFile.inputStream().use { it.read(header) }
                        if (header.contentEquals(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))) {
                            oosplashFile.renameTo(oosplashOrig)
                        }
                    }
                } catch (ignored: Exception) {}

                val oosplashScript = "#!/bin/bash\n" +
                    "DIR=\"\$(dirname \"\$0\")\"\n" +
                    "mkdir -p /prod 2>/dev/null || true\n" +
                    "[ ! -f /prod/version ] && touch /prod/version 2>/dev/null || true\n" +
                    "rm -f /tmp/OSL_PIPE_* /tmp/.osl_* 2>/dev/null || true\n" +
                    "if [ -z \"\$SAL_USE_VCLPLUGIN\" ]; then\n" +
                    "    if [ -f \"\$DIR/libvclplug_gtk3lo.so\" ]; then\n" +
                    "        export SAL_USE_VCLPLUGIN=gtk3\n" +
                    "    else\n" +
                    "        export SAL_USE_VCLPLUGIN=gen\n" +
                    "    fi\n" +
                    "fi\n" +
                    "exec \"\$DIR/soffice.bin\" \"$@\"\n"

                writeFileIfChanged(oosplashFile, oosplashScript)
                oosplashFile.setExecutable(true, false)
                oosplashFile.setReadable(true, false)

                val loScript = "#!/bin/bash\n" +
                    "export DISPLAY=\"\${DISPLAY:-:1}\"\n" +
                    "if [ -z \"\$SAL_USE_VCLPLUGIN\" ]; then\n" +
                    "    if [ -f /usr/lib/libreoffice/program/libvclplug_gtk3lo.so ]; then\n" +
                    "        export SAL_USE_VCLPLUGIN=gtk3\n" +
                    "    else\n" +
                    "        export SAL_USE_VCLPLUGIN=gen\n" +
                    "    fi\n" +
                    "fi\n" +
                    "rm -f /tmp/OSL_PIPE_* /tmp/.osl_* 2>/dev/null || true\n" +
                    "if [ -x /usr/lib/libreoffice/program/soffice ]; then\n" +
                    "    exec /usr/lib/libreoffice/program/soffice \"$@\"\n" +
                    "elif [ -f /usr/bin/libreoffice ]; then\n" +
                    "    exec /usr/bin/libreoffice \"$@\"\n" +
                    "fi\n" +
                    "exit 1\n"

                writeFileIfChanged(loWrapper, loScript)
                loWrapper.setExecutable(true, false)
                loWrapper.setReadable(true, false)

                writeFileIfChanged(sofficeWrapper, loScript)
                sofficeWrapper.setExecutable(true, false)
                sofficeWrapper.setReadable(true, false)
            } else {
                if (loWrapper.exists()) loWrapper.delete()
                if (sofficeWrapper.exists()) sofficeWrapper.delete()
            }

            val ffWrapper = File(usrLocalBin, "firefox")
            if (File(rootfsDir, "usr/lib/firefox/firefox").exists() ||
                File(rootfsDir, "opt/firefox/firefox").exists() ||
                File(rootfsDir, "usr/bin/firefox-esr").exists() ||
                File(rootfsDir, "usr/bin/firefox").exists()) {
                writeFileIfChanged(
                    ffWrapper,
                    "#!/bin/bash\n" +
                    "export DISPLAY=\"\${DISPLAY:-:1}\"\n" +
                    "export MOZ_FAKE_NO_SANDBOX=1\n" +
                    "export MOZ_DISABLE_CONTENT_SANDBOX=1\n" +
                    "export MOZ_DISABLE_GMP_SANDBOX=1\n" +
                    "export MOZ_DISABLE_RDD_SANDBOX=1\n" +
                    "export LIBGL_ALWAYS_SOFTWARE=1\n" +
                    "export NO_AT_BRIDGE=1\n" +
                    "unset GDK_SYNCHRONIZE\n" +
                    "chmod 1777 /tmp/.X11-unix 2>/dev/null || true\n" +
                    "xhost +SI:localuser:ubuntu +SI:localuser:root >/dev/null 2>&1 || true\n" +
                    "\n" +
                    "REAL_FF=\"\"\n" +
                    "if [ -x /usr/lib/firefox/firefox ]; then\n" +
                    "    REAL_FF=\"/usr/lib/firefox/firefox\"\n" +
                    "elif [ -x /opt/firefox/firefox ]; then\n" +
                    "    REAL_FF=\"/opt/firefox/firefox\"\n" +
                    "elif [ -x /usr/bin/firefox-esr ]; then\n" +
                    "    REAL_FF=\"/usr/bin/firefox-esr\"\n" +
                    "elif [ -x /usr/bin/firefox ] && [ \"\$(readlink -f /usr/bin/firefox 2>/dev/null)\" != \"/usr/local/bin/firefox\" ]; then\n" +
                    "    REAL_FF=\"/usr/bin/firefox\"\n" +
                    "fi\n" +
                    "\n" +
                    "if [ -z \"\$REAL_FF\" ]; then\n" +
                    "    echo 'Firefox binary not found.'\n" +
                    "    exit 1\n" +
                    "fi\n" +
                    "\n" +
                    "if [ \"\$(id -u)\" = \"0\" ]; then\n" +
                    "    exec su - ubuntu -c \"export DISPLAY='\$DISPLAY'; export MOZ_FAKE_NO_SANDBOX=1; export MOZ_DISABLE_CONTENT_SANDBOX=1; export LIBGL_ALWAYS_SOFTWARE=1; export NO_AT_BRIDGE=1; unset GDK_SYNCHRONIZE; '\$REAL_FF' \$(printf '%q ' \\\"\\$@\\\")\"\n" +
                    "else\n" +
                    "    exec \"\$REAL_FF\" \"$@\"\n" +
                    "fi\n"
                )
                ffWrapper.setExecutable(true, false)
                ffWrapper.setReadable(true, false)
            } else {
                if (ffWrapper.exists()) ffWrapper.delete()
            }

            // Multi-Environment Python Installer, Uninstaller & Conda Synchronizer
            val pkgInstallPythonFile = File(usrLocalBin, "pkg-install-python")
            writeFileIfChanged(pkgInstallPythonFile, getPkgInstallPythonScript())
            pkgInstallPythonFile.setExecutable(true, false)
            pkgInstallPythonFile.setReadable(true, false)

            val pkgUninstallPythonFile = File(usrLocalBin, "pkg-uninstall-python")
            writeFileIfChanged(pkgUninstallPythonFile, getPkgUninstallPythonScript())
            pkgUninstallPythonFile.setExecutable(true, false)
            pkgUninstallPythonFile.setReadable(true, false)

            val pkgCheckPythonFile = File(usrLocalBin, "pkg-check-python")
            writeFileIfChanged(pkgCheckPythonFile, getPkgCheckPythonScript())
            pkgCheckPythonFile.setExecutable(true, false)
            pkgCheckPythonFile.setReadable(true, false)

            val condaSyncFile = File(usrLocalBin, "conda-sync-packages")
            writeFileIfChanged(condaSyncFile, getCondaSyncPackagesScript())
            condaSyncFile.setExecutable(true, false)
            condaSyncFile.setReadable(true, false)

            val condaSyncAlias = File(usrLocalBin, "conda-sync")
            writeFileIfChanged(condaSyncAlias, getCondaSyncPackagesScript())
            condaSyncAlias.setExecutable(true, false)
            condaSyncAlias.setReadable(true, false)

            val condaManagerFile = File(usrLocalBin, "conda-manager")
            try {
                val assetBytes = context.assets.open("scripts/conda-manager.sh")
                    .use { it.readBytes() }
                if (!condaManagerFile.isFile ||
                    !condaManagerFile.readBytes().contentEquals(assetBytes)
                ) {
                    condaManagerFile.writeBytes(assetBytes)
                }
                condaManagerFile.setExecutable(true, false)
                condaManagerFile.setReadable(true, false)
            } catch (ignored: Exception) {}

            val installCondaFile = File(usrLocalBin, "install-conda")
            writeFileIfChanged(installCondaFile, getInstallCondaScript())
            installCondaFile.setExecutable(true, false)
            installCondaFile.setReadable(true, false)

            val condaInstallAlias = File(usrLocalBin, "conda-install")
            writeFileIfChanged(condaInstallAlias, getInstallCondaScript())
            condaInstallAlias.setExecutable(true, false)
            condaInstallAlias.setReadable(true, false)

            val installJupyterFile = File(usrLocalBin, "install-jupyter")
            writeFileIfChanged(installJupyterFile, getInstallJupyterScript())
            installJupyterFile.setExecutable(true, false)
            installJupyterFile.setReadable(true, false)

            val jupyterWrapper = File(usrLocalBin, "jupyter")
            writeFileIfChanged(jupyterWrapper, getJupyterDispatcherScript())
            jupyterWrapper.setExecutable(true, false)
            jupyterWrapper.setReadable(true, false)

            val jupyterNotebookWrapper = File(usrLocalBin, "jupyter-notebook")
            writeFileIfChanged(jupyterNotebookWrapper, getJupyterNotebookDispatcherScript())
            jupyterNotebookWrapper.setExecutable(true, false)
            jupyterNotebookWrapper.setReadable(true, false)

            val jupyterLabWrapper = File(usrLocalBin, "jupyter-lab")
            writeFileIfChanged(jupyterLabWrapper, getJupyterLabDispatcherScript())
            jupyterLabWrapper.setExecutable(true, false)
            jupyterLabWrapper.setReadable(true, false)

            val fixJupyterMobileFile = File(usrLocalBin, "fix-jupyter-mobile")
            writeFileIfChanged(fixJupyterMobileFile, getFixJupyterMobileScript())
            fixJupyterMobileFile.setExecutable(true, false)
            fixJupyterMobileFile.setReadable(true, false)

            // Device bridge CLI: the only way a guest command can reach the phone.
            val anLixCliFile = File(usrLocalBin, "anlix")
            writeFileIfChanged(anLixCliFile, getAnLixCliScript())
            anLixCliFile.setExecutable(true, false)
            anLixCliFile.setReadable(true, false)

            // Browser dispatchers for integrated AnLix Dev Browser (xdg-open, sensible-browser, etc.)
            val xdgOpenScript = getXdgOpenScript()
            listOf("xdg-open", "x-www-browser", "sensible-browser", "www-browser").forEach { browserCmd ->
                val bFile = File(usrLocalBin, browserCmd)
                writeFileIfChanged(bFile, xdgOpenScript)
                bFile.setExecutable(true, false)
                bFile.setReadable(true, false)
            }

            // Install Smart Python CLI Utilities in /usr/local/bin
            for (cfg in pythonCliConfigs) {
                try {
                    val f = File(usrLocalBin, cfg.cmdName)
                    writeFileIfChanged(f, getPythonCliWrapperScript(cfg))
                    f.setExecutable(true, false)
                    f.setReadable(true, false)
                } catch (ignored: Exception) {}
            }

            // Mirror real CLI utility scripts into all discovered Conda bin directories
            try {
                val condaBins = mutableListOf<File>()
                val baseCondaBin = File(rootfsDir, "home/ubuntu/miniforge3/bin")
                if (baseCondaBin.exists()) condaBins.add(baseCondaBin)
                val rootCondaBin = File(rootfsDir, "root/miniconda3/bin")
                if (rootCondaBin.exists()) condaBins.add(rootCondaBin)

                val condaEnvsDir = File(rootfsDir, "home/ubuntu/miniforge3/envs")
                if (condaEnvsDir.exists() && condaEnvsDir.isDirectory) {
                    condaEnvsDir.listFiles()?.forEach { envDir ->
                        val envBin = File(envDir, "bin")
                        if (envBin.exists() && envBin.isDirectory) condaBins.add(envBin)
                    }
                }
                val rootEnvsDir = File(rootfsDir, "root/miniconda3/envs")
                if (rootEnvsDir.exists() && rootEnvsDir.isDirectory) {
                    rootEnvsDir.listFiles()?.forEach { envDir ->
                        val envBin = File(envDir, "bin")
                        if (envBin.exists() && envBin.isDirectory) condaBins.add(envBin)
                    }
                }

                val targetBins = mutableListOf<File>()
                val ubuntuLocalBin = File(rootfsDir, "home/ubuntu/.local/bin")
                if (ubuntuLocalBin.exists() || ubuntuLocalBin.mkdirs()) targetBins.add(ubuntuLocalBin)
                val rootLocalBin = File(rootfsDir, "root/.local/bin")
                if (rootLocalBin.exists() || rootLocalBin.mkdirs()) targetBins.add(rootLocalBin)
                targetBins.addAll(condaBins)

                val toolsToLink = listOf(
                    "pkg-install", "pkg-uninstall", "ensure-pip",
                    "pkg-install-python", "pkg-uninstall-python", "pkg-check-python",
                    "conda-sync-packages", "conda-sync",
                    "conda-manager", "install-jupyter", "jupyter", "jupyter-start", "jupyter-restart", "jupyter-notebook", "jupyter-lab",
                    "fix-jupyter-mobile", "xdg-open", "x-www-browser", "sensible-browser", "www-browser",
                    "anlix",
                    "desktop-start", "start-desktop", "desktop-stop", "stop-desktop"
                ) + pythonCliConfigs.map { it.cmdName }
                for (cBin in targetBins) {
                    // ensure-pip is mirrored like every other tool; deleting
                    // it here while configureCondaEnvironment recreates it
                    // was an overwrite war with no winner.
                    for (tool in toolsToLink) {
                        val targetLink = File(cBin, tool)
                        writeFileIfChanged(targetLink, "#!/bin/sh\nexec /usr/local/bin/$tool \"$@\"\n")
                        targetLink.setExecutable(true, false)
                        targetLink.setReadable(true, false)
                    }
                }
            } catch (ignored: Exception) {}

            // Synchronize Jupyter mobile configs and netlink shims
            try {
                installJupyterAndNetlinkFixes()
            } catch (e: Exception) {
                Log.w(TAG, "Notice: sync configs in installCommandWrappers: ${e.message}")
            }

            // Marker last, with the post-body fingerprint, so the next
            // call can skip. A body that threw never reaches this and is
            // retried on the next call.
            safeWriteFile(marker, wrappersFingerprint() + "\n")
            Log.d(TAG, "Command wrappers installed ✓")
            ensureParityBootstrap()
        } catch (e: Exception) {
            Log.w(TAG, "Wrappers install notice: ${e.message}")
            AnLixLog.write(context, "wrappers", "WARN", "install notice: ${e.message}")
        } finally {
            isInstallingWrappers.set(false)
        }
    }

    /**
     * Idempotent Ubuntu-parity repair for environments that were set up by an earlier build:
     * bind targets the minimal rootfs lacks, the guest timezone, and the volume staging dir.
     * Runs from every installCommandWrappers() call site, so an existing install picks it up
     * on the next launch without a dedicated migration step. Bump the marker suffix when the
     * body changes so already-patched rootfs files are re-checked.
     */
    fun ensureParityBootstrap() {
        try {
            val marker = File(rootfsDir, "etc/anlix/$PARITY_MARKER")
            if (marker.exists()) return
            if (!File(rootfsDir, "usr").exists()) return

            listOf("run/user/1000", "home/ubuntu", "storage", "mnt", "tmp").forEach { dir ->
                try {
                    val target = File(rootfsDir, dir)
                    ensureRealDirectory(target)
                    if (dir == "run/user/1000" || dir == "home/ubuntu") {
                        target.setReadable(true, false)
                        target.setWritable(true, false)
                        target.setExecutable(true, false)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Parity mkdir $dir notice: ${e.message}")
                }
            }

            ensureTimezoneLinked()
            if (!externalVolumesDir().exists()) externalVolumesDir().mkdirs()

            // Copy cleanup scripts to rootfs for in-container execution.
            // The marker is written only AFTER this succeeds: writing it
            // first meant a failed copy was never retried.
            var scriptsOk = false
            try {
                val rootfsScriptsDir = File(rootfsDir, "rootfs-scripts")
                ensureRealDirectory(rootfsScriptsDir)
                val cleanupScript = File(rootfsDir, "rootfs-scripts/cleanup.sh")
                val optimizedScript = File(rootfsDir, "rootfs-scripts/proot-optimized.sh")
                context.assets.open("scripts/cleanup.sh").use { input ->
                    cleanupScript.outputStream().use { output -> input.copyTo(output) }
                }
                context.assets.open("scripts/proot-optimized.sh").use { input ->
                    optimizedScript.outputStream().use { output -> input.copyTo(output) }
                }
                cleanupScript.setExecutable(true, false)
                optimizedScript.setExecutable(true, false)
                scriptsOk = cleanupScript.length() > 0 && optimizedScript.length() > 0
                Log.i(TAG, "Cleanup scripts installed to rootfs")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to install cleanup scripts: ${e.message}")
            }
            if (!scriptsOk) {
                Log.w(TAG, "Parity bootstrap incomplete; marker not written, will retry")
                return
            }
            safeWriteFile(marker, PARITY_MARKER_VERSION + "\n")
            Log.i(TAG, "Ubuntu parity bootstrap applied ($PARITY_MARKER_VERSION)")
            AnLixLog.write(context, "parity", "INFO", "Bootstrap applied (v$PARITY_MARKER_VERSION)")
        } catch (e: Exception) {
            Log.w(TAG, "Parity bootstrap notice: ${e.message}")
            AnLixLog.write(context, "parity", "WARN", "Bootstrap notice: ${e.message}")
        }
    }

    /**
     * Runs the in-container parity probe — what Settings → System check shows, and the
     * only view of the environment that accounts for binds PRoot may have refused.
     */
    suspend fun runParityProbe(): List<UbuntuParityProbe.Result> {
        val result = runCommand(
            UbuntuParityProbe.script(),
            timeoutSeconds = 60L,
            repairAptOnFailure = false
        )
        return UbuntuParityProbe.parse(result.second)
    }

    /**
     * Prunes apt/pip/wget caches, cleans dpkg logs, and optionally mounts /tmp as tmpfs to prevent bloat during multi-package installs.
     * Returns Pair<exitCode, output>; exit code 0 means success; use in post-install hooks or Settings → Cleanup button.
     */
    suspend fun runCleanupScript(timeoutSeconds: Long = 120L): Pair<Int, String> = withContext(Dispatchers.IO) {
        val cleanupCmd = "cd /usr/local/bin && bash /rootfs-scripts/cleanup.sh --no-prompt"
        Log.d(TAG, "Running rootfs cleanup script...")
        
        try {
            runCommand(cleanupCmd, timeoutSeconds = timeoutSeconds, repairAptOnFailure = false)
        } catch (e: Exception) {
            Log.e(TAG, "Cleanup script failed: ${e.message}")
            AnLixLog.write(context, "cleanup", "ERROR", "failed: ${e.message}")
            return@withContext Pair(-1, "Cleanup failed: ${e.message}")
        }
    }

    private fun installBashEnvironments() {
        if (!isInstallingBashEnvs.compareAndSet(false, true)) return
        try {
            val ubuntuHome = File(rootfsDir, "home/ubuntu")
            ensureRealDirectory(ubuntuHome)
            ubuntuHome.setReadable(true, false)
            ubuntuHome.setWritable(false, false)
            ubuntuHome.setWritable(true, true)
            ubuntuHome.setExecutable(true, false)

            val ubuntuLocalBin = File(ubuntuHome, ".local/bin")
            val ubuntuLocalShare = File(ubuntuHome, ".local/share")
            val ubuntuGoBin = File(ubuntuHome, "go/bin")
            val ubuntuCargoBin = File(ubuntuHome, ".cargo/bin")
            ensureRealDirectory(ubuntuLocalBin)
            ensureRealDirectory(ubuntuLocalShare)
            ensureRealDirectory(ubuntuGoBin)
            ensureRealDirectory(ubuntuCargoBin)
            listOf(ubuntuHome, File(ubuntuHome, ".local"), ubuntuLocalBin, ubuntuLocalShare, File(ubuntuHome, "go"), ubuntuGoBin, File(ubuntuHome, ".cargo"), ubuntuCargoBin).forEach {
                it.setReadable(true, false)
                it.setWritable(false, false) // Strip any other-writable (o+w) bits to eliminate ugly green highlights in ls
                it.setWritable(true, true)  // Owner only (0755)
                it.setExecutable(true, false)
            }
            val ubuntuBashrc = File(ubuntuHome, ".bashrc")
            if (!ubuntuBashrc.exists()) {
                safeWriteFile(ubuntuBashrc, getUbuntuBashrc())
            } else {
                var existing = ubuntuBashrc.readText()
                var modified = false
                if (!existing.contains("alias clear=")) {
                    val sb = StringBuilder(existing)
                    if (!existing.endsWith("\n") && existing.isNotEmpty()) sb.append("\n")
                    sb.append("alias clear='printf \"\\033[H\\033[2J\\033[3J\"'\n")
                    sb.append("alias cls='printf \"\\033[H\\033[2J\\033[3J\"'\n")
                    existing = sb.toString()
                    modified = true
                }
                // Strip legacy python/pip aliases that override Conda/venv environment isolation
                if (existing.contains("alias python='python3'") || existing.contains("alias pip='python3 -m pip'")) {
                    existing = existing.replace("alias python='python3'\n", "")
                        .replace("alias python='python3'", "")
                        .replace("alias pip='python3 -m pip'\n", "")
                        .replace("alias pip='python3 -m pip'", "")
                    modified = true
                }
                // Ensure PATH includes user local bin (~/.local/bin, go/bin, cargo/bin)
                if (!existing.contains("/home/ubuntu/.local/bin")) {
                    val sb = StringBuilder(existing)
                    if (!existing.endsWith("\n") && existing.isNotEmpty()) sb.append("\n")
                    sb.append("export PATH=\"/home/ubuntu/.local/bin:/root/.local/bin:/home/ubuntu/go/bin:/root/go/bin:/home/ubuntu/.cargo/bin:/root/.cargo/bin:\$PATH\"\n")
                    existing = sb.toString()
                    modified = true
                }
                // Ensure clean LS_COLORS (disable hideous green/black highlight on other-writable/sticky folders)
                if (!existing.contains("ow=01;34")) {
                    val sb = StringBuilder(existing)
                    if (!existing.endsWith("\n") && existing.isNotEmpty()) sb.append("\n")
                    sb.append("""
                        # AnLix Clean Terminal Colors
                        if command -v dircolors >/dev/null 2>&1; then
                            eval "${'$'}(dircolors -b 2>/dev/null)"
                        fi
                        if [ -n "${'$'}LS_COLORS" ]; then
                            export LS_COLORS="${'$'}(echo "${'$'}LS_COLORS" | sed 's/ow=[0-9;]*/ow=01;34/g; s/tw=[0-9;]*/tw=01;34/g; s/st=[0-9;]*/st=01;34/g'):ow=01;34:tw=01;34:st=01;34:"
                        else
                            export LS_COLORS="rs=0:di=01;34:ln=01;36:mh=00:pi=40;33:so=01;35:do=01;35:bd=40;33;01:cd=40;33;01:or=40;31;01:mi=00:su=37;41:sg=30;43:ca=00:tw=01;34:ow=01;34:st=01;34:ex=01;32:"
                        fi
                    """.trimIndent()).append("\n")
                    existing = sb.toString()
                    modified = true
                }
                // Ensure BROWSER points to integrated AnLix Dev Browser dispatcher
                if (!existing.contains("export BROWSER=")) {
                    val sb = StringBuilder(existing)
                    if (!existing.endsWith("\n") && existing.isNotEmpty()) sb.append("\n")
                    sb.append("export BROWSER=\"/usr/local/bin/xdg-open\"\n")
                    existing = sb.toString()
                    modified = true
                }
                if (!existing.contains("alias open=")) {
                    val sb = StringBuilder(existing)
                    if (!existing.endsWith("\n") && existing.isNotEmpty()) sb.append("\n")
                    sb.append("alias open='/usr/local/bin/xdg-open'\n")
                    sb.append("alias xdg-open='/usr/local/bin/xdg-open'\n")
                    existing = sb.toString()
                    modified = true
                }
                // Ensure PATH includes conda/miniforge
                if (existing.contains("export PATH=") && !existing.contains("/home/ubuntu/miniforge3/bin")) {
                    existing = existing.replace(
                        "export PATH=\"/usr/local/sbin",
                        "export PATH=\"/home/ubuntu/miniforge3/bin:/home/ubuntu/miniforge3/condabin:/root/miniconda3/bin:/usr/local/sbin"
                    )
                    modified = true
                }
                if (modified) {
                    safeWriteFile(ubuntuBashrc, existing)
                }
            }
            ubuntuBashrc.setReadable(true, false)
            ubuntuBashrc.setWritable(true, true)

            val ubuntuProfile = File(ubuntuHome, ".profile")
            if (!ubuntuProfile.exists()) {
                safeWriteFile(ubuntuProfile, getProfileContent())
            }
            ubuntuProfile.setReadable(true, false)
            ubuntuProfile.setWritable(true, true)

            val ubuntuBashProfile = File(ubuntuHome, ".bash_profile")
            if (ubuntuBashProfile.exists()) {
                val profileText = ubuntuBashProfile.readText()
                if (!profileText.contains(".bashrc")) {
                    safeWriteFile(ubuntuBashProfile, "$profileText\nif [ -f \"\$HOME/.bashrc\" ]; then\n    . \"\$HOME/.bashrc\"\nfi\n")
                }
            } else {
                safeWriteFile(ubuntuBashProfile, "if [ -f \"\$HOME/.bashrc\" ]; then\n    . \"\$HOME/.bashrc\"\nfi\n")
            }
            ubuntuBashProfile.setReadable(true, false)
            ubuntuBashProfile.setWritable(true, true)

            // Ensure PRoot compatibility: enforce always_copy and auto_activate_base so Conda does not use hardlinks (.l2s)
            val condarcContent = RuntimeGuards.CONDARC
            val ubuntuCondarc = File(ubuntuHome, ".condarc")
            if (!ubuntuCondarc.exists() || !ubuntuCondarc.readText().contains("auto_activate_base")) {
                safeWriteFile(ubuntuCondarc, condarcContent)
            }
            ubuntuCondarc.setReadable(true, false)
            ubuntuCondarc.setWritable(true, true)

            val rootHome = File(rootfsDir, "root")
            ensureRealDirectory(rootHome)
            val rootLocalBin = File(rootHome, ".local/bin")
            val rootLocalShare = File(rootHome, ".local/share")
            val rootGoBin = File(rootHome, "go/bin")
            val rootCargoBin = File(rootHome, ".cargo/bin")
            ensureRealDirectory(rootLocalBin)
            ensureRealDirectory(rootLocalShare)
            ensureRealDirectory(rootGoBin)
            ensureRealDirectory(rootCargoBin)
            rootHome.setReadable(true, false)
            rootHome.setWritable(false, false)
            rootHome.setWritable(true, true)
            rootHome.setExecutable(true, false)

            listOf(rootHome, File(rootHome, ".local"), rootLocalBin, rootLocalShare, File(rootHome, "go"), rootGoBin, File(rootHome, ".cargo"), rootCargoBin).forEach {
                it.setReadable(true, false)
                it.setWritable(false, false) // Strip other-writable bits
                it.setWritable(true, true)  // Owner only (0755)
                it.setExecutable(true, false)
            }

            val rootBashrc = File(rootHome, ".bashrc")
            if (!rootBashrc.exists()) {
                safeWriteFile(rootBashrc, getRootBashrc())
            } else {
                var existing = rootBashrc.readText()
                var modified = false
                if (!existing.contains("alias clear=")) {
                    val sb = StringBuilder(existing)
                    if (!existing.endsWith("\n") && existing.isNotEmpty()) sb.append("\n")
                    sb.append("alias clear='printf \"\\033[H\\033[2J\\033[3J\"'\n")
                    sb.append("alias cls='printf \"\\033[H\\033[2J\\033[3J\"'\n")
                    existing = sb.toString()
                    modified = true
                }
                if (existing.contains("alias python='python3'") || existing.contains("alias pip='python3 -m pip'")) {
                    existing = existing.replace("alias python='python3'\n", "")
                        .replace("alias python='python3'", "")
                        .replace("alias pip='python3 -m pip'\n", "")
                        .replace("alias pip='python3 -m pip'", "")
                    modified = true
                }
                // Ensure PATH includes user local bin (~/.local/bin, go/bin, cargo/bin)
                if (!existing.contains("/root/.local/bin")) {
                    val sb = StringBuilder(existing)
                    if (!existing.endsWith("\n") && existing.isNotEmpty()) sb.append("\n")
                    sb.append("export PATH=\"/root/.local/bin:/home/ubuntu/.local/bin:/root/go/bin:/home/ubuntu/go/bin:/root/.cargo/bin:/home/ubuntu/.cargo/bin:\$PATH\"\n")
                    existing = sb.toString()
                    modified = true
                }
                // Ensure clean LS_COLORS (disable hideous green/black highlight on other-writable/sticky folders)
                if (!existing.contains("ow=01;34")) {
                    val sb = StringBuilder(existing)
                    if (!existing.endsWith("\n") && existing.isNotEmpty()) sb.append("\n")
                    sb.append("""
                        # AnLix Clean Terminal Colors
                        if command -v dircolors >/dev/null 2>&1; then
                            eval "${'$'}(dircolors -b 2>/dev/null)"
                        fi
                        if [ -n "${'$'}LS_COLORS" ]; then
                            export LS_COLORS="${'$'}(echo "${'$'}LS_COLORS" | sed 's/ow=[0-9;]*/ow=01;34/g; s/tw=[0-9;]*/tw=01;34/g; s/st=[0-9;]*/st=01;34/g'):ow=01;34:tw=01;34:st=01;34:"
                        else
                            export LS_COLORS="rs=0:di=01;34:ln=01;36:mh=00:pi=40;33:so=01;35:do=01;35:bd=40;33;01:cd=40;33;01:or=40;31;01:mi=00:su=37;41:sg=30;43:ca=00:tw=01;34:ow=01;34:st=01;34:ex=01;32:"
                        fi
                    """.trimIndent()).append("\n")
                    existing = sb.toString()
                    modified = true
                }
                // Ensure BROWSER points to integrated AnLix Dev Browser dispatcher
                if (!existing.contains("export BROWSER=")) {
                    val sb = StringBuilder(existing)
                    if (!existing.endsWith("\n") && existing.isNotEmpty()) sb.append("\n")
                    sb.append("export BROWSER=\"/usr/local/bin/xdg-open\"\n")
                    existing = sb.toString()
                    modified = true
                }
                if (!existing.contains("alias open=")) {
                    val sb = StringBuilder(existing)
                    if (!existing.endsWith("\n") && existing.isNotEmpty()) sb.append("\n")
                    sb.append("alias open='/usr/local/bin/xdg-open'\n")
                    sb.append("alias xdg-open='/usr/local/bin/xdg-open'\n")
                    existing = sb.toString()
                    modified = true
                }
                // Ensure PATH includes conda/miniforge
                if (existing.contains("export PATH=") && !existing.contains("/home/ubuntu/miniforge3/bin")) {
                    existing = existing.replace(
                        "export PATH=\"/usr/local/sbin",
                        "export PATH=\"/home/ubuntu/miniforge3/bin:/home/ubuntu/miniforge3/condabin:/root/miniconda3/bin:/usr/local/sbin"
                    )
                    modified = true
                }
                if (modified) {
                    safeWriteFile(rootBashrc, existing)
                }
            }
            rootBashrc.setReadable(true, false)
            rootBashrc.setWritable(true, true)

            val rootProfile = File(rootHome, ".profile")
            if (!rootProfile.exists()) {
                safeWriteFile(rootProfile, getProfileContent())
            }
            rootProfile.setReadable(true, false)
            rootProfile.setWritable(true, true)

            val rootBashProfile = File(rootHome, ".bash_profile")
            if (rootBashProfile.exists()) {
                val profileText = rootBashProfile.readText()
                if (!profileText.contains(".bashrc")) {
                    safeWriteFile(rootBashProfile, "$profileText\nif [ -f \"\$HOME/.bashrc\" ]; then\n    . \"\$HOME/.bashrc\"\nfi\n")
                }
            } else {
                safeWriteFile(rootBashProfile, "if [ -f \"\$HOME/.bashrc\" ]; then\n    . \"\$HOME/.bashrc\"\nfi\n")
            }
            rootBashProfile.setReadable(true, false)
            rootBashProfile.setWritable(true, true)

            val rootCondarc = File(rootHome, ".condarc")
            if (!rootCondarc.exists() || !rootCondarc.readText().contains("auto_activate_base")) {
                safeWriteFile(rootCondarc, condarcContent)
            }
            rootCondarc.setReadable(true, false)
            rootCondarc.setWritable(true, true)

            // CRITICAL: Clean up obsolete anlix-shell.sh from user home directories
            // In earlier versions, this file was placed in ~/ and caused line-wrapping (e.g. stray 'd') in `ls`
            try {
                File(ubuntuHome, "anlix-shell.sh").delete()
                File(rootHome, "anlix-shell.sh").delete()
            } catch (ignored: Exception) {}

            val usrLocalBin = File(rootfsDir, "usr/local/bin")
            ensureRealDirectory(usrLocalBin)
            val shellLauncher = File(usrLocalBin, "anlix-shell.sh")
            val shellLauncherContent = getShellLauncher()
            safeWriteFile(shellLauncher, shellLauncherContent)
            shellLauncher.setReadable(true, false)
            shellLauncher.setExecutable(true, false)

            val ptyBridge = File(usrLocalBin, "anlix-pty.py")
            val ptyBridgeContent = getPtyBridgeScript()
            safeWriteFile(ptyBridge, ptyBridgeContent)
            ptyBridge.setReadable(true, false)
            ptyBridge.setExecutable(true, false)

            // Auto-detect and configure Conda initialization & auto-activation in .bashrc & .condarc
            configureCondaEnvironment()

            Log.d(TAG, "Bash environments configured ✓")
        } catch (e: Exception) {
            Log.w(TAG, "Bash environment install notice: ${e.message}")
        } finally {
            isInstallingBashEnvs.set(false)
        }
    }

    /**
     * Automatically configures Conda initialization and default auto-activation in .bashrc and .condarc.
     * Guarantees that the Conda 'base' environment (or user's selected default env) is automatically
     * activated when any terminal session starts, without requiring manual activation commands.
     */
    fun configureCondaEnvironment() {
        if (!isConfiguringConda.compareAndSet(false, true)) return
        try {
            val candidatePaths = listOf(
                "/home/ubuntu/miniforge3",
                "/home/ubuntu/miniconda3",
                "/home/ubuntu/anaconda3",
                "/root/miniconda3",
                "/root/miniforge3",
                "/root/anaconda3",
                "/opt/conda",
                "/opt/anaconda3"
            )

            var detectedContainerDir: String? = null
            for (candidate in candidatePaths) {
                val relBin = "${candidate.removePrefix("/")}/bin/conda"
                val condaBin = File(rootfsDir, relBin)
                if (condaBin.exists() || existsNoFollow(relBin)) {
                    try {
                        condaBin.setExecutable(true, false)
                        condaBin.setReadable(true, false)
                    } catch (ignored: Exception) {}
                    detectedContainerDir = candidate
                    break
                }
            }

            if (detectedContainerDir == null) {
                return
            }

            val condaBinPath = "$detectedContainerDir/bin/conda"
            val ubuntuHome = File(rootfsDir, "home/ubuntu")
            val rootHome = File(rootfsDir, "root")

            // 1. Ensure .condarc has always_copy and auto_activate_base
            val condarcContent = RuntimeGuards.CONDARC
            val ubuntuCondarc = File(ubuntuHome, ".condarc")
            safeWriteFile(ubuntuCondarc, condarcContent)
            ubuntuCondarc.setReadable(true, false)
            ubuntuCondarc.setWritable(false, false)
            ubuntuCondarc.setWritable(true, true)

            val rootCondarc = File(rootHome, ".condarc")
            safeWriteFile(rootCondarc, condarcContent)
            rootCondarc.setReadable(true, false)
            rootCondarc.setWritable(false, false)
            rootCondarc.setWritable(true, true)

            // 2. Configure .bashrc for ubuntu user
            val ubuntuBashrc = File(ubuntuHome, ".bashrc")
            if (ubuntuBashrc.exists()) {
                configureBashrcForConda(ubuntuBashrc, detectedContainerDir, condaBinPath)
            }

            // 3. Configure .bashrc for root user
            val rootCondaDir = if (File(rootfsDir, "root/miniconda3/bin/conda").exists() || existsNoFollow("root/miniconda3/bin/conda")) {
                "/root/miniconda3"
            } else {
                detectedContainerDir
            }
            val rootBashrc = File(rootHome, ".bashrc")
            if (rootBashrc.exists()) {
                configureBashrcForConda(rootBashrc, rootCondaDir, "$rootCondaDir/bin/conda")
            }

            // 4. Create direct global wrappers for conda and mamba in /usr/local/bin
            val usrLocalBin = File(rootfsDir, "usr/local/bin")
            ensureRealDirectory(usrLocalBin)
            val condaWrapper = File(usrLocalBin, "conda")
            safeWriteFile(condaWrapper, "#!/bin/sh\nexec $condaBinPath \"$@\"\n")
            condaWrapper.setExecutable(true, false)
            condaWrapper.setReadable(true, false)

            val mambaRel = "${detectedContainerDir.removePrefix("/")}/bin/mamba"
            val mambaBin = File(rootfsDir, mambaRel)
            if (mambaBin.exists() || existsNoFollow(mambaRel)) {
                val mambaWrapper = File(usrLocalBin, "mamba")
                safeWriteFile(mambaWrapper, "#!/bin/sh\nexec $detectedContainerDir/bin/mamba \"$@\"\n")
                mambaWrapper.setExecutable(true, false)
                mambaWrapper.setReadable(true, false)
            }

            // 5. Mirror wrappers into discovered Conda bin directories directly without recursion
            try {
                val condaBinDir = File(rootfsDir, "${detectedContainerDir.removePrefix("/")}/bin")
                if (condaBinDir.exists() && condaBinDir.isDirectory) {
                    val toolsToLink = listOf(
                        "pkg-install", "pkg-uninstall", "ensure-pip",
                        "pkg-install-python", "pkg-uninstall-python", "conda-sync-packages", "conda-sync",
                        "conda-manager", "install-jupyter", "jupyter", "jupyter-start", "jupyter-restart", "jupyter-notebook", "jupyter-lab",
                        "fix-jupyter-mobile", "xdg-open", "x-www-browser", "sensible-browser", "www-browser",
                        "anlix",
                        "desktop-start", "start-desktop", "desktop-stop", "stop-desktop"
                    ) + pythonCliConfigs.map { it.cmdName }
                    for (tool in toolsToLink) {
                        val targetLink = File(condaBinDir, tool)
                        safeWriteFile(targetLink, "#!/bin/sh\nexec /usr/local/bin/$tool \"$@\"\n")
                        targetLink.setExecutable(true, false)
                        targetLink.setReadable(true, false)
                    }
                }
            } catch (ignored: Exception) {}

            Log.d(TAG, "Conda environment configured & auto-activated for: $detectedContainerDir")
        } catch (e: Exception) {
            Log.w(TAG, "configureCondaEnvironment notice: ${e.message}")
        } finally {
            isConfiguringConda.set(false)
        }
    }

    private fun configureBashrcForConda(bashrcFile: File, condaDir: String, condaBin: String) {
        try {
            var content = bashrcFile.readText()
            var modified = false

            val condaInitMarkerStart = "# >>> conda initialize >>>"
            val condaInitMarkerEnd = "# <<< conda initialize <<<"
            val autoActivateMarkerStart = "# >>> AnLix: Auto-activate Conda environment >>>"
            val autoActivateMarkerEnd = "# <<< AnLix: Auto-activate Conda environment <<<"
            val legacyAutoActivateMarker = "# AnLix: Auto-activate Conda environment"

            // Clean legacy auto-activate block if present to avoid stray fi issues
            if (content.contains(legacyAutoActivateMarker) && !content.contains(autoActivateMarkerStart)) {
                content = content.replace(Regex("(?s)# AnLix: Auto-activate Conda environment.*?\\bfi\\s*\\bfi\\s*"), "")
                content = content.replace(Regex("(?s)# AnLix: Auto-activate Conda environment.*?\\bfi\\s*"), "")
                modified = true
            }

            val condaSetupBlock = buildString {
                append("\n$condaInitMarkerStart\n")
                append("# !! Contents within this block are managed by 'conda init' !!\n")
                append("if [ -f \"$condaDir/etc/profile.d/conda.sh\" ]; then\n")
                append("    . \"$condaDir/etc/profile.d/conda.sh\"\n")
                append("else\n")
                append("    __conda_setup=\"\$('$condaBin' 'shell.bash' 'hook' 2> /dev/null)\"\n")
                append("    if [ $? -eq 0 ]; then\n")
                append("        eval \"\$__conda_setup\"\n")
                append("    else\n")
                append("        export PATH=\"$condaDir/bin:\$PATH\"\n")
                append("    fi\n")
                append("    unset __conda_setup\n")
                append("fi\n")
                append("$condaInitMarkerEnd\n")
            }

            val autoActivateBlock = buildString {
                append("\n$autoActivateMarkerStart\n")
                append("if [ -z \"\$CONDA_DEFAULT_ENV\" ] && type conda >/dev/null 2>&1; then\n")
                append("    if ! grep -q \"conda-manager default-env\" \"\$HOME/.bashrc\" 2>/dev/null; then\n")
                append("        conda activate base 2>/dev/null || true\n")
                append("    fi\n")
                append("fi\n")
                append("$autoActivateMarkerEnd\n")
            }

            if (!content.contains(condaInitMarkerStart)) {
                content = content.trimEnd() + "\n" + condaSetupBlock + autoActivateBlock
                modified = true
            } else {
                if (!content.contains(autoActivateMarkerStart)) {
                    content = content.trimEnd() + "\n" + autoActivateBlock
                    modified = true
                }
            }

            // Ensure Conda block is placed AFTER PS1 definition so (base) is not overwritten
            if (content.contains(condaInitMarkerStart) && content.contains("PS1=")) {
                val lastPs1Index = content.lastIndexOf("PS1=")
                val condaStartIndex = content.indexOf(condaInitMarkerStart)
                if (lastPs1Index > condaStartIndex) {
                    val startIdx = content.indexOf(condaInitMarkerStart)
                    val endMarkerIdx = content.indexOf(condaInitMarkerEnd)
                    if (startIdx != -1 && endMarkerIdx != -1) {
                        val endIdx = content.indexOf("\n", endMarkerIdx)
                        val actualEnd = if (endIdx != -1) endIdx + 1 else content.length
                        val extractedConda = content.substring(startIdx, actualEnd)
                        content = (content.substring(0, startIdx) + content.substring(actualEnd)).trimEnd() + "\n\n" + extractedConda
                        if (!content.contains(autoActivateMarkerStart)) {
                            content += "\n" + autoActivateBlock
                        }
                        modified = true
                    }
                }
            }

            // Clean any orphaned stray 'fi' line left by legacy uninstallation bugs
            val lines = content.lines()
            val sanitized = mutableListOf<String>()
            for (line in lines) {
                if (line.trim() == "fi") {
                    val ifCount = sanitized.count {
                        val t = it.trim()
                        t.startsWith("if ") || t.startsWith("if [") || t.startsWith("if [[")
                    }
                    val fiCount = sanitized.count { it.trim() == "fi" }
                    if (fiCount < ifCount) {
                        sanitized.add(line)
                    } else {
                        modified = true // Dropped orphaned fi
                    }
                } else {
                    sanitized.add(line)
                }
            }
            if (modified) {
                content = sanitized.joinToString("\n")
                safeWriteFile(bashrcFile, content)
                bashrcFile.setReadable(true, false)
                bashrcFile.setWritable(false, false)
                bashrcFile.setWritable(true, true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "configureBashrcForConda notice: ${e.message}")
        }
    }

    /**
     * Installs ZeroMQ netlink fix (libfixgetifaddrs.so) to prevent ipykernel/ZeroMQ crashes
     * on Android 11-16, and pre-configures Jupyter Server, Notebook, and IPython kernel.
     */
    /**
     * App-generated secrets for loopback services (Jupyter token, VNC
     * password). Loopback is not private on Android: any app with INTERNET
     * permission can connect to 127.0.0.1, so unauthenticated Jupyter/VNC
     * gave every installed app a shell/desktop. Secrets are generated once,
     * stored owner-only in the rootfs at etc/anlix/, and never rotated
     * automatically (rotation would break open sessions).
     *
     * Token file convention (host path -> guest path):
     *   <rootfs>/etc/anlix/jupyter-token  -> /etc/anlix/jupyter-token
     *   <rootfs>/etc/anlix/vnc-password   -> /etc/anlix/vnc-password
     * UI code that opens Jupyter/VNC must read these files and present the
     * token/password; guest launch scripts already do.
     */
    fun jupyterTokenFile(): File =
        File(rootfsDir, RuntimeGuards.JUPYTER_TOKEN_GUEST_PATH.removePrefix("/"))

    fun vncPasswordFile(): File =
        File(rootfsDir, RuntimeGuards.VNC_PASSWORD_GUEST_PATH.removePrefix("/"))

    private fun writeSecretFile(file: File, value: String) {
        ensureRealDirectory(file.parentFile!!)
        safeWriteFile(file, value + "\n")
        try {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        } catch (ignored: Exception) {}
    }

    /** Writes [content] then restricts the file to owner read/write. */
    private fun writeOwnerOnlyFile(file: File, content: String) {
        safeWriteFile(file, content)
        try {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        } catch (ignored: Exception) {}
    }

    /** Returns the Jupyter token, generating and storing it if needed. */
    fun ensureJupyterToken(): String {
        val file = jupyterTokenFile()
        val existing = safeReadFile(file).trim()
        if (RuntimeGuards.isValidJupyterToken(existing)) return existing
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        writeSecretFile(file, token)
        Log.i(TAG, "Generated Jupyter auth token at ${RuntimeGuards.JUPYTER_TOKEN_GUEST_PATH}")
        return token
    }

    /** Returns the VNC password, generating and storing it if needed. */
    fun ensureVncPassword(): String {
        val file = vncPasswordFile()
        val existing = safeReadFile(file).trim()
        if (RuntimeGuards.isValidVncPassword(existing)) return existing
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789"
        val random = SecureRandom()
        val password = (1..8).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
        writeSecretFile(file, password)
        Log.i(TAG, "Generated VNC password at ${RuntimeGuards.VNC_PASSWORD_GUEST_PATH}")
        return password
    }

    /**
     * Writes the obfuscated TigerVNC password file (~/.vnc/passwd) from the
     * host. The guest cannot be trusted to create it: vncpasswd ships in
     * tigervnc-tools (often absent) and Ubuntu OpenSSL 3 refuses DES-ECB
     * without the legacy provider — together they made every desktop start
     * fail with "could not create the VNC password file".
     */
    fun ensureVncPasswdFile() {
        val password = ensureVncPassword()
        val encoded = com.anlix.shell.util.VncPasswd.encode(password)
        for (home in listOf("home/ubuntu", "root")) {
            val vncDir = File(rootfsDir, "$home/.vnc")
            ensureRealDirectory(vncDir)
            val passwd = File(vncDir, "passwd")
            passwd.writeBytes(encoded)
            try {
                passwd.setReadable(false, false)
                passwd.setWritable(false, false)
                passwd.setExecutable(false, false)
                passwd.setReadable(true, true)
                passwd.setWritable(true, true)
            } catch (ignored: Exception) {}
        }
        AnLixLog.write(context, "desktop", "INFO",
            "VNC password file written host-side (home/ubuntu/.vnc/passwd, root/.vnc/passwd)")
    }

    /** Ensures both loopback-service secrets exist. */
    fun ensureLocalAuthSecrets() {
        try {
            ensureJupyterToken()
            ensureVncPassword()
        } catch (e: Exception) {
            Log.w(TAG, "ensureLocalAuthSecrets notice: ${e.message}")
        }
    }

    private fun installJupyterAndNetlinkFixes() {
        try {
            val etcDir = File(rootfsDir, "etc")
            ensureRealDirectory(etcDir)

            // 1. ZeroMQ Netlink Fix for Android (libfixgetifaddrs.so)
            val usrLocalLib = File(rootfsDir, "usr/local/lib")
            ensureRealDirectory(usrLocalLib)
            val shimTarget = File(usrLocalLib, "libfixgetifaddrs.so")
            if (!shimTarget.exists() || shimTarget.length() == 0L) {
                val nativeShim = File(context.applicationInfo.nativeLibraryDir, "libfixgetifaddrs.so")
                val scriptShim = File(scriptsDir, "libfixgetifaddrs.so")
                if (nativeShim.exists() && nativeShim.length() > 0) {
                    nativeShim.copyTo(shimTarget, overwrite = true)
                } else if (scriptShim.exists() && scriptShim.length() > 0) {
                    scriptShim.copyTo(shimTarget, overwrite = true)
                } else {
                    try {
                        context.assets.open("scripts/libfixgetifaddrs.so").use { input ->
                            shimTarget.outputStream().use { output -> input.copyTo(output) }
                        }
                    } catch (ignored: Exception) {}
                }
                shimTarget.setReadable(true, false)
                shimTarget.setExecutable(true, false)
            }

            if (shimTarget.exists() && shimTarget.length() > 0) {
                val preloadFile = File(etcDir, "ld.so.preload")
                val shimPath = "/usr/local/lib/libfixgetifaddrs.so"
                val existingPreload = if (preloadFile.exists()) preloadFile.readText() else ""
                if (!existingPreload.contains(shimPath)) {
                    val newPreload = if (existingPreload.isEmpty()) "$shimPath\n" else "$existingPreload\n$shimPath\n"
                    writeFileIfChanged(preloadFile, newPreload)
                    preloadFile.setReadable(true, false)
                }
                val profileDir = File(etcDir, "profile.d")
                ensureRealDirectory(profileDir)
                writeFileIfChanged(File(profileDir, "01-netlink-fix.sh"), "export LD_PRELOAD=/usr/local/lib/libfixgetifaddrs.so\n")
            }

            // 2. Pre-configure Jupyter Server & Notebook system-wide & per-user
            val jupyterDir = File(etcDir, "jupyter")
            ensureRealDirectory(jupyterDir)
            val ipythonDir = File(etcDir, "ipython")
            ensureRealDirectory(ipythonDir)

            // Real app-generated token (see ensureJupyterToken): empty
            // token/password let any app on the phone drive Jupyter.
            val jupyterConfigContent = RuntimeGuards.jupyterConfigContent(ensureJupyterToken())

            // These configs embed the auth token: owner-only (0600), like
            // the token file itself, never world-readable.
            writeOwnerOnlyFile(File(jupyterDir, "jupyter_server_config.py"), jupyterConfigContent)
            writeOwnerOnlyFile(File(jupyterDir, "jupyter_notebook_config.py"), jupyterConfigContent)
            writeFileIfChanged(File(ipythonDir, "ipython_kernel_config.py"), "c = get_config()\nc.IPKernelApp.ip = '127.0.0.1'\n")

            val ubuntuHome = File(rootfsDir, "home/ubuntu")
            val rootHome = File(rootfsDir, "root")
            ensureRealDirectory(ubuntuHome)
            ensureRealDirectory(rootHome)

            val ubuntuJupyterDir = File(ubuntuHome, ".jupyter")
            val rootJupyterDir = File(rootHome, ".jupyter")
            ensureRealDirectory(ubuntuJupyterDir)
            ensureRealDirectory(rootJupyterDir)

            writeOwnerOnlyFile(File(ubuntuJupyterDir, "jupyter_server_config.py"), jupyterConfigContent)
            writeOwnerOnlyFile(File(ubuntuJupyterDir, "jupyter_notebook_config.py"), jupyterConfigContent)
            writeOwnerOnlyFile(File(rootJupyterDir, "jupyter_server_config.py"), jupyterConfigContent)
            writeOwnerOnlyFile(File(rootJupyterDir, "jupyter_notebook_config.py"), jupyterConfigContent)

            // Custom.js to open notebooks in same tab on mobile
            val customDir = File(ubuntuJupyterDir, "custom")
            val rootCustomDir = File(rootJupyterDir, "custom")
            ensureRealDirectory(customDir)
            ensureRealDirectory(rootCustomDir)
            writeFileIfChanged(
                File(customDir, "custom.js"),
                "define(['base/js/namespace'], function(Jupyter) { if (Jupyter) { Jupyter._target = '_self'; } });\n"
            )

            // Mobile-optimized touch CSS for menus and toolbar
            val customCss = listOf(
                "/* AnLix Touch Optimization for Jupyter Notebook */",
                ".lm-Menu-item { min-height: 44px !important; padding: 10px 18px !important; font-size: 15px !important; touch-action: manipulation !important; }",
                ".lm-MenuBar-item { min-height: 38px !important; padding: 8px 14px !important; font-size: 14px !important; touch-action: manipulation !important; }\n"
            ).joinToString("\n")
            writeFileIfChanged(File(customDir, "custom.css"), customCss)
            writeFileIfChanged(File(rootCustomDir, "custom.css"), customCss)

            // Install fix-jupyter-mobile script and patch existing HTML templates
            val usrLocalBin = File(rootfsDir, "usr/local/bin")
            ensureRealDirectory(usrLocalBin)
            val fixJupyterMobileFile = File(usrLocalBin, "fix-jupyter-mobile")
            writeFileIfChanged(fixJupyterMobileFile, getFixJupyterMobileScript())
            fixJupyterMobileFile.setExecutable(true, false)
            fixJupyterMobileFile.setReadable(true, false)

            patchJupyterTemplatesForMobile(rootfsDir)

            // Conda always_copy mode — use FULL .condarc content (must match installBashEnvironments)
            // BUG FIX: Previously this wrote only "always_copy: true" which overwrote the
            // complete .condarc from installBashEnvironments(), breaking auto_activate_base.
            val fullCondarcContent = RuntimeGuards.CONDARC
            val ubuntuCondarcFile = File(ubuntuHome, ".condarc")
            if (!ubuntuCondarcFile.exists() || !ubuntuCondarcFile.readText().contains("auto_activate_base")) {
                writeFileIfChanged(ubuntuCondarcFile, fullCondarcContent)
            }
            val rootCondarcFile = File(rootHome, ".condarc")
            if (!rootCondarcFile.exists() || !rootCondarcFile.readText().contains("auto_activate_base")) {
                writeFileIfChanged(rootCondarcFile, fullCondarcContent)
            }

            // Clean up obsolete Debian jsonschema dist-packages that lack pip RECORD files
            try {
                val debianDistDir = File(rootfsDir, "usr/lib/python3/dist-packages")
                if (debianDistDir.exists() && debianDistDir.isDirectory) {
                    debianDistDir.listFiles()?.forEach { file ->
                        if (file.name.startsWith("jsonschema")) {
                            RuntimeGuards.deleteTreeGuarded(file)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Notice: cleanDebianDistPackages: ${e.message}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Notice: installJupyterAndNetlinkFixes: ${e.message}")
        }
    }

    private fun getJupyterStartScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix - Smart Jupyter Launcher",
        "echo -e \"\\033[1;36m┌─[AnLix]─[Jupyter Server]\\033[0m\"",
        "echo -e \"\\033[1;36m│\\033[0m Starting Jupyter on \\033[1;33m127.0.0.1:8888\\033[0m (token auth enabled)\"",
        "echo -e \"\\033[1;36m│\\033[0m \\033[1;32mJupyterLab URL:\\033[0m http://127.0.0.1:8888/lab\"",
        "echo -e \"\\033[1;36m│\\033[0m \\033[1;32mNotebook URL:\\033[0m   http://127.0.0.1:8888/tree\"",
        "echo -e \"\\033[1;36m└──────────────────────────────────────────────\\033[0m\"",
        "",
        "JUPYTER_CMD=\"\"",
        "HAS_NOTEBOOK=0",
        "HAS_LAB=0",
        "if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/python\" ] && \"\$CONDA_PREFIX/bin/python\" -c \"import notebook\" 2>/dev/null; then",
        "    HAS_NOTEBOOK=1",
        "    JUPYTER_CMD=\"\$CONDA_PREFIX/bin/python -m\"",
        "elif [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/python\" ] && \"\$CONDA_PREFIX/bin/python\" -c \"import jupyterlab\" 2>/dev/null; then",
        "    HAS_LAB=1",
        "    JUPYTER_CMD=\"\$CONDA_PREFIX/bin/python -m\"",
        "elif python3 -c \"import notebook\" 2>/dev/null; then",
        "    HAS_NOTEBOOK=1",
        "    JUPYTER_CMD=\"python3 -m\"",
        "elif python3 -c \"import jupyterlab\" 2>/dev/null; then",
        "    HAS_LAB=1",
        "    JUPYTER_CMD=\"python3 -m\"",
        "elif [ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c \"import notebook\" 2>/dev/null; then",
        "    HAS_NOTEBOOK=1",
        "    JUPYTER_CMD=\"/home/ubuntu/miniforge3/bin/python -m\"",
        "elif [ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c \"import jupyterlab\" 2>/dev/null; then",
        "    HAS_LAB=1",
        "    JUPYTER_CMD=\"/home/ubuntu/miniforge3/bin/python -m\"",
        "fi",
        "",
        "if [ \$HAS_LAB -eq 0 ] && [ \$HAS_NOTEBOOK -eq 0 ]; then",
        "    echo -e \"\\033[1;31m[AnLix]\\033[0m Neither JupyterLab nor Jupyter Notebook is installed yet.\"",
        "    echo -e \"Run \\033[1;33minstall-jupyter\\033[0m in terminal or install from 'Libraries & Packages' in the app.\"",
        "    exit 1",
        "fi",
        "",
        "if [ -x /usr/local/bin/fix-jupyter-mobile ]; then",
        "    /usr/local/bin/fix-jupyter-mobile >/dev/null 2>&1 || true",
        "fi",
        "",
        "(",
        "    ANLIX_TOKEN=\"\$(cat /etc/anlix/jupyter-token 2>/dev/null)\"",
        "    TARGET_URL=\"http://127.0.0.1:8888/tree?token=\$ANLIX_TOKEN\"",
        "    for i in \$(seq 1 50); do",
        "        sleep 0.3",
        "        if grep -q \":22B8\" /proc/net/tcp /proc/net/tcp6 2>/dev/null || curl -s -I \"http://127.0.0.1:8888\" >/dev/null 2>&1; then",
        "            /usr/local/bin/xdg-open \"\$TARGET_URL\" >/dev/null 2>&1",
        "            exit 0",
        "        fi",
        "    done",
        "    /usr/local/bin/xdg-open \"\$TARGET_URL\" >/dev/null 2>&1",
        ") &",
        "if [ \$HAS_NOTEBOOK -eq 1 ]; then",
        "    exec \$JUPYTER_CMD notebook --allow-root --no-browser --ip=127.0.0.1 --JupyterNotebookApp.expose_app_in_browser=True --LabApp.expose_app_in_browser=True \"$@\"",
        "else",
        "    exec \$JUPYTER_CMD lab --allow-root --no-browser --ip=127.0.0.1 --LabApp.expose_app_in_browser=True --JupyterNotebookApp.expose_app_in_browser=True \"$@\"",
        "fi\n"
    ).joinToString("\n")

    private fun getJupyterRestartScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix - Clean Jupyter Server Restart",
        "echo -e \"\\033[1;36m┌─[AnLix]─[Restarting Jupyter]\\033[0m\"",
        "echo -e \"\\033[1;36m│\\033[0m Terminating any running Jupyter python instances...\"",
        "pgrep -f \"python.*(notebook|jupyterlab|jupyter_server)\" | grep -v \"\$\$\" | xargs -r kill -9 2>/dev/null || true",
        "sleep 0.8",
        "echo -e \"\\033[1;36m│\\033[0m Starting clean Jupyter Server...\"",
        "echo -e \"\\033[1;36m└──────────────────────────────────────────────\\033[0m\"",
        "exec /usr/local/bin/jupyter-start \"$@\"\n"
    ).joinToString("\n")

    fun existsNoFollow(relPath: String): Boolean {
        val f = File(rootfsDir, relPath.removePrefix("/"))
        if (f.exists()) return true
        return try {
            java.nio.file.Files.exists(f.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Checks if XFCE4 Desktop and TigerVNC binaries are installed.
     * Accounts for symlinks (/usr/bin/vncserver -> /etc/alternatives/vncserver)
     * that cannot be followed by standard Java File.exists() from the Android host JVM.
     */
    fun isDesktopInstalled(): Boolean {
        val hasXfce = existsNoFollow("usr/bin/startxfce4") ||
                      existsNoFollow("usr/bin/xfce4-session") ||
                      existsNoFollow("usr/bin/xfwm4")

        val hasVnc = existsNoFollow("usr/bin/tigervncserver") ||
                     existsNoFollow("usr/bin/Xtigervnc") ||
                     existsNoFollow("usr/bin/vncserver") ||
                     existsNoFollow("usr/bin/Xvnc")

        return hasXfce && hasVnc
    }

    /**
     * Instantly checks (0ms) if Conda (Miniforge3, Miniconda3, Anaconda) binary is present on disk.
     * Checks all known candidate paths directly on the host rootfs.
     */
    fun isCondaInstalled(): Boolean {
        val candidatePaths = listOf(
            "home/ubuntu/miniforge3/bin/conda",
            "home/ubuntu/miniforge3/condabin/conda",
            "home/ubuntu/miniconda3/bin/conda",
            "home/ubuntu/miniconda3/condabin/conda",
            "home/ubuntu/anaconda3/bin/conda",
            "home/ubuntu/anaconda3/condabin/conda",
            "root/miniconda3/bin/conda",
            "root/miniconda3/condabin/conda",
            "root/miniforge3/bin/conda",
            "root/miniforge3/condabin/conda",
            "root/anaconda3/bin/conda",
            "opt/conda/bin/conda",
            "opt/conda/condabin/conda",
            "opt/anaconda3/bin/conda"
        )
        for (rel in candidatePaths) {
            val f = File(rootfsDir, rel)
            if (f.exists() || existsNoFollow(rel)) {
                try {
                    f.setExecutable(true, false)
                    f.setReadable(true, false)
                } catch (ignored: Exception) {}
                return true
            }
        }
        return false
    }

    /**
     * Checks whether Conda is fully initialized and activated for bash sessions.
     */
    fun isCondaActive(): Boolean {
        if (!isCondaInstalled()) return false
        val bashrc = File(rootfsDir, "home/ubuntu/.bashrc")
        val condarc = File(rootfsDir, "home/ubuntu/.condarc")
        val rootCondarc = File(rootfsDir, "root/.condarc")
        return (condarc.exists() || rootCondarc.exists()) &&
                bashrc.exists() &&
                bashrc.readText().contains("conda initialize")
    }

    /**
     * Returns the File directory of the installed Conda distribution, or null if not installed.
     */
    fun getCondaInstallDir(): File? {
        val candidateDirs = listOf(
            "home/ubuntu/miniforge3",
            "home/ubuntu/miniconda3",
            "home/ubuntu/anaconda3",
            "root/miniconda3",
            "root/miniforge3",
            "root/anaconda3",
            "opt/conda",
            "opt/anaconda3"
        )
        for (rel in candidateDirs) {
            val dir = File(rootfsDir, rel)
            val bin = File(dir, "bin/conda")
            val condabin = File(dir, "condabin/conda")
            if (bin.exists() || condabin.exists() || existsNoFollow("$rel/bin/conda") || existsNoFollow("$rel/condabin/conda")) {
                return dir
            }
        }
        return null
    }

    /**
     * Permanently and cleanly purges Conda from the host filesystem.
     * Deletes all conda folders, environments, caches, and cleanly strips .bashrc blocks
     * without leaving stray 'fi' or syntax errors.
     */
    fun purgeCondaFromHost(): Boolean {
        return try {
            val dirsToRemove = listOf(
                "home/ubuntu/miniforge3",
                "home/ubuntu/miniconda3",
                "home/ubuntu/anaconda3",
                "root/miniconda3",
                "root/miniforge3",
                "root/anaconda3",
                "opt/conda",
                "opt/anaconda3",
                "home/ubuntu/.conda",
                "root/.conda"
            )
            for (rel in dirsToRemove) {
                val f = File(rootfsDir, rel)
                if (f.exists()) {
                    RuntimeGuards.deleteTreeGuarded(f)
                }
            }

            val filesToRemove = listOf(
                "home/ubuntu/.condarc",
                "root/.condarc",
                "home/ubuntu/.miniforge.sh",
                "home/ubuntu/.miniforge_installer.sh",
                "root/.miniforge.sh",
                "root/.miniforge_installer.sh",
                "tmp/miniforge.sh",
                "tmp/Miniforge3-Linux-aarch64.sh"
            )
            for (rel in filesToRemove) {
                File(rootfsDir, rel).delete()
            }

            // Clean .bashrc on both user and root
            removeCondaFromBashrc(File(rootfsDir, "home/ubuntu/.bashrc"))
            removeCondaFromBashrc(File(rootfsDir, "root/.bashrc"))
            removeCondaFromBashrc(File(rootfsDir, "etc/bash.bashrc"))

            // Clean conda and mamba wrappers from /usr/local/bin to prevent false-positive checks
            val usrLocalBin = File(rootfsDir, "usr/local/bin")
            if (usrLocalBin.exists()) {
                val condaWrapper = File(usrLocalBin, "conda")
                if (condaWrapper.exists()) condaWrapper.delete()
                val mambaWrapper = File(usrLocalBin, "mamba")
                if (mambaWrapper.exists()) mambaWrapper.delete()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "purgeCondaFromHost error: ${e.message}")
            false
        }
    }

    private fun removeCondaFromBashrc(bashrcFile: File) {
        if (!bashrcFile.exists()) return
        try {
            // RuntimeGuards.stripCondaFromRc keeps the main PATH line (minus
            // its conda entries); deleting every line mentioning miniforge3
            // removed PATH entirely and broke the shell (chain 4).
            val cleaned = RuntimeGuards.stripCondaFromRc(bashrcFile.readText())
            safeWriteFile(bashrcFile, cleaned)
        } catch (ignored: Exception) {}
    }

    @Volatile
    private var desktopProcess: Process? = null

    fun startDesktopProcess(resolution: String): Process {
        stopDesktopProcess()
        // Fail closed: without a VNC password the desktop must not start
        // at all (loopback is reachable by every app on the phone). Let
        // the exception reach the UI so the user sees the reason instead
        // of an unauthenticated desktop.
        ensureVncPassword()
        ensureLocalAuthSecrets()
        ensureVncPasswdFile()
        AnLixLog.write(context, "desktop", "INFO",
            "Desktop start requested (resolution=$resolution, installed=${isDesktopInstalled()})")
        ensureBashConfigured()
        installCommandWrappers()

        val usrLocalBin = File(rootfsDir, "usr/local/bin")
        ensureRealDirectory(usrLocalBin)
        val desktopStartFile = File(usrLocalBin, "desktop-start")
        safeWriteFile(desktopStartFile, getDesktopStartScript())
        desktopStartFile.setExecutable(true, false)
        desktopStartFile.setReadable(true, false)

        val proc = createSessionProcess(
            sessionId = "desktop_${System.currentTimeMillis()}",
            cols = 120,
            rows = 40,
            execCommand = "/usr/local/bin/desktop-start $resolution"
        )
        desktopProcess = proc
        return proc
    }

    fun stopDesktopProcess() {
        val proc = desktopProcess
        desktopProcess = null
        if (proc != null) {
            // Tree kill off-thread: Xvnc/XFCE children must not orphan (A2),
            // and callers include onDestroy on the main thread.
            Thread { com.anlix.shell.util.ProcessTree.killTree(proc, graceMs = 1_500L) }
                .apply { isDaemon = true; name = "AnLixDesktopStop" }.start()
        }
    }

    fun isDesktopProcessRunning(): Boolean {
        return desktopProcess?.isAlive == true
    }

    private fun getDesktopStartScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix - XFCE4 Graphical Desktop Environment Launcher",
        "echo \"[AnLix] XFCE4 Desktop & TigerVNC starting on :1 (127.0.0.1:5901)...\"",
        "",
        "# 1. Environment & Hostname Setup",
        "export USER=\"\${USER:-ubuntu}\"",
        "export HOME=\"\${HOME:-/home/ubuntu}\"",
        "export DISPLAY=:1",
        "export LC_ALL=C.UTF-8",
        "export LANG=C.UTF-8",
        "export SAL_USE_VCLPLUGIN=\"\${SAL_USE_VCLPLUGIN:-gtk3}\"",
        "export MOZ_FAKE_NO_SANDBOX=1",
        "export QT_X11_NO_MITSHM=1",
        "export NO_AT_BRIDGE=1",
        "unset GDK_SYNCHRONIZE",
        "export XKL_XMODMAP_DISABLE=1",
        "H=\"\$(hostname 2>/dev/null || echo localhost)\"",
        "[ -z \"\$H\" ] && H=\"localhost\"",
        "if [ -w /etc/hosts ]; then",
        "    grep -q \"127.0.0.1\" /etc/hosts 2>/dev/null || echo \"127.0.0.1 localhost localhost.localdomain ubuntu\" >> /etc/hosts 2>/dev/null || true",
        "    grep -q \"\$H\" /etc/hosts 2>/dev/null || echo \"127.0.0.1 \$H\" >> /etc/hosts 2>/dev/null || true",
        "fi",
        "export HOST=\"\$H\"",
        "export HOSTNAME=\"\$H\"",
        "",
        "# 2. Machine ID for D-Bus",
        "if [ ! -s /etc/machine-id ]; then",
        "    dbus-uuidgen > /etc/machine-id 2>/dev/null || echo \"0123456789abcdef0123456789abcdef\" > /etc/machine-id 2>/dev/null || true",
        "fi",
        "mkdir -p /var/lib/dbus 2>/dev/null || true",
        "if [ ! -e /var/lib/dbus/machine-id ]; then",
        "    ln -sf /etc/machine-id /var/lib/dbus/machine-id 2>/dev/null || true",
        "fi",
        "",
        "# 3. Clean stale locks, sockets, and processes from prior crashed sessions",
        "pkill -9 -x Xtigervnc >/dev/null 2>&1 || true",
        "pkill -9 -x Xvnc >/dev/null 2>&1 || true",
        "pkill -9 -x xfce4-session >/dev/null 2>&1 || true",
        "pkill -9 -x xfwm4 >/dev/null 2>&1 || true",
        "pkill -9 -x dbus-daemon >/dev/null 2>&1 || true",
        "pkill -9 -x dbus-launch >/dev/null 2>&1 || true",
        "rm -rf /tmp/.X11-unix/X1 /tmp/.X1-lock \"\$HOME/.vnc\"/*.pid \"\$HOME/.vnc\"/*.log /tmp/.X*-lock /tmp/.X11-unix/X* /tmp/tigervnc.* 2>/dev/null || true",
        "",
        "# 4. Prepare /tmp/.X11-unix and ~/.vnc directories",
        "mkdir -p /tmp/.X11-unix \"\$HOME/.vnc\" 2>/dev/null || true",
        "chmod 1777 /tmp/.X11-unix 2>/dev/null || true",
        "",
        "# 5. Ensure ~/.vnc/xstartup exists and launches xfce4",
        "cat << 'XSTARTUP_EOF' > \"\$HOME/.vnc/xstartup\"",
        "#!/bin/bash",
        "unset SESSION_MANAGER",
        "unset DBUS_SESSION_BUS_ADDRESS",
        "unset GDK_SYNCHRONIZE",
        "export DISPLAY=:1",
        "export XKL_XMODMAP_DISABLE=1",
        "export LC_ALL=C.UTF-8",
        "export LANG=C.UTF-8",
        "export SAL_USE_VCLPLUGIN=\"\${SAL_USE_VCLPLUGIN:-gtk3}\"",
        "export MOZ_FAKE_NO_SANDBOX=1",
        "export QT_X11_NO_MITSHM=1",
        "export NO_AT_BRIDGE=1",
        "xhost +SI:localuser:ubuntu +SI:localuser:root >/dev/null 2>&1 || true",
        "chmod 1777 /tmp/.X11-unix 2>/dev/null || true",
        "[ -r \"\$HOME/.Xresources\" ] && xrdb \"\$HOME/.Xresources\" 2>/dev/null",
        "",
        "# Performance: disable software compositing & animations for snappy response",
        "for d in \"\$HOME\" /home/ubuntu /root; do",
        "    mkdir -p \"\$d/.config/xfce4/xfconf/xfce-perchannel-xml\" \"\$d/.config/gtk-3.0\" 2>/dev/null || true",
        "    cat << 'XFWM_EOF' > \"\$d/.config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml\"",
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>",
        "<channel name=\"xfwm4\" version=\"1.0\">",
        "  <property name=\"general\" type=\"empty\">",
        "    <property name=\"use_compositing\" type=\"bool\" value=\"false\"/>",
        "    <property name=\"box_move\" type=\"bool\" value=\"true\"/>",
        "    <property name=\"box_resize\" type=\"bool\" value=\"true\"/>",
        "    <property name=\"shadow_delta_height\" type=\"int\" value=\"0\"/>",
        "    <property name=\"shadow_delta_width\" type=\"int\" value=\"0\"/>",
        "    <property name=\"shadow_opacity\" type=\"int\" value=\"0\"/>",
        "    <property name=\"show_dock_shadow\" type=\"bool\" value=\"false\"/>",
        "    <property name=\"show_frame_shadow\" type=\"bool\" value=\"false\"/>",
        "    <property name=\"show_popup_shadow\" type=\"bool\" value=\"false\"/>",
        "  </property>",
        "</channel>",
        "XFWM_EOF",
        "    cat << 'GTK_EOF' > \"\$d/.config/gtk-3.0/settings.ini\"",
        "[Settings]",
        "gtk-enable-animations=0",
        "gtk-menu-images=1",
        "gtk-button-images=1",
        "GTK_EOF",
        "    cat << 'GTK2_EOF' > \"\$d/.gtkrc-2.0\"",
        "gtk-enable-animations=0",
        "GTK2_EOF",
        "    chown -R 1000:1000 \"/home/ubuntu/.config\" \"/home/ubuntu/.gtkrc-2.0\" 2>/dev/null || true",
        "done",
        "xfconf-query -c xfwm4 -p /general/use_compositing -s false 2>/dev/null || true",
        "",
        "exec dbus-launch --exit-with-session startxfce4",
        "XSTARTUP_EOF",
        "chmod +x \"\$HOME/.vnc/xstartup\"",
        "",
        "# 6. VNC authentication: app-generated password (see /etc/anlix/vnc-password).",
        "# Loopback alone is not private on Android; any app can connect to 127.0.0.1.",
        "VNC_SECURITY_TYPES=\"VncAuth\"",
        "VNC_PASSWORD_ARG=\"\"",
        "VNC_WRAPPER_EXTRA=\"\"",
        "ANLIX_VNC_PW=\"\$(cat /etc/anlix/vnc-password 2>/dev/null)\"",
        "# The app writes ~/.vnc/passwd host-side before launch (vncpasswd may be",
        "# absent and OpenSSL 3 refuses DES-ECB); only regenerate as a fallback.",
        "for vnc_home in \"\$HOME\" /home/ubuntu /root; do",
        "    mkdir -p \"\$vnc_home/.vnc\" 2>/dev/null || true",
        "    if [ ! -s \"\$vnc_home/.vnc/passwd\" ] && [ -n \"\$ANLIX_VNC_PW\" ]; then",
        "        if command -v vncpasswd >/dev/null 2>&1; then",
        "            printf '%s\n' \"\$ANLIX_VNC_PW\" | vncpasswd -f > \"\$vnc_home/.vnc/passwd\" 2>/dev/null || true",
        "        elif command -v openssl >/dev/null 2>&1; then",
        "            printf '%s' \"\$ANLIX_VNC_PW\" | openssl enc -des-ecb -K e84ad660c4721ae0 -nopad -out \"\$vnc_home/.vnc/passwd\" 2>/dev/null || true",
        "        fi",
        "    fi",
        "    chmod 600 \"\$vnc_home/.vnc/passwd\" 2>/dev/null || true",
        "done",
        "for vnc_home in \"\$HOME\" /home/ubuntu /root; do",
        "    if [ -s \"\$vnc_home/.vnc/passwd\" ]; then",
        "        VNC_PASSWORD_ARG=\"-PasswordFile \$vnc_home/.vnc/passwd\"",
        "        echo \"[AnLix] VNC password file ready: \$vnc_home/.vnc/passwd\"",
        "        break",
        "    fi",
        "done",
        "# Fail closed: no password file, no desktop. SecurityTypes None would",
        "# hand the desktop to any app that can reach 127.0.0.1:5901.",
        "if [ -z \"\$VNC_PASSWORD_ARG\" ]; then",
        "    echo \"[AnLix] ERROR: VNC password file missing in every home and could not be regenerated. Desktop not started. Please retry; if it repeats, share the debug log from Downloads.\"",
        "    ls -la \"\$HOME/.vnc\" /home/ubuntu/.vnc /root/.vnc /etc/anlix 2>&1 | head -20",
        "    exit 1",
        "fi",
        "cat << CONF_EOF > \"\$HOME/.vnc/tigervnc.conf\"",
        "\\\$SecurityTypes = \"\$VNC_SECURITY_TYPES\";",
        "\\\$PasswordFile = \"\$HOME/.vnc/passwd\";",
        "\\\$localhost = \"yes\";",
        "CONF_EOF",
        "",
        "# 7. Auto-patch desktop applications for PRoot & root compatibility",
        "# VLC patch, binary recovery & smart wrapper",
        "is_vlc_elf=0",
        "[ -f /usr/bin/vlc.real ] && head -c 4 /usr/bin/vlc.real 2>/dev/null | grep -q $'\\x7FELF' && is_vlc_elf=1",
        "[ \$is_vlc_elf -eq 0 ] && [ -f /usr/bin/vlc ] && head -c 4 /usr/bin/vlc 2>/dev/null | grep -q $'\\x7FELF' && cp -f /usr/bin/vlc /usr/bin/vlc.real && is_vlc_elf=1",
        "",
        "if [ \$is_vlc_elf -eq 0 ]; then",
        "    if dpkg -s vlc-bin >/dev/null 2>&1 || dpkg -s vlc >/dev/null 2>&1; then",
        "        echo \"[AnLix] Recovering VLC binary & dependencies...\"",
        "        true # apt/dpkg locks are flock-based; never delete them (DPkg::Lock::Timeout waits)",
        "        DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=60 install --reinstall -y vlc-bin libxcb-cursor0 libqt5svg5 libqt5x11extras5 vlc-plugin-qt >/dev/null 2>&1 || true",
        "        if [ -f /usr/bin/vlc ] && head -c 4 /usr/bin/vlc 2>/dev/null | grep -q $'\\x7FELF'; then",
        "            cp -f /usr/bin/vlc /usr/bin/vlc.real",
        "            is_vlc_elf=1",
        "        fi",
        "    fi",
        "fi",
        "",
        "if [ -f /usr/bin/vlc.real ]; then",
        "    sed -i 's/geteuid/getppid/g' /usr/bin/vlc.real 2>/dev/null || true",
        "fi",
        "for lib in /usr/lib/*-linux-gnu*/libvlccore*; do",
        "    if [ -f \"\$lib\" ]; then",
        "        sed -i 's/geteuid/getppid/g' \"\$lib\" 2>/dev/null || true",
        "    fi",
        "done",
        "if [ ! -f /usr/lib/*-linux-gnu*/libxcb-cursor.so.0 ] || [ ! -f /usr/lib/*-linux-gnu*/libQt5Svg.so.5 ] || [ ! -f /usr/lib/*-linux-gnu*/vlc/plugins/gui/libqt_plugin.so ]; then",
        "    (DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=60 update >/dev/null 2>&1 && DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends libxcb-cursor0 libxcb-xinerama0 libqt5svg5 libqt5x11extras5 vlc-plugin-qt >/dev/null 2>&1; for p in /usr/lib/*-linux-gnu*/vlc; do [ -x \"\$p/vlc-cache-gen\" ] && \"\$p/vlc-cache-gen\" \"\$p/plugins\" >/dev/null 2>&1 || true; done) &",
        "fi",
        "for p in /usr/lib/*-linux-gnu*/vlc; do",
        "    [ -x \"\$p/vlc-cache-gen\" ] && \"\$p/vlc-cache-gen\" \"\$p/plugins\" >/dev/null 2>&1 || true",
        "done",
        "if [ -f /usr/share/applications/vlc.desktop ]; then",
        "    sed -i 's/^Exec=.*vlc.*$/Exec=\\/usr\\/bin\\/vlc %U/g' /usr/share/applications/vlc.desktop 2>/dev/null || true",
        "fi",
        "if [ -f /usr/bin/vlc.real ] || dpkg -s vlc >/dev/null 2>&1 || dpkg -s vlc-bin >/dev/null 2>&1; then",
        "    cat << 'VLC_EOF' > /usr/bin/vlc",
        "#!/bin/bash",
        "export DISPLAY=\"\${DISPLAY:-:1}\"",
        "export QT_X11_NO_MITSHM=1",
        "export QT_QPA_PLATFORM=xcb",
        "export LIBGL_ALWAYS_SOFTWARE=1",
        "export XDG_RUNTIME_DIR=\"\${XDG_RUNTIME_DIR:-/tmp}\"",
        "export NO_AT_BRIDGE=1",
        "unset GDK_SYNCHRONIZE",
        "",
        "REAL_VLC=\"/usr/bin/vlc.real\"",
        "if [ ! -f \"\$REAL_VLC\" ] || ! head -c 4 \"\$REAL_VLC\" 2>/dev/null | grep -q $'\\x7FELF'; then",
        "    REAL_VLC=\"/usr/bin/vlc\"",
        "fi",
        "",
        "VLC_ARGS=()",
        "has_intf=0",
        "is_info=0",
        "for arg in \"$@\"; do",
        "    case \"\$arg\" in",
        "        -I|--intf|--extraintf) has_intf=1 ;;",
        "        -h|--help|--version|-v) is_info=1 ;;",
        "    esac",
        "done",
        "if [ \$is_info -eq 0 ]; then",
        "    if [ \$has_intf -eq 0 ]; then",
        "        VLC_ARGS+=(\"-I\" \"qt\")",
        "    fi",
        "    VLC_ARGS+=(\"--no-dbus\" \"--avcodec-hw=none\" \"--vout=xcb_x11\")",
        "fi",
        "",
        "chmod 1777 /tmp/.X11-unix 2>/dev/null || true",
        "xhost +SI:localuser:ubuntu +SI:localuser:root >/dev/null 2>&1 || true",
        "",
        "if [ \"\$(id -u)\" = \"0\" ]; then",
        "    exec su - ubuntu -s /bin/bash -c 'export DISPLAY=\"\$DISPLAY\"; export QT_X11_NO_MITSHM=1; export QT_QPA_PLATFORM=xcb; export XDG_RUNTIME_DIR=/tmp; export LIBGL_ALWAYS_SOFTWARE=1; export NO_AT_BRIDGE=1; unset GDK_SYNCHRONIZE; REAL_VLC=\"\$1\"; shift; exec \"\$REAL_VLC\" \"$@\"' -- \"\$REAL_VLC\" \"\${VLC_ARGS[@]}\" \"$@\"",
        "else",
        "    exec \"\$REAL_VLC\" \"\${VLC_ARGS[@]}\" \"$@\"",
        "fi",
        "VLC_EOF",
        "    chmod +x /usr/bin/vlc 2>/dev/null || true",
        "    cp -f /usr/bin/vlc /usr/local/bin/vlc 2>/dev/null || true",
        "fi",
        "",
        "# LibreOffice oosplash patch & dummy /prod",
        "mkdir -p /prod 2>/dev/null || true",
        "[ ! -f /prod/version ] && touch /prod/version 2>/dev/null || true",
        "rm -f /tmp/OSL_PIPE_* /tmp/.osl_* 2>/dev/null || true",
        "rm -f /etc/apparmor.d/usr.lib.libreoffice.program.* 2>/dev/null || true",
        "if [ -f /usr/lib/libreoffice/program/soffice.bin ]; then",
        "    if [ -f /usr/lib/libreoffice/program/oosplash ] && [ ! -f /usr/lib/libreoffice/program/oosplash.orig ]; then",
        "        if file /usr/lib/libreoffice/program/oosplash 2>/dev/null | grep -q 'ELF'; then",
        "            mv /usr/lib/libreoffice/program/oosplash /usr/lib/libreoffice/program/oosplash.orig 2>/dev/null || true",
        "        fi",
        "    fi",
        "    cat << 'LO_EOF' > /usr/lib/libreoffice/program/oosplash",
        "#!/bin/bash",
        "DIR=\"\$(dirname \"\$0\")\"",
        "mkdir -p /prod 2>/dev/null || true",
        "[ ! -f /prod/version ] && touch /prod/version 2>/dev/null || true",
        "rm -f /tmp/OSL_PIPE_* /tmp/.osl_* 2>/dev/null || true",
        "if [ -z \"\$SAL_USE_VCLPLUGIN\" ]; then",
        "    if [ -f \"\$DIR/libvclplug_gtk3lo.so\" ]; then",
        "        export SAL_USE_VCLPLUGIN=gtk3",
        "    else",
        "        export SAL_USE_VCLPLUGIN=gen",
        "    fi",
        "fi",
        "exec \"\$DIR/soffice.bin\" \"$@\"",
        "LO_EOF",
        "    chmod +x /usr/lib/libreoffice/program/oosplash 2>/dev/null || true",
        "fi",
        "if [ -f /usr/bin/libreoffice ] && [ ! -f /usr/share/libreoffice/share/config/images_colibre.zip ]; then",
        "    (export DEBIAN_FRONTEND=noninteractive; apt-get -o DPkg::Lock::Timeout=60 update >/dev/null 2>&1 && apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends libreoffice-style-colibre fonts-dejavu-core >/dev/null 2>&1) &",
        "fi",
        "",
        "# Visual Studio Code sandbox & root bypass patch",
        "if [ -f /usr/share/code/code ] || [ -f /usr/bin/code ] || dpkg -s code >/dev/null 2>&1; then",
        "    if [ -f /usr/share/applications/code.desktop ]; then",
        "        sed -i 's|^Exec=/usr/share/code/code.*|Exec=/usr/local/bin/code %F|g' /usr/share/applications/code.desktop 2>/dev/null || true",
        "        sed -i 's|^Exec=/usr/bin/code.*|Exec=/usr/local/bin/code %F|g' /usr/share/applications/code.desktop 2>/dev/null || true",
        "    fi",
        "    if [ -f /usr/share/applications/code-url-handler.desktop ]; then",
        "        sed -i 's|^Exec=/usr/share/code/code.*|Exec=/usr/local/bin/code %F|g' /usr/share/applications/code-url-handler.desktop 2>/dev/null || true",
        "        sed -i 's|^Exec=/usr/bin/code.*|Exec=/usr/local/bin/code %F|g' /usr/share/applications/code-url-handler.desktop 2>/dev/null || true",
        "    fi",
        "    cat << 'CODE_EOF' > /usr/local/bin/code",
        "#!/bin/bash",
        "export DISPLAY=\"\${DISPLAY:-:1}\"",
        "export LIBGL_ALWAYS_SOFTWARE=1",
        "export NO_AT_BRIDGE=1",
        "export DONT_PROMPT_WSL_INSTALL=1",
        "REAL_CODE=\"/usr/share/code/code\"",
        "[ ! -f \"\$REAL_CODE\" ] && REAL_CODE=\"/usr/bin/code\"",
        "EXTRA_FLAGS=(\"--no-sandbox\" \"--disable-gpu\" \"--disable-dev-shm-usage\")",
        "if [ \"\$(id -u)\" = \"0\" ]; then",
        "    mkdir -p /root/.config/Code /root/.vscode 2>/dev/null || true",
        "    EXTRA_FLAGS+=(\"--user-data-dir=/root/.config/Code\")",
        "    exec \"\$REAL_CODE\" \"\${EXTRA_FLAGS[@]}\" \"$@\"",
        "else",
        "    mkdir -p \"\$HOME/.config/Code\" \"\$HOME/.vscode\" 2>/dev/null || true",
        "    exec \"\$REAL_CODE\" \"\${EXTRA_FLAGS[@]}\" \"$@\"",
        "fi",
        "CODE_EOF",
        "    chmod +x /usr/local/bin/code 2>/dev/null || true",
        "fi",
        "",
        "# 8. Desired resolution",
        "RES=\"\${1:-1280x720}\"",
        "",
        "# 9. Start display server in background",
        "VNC_PID=\"\"",
        "for xbin in /usr/bin/Xtigervnc /usr/bin/Xvnc; do",
        "    if [ -x \"\$xbin\" ]; then",
        "        echo \"[AnLix] Launching native \$xbin on display :1...\"",
        "        \"\$xbin\" :1 -localhost -geometry \"\$RES\" -depth 24 -rfbport 5901 -SecurityTypes \$VNC_SECURITY_TYPES \$VNC_PASSWORD_ARG -nolisten tcp -pn -noreset > \"\$HOME/.vnc/desktop.log\" 2>&1 &",
        "        VNC_PID=\$!",
        "        sleep 0.5",
        "        if kill -0 \$VNC_PID 2>/dev/null; then",
        "            break",
        "        fi",
        "        echo \"[AnLix] \$xbin direct launch did not stay alive. Falling back...\"",
        "        VNC_PID=\"\"",
        "    fi",
        "done",
        "",
        "if [ -z \"\$VNC_PID\" ]; then",
        "    VNC_WRAPPER=\"\$(command -v tigervncserver || command -v vncserver)\"",
        "    if [ -n \"\$VNC_WRAPPER\" ]; then",
        "        echo \"[AnLix] Launching wrapper \$VNC_WRAPPER on display :1...\"",
        "        \"\$VNC_WRAPPER\" :1 -localhost -geometry \"\$RES\" -depth 24 -SecurityTypes \$VNC_SECURITY_TYPES \$VNC_PASSWORD_ARG \$VNC_WRAPPER_EXTRA > \"\$HOME/.vnc/desktop.log\" 2>&1 &",
        "        VNC_PID=\$!",
        "    fi",
        "fi",
        "",
        "# 9. Wait for display :1 / port 5901 readiness",
        "STARTED=0",
        "for i in \$(seq 1 40); do",
        "    sleep 0.2",
        "    if [ -e /tmp/.X11-unix/X1 ] || (echo > /dev/tcp/127.0.0.1/5901) 2>/dev/null; then",
        "        STARTED=1",
        "        break",
        "    fi",
        "done",
        "",
        "# 10. Launch XFCE desktop in the foreground to keep the PRoot container alive",
        "if [ \$STARTED -eq 1 ]; then",
        "    echo -e \"\\033[1;32m[AnLix]\\033[0m Desktop display :1 ready on port 5901.\"",
        "    DISPLAY=:1 xhost +SI:localuser:ubuntu +SI:localuser:root >/dev/null 2>&1 || true",
        "    [ -r \"\$HOME/.Xresources\" ] && xrdb \"\$HOME/.Xresources\" 2>/dev/null",
        "    if command -v startxfce4 >/dev/null 2>&1; then",
        "        echo \"[AnLix] Executing XFCE4 desktop session...\"",
        "        exec dbus-launch --exit-with-session startxfce4",
        "    elif command -v xfce4-session >/dev/null 2>&1; then",
        "        echo \"[AnLix] Executing xfce4-session...\"",
        "        exec dbus-launch --exit-with-session xfce4-session",
        "    elif [ -n \"\$VNC_PID\" ]; then",
        "        echo \"[AnLix] Waiting on display server process...\"",
        "        wait \$VNC_PID",
        "    fi",
        "else",
        "    echo -e \"\\033[1;31m[AnLix]\\033[0m Failed to start TigerVNC server. Check ~/.vnc/desktop.log:\"",
        "    cat \"\$HOME/.vnc/desktop.log\" 2>/dev/null | tail -n 25",
        "    exit 1",
        "fi",
        ""
    ).joinToString("\n")

    private fun getDesktopStopScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix - XFCE4 Graphical Desktop Shutdown & Memory Release",
        "echo -e \"\\033[1;36m┌─[AnLix]─[Stopping Desktop Environment]\\033[0m\"",
        "echo -e \"\\033[1;36m│\\033[0m Releasing RAM and CPU...\"",
        "pkill -9 -x Xtigervnc >/dev/null 2>&1 || true",
        "pkill -9 -x Xvnc >/dev/null 2>&1 || true",
        "pkill -9 -x xfce4-session >/dev/null 2>&1 || true",
        "pkill -9 -x xfwm4 >/dev/null 2>&1 || true",
        "pkill -9 -x dbus-daemon >/dev/null 2>&1 || true",
        "pkill -9 -x dbus-launch >/dev/null 2>&1 || true",
        "pkill -9 -f thunar >/dev/null 2>&1 || true",
        "vncserver -kill :1 >/dev/null 2>&1 || tigervncserver -kill :1 >/dev/null 2>&1 || true",
        "rm -rf /tmp/.X11-unix/X1 /tmp/.X1-lock \"\$HOME/.vnc\"/*.pid /tmp/.X*-lock /tmp/.X11-unix/X* /tmp/tigervnc.* 2>/dev/null || true",
        "echo -e \"\\033[1;32m│\\033[0m Desktop stopped cleanly. 100% memory released.\"",
        "echo -e \"\\033[1;36m└──────────────────────────────────────────────\\033[0m\"\n"
    ).joinToString("\n")

    private fun getXdgOpenScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix - Integrated Dev Browser Dispatcher",
        "# Routes web URLs and local HTML files to the integrated Dev Browser through the",
        "# device bridge CLI, so there is exactly one place that owns the trigger file.",
        "TARGET=\"\$1\"",
        "if [ -z \"\$TARGET\" ]; then",
        "    echo \"Usage: xdg-open <url-or-file>\" >&2",
        "    exit 1",
        "fi",
        "",
        "# If target is an existing local file or relative path, normalize it",
        "if [ -f \"\$TARGET\" ]; then",
        "    REAL_P=\$(realpath \"\$TARGET\" 2>/dev/null || echo \"\$TARGET\")",
        "    TARGET=\"file://\$REAL_P\"",
        "fi",
        "",
        "if [ -x /usr/local/bin/anlix ]; then",
        "    exec /usr/local/bin/anlix browser open \"\$TARGET\"",
        "fi",
        "",
        "# The bridge CLI is missing (a partial wrapper install): fall back to the trigger file",
        "# itself so opening a URL still works. /system/bin/am is deliberately not tried -",
        "# /system is not bind-mounted, so that call could never have run.",
        "for trig in /dev/shm/.open_url /tmp/.open_url \"\$HOME/.open_url\" /home/ubuntu/.open_url /sdcard/Download/.open_url; do",
        "    dir=\$(dirname \"\$trig\")",
        "    if [ -d \"\$dir\" ] && [ -w \"\$dir\" ]; then",
        "        if (printf \"%s\\n\" \"\$TARGET\" > \"\${trig}.tmp\" 2>/dev/null && mv -f \"\${trig}.tmp\" \"\$trig\" 2>/dev/null) || printf \"%s\\n\" \"\$TARGET\" > \"\$trig\" 2>/dev/null; then",
        "            chmod 666 \"\$trig\" 2>/dev/null || true",
        "            exit 0",
        "        fi",
        "    fi",
        "done",
        "echo \"xdg-open: no AnLix browser trigger location was writable\" >&2",
        "exit 1\n"
    ).joinToString("\n")

    /**
     * The guest half of the device bridge: write one request file, poll for the reply.
     *
     * Only the three directories the Android side actually watches are offered — a request
     * written somewhere unmirrored would look like success and never be answered. The wire
     * format is line-based (see [com.anlix.shell.util.RootfsIpcPaths]) because bash has no
     * JSON writer, and quoting mistakes there corrupt the arguments silently.
     */
    private fun getAnLixCliScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix device bridge - lets an Ubuntu command act on the phone.",
        "SESSION=\"\${ANLIX_SESSION:-shared}\"",
        "TIMEOUT=\"\${ANLIX_BRIDGE_TIMEOUT:-12}\"",
        "",
        "DIR=\"\"",
        "for d in /dev/shm /tmp \"\$HOME\" /home/ubuntu; do",
        "    if [ -d \"\$d\" ] && [ -w \"\$d\" ]; then DIR=\"\$d\"; break; fi",
        "done",
        "if [ -z \"\$DIR\" ]; then",
        "    echo \"anlix: no bridge directory is writable (/dev/shm, /tmp, home).\" >&2",
        "    exit 1",
        "fi",
        "",
        "# 'anlix browser open <url>' uses the URL trigger channel, not the reply channel.",
        "if [ \"\$1\" = \"browser\" ] && [ \"\$2\" = \"open\" ] && [ -n \"\$3\" ]; then",
        "    TRIG=\"\$DIR/.open_url\"",
        "    printf '%s\\n' \"\$3\" > \"\${TRIG}.tmp\" 2>/dev/null && mv -f \"\${TRIG}.tmp\" \"\$TRIG\" 2>/dev/null",
        "    if [ ! -s \"\$TRIG\" ]; then",
        "        printf '%s\\n' \"\$3\" > \"\$TRIG\" 2>/dev/null || { echo \"anlix: cannot write the browser trigger\" >&2; exit 1; }",
        "    fi",
        "    chmod 666 \"\$TRIG\" 2>/dev/null || true",
        "    exit 0",
        "fi",
        "",
        "# 'anlix check' runs a probe inside the container, which legitimately takes longer.",
        "if [ \"\$1\" = \"check\" ]; then TIMEOUT=90; fi",
        "if [ \"\$1\" = \"camera\" ] || [ \"\$1\" = \"location\" ] || [ \"\$1\" = \"record\" ]; then TIMEOUT=120; fi",
        "# Serial monitor/read run for the seconds asked; flash writes firmware",
        "# over a 115200 link and legitimately takes minutes. USB permission",
        "# dialogs also wait on the user, so these get a long ceiling.",
        "if [ \"$1\" = \"serial\" ]; then TIMEOUT=360; fi",
        "if [ \"$1\" = \"flash\" ]; then TIMEOUT=1800; fi",
        "",
        "# Unique channel per invocation: two terminals (or SSH plus a terminal)",
        "# sharing one session name used to overwrite each other's request.",
        "SESSION=\"\$SESSION-$$\"",
        "REQ=\"\$DIR/.anlix_req.\$SESSION\"",
        "RESP=\"\$DIR/.anlix_resp.\$SESSION\"",
        "# Staging name deliberately does NOT start with .anlix_req. : the Android",
        "# observer matches that prefix, and claiming the staging file mid-write",
        "# made the CLI fail with 'cannot write' (found live via Muse Bridge SSH).",
        "STAGE=\"\$DIR/.anlix_stage.\$SESSION\"",
        "rm -f \"\$RESP\" \"\$STAGE\" 2>/dev/null",
        "",
        "{",
        "    printf 'ANLIX-REQ %s\\n' \"\$SESSION\"",
        "    for arg in \"$@\"; do printf '%s\\n' \"\$arg\"; done",
        "} > \"\$STAGE\" 2>/dev/null",
        "if [ ! -s \"\$STAGE\" ]; then",
        "    echo \"anlix: cannot write \$REQ\" >&2",
        "    exit 1",
        "fi",
        "mv -f \"\$STAGE\" \"\$REQ\" 2>/dev/null || { echo \"anlix: cannot publish \$REQ\" >&2; exit 1; }",
        "chmod 666 \"\$REQ\" 2>/dev/null || true",
        "",
        "TICKS=0",
        "LIMIT=\$(( TIMEOUT * 10 ))",
        "while [ \"\$TICKS\" -lt \"\$LIMIT\" ]; do",
        "    if [ -s \"\$RESP\" ]; then",
        "        HEADER=\$(head -n 1 \"\$RESP\" 2>/dev/null)",
        "        case \"\$HEADER\" in",
        "            ANLIX-RESP\\ *)",
        "                CODE=\$(printf '%s' \"\${HEADER#ANLIX-RESP }\" | tr -dc '0-9')",
        "                [ -n \"\$CODE\" ] || CODE=1",
        "                tail -n +2 \"\$RESP\" 2>/dev/null",
        "                rm -f \"\$RESP\" \"\$REQ\" 2>/dev/null",
        "                exit \"\$CODE\"",
        "                ;;",
        "        esac",
        "    fi",
        "    sleep 0.1",
        "    TICKS=\$(( TICKS + 1 ))",
        "done",
        "",
        "rm -f \"\$REQ\" 2>/dev/null",
        "echo \"anlix: no reply from Android within \${TIMEOUT}s.\" >&2",
        "echo \"The bridge only answers while AnLix's Linux service is running.\" >&2",
        "exit 124\n"
    ).joinToString("\n")

    private fun getCondaWrapperScript(): String = listOf(
        "#!/bin/sh",
        "# AnLix Conda dispatcher",
        "for d in /home/ubuntu/miniforge3 /home/ubuntu/miniconda3 /root/miniconda3 /root/miniforge3 /opt/conda; do",
        "    if [ -x \"\$d/bin/conda\" ]; then",
        "        exec \"\$d/bin/conda\" \"$@\"",
        "    fi",
        "done",
        "echo \"conda: command not found (Miniconda / Miniforge not installed yet. You can install it from Libraries & Packages)\" >&2",
        "exit 127\n"
    ).joinToString("\n")

    private fun getMambaWrapperScript(): String = listOf(
        "#!/bin/sh",
        "# AnLix Mamba dispatcher",
        "for d in /home/ubuntu/miniforge3 /home/ubuntu/miniconda3 /root/miniconda3 /root/miniforge3 /opt/conda; do",
        "    if [ -x \"\$d/bin/mamba\" ]; then",
        "        exec \"\$d/bin/mamba\" \"$@\"",
        "    fi",
        "done",
        "if [ -x /usr/local/bin/conda ]; then",
        "    exec /usr/local/bin/conda \"$@\"",
        "fi",
        "echo \"mamba: command not found\" >&2",
        "exit 127\n"
    ).joinToString("\n")

    private fun getSudoScript(): String = listOf(
        "#!/bin/bash",
        "export LANG=C.UTF-8",
        "export LC_ALL=C.UTF-8",
        "export PATH=\"/home/ubuntu/.local/bin:/root/.local/bin:/home/ubuntu/go/bin:/root/go/bin:/home/ubuntu/.cargo/bin:/root/.cargo/bin:/home/ubuntu/miniforge3/bin:/home/ubuntu/miniforge3/condabin:/home/ubuntu/miniconda3/bin:/root/miniconda3/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:\$PATH\"",
        "if [ \$# -eq 0 ]; then",
        "    echo \"usage: sudo [-h] [-i | -s] [command]\"",
        "    exit 1",
        "fi",
        "while [ \$# -gt 0 ]; do",
        "    case \"\$1\" in",
        "        su)",
        "            shift",
        "            export USER=root",
        "            export LOGNAME=root",
        "            export HOME=/root",
        "            export LANG=C.UTF-8",
        "            export LC_ALL=C.UTF-8",
        "            if [ \"\$1\" = \"-\" ] || [ \"\$1\" = \"-l\" ] || [ \"\$1\" = \"--login\" ]; then",
        "                cd /root",
        "            fi",
        "            exec /bin/bash --login -i",
        "            ;;",
        "        -i|--login|-s|--shell)",
        "            shift",
        "            cd /root",
        "            export USER=root",
        "            export LOGNAME=root",
        "            export HOME=/root",
        "            export LANG=C.UTF-8",
        "            export LC_ALL=C.UTF-8",
        "            if [ \$# -gt 0 ]; then",
        "                exec /bin/bash --login -c \"\$*\"",
        "            else",
        "                exec /bin/bash --login -i",
        "            fi",
        "            ;;",
        "        bash|/bin/bash|/usr/bin/bash|sh|/bin/sh)",
        "            shift",
        "            export USER=root",
        "            export LOGNAME=root",
        "            export HOME=/root",
        "            export LANG=C.UTF-8",
        "            export LC_ALL=C.UTF-8",
        "            if [ \$# -gt 0 ]; then",
        "                exec /bin/bash \"$@\"",
        "            else",
        "                exec /bin/bash --login -i",
        "            fi",
        "            ;;",
        "        -u|-g)",
        "            shift 2",
        "            ;;",
        "        -o)",
        "            OPT=\"\$2\"",
        "            shift 2",
        "            if [ \"\$1\" = \"apt-get\" ] || [ \"\$1\" = \"apt\" ] || [ \"\$1\" = \"dpkg\" ]; then",
        "                CMD=\"\$1\"",
        "                shift",
        "                export USER=root",
        "                export LOGNAME=root",
        "                export HOME=/root",
        "                export LANG=C.UTF-8",
        "                export LC_ALL=C.UTF-8",
        "                exec \"\$CMD\" -o \"\$OPT\" \"$@\"",
        "            fi",
        "            ;;",
        "        -E|-H|-n|-S|-k|-K|-v|-l|-b|--)",
        "            shift",
        "            ;;",
        "        *)",
        "            export USER=root",
        "            export LOGNAME=root",
        "            export HOME=/root",
        "            export LANG=C.UTF-8",
        "            export LC_ALL=C.UTF-8",
        "            exec \"$@\"",
        "            ;;",
        "    esac",
        "done\n"
    ).joinToString("\n")

    private fun getSuScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix su shim: understands -l/--login/-, -s/--shell <shell>,",
        "# -c <command> [name [args...]], --, and an optional user name.",
        "# (VLC/Firefox launchers call: su - ubuntu -s /bin/bash -c '...' -- args)",
        "TARGET_USER=\"root\"",
        "LOGIN_SHELL=false",
        "SHELL_BIN=\"/bin/bash\"",
        "CMD=\"\"",
        "HAS_CMD=0",
        "declare -a CMD_ARGS=()",
        "while [ \$# -gt 0 ]; do",
        "    case \"\$1\" in",
        "        -|--login|-l)",
        "            LOGIN_SHELL=true",
        "            shift",
        "            ;;",
        "        -s|--shell)",
        "            SHELL_BIN=\"\$2\"",
        "            shift 2",
        "            ;;",
        "        --shell=*)",
        "            SHELL_BIN=\"\${1#--shell=}\"",
        "            shift",
        "            ;;",
        "        -c|--command)",
        "            CMD=\"\$2\"",
        "            HAS_CMD=1",
        "            shift 2",
        "            # Remaining args are \$0, \$1, ... for the command.",
        "            CMD_ARGS=(\"$@\")",
        "            break",
        "            ;;",
        "        --)",
        "            shift",
        "            if [ \$# -gt 0 ]; then",
        "                TARGET_USER=\"\$1\"",
        "                shift",
        "            fi",
        "            ;;",
        "        -m|-p|--preserve-environment|-f|--fast|-g|--group|-G|--supp-group)",
        "            # Accepted and ignored in the single-user guest.",
        "            case \"\$1\" in -g|--group|-G|--supp-group) shift ;; esac",
        "            shift",
        "            ;;",
        "        -*)",
        "            echo \"su: unrecognized option '\$1'\" >&2",
        "            exit 1",
        "            ;;",
        "        *)",
        "            TARGET_USER=\"\$1\"",
        "            shift",
        "            ;;",
        "    esac",
        "done",
        "",
        "case \"\$TARGET_USER\" in",
        "    root)",
        "        export USER=root LOGNAME=root HOME=/root",
        "        [ \"\$LOGIN_SHELL\" = true ] && cd /root",
        "        ;;",
        "    ubuntu)",
        "        export USER=ubuntu LOGNAME=ubuntu HOME=/home/ubuntu",
        "        [ \"\$LOGIN_SHELL\" = true ] && cd /home/ubuntu",
        "        ;;",
        "    *)",
        "        echo \"su: user \$TARGET_USER does not exist\" >&2",
        "        exit 1",
        "        ;;",
        "esac",
        "export LANG=C.UTF-8 LC_ALL=C.UTF-8",
        "[ -x \"\$SHELL_BIN\" ] || SHELL_BIN=/bin/bash",
        "if [ \$HAS_CMD -eq 1 ]; then",
        "    if [ \${#CMD_ARGS[@]} -gt 0 ]; then",
        "        exec \"\$SHELL_BIN\" -c \"\$CMD\" \"\${CMD_ARGS[@]}\"",
        "    else",
        "        exec \"\$SHELL_BIN\" -c \"\$CMD\"",
        "    fi",
        "else",
        "    exec \"\$SHELL_BIN\" --login -i",
        "fi\n"
    ).joinToString("\n")

    private fun getWhoamiScript(): String = "#!/bin/bash\necho \"\${USER:-ubuntu}\"\n"

    private fun getWhoScript(): String = listOf(
        "#!/bin/bash",
        "CURRENT_USER=\"\${USER:-ubuntu}\"",
        "if [ \"\$1\" = \"am\" ] && [ \"\$2\" = \"i\" ]; then",
        "    echo \"\$CURRENT_USER  pts/0        \$(date '+%Y-%m-%d %H:%M')\"",
        "    exit 0",
        "fi",
        "if [ \$# -eq 0 ]; then",
        "    echo \"\$CURRENT_USER  pts/0        \$(date '+%Y-%m-%d %H:%M')\"",
        "    exit 0",
        "fi",
        "exec /usr/bin/who \"$@\" 2>/dev/null || echo \"\$CURRENT_USER  pts/0        \$(date '+%Y-%m-%d %H:%M')\"\n"
    ).joinToString("\n")

    private fun getIdScript(): String = listOf(
        "#!/bin/bash",
        "CURRENT_USER=\"\${USER:-ubuntu}\"",
        "if [ \"\$CURRENT_USER\" = \"root\" ]; then",
        "    if [ \"\$1\" = \"-u\" ] || [ \"\$1\" = \"--user\" ]; then",
        "        echo \"0\"",
        "    elif [ \"\$1\" = \"-un\" ]; then",
        "        echo \"root\"",
        "    elif [ \"\$1\" = \"-g\" ] || [ \"\$1\" = \"--group\" ]; then",
        "        echo \"0\"",
        "    elif [ \"\$1\" = \"-gn\" ]; then",
        "        echo \"root\"",
        "    elif [ \$# -eq 0 ]; then",
        "        echo \"uid=0(root) gid=0(root) groups=0(root)\"",
        "    else",
        "        exec /usr/bin/id \"$@\"",
        "    fi",
        "else",
        "    if [ \"\$1\" = \"-u\" ] || [ \"\$1\" = \"--user\" ]; then",
        "        echo \"1000\"",
        "    elif [ \"\$1\" = \"-un\" ]; then",
        "        echo \"ubuntu\"",
        "    elif [ \"\$1\" = \"-g\" ] || [ \"\$1\" = \"--group\" ]; then",
        "        echo \"1000\"",
        "    elif [ \"\$1\" = \"-gn\" ]; then",
        "        echo \"ubuntu\"",
        "    elif [ \$# -eq 0 ]; then",
        "        echo \"uid=1000(ubuntu) gid=1000(ubuntu) groups=1000(ubuntu),4(adm),24(cdrom),27(sudo),30(dip),46(plugdev)\"",
        "    else",
        "        exec /usr/bin/id \"$@\"",
        "    fi",
        "fi\n"
    ).joinToString("\n")

    private fun getUbuntuBashrc(): String = listOf(
        "# AnLix ~/.bashrc for ubuntu user",
        "export TERM=xterm-256color",
        "export COLORTERM=truecolor",
        "export LANG=C.UTF-8",
        "export LC_ALL=C.UTF-8",
        "export USER=ubuntu",
        "export LOGNAME=ubuntu",
        "export HOME=/home/ubuntu",
        "export TMPDIR=/tmp",
        "export BROWSER=/usr/local/bin/xdg-open",
        "export PATH=\"/home/ubuntu/.local/bin:/root/.local/bin:/home/ubuntu/go/bin:/root/go/bin:/home/ubuntu/.cargo/bin:/root/.cargo/bin:/home/ubuntu/miniforge3/bin:/home/ubuntu/miniforge3/condabin:/root/miniconda3/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games\"",
        "shopt -s checkwinsize",
        "",
        "# Terminal Colors: Clean directory colors (disable green/black highlight on other-writable/sticky dirs)",
        "if command -v dircolors >/dev/null 2>&1; then",
        "    eval \"\$(dircolors -b 2>/dev/null)\"",
        "fi",
        "if [ -n \"\$LS_COLORS\" ]; then",
        "    export LS_COLORS=\"\$(echo \"\$LS_COLORS\" | sed 's/ow=[0-9;]*/ow=01;34/g; s/tw=[0-9;]*/tw=01;34/g; s/st=[0-9;]*/st=01;34/g'):ow=01;34:tw=01;34:st=01;34:\"",
        "else",
        "    export LS_COLORS=\"rs=0:di=01;34:ln=01;36:mh=00:pi=40;33:so=01;35:do=01;35:bd=40;33;01:cd=40;33;01:or=40;31;01:mi=00:su=37;41:sg=30;43:ca=00:tw=01;34:ow=01;34:st=01;34:ex=01;32:\"",
        "fi",
        "",
        "# Aliases",
        "alias ls='ls --color=auto'",
        "alias ll='ls -la --color=auto'",
        "alias update='sudo apt-get update'",
        "alias install='sudo apt-get install -y'",
        "alias clear='printf \"\\033[H\\033[2J\\033[3J\"'",
        "alias cls='printf \"\\033[H\\033[2J\\033[3J\"'",
        "alias open='/usr/local/bin/xdg-open'",
        "alias xdg-open='/usr/local/bin/xdg-open'",
        "alias install-tools='/usr/local/bin/install-tools'",
        "alias pkg-install='/usr/local/bin/pkg-install'",
        "alias pkg-uninstall='/usr/local/bin/pkg-uninstall'",
        "alias ensure-pip='/usr/local/bin/ensure-pip'",
        "alias fix-perms='/usr/local/bin/fix-permissions'",
        "alias force-rm='/usr/local/bin/force-rm'",
        "alias jupyter-start='/usr/local/bin/jupyter-start'",
        "alias jupyter-lab='/usr/local/bin/jupyter-start'",
        "alias pkg-install-python='/usr/local/bin/pkg-install-python'",
        "alias pkg-uninstall-python='/usr/local/bin/pkg-uninstall-python'",
        "alias conda-sync='/usr/local/bin/conda-sync-packages'",
        "alias conda-manager='/usr/local/bin/conda-manager'",
        "",
        "# Standard Ubuntu green prompt for normal user with $ sign",
        "PS1='\\[\\033[1;32m\\]ubuntu@anlix\\[\\033[0m\\]:\\[\\033[1;34m\\]\\w\\[\\033[0m\\]\$ '\n"
    ).joinToString("\n")

    private fun getRootBashrc(): String = listOf(
        "# AnLix ~/.bashrc for root user",
        "export TERM=xterm-256color",
        "export COLORTERM=truecolor",
        "export LANG=C.UTF-8",
        "export LC_ALL=C.UTF-8",
        "export USER=root",
        "export LOGNAME=root",
        "export HOME=/root",
        "export TMPDIR=/tmp",
        "export BROWSER=/usr/local/bin/xdg-open",
        "export PATH=\"/root/.local/bin:/home/ubuntu/.local/bin:/root/go/bin:/home/ubuntu/go/bin:/root/.cargo/bin:/home/ubuntu/.cargo/bin:/home/ubuntu/miniforge3/bin:/home/ubuntu/miniforge3/condabin:/root/miniconda3/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games\"",
        "shopt -s checkwinsize",
        "",
        "# Terminal Colors: Clean directory colors (disable green/black highlight on other-writable/sticky dirs)",
        "if command -v dircolors >/dev/null 2>&1; then",
        "    eval \"\$(dircolors -b 2>/dev/null)\"",
        "fi",
        "if [ -n \"\$LS_COLORS\" ]; then",
        "    export LS_COLORS=\"\$(echo \"\$LS_COLORS\" | sed 's/ow=[0-9;]*/ow=01;34/g; s/tw=[0-9;]*/tw=01;34/g; s/st=[0-9;]*/st=01;34/g'):ow=01;34:tw=01;34:st=01;34:\"",
        "else",
        "    export LS_COLORS=\"rs=0:di=01;34:ln=01;36:mh=00:pi=40;33:so=01;35:do=01;35:bd=40;33;01:cd=40;33;01:or=40;31;01:mi=00:su=37;41:sg=30;43:ca=00:tw=01;34:ow=01;34:st=01;34:ex=01;32:\"",
        "fi",
        "",
        "# Aliases",
        "alias ls='ls --color=auto'",
        "alias ll='ls -la --color=auto'",
        "alias update='apt-get update'",
        "alias install='apt-get install -y'",
        "alias clear='printf \"\\033[H\\033[2J\\033[3J\"'",
        "alias cls='printf \"\\033[H\\033[2J\\033[3J\"'",
        "alias open='/usr/local/bin/xdg-open'",
        "alias xdg-open='/usr/local/bin/xdg-open'",
        "alias install-tools='/usr/local/bin/install-tools'",
        "alias pkg-install='/usr/local/bin/pkg-install'",
        "alias pkg-uninstall='/usr/local/bin/pkg-uninstall'",
        "alias ensure-pip='/usr/local/bin/ensure-pip'",
        "alias fix-perms='/usr/local/bin/fix-permissions'",
        "alias force-rm='/usr/local/bin/force-rm'",
        "alias jupyter-start='/usr/local/bin/jupyter-start'",
        "alias jupyter-lab='/usr/local/bin/jupyter-start'",
        "alias pkg-install-python='/usr/local/bin/pkg-install-python'",
        "alias pkg-uninstall-python='/usr/local/bin/pkg-uninstall-python'",
        "alias conda-sync='/usr/local/bin/conda-sync-packages'",
        "alias conda-manager='/usr/local/bin/conda-manager'",
        "",
        "# Standard Ubuntu red prompt for root user with # sign",
        "PS1='\\[\\033[1;31m\\]root@anlix\\[\\033[0m\\]:\\[\\033[1;34m\\]\\w\\[\\033[0m\\]# '\n"
    ).joinToString("\n")

    private fun getProfileContent(): String = listOf(
        "if [ -f \"\$HOME/.bashrc\" ]; then",
        "    . \"\$HOME/.bashrc\"",
        "fi\n"
    ).joinToString("\n")

    private fun getShellLauncher(): String = listOf(
        "#!/bin/bash",
        "export TERM=xterm-256color",
        "export COLORTERM=truecolor",
        "export HOME=/home/ubuntu",
        "export USER=ubuntu",
        "export LOGNAME=ubuntu",
        "export PATH=\"/home/ubuntu/.local/bin:/root/.local/bin:/home/ubuntu/go/bin:/root/go/bin:/home/ubuntu/.cargo/bin:/root/.cargo/bin:/home/ubuntu/miniforge3/bin:/home/ubuntu/miniforge3/condabin:/root/miniconda3/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\"",
        "export LANG=C.UTF-8",
        "export LC_ALL=C.UTF-8",
        "export TMPDIR=/tmp",
        "TARGET_DIR=\"\${INITIAL_CWD:-\$1}\"",
        "if [ -n \"\$TARGET_DIR\" ] && [ -d \"\$TARGET_DIR\" ]; then",
        "    cd \"\$TARGET_DIR\"",
        "elif [ -d \"/home/ubuntu\" ]; then",
        "    cd /home/ubuntu",
        "fi",
        "",
        "# Fast check: ensure environment & storage symlinks are initialized once per boot",
        "if [ ! -f /tmp/.anlix_env_ready ]; then",
        "    chmod 1777 /dev/shm /run/shm /tmp 2>/dev/null || true",
        "    chmod u+w /home/ubuntu 2>/dev/null || true",
        "    [ -L /home/ubuntu/AnLix ] && [ ! -e /home/ubuntu/AnLix ] && rm -f /home/ubuntu/AnLix 2>/dev/null || true",
        "    [ -L /root/AnLix ] && [ ! -e /root/AnLix ] && rm -f /root/AnLix 2>/dev/null || true",
        "    mkdir -p /sdcard/AnLix /sdcard/Download 2>/dev/null || true",
        "    if [ ! -e /home/ubuntu/AnLix ]; then",
        "        if [ -d /sdcard/AnLix ]; then",
        "            ln -s /sdcard/AnLix /home/ubuntu/AnLix 2>/dev/null || true",
        "        elif [ -d /sdcard/Download/AnLix ]; then",
        "            ln -s /sdcard/Download/AnLix /home/ubuntu/AnLix 2>/dev/null || true",
        "        fi",
        "    fi",
        "    if [ ! -e /home/ubuntu/downloads ] && [ -d /sdcard/Download ]; then",
        "        ln -s /sdcard/Download /home/ubuntu/downloads 2>/dev/null || true",
        "    fi",
        "    if [ ! -e /home/ubuntu/sdcard ] && [ -d /sdcard ]; then",
        "        ln -s /sdcard /home/ubuntu/sdcard 2>/dev/null || true",
        "    fi",
        "    if [ ! -e /root/AnLix ]; then",
        "        if [ -d /sdcard/AnLix ]; then",
        "            ln -s /sdcard/AnLix /root/AnLix 2>/dev/null || true",
        "        elif [ -d /sdcard/Download/AnLix ]; then",
        "            ln -s /sdcard/Download/AnLix /root/AnLix 2>/dev/null || true",
        "        fi",
        "    fi",
        "    if [ ! -e /root/downloads ] && [ -d /sdcard/Download ]; then",
        "        ln -s /sdcard/Download /root/downloads 2>/dev/null || true",
        "    fi",
        "    if [ ! -e /root/sdcard ] && [ -d /sdcard ]; then",
        "        ln -s /sdcard /root/sdcard 2>/dev/null || true",
        "    fi",
        "    touch /tmp/.anlix_env_ready 2>/dev/null || true",
        "fi",
        "",
        "# Prefer the AnLix workspace for an interactive login shell",
        "if [ -z \"\$TARGET_DIR\" ] || [ \"\$TARGET_DIR\" = \"/home/ubuntu\" ]; then",
        "    if [ -d /home/ubuntu/AnLix ]; then TARGET_DIR=/home/ubuntu/AnLix; fi",
        "fi",
        "",
        "# Re-affirm target directory before shell handoff",
        "if [ -n \"\$TARGET_DIR\" ] && [ -d \"\$TARGET_DIR\" ]; then",
        "    cd \"\$TARGET_DIR\"",
        "fi",
        "",
        "# Enable bash automatic window size checking on resize signals",
        "shopt -s checkwinsize 2>/dev/null || true",
        "",
        "# Clean one-line welcome banner ONCE at session start",
        "printf \"\\r\\033[1;36mAnLix\\033[0m \\033[0;37m(Ubuntu 24.04 ARM64)\\033[0m — \\033[0;32m~/AnLix\\033[0m\\r\\n\\r\\n\"",
        "",
        "# Launch interactive shell with dynamic PTY bridge",
        "if [ -x /usr/bin/python3 ] && [ -f /usr/local/bin/anlix-pty.py ]; then",
        "    exec /usr/bin/python3 /usr/local/bin/anlix-pty.py /usr/bin/bash --login -i",
        "elif [ -x /usr/bin/python3 ]; then",
        "    python3 -c \"import pty, sys; sys.exit(pty.spawn(['/usr/bin/bash', '--login', '-i']))\" 2>/dev/null && exit 0",
        "fi",
        "",
        "if [ -x /usr/bin/stdbuf ]; then",
        "    exec /usr/bin/stdbuf -i0 -o0 -e0 /usr/bin/bash --login -i",
        "fi",
        "",
        "exec /usr/bin/bash --login -i\n"
    ).joinToString("\n")

    private fun getPtyBridgeScript(): String = listOf(
        "#!/usr/bin/env python3",
        "import os",
        "import sys",
        "import pty",
        "import fcntl",
        "import termios",
        "import struct",
        "import select",
        "import errno",
        "import re",
        "import signal",
        "",
        "def main():",
        "    cols = int(os.environ.get('COLUMNS', 46))",
        "    rows = int(os.environ.get('LINES', 42))",
        "    if cols <= 0: cols = 46",
        "    if rows <= 0: rows = 42",
        "",
        "    master_fd, slave_fd = pty.openpty()",
        "",
        "    try:",
        "        fcntl.ioctl(master_fd, termios.TIOCSWINSZ, struct.pack('HHHH', rows, cols, 0, 0))",
        "    except Exception:",
        "        pass",
        "",
        "    pid = os.fork()",
        "    if pid == 0:",
        "        os.close(master_fd)",
        "        os.setsid()",
        "        try:",
        "            fcntl.ioctl(slave_fd, termios.TIOCSCTTY, 0)",
        "        except Exception:",
        "            pass",
        "        os.dup2(slave_fd, 0)",
        "        os.dup2(slave_fd, 1)",
        "        os.dup2(slave_fd, 2)",
        "        if slave_fd > 2:",
        "            os.close(slave_fd)",
        "        cmd = sys.argv[1:] if len(sys.argv) > 1 else ['/bin/bash', '--login', '-i']",
        "        os.execvp(cmd[0], cmd)",
        "        sys.exit(1)",
        "",
        "    os.close(slave_fd)",
        "    pattern = re.compile(bytes([0, 27]) + rb'\\[9999;(\\d+);(\\d+)R' + bytes([0]))",
        "    carry = b''",
        "    def write_all(fd, data):",
        "        view = memoryview(data)",
        "        while view:",
        "            n = os.write(fd, view)",
        "            view = view[n:]",
        "    stdin_fd = sys.stdin.fileno()",
        "",
        "    try:",
        "        while True:",
        "            try:",
        "                rlist, _, _ = select.select([stdin_fd, master_fd], [], [])",
        "            except (select.error, OSError) as e:",
        "                if getattr(e, 'errno', None) == errno.EINTR:",
        "                    continue",
        "                break",
        "",
        "            if stdin_fd in rlist:",
        "                try:",
        "                    data = carry + os.read(stdin_fd, 4096)",
        "                    carry = b''",
        "                except OSError:",
        "                    break",
        "                if not data:",
        "                    break",
        "",
        "                while True:",
        "                    m = pattern.search(data)",
        "                    if not m:",
        "                        break",
        "                    try:",
        "                        new_rows = int(m.group(1))",
        "                        new_cols = int(m.group(2))",
        "                        if new_rows > 0 and new_cols > 0:",
        "                            fcntl.ioctl(master_fd, termios.TIOCSWINSZ, struct.pack('HHHH', new_rows, new_cols, 0, 0))",
        "                            os.environ['LINES'] = str(new_rows)",
        "                            os.environ['COLUMNS'] = str(new_cols)",
        "                            try:",
        "                                os.kill(pid, signal.SIGWINCH)",
        "                            except Exception:",
        "                                pass",
        "                    except Exception:",
        "                        pass",
        "                    data = pattern.sub(b'', data, count=1)",
        "",
        "                # Hold a split resize sequence for the next read: the",
        "                # marker may straddle the 4096-byte boundary.",
        "                tail = data.rfind(bytes([0, 27]))",
        "                if tail >= 0 and not pattern.search(data[tail:]):",
        "                    frag = data[tail:]",
        "                    if len(frag) < 32 and b'R' not in frag[2:]:",
        "                        carry = frag",
        "                        data = data[:tail]",
        "                if data:",
        "                    try:",
        "                        write_all(master_fd, data)",
        "                    except OSError:",
        "                        break",
        "",
        "            if master_fd in rlist:",
        "                try:",
        "                    data = os.read(master_fd, 4096)",
        "                except OSError as e:",
        "                    if e.errno == errno.EIO:",
        "                        break",
        "                    break",
        "                if not data:",
        "                    break",
        "                try:",
        "                    write_all(sys.stdout.fileno(), data)",
        "                except OSError:",
        "                    break",
        "    finally:",
        "        try:",
        "            os.close(master_fd)",
        "        except Exception:",
        "            pass",
        "        try:",
        "            _, status = os.waitpid(pid, 0)",
        "            exit_code = os.waitstatus_to_exitcode(status) if hasattr(os, 'waitstatus_to_exitcode') else (status >> 8)",
        "            sys.exit(exit_code)",
        "        except Exception:",
        "            sys.exit(0)",
        "",
        "if __name__ == '__main__':",
        "    main()\n"
    ).joinToString("\n")

    private fun getPythonWrapperScript(): String = listOf(
        "#!/bin/bash",
        "if [ -x /usr/bin/python3 ]; then",
        "    exec /usr/bin/python3 \"$@\"",
        "elif [ -x /bin/python3 ]; then",
        "    exec /bin/python3 \"$@\"",
        "else",
        "    echo \"[AnLix] python3 is not found. Run: sudo apt-get update && sudo apt-get install -y python3\"",
        "    exit 127",
        "fi\n"
    ).joinToString("\n")

    private fun getEnsurePipScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix Ensure Pip Tool",
        "export PATH=\"/home/ubuntu/.local/bin:/root/.local/bin:/home/ubuntu/miniforge3/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:\$PATH\"",
        "if /usr/bin/python3 -m pip --version >/dev/null 2>&1 || [ -x /home/ubuntu/.local/bin/pip ] || [ -x /usr/bin/pip3 ]; then",
        "    echo \"[AnLix] pip is already installed!\"",
        "    exit 0",
        "fi",
        "echo -e \"\\033[1;36m[AnLix]\\033[0m Setting up pip...\"",
        "export DEBIAN_FRONTEND=noninteractive",
        "true # apt/dpkg locks are flock-based; never delete them (DPkg::Lock::Timeout waits)",
        "# Try apt-get first",
        "if sudo apt-get -o DPkg::Lock::Timeout=60 -o Acquire::ForceIPv4=true install -y --no-install-recommends python3-pip python3-setuptools python3-wheel 2>/dev/null; then",
        "    echo -e \"\\033[1;32m[AnLix]\\033[0m Successfully installed python3-pip via apt!\"",
        "    exit 0",
        "fi",
        "# Fallback: get-pip.py",
        "GET_PIP=\"/usr/local/share/anlix/get-pip.py\"",
        "if [ -f \"\$GET_PIP\" ]; then",
        "    echo -e \"\\033[1;33m[AnLix]\\033[0m Running offline get-pip.py bootstrap...\"",
        "    true # apt/dpkg locks are flock-based; never delete them (DPkg::Lock::Timeout waits)",
        "    sudo apt-get -o DPkg::Lock::Timeout=30 install -y --no-install-recommends python3-distutils 2>/dev/null || true",
        "    if python3 \"\$GET_PIP\" --break-system-packages --no-warn-script-location; then",
        "        echo -e \"\\033[1;32m[AnLix]\\033[0m Successfully installed pip via get-pip.py!\"",
        "        exit 0",
        "    fi",
        "fi",
        "echo -e \"\\033[1;31m[AnLix]\\033[0m Failed to install pip. Check internet connection.\"",
        "exit 1\n"
    ).joinToString("\n")

    private fun getEnsureNodeScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix Node.js 22 LTS bootstrap",
        "export PATH=\"/home/ubuntu/.local/bin:/usr/local/bin:/usr/bin:/bin:\$PATH\"",
        "CURRENT_MAJOR=\"\"",
        "if command -v node >/dev/null 2>&1; then",
        "    CURRENT_MAJOR=\"\$(node -e 'process.stdout.write(process.versions.node.split(\".\")[0])' 2>/dev/null)\"",
        "fi",
        "if [ -n \"\$CURRENT_MAJOR\" ] && [ \"\$CURRENT_MAJOR\" -ge 22 ] 2>/dev/null; then",
        "    echo \"[AnLix] Node.js \$(node --version) is already installed\"",
        "    exit 0",
        "fi",
        "echo -e \"\\033[1;36m[AnLix]\\033[0m Installing Node.js 22 LTS...\"",
        "export DEBIAN_FRONTEND=noninteractive",
        "if ! command -v curl >/dev/null 2>&1; then",
        "    sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends curl ca-certificates 2>/dev/null || true",
        "fi",
        "true # apt/dpkg locks are flock-based; never delete them (DPkg::Lock::Timeout waits)",
        "# NodeSource publishes no stable checksum for setup_22.x (it is a",
        "# mutable script), so pin what we can: HTTPS download (curl -f, no -k),",
        "# then refuse to execute anything that is not a shell script pointing",
        "# at the NodeSource apt repository.",
        "if curl -fsSL https://deb.nodesource.com/setup_22.x -o /tmp/nodesource_setup.sh 2>/dev/null; then",
        "    if head -n 1 /tmp/nodesource_setup.sh | grep -q '^#!' && grep -q 'deb.nodesource.com' /tmp/nodesource_setup.sh; then",
        "        sudo bash /tmp/nodesource_setup.sh >/dev/null 2>&1 || true",
        "    else",
        "        echo \"[AnLix] NodeSource setup script failed verification; not executing it.\"",
        "    fi",
        "    rm -f /tmp/nodesource_setup.sh",
        "    sudo apt-get -o DPkg::Lock::Timeout=60 install -y nodejs 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y nodejs npm 2>&1 || true",
        "fi",
        "hash -r 2>/dev/null || true",
        "if command -v node >/dev/null 2>&1 && node -e 'process.exit(parseInt(process.versions.node, 10) >= 22 ? 0 : 1)' 2>/dev/null; then",
        "    echo -e \"\\033[1;32m[AnLix]\\033[0m ✓ Node.js \$(node --version) ready\"",
        "    exit 0",
        "fi",
        "echo -e \"\\033[1;31m[AnLix]\\033[0m ✗ Node.js 22 LTS installation failed\"",
        "exit 1\n"
    ).joinToString("\n")

    private fun getPipWrapperScript(): String = listOf(
        "#!/bin/bash",
        "export PATH=\"/home/ubuntu/.local/bin:/root/.local/bin:/home/ubuntu/miniforge3/bin:/home/ubuntu/miniforge3/condabin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:\$PATH\"",
        "if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then",
        "    exec \"\$CONDA_PREFIX/bin/pip\" \"$@\"",
        "elif [ -x /home/ubuntu/miniforge3/bin/pip ]; then",
        "    exec /home/ubuntu/miniforge3/bin/pip \"$@\"",
        "elif [ -x /home/ubuntu/.local/bin/pip ]; then",
        "    exec /home/ubuntu/.local/bin/pip \"$@\"",
        "elif /usr/bin/python3 -m pip --version >/dev/null 2>&1; then",
        "    exec /usr/bin/python3 -m pip \"$@\"",
        "elif [ -x /usr/bin/pip3 ]; then",
        "    exec /usr/bin/pip3 \"$@\"",
        "fi",
        "echo -e \"\\033[1;36m[AnLix]\\033[0m pip is not installed yet. Installing python3-pip...\"",
        "if [ -x /usr/local/bin/ensure-pip ]; then",
        "    /usr/local/bin/ensure-pip || true",
        "else",
        "    export DEBIAN_FRONTEND=noninteractive",
        "    true # apt/dpkg locks are flock-based; never delete them (DPkg::Lock::Timeout waits)",
        "    (sudo apt-get -o DPkg::Lock::Timeout=60 -o Acquire::ForceIPv4=true install -y --no-install-recommends python3-pip || ((sudo apt-get -o DPkg::Lock::Timeout=60 -o Acquire::ForceIPv4=true update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 -o Acquire::ForceIPv4=true install -y --no-install-recommends python3-pip)) || true",
        "fi",
        "if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then",
        "    exec \"\$CONDA_PREFIX/bin/pip\" \"$@\"",
        "elif [ -x /home/ubuntu/miniforge3/bin/pip ]; then",
        "    exec /home/ubuntu/miniforge3/bin/pip \"$@\"",
        "elif [ -x /home/ubuntu/.local/bin/pip ]; then",
        "    exec /home/ubuntu/.local/bin/pip \"$@\"",
        "elif /usr/bin/python3 -m pip --version >/dev/null 2>&1; then",
        "    exec /usr/bin/python3 -m pip \"$@\"",
        "elif [ -x /usr/bin/pip3 ]; then",
        "    exec /usr/bin/pip3 \"$@\"",
        "else",
        "    echo -e \"\\033[1;31m[AnLix]\\033[0m Failed to install pip. Check internet connection.\"",
        "    exit 1",
        "fi\n"
    ).joinToString("\n")

    private fun getSmartToolWrapperScript(cmdName: String, pkgName: String): String = listOf(
        "#!/bin/bash",
        // Marker so package detection can tell this stub from the real
        // tool (chain 1: `which git` finding the wrapper made the store
        // report uninstalled packages as installed).
        RuntimeGuards.smartWrapperHeader(cmdName, pkgName).trimEnd(),
        "for candidate in \"/usr/bin/$cmdName\" \"/usr/bin/$cmdName.tiny\" \"/bin/$cmdName\" \"/usr/sbin/$cmdName\" \"/sbin/$cmdName\"; do",
        "    if [ -x \"\$candidate\" ]; then",
        "        exec \"\$candidate\" \"\$@\"",
        "    fi",
        "done",
        "echo -e \"\\033[1;36m[AnLix]\\033[0m '$cmdName' is not installed yet. Installing $pkgName...\"",
        "if [ -x /usr/local/bin/pkg-install ]; then",
        "    if /usr/local/bin/pkg-install \"$pkgName\"; then",
        "        echo -e \"\\033[1;32m[AnLix]\\033[0m '$cmdName' installed successfully!\\n\"",
        "        for candidate in \"/usr/bin/$cmdName\" \"/usr/bin/$cmdName.tiny\" \"/bin/$cmdName\" \"/usr/sbin/$cmdName\" \"/sbin/$cmdName\"; do",
        "            if [ -x \"\$candidate\" ]; then",
        "                exec \"\$candidate\" \"\$@\"",
        "            fi",
        "        done",
        "    fi",
        "else",
        "    export DEBIAN_FRONTEND=noninteractive",
        "    true # apt/dpkg locks are flock-based; never delete them (DPkg::Lock::Timeout waits)",
        "    if (sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends \"$pkgName\" || ((sudo apt-get update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends \"$pkgName\")); then",
        "        echo -e \"\\033[1;32m[AnLix]\\033[0m '$cmdName' installed successfully!\\n\"",
        "        for candidate in \"/usr/bin/$cmdName\" \"/usr/bin/$cmdName.tiny\" \"/bin/$cmdName\" \"/usr/sbin/$cmdName\" \"/sbin/$cmdName\"; do",
        "            if [ -x \"\$candidate\" ]; then",
        "                exec \"\$candidate\" \"\$@\"",
        "            fi",
        "        done",
        "    fi",
        "fi",
        "echo -e \"\\033[1;31m[AnLix]\\033[0m Failed to install $pkgName. Please check internet connection.\"",
        "exit 1\n"
    ).joinToString("\n")

    private fun getInstallToolsScript(): String = listOf(
        "#!/bin/bash",
        "echo -e \"\\033[1;36m[AnLix]\\033[0m Installing essential Linux CLI tools...\"",
        "echo -e \"\\033[0;37mPackages: $ESSENTIAL_UBUNTU_PACKAGES\\033[0m\\n\"",
        "if [ -x /usr/local/bin/pkg-install ]; then",
        "    /usr/local/bin/pkg-install $ESSENTIAL_UBUNTU_PACKAGES || true",
        "fi",
        "export DEBIAN_FRONTEND=noninteractive",
        "true # apt/dpkg locks are flock-based; never delete them (DPkg::Lock::Timeout waits)",
        "sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends $ESSENTIAL_UBUNTU_PACKAGES ||",
        "    ((sudo apt-get update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends $ESSENTIAL_UBUNTU_PACKAGES) || true",
        // The marker gates the auto-bootstrap, so it may only be written when the
        // binaries the set promises are actually present.
        "for probe in $ESSENTIAL_UBUNTU_PROBES; do",
        "    if [ ! -x \"\$probe\" ]; then",
        "        echo -e \"\\n\\033[1;31m[AnLix] '\$probe' is still missing — not marking the set complete.\\033[0m\"",
        "        exit 1",
        "    fi",
        "done",
        "sudo mkdir -p /etc/anlix 2>/dev/null || true",
        "sudo touch /etc/anlix/.tools_installed 2>/dev/null || true",
        "echo -e \"\\n\\033[1;32m[AnLix] All essential tools installed successfully!\\033[0m\"\n"
    ).joinToString("\n")

    private fun getPkgInstallScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix Universal Smart Package Installer",
        "export DEBIAN_FRONTEND=noninteractive",
        "export PATH=\"/home/ubuntu/miniforge3/bin:/home/ubuntu/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:\$PATH\"",
        "if [ \$# -eq 0 ]; then",
        "    echo \"Usage: pkg-install <package_name> [packages...]\"",
        "    exit 1",
        "fi",
        "echo -e \"\\033[1;36m[AnLix]\\033[0m Installing \\033[1;32m\$*\\033[0m...\"",
        "# (apt/dpkg locks are flock-based and are never deleted)",
        "true # apt/dpkg locks are flock-based; never delete them (DPkg::Lock::Timeout waits)",
        "# Check if package index exists",
        "LISTS_COUNT=\$(ls -1 /var/lib/apt/lists/ 2>/dev/null | grep -v \"lock\" | wc -l)",
        "if [ \"\$LISTS_COUNT\" -lt 2 ]; then",
        "    echo -e \"\\033[1;34m[AnLix]\\033[0m Initializing package index (one-time setup)...\"",
        "    sudo apt-get -o DPkg::Lock::Timeout=60 update || true",
        "fi",
        "# Try direct install, keeping the log so a retry can be gated on",
        "# WHY it failed. Retrying every failure with a full apt-get update",
        "# + reinstall doubled the load after OOM/disk-full failures and",
        "# helped cause the queued-install crash (round 2).",
        "LOG=\$(mktemp /tmp/anlix-pkg-install.XXXXXX 2>/dev/null || echo /tmp/anlix-pkg-install.log)",
        "trap 'rm -f \"\$LOG\"' EXIT",
        "set -o pipefail",
        "if sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends \"$@\" 2>&1 | tee \"\$LOG\"; then",
        "    echo -e \"\\033[1;32m[AnLix]\\033[0m ✓ Successfully installed \$*\"",
        "    exit 0",
        "fi",
        "if grep -qiE 'no space left|out of memory|cannot allocate memory|dpkg was interrupted' \"\$LOG\"; then",
        "    echo -e \"\\033[1;31m[AnLix]\\033[0m ✗ Failed to install \$* (disk/memory/dpkg state — not retrying; free space or repair dpkg first)\"",
        "    exit 1",
        "fi",
        "if grep -qiE 'unable to locate package|has no installation candidate|no installation candidate|failed to fetch|404  not found|hash sum mismatch' \"\$LOG\"; then",
        "    echo -e \"\\033[1;33m[AnLix]\\033[0m Package lists look stale; updating and retrying once...\"",
        "    sudo apt-get -o DPkg::Lock::Timeout=60 update || true",
        "    if sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends \"$@\" 2>&1 | tee \"\$LOG\"; then",
        "        echo -e \"\\033[1;32m[AnLix]\\033[0m ✓ Successfully installed \$*\"",
        "        exit 0",
        "    fi",
        "fi",
        "echo -e \"\\033[1;31m[AnLix]\\033[0m ✗ Failed to install \$*\"",
        "exit 1\n"
    ).joinToString("\n")

    private fun getPkgUninstallScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix Universal Smart Package Uninstaller",
        "export DEBIAN_FRONTEND=noninteractive",
        "if [ \$# -eq 0 ]; then",
        "    echo \"Usage: pkg-uninstall <package_name> [packages...]\"",
        "    exit 1",
        "fi",
        "echo -e \"\\033[1;36m[AnLix]\\033[0m Purging \\033[1;33m\$*\\033[0m...\"",
        "# apt/dpkg lock files are never deleted; DPkg::Lock::Timeout waits",
        "true # apt/dpkg locks are flock-based; never delete them (DPkg::Lock::Timeout waits)",
        "# PURGE_OK: 0 = purge succeeded, 1 = purge failed (was inverted:",
        "# success used to be reported as failure and vice versa).",
        "PURGE_OK=0",
        "sudo apt-get -o DPkg::Lock::Timeout=30 purge -y \"$@\" || PURGE_OK=1",
        "sudo apt-get -o DPkg::Lock::Timeout=30 clean 2>/dev/null || true",
        "# A successful exit is only reported when every package is really gone",
        "REMAINING=0",
        "for p in \"$@\"; do",
        "    if dpkg-query -W -f='\${Status}' \"\$p\" 2>/dev/null | grep -q \"install ok installed\"; then",
        "        echo -e \"\\033[1;31m[AnLix]\\033[0m Package is still installed: \$p\"",
        "        REMAINING=1",
        "    fi",
        "done",
        "if [ \$PURGE_OK -ne 0 ] || [ \$REMAINING -ne 0 ]; then",
        "    echo -e \"\\033[1;31m[AnLix]\\033[0m ✗ Failed to remove \$*\"",
        "    exit 1",
        "fi",
        "echo -e \"\\033[1;32m[AnLix]\\033[0m ✓ Successfully uninstalled and purged \$*\"",
        "exit 0\n"
    ).joinToString("\n")

    private fun getPkgUninstallPythonScript(): String {
        val aliasCases = PackageCompat.MODULE_ALIASES.entries.joinToString("\n") { (pip, mod) ->
            "        $pip) MODULE_NAME=\"$mod\" ;;"
        }
        return listOf(
            "#!/bin/bash",
            "# AnLix Smart Multi-Environment Python Package Uninstaller & Fast Purger",
            "PIP_PKG=\"\$1\"",
            "APT_PKG=\"\$2\"",
            "MODULE_NAME=\"\$3\"",
            "if [ -z \"\$PIP_PKG\" ]; then",
            "    echo \"Usage: pkg-uninstall-python <pip_package_name> [apt_package_name] [module_name]\"",
            "    exit 1",
            "fi",
            "# Auto-resolve Python import module name if not explicitly provided",
            "if [ -z \"\$MODULE_NAME\" ]; then",
            "    case \"\$PIP_PKG\" in",
            aliasCases,
            "        *) MODULE_NAME=\"\${PIP_PKG//-/_}\" ;;",
            "    esac",
            "fi",
            "echo -e \"\\033[1;36m[AnLix]\\033[0m Purging \\033[1;31m\$PIP_PKG\\033[0m across all environments...\"",
            "# 1. Purge all possible APT names for this module (locks are never deleted; DPkg::Lock::Timeout waits)",
            "true # apt/dpkg locks are flock-based; never delete them (DPkg::Lock::Timeout waits)",
            "export DEBIAN_FRONTEND=noninteractive",
            "# Only purge names dpkg actually has installed. The old list",
            "# always added python-<name> (does not exist on Ubuntu 24.04),",
            "# so apt failed the WHOLE purge with 'Unable to locate",
            "# package', and the rm -rf steps below then deleted dpkg-owned",
            "# files by hand: dpkg still believed the package installed,",
            "# apt later said 'already newest', and reinstall was impossible.",
            "CANDIDATES=\"\"",
            "if [ -n \"\$APT_PKG\" ] && [ \"\$APT_PKG\" != \"-\" ]; then CANDIDATES=\"\$CANDIDATES \$APT_PKG\"; fi",
            "CANDIDATES=\"\$CANDIDATES python3-\$PIP_PKG\"",
            "TARGETS=\"\"",
            "for t in \$CANDIDATES; do",
            "    case \" \$TARGETS \" in *\" \$t \"*) continue ;; esac",
            "    if dpkg-query -W -f='\${Status}' \"\$t\" 2>/dev/null | grep -q 'install ok installed'; then TARGETS=\"\$TARGETS \$t\"; fi",
            "done",
            "if [ -n \"\$TARGETS\" ]; then",
            "    echo -e \"\\033[1;34m[AnLix]\\033[0m Removing APT packages (\$TARGETS)...\"",
            "    sudo apt-get -o DPkg::Lock::Timeout=30 purge -y \$TARGETS 2>&1 || true",
            "fi",
            "STILL_APT=\"\"",
            "for t in \$TARGETS; do",
            "    if dpkg-query -W -f='\${Status}' \"\$t\" 2>/dev/null | grep -q 'install ok installed'; then STILL_APT=\"\$STILL_APT \$t\"; fi",
            "done",
            "if [ -n \"\$STILL_APT\" ]; then",
            "    echo -e \"\\033[1;31m[AnLix]\\033[0m ✗ apt purge failed for:\$STILL_APT — refusing to delete dpkg-owned files by hand (that corrupts dpkg state). Fix apt/dpkg first, then uninstall again.\"",
            "    exit 1",
            "fi",
            "sudo apt-get clean 2>/dev/null || true",
            "# 2. System Python: pip-uninstall only a pip-owned copy. If the",
            "# distribution still lives under /usr/lib it belongs to dpkg and",
            "# apt purge above was its only remover; pip deleting those files",
            "# is exactly how dpkg state got corrupted.",
            "echo -e \"\\033[1;34m[AnLix]\\033[0m Removing from system pip3...\"",
            "DIST_LOC=\"\$(python3 -c 'import importlib.metadata,sys; print(importlib.metadata.distribution(sys.argv[1]).locate_file(\"\"))' \"\$PIP_PKG\" 2>/dev/null)\"",
            "if [ -z \"\$DIST_LOC\" ]; then DIST_LOC=\"\$(python3 -c 'import importlib.metadata,sys; print(importlib.metadata.distribution(sys.argv[1]).locate_file(\"\"))' \"\$MODULE_NAME\" 2>/dev/null)\"; fi",
            "case \"\$DIST_LOC\" in",
            "    /usr/lib/*) echo -e \"\\033[1;33m[AnLix]\\033[0m \$PIP_PKG copy under \$DIST_LOC is apt-owned; leaving it to dpkg.\" ;;",
            "    *) pip3 uninstall -y --break-system-packages \"\$PIP_PKG\" 2>&1 || true ;;",
            "esac",
            "# 3. Purge site-packages entries by exact package/module names only",
            "echo -e \"\\033[1;34m[AnLix]\\033[0m Cleaning Python site-packages...\"",
            "# pip/user locations only — /usr/lib/... is dpkg-owned and is",
            "# removed by apt purge above, never by hand.",
            "for sp in /home/ubuntu/.local/lib/python*/site-packages /root/.local/lib/python*/site-packages /usr/local/lib/python*/dist-packages /usr/local/lib/python*/site-packages; do",
            "    [ -d \"\$sp\" ] || continue",
            "    rm -rf \"\$sp/\$PIP_PKG\" \"\$sp/\$PIP_PKG\"-*.dist-info \"\$sp/\$PIP_PKG\"-*.egg-info \"\$sp/\$MODULE_NAME\" \"\$sp/\$MODULE_NAME\".py 2>/dev/null || true",
            "done",
            "# 4. Conda base and custom environments — exact-name cleanup",
            "echo -e \"\\033[1;34m[AnLix]\\033[0m Cleaning Conda environments...\"",
            "for env_dir in /home/ubuntu/miniforge3 /root/miniconda3 /opt/conda /home/ubuntu/anaconda3 /root/anaconda3 /home/ubuntu/miniforge3/envs/* /root/miniconda3/envs/* /opt/conda/envs/* /home/ubuntu/anaconda3/envs/* /root/anaconda3/envs/* /home/ubuntu/.conda/envs/* /root/.conda/envs/*; do",
            "    [ -d \"\$env_dir\" ] || continue",
            "    if [ -x \"\$env_dir/bin/pip\" ]; then",
            "        \"\$env_dir/bin/pip\" uninstall -y \"\$PIP_PKG\" 2>/dev/null || true",
            "    fi",
            "    for sp in \"\$env_dir\"/lib/python*/site-packages; do",
            "        [ -d \"\$sp\" ] || continue",
            "        rm -rf \"\$sp/\$PIP_PKG\" \"\$sp/\$PIP_PKG\"-*.dist-info \"\$sp/\$PIP_PKG\"-*.egg-info \"\$sp/\$MODULE_NAME\" \"\$sp/\$MODULE_NAME\".py 2>/dev/null || true",
            "    done",
            "    if [ -x \"\$env_dir/bin/conda\" ] && \"\$env_dir/bin/conda\" list 2>/dev/null | grep -E -q \"^\${PIP_PKG}[[:space:]]\"; then",
            "        \"\$env_dir/bin/conda\" remove -y -q \"\$PIP_PKG\" 2>/dev/null || true",
            "    fi",
            "done",
            "# 5. Active Conda Prefix if set",
            "if [ -n \"\$CONDA_PREFIX\" ] && [ -d \"\$CONDA_PREFIX\" ]; then",
            "    if [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then",
            "        \"\$CONDA_PREFIX/bin/pip\" uninstall -y \"\$PIP_PKG\" 2>/dev/null || true",
            "    fi",
            "    for sp in \"\$CONDA_PREFIX\"/lib/python*/site-packages; do",
            "        [ -d \"\$sp\" ] || continue",
            "        rm -rf \"\$sp/\$PIP_PKG\" \"\$sp/\$PIP_PKG\"-*.dist-info \"\$sp/\$PIP_PKG\"-*.egg-info \"\$sp/\$MODULE_NAME\" \"\$sp/\$MODULE_NAME\".py 2>/dev/null || true",
            "    done",
            "fi",
            "# 6. Python introspection force wipe across every environment",
            "for py in \"\$(command -v python3 2>/dev/null)\" /usr/bin/python3 /home/ubuntu/miniforge3/bin/python /root/miniconda3/bin/python /opt/conda/bin/python /home/ubuntu/anaconda3/bin/python /root/anaconda3/bin/python /home/ubuntu/miniforge3/envs/*/bin/python /root/miniconda3/envs/*/bin/python /opt/conda/envs/*/bin/python /home/ubuntu/anaconda3/envs/*/bin/python /root/anaconda3/envs/*/bin/python /home/ubuntu/.conda/envs/*/bin/python /root/.conda/envs/*/bin/python; do",
            "    [ -x \"\$py\" ] || continue",
            "    LOC=\"\$(\"\$py\" -c \"import \$MODULE_NAME; import os; print(os.path.dirname(getattr(\$MODULE_NAME, '__file__', '')))\" 2>/dev/null)\"",
            "    case \"\$LOC\" in /usr/local/lib/*|/home/*|/root/*|/opt/conda/*) ;; *) LOC=\"\" ;; esac",
            "    if [ -n \"\$LOC\" ] && [ -d \"\$LOC\" ]; then",
            "        rm -rf \"\$LOC\" \"\${LOC}.dist-info\" \"\${LOC}.egg-info\" \"\${LOC}\"-*.dist-info 2>/dev/null || true",
            "    fi",
            "    FILE_LOC=\"\$(\"\$py\" -c \"import \$MODULE_NAME; print(getattr(\$MODULE_NAME, '__file__', ''))\" 2>/dev/null)\"",
            "    case \"\$FILE_LOC\" in /usr/local/lib/*|/home/*|/root/*|/opt/conda/*) rm -f \"\$FILE_LOC\" 2>/dev/null || true ;; esac",
            "done",
            "# 7. Remove legacy wrappers or binary symlinks",
            "rm -f \"/usr/local/bin/\$PIP_PKG\" \"/usr/local/bin/\${PIP_PKG}3\" \"/usr/local/bin/\$MODULE_NAME\" 2>/dev/null || true",
            "rm -f \"/home/ubuntu/.local/bin/\$PIP_PKG\" \"/home/ubuntu/.local/bin/\$MODULE_NAME\" \"/root/.local/bin/\$PIP_PKG\" \"/root/.local/bin/\$MODULE_NAME\" 2>/dev/null || true",
            "for cb in /home/ubuntu/miniforge3/bin /root/miniconda3/bin /opt/conda/bin /home/ubuntu/miniforge3/envs/*/bin /root/miniconda3/envs/*/bin /home/ubuntu/.conda/envs/*/bin /root/.conda/envs/*/bin; do",
            "    rm -f \"\$cb/\$PIP_PKG\" \"\$cb/\${PIP_PKG}3\" \"\$cb/\$MODULE_NAME\" 2>/dev/null || true",
            "done",
            "# 8. Clear pip/package caches",
            "find /home/ubuntu/.cache /root/.cache /tmp \\( -name \"*\${PIP_PKG}*\" -o -name \"*\${MODULE_NAME}*\" \\) -exec rm -rf {} + 2>/dev/null || true",
            "# 9. STRICT post-removal verification — import or pip metadata must both be gone",
            "echo -e \"\\033[1;34m[AnLix]\\033[0m Verifying removal...\"",
            "STILL_INSTALLED=0",
            "for py in \"\$(command -v python3 2>/dev/null)\" /usr/bin/python3 /home/ubuntu/miniforge3/bin/python /root/miniconda3/bin/python /opt/conda/bin/python /home/ubuntu/anaconda3/bin/python /root/anaconda3/bin/python /home/ubuntu/miniforge3/envs/*/bin/python /root/miniconda3/envs/*/bin/python /opt/conda/envs/*/bin/python /home/ubuntu/anaconda3/envs/*/bin/python /root/anaconda3/envs/*/bin/python /home/ubuntu/.conda/envs/*/bin/python /root/.conda/envs/*/bin/python; do",
            "    [ -x \"\$py\" ] || continue",
            "    if \"\$py\" -c \"import \$MODULE_NAME\" >/dev/null 2>&1; then",
            "        STILL_INSTALLED=1",
            "        echo -e \"\\033[1;33m[AnLix]\\033[0m Still importable via \$py\"",
            "    elif \"\$py\" -m pip show \"\$PIP_PKG\" >/dev/null 2>&1; then",
            "        STILL_INSTALLED=1",
            "        echo -e \"\\033[1;33m[AnLix]\\033[0m pip metadata still present in \$py\"",
            "    fi",
            "done",
            "if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/python\" ]; then",
            "    if \"\$CONDA_PREFIX/bin/python\" -c \"import \$MODULE_NAME\" >/dev/null 2>&1 || \"\$CONDA_PREFIX/bin/python\" -m pip show \"\$PIP_PKG\" >/dev/null 2>&1; then",
            "        STILL_INSTALLED=1",
            "        echo -e \"\\033[1;33m[AnLix]\\033[0m Still present in active Conda environment\"",
            "    fi",
            "fi",
            "if [ \$STILL_INSTALLED -eq 0 ]; then",
            "    echo -e \"\\033[1;32m[AnLix]\\033[0m ✓ \$PIP_PKG permanently uninstalled and purged from all environments!\\n\"",
            "    exit 0",
            "else",
            "    echo -e \"\\033[1;31m[AnLix]\\033[0m ✗ \$PIP_PKG could not be fully removed — still present. Package may be system-protected.\\n\"",
            "    exit 1",
            "fi\n"
        ).joinToString("\n")
    }

    /**
     * Shared import check used by install/uninstall success gates. The Python
     * installer writes packages to every environment it can reach, so a package
     * is installed when any of those interpreters can import it — not only the
     * PATH python3 (which points at Miniforge inside AnLix).
     */
    private fun getPkgCheckPythonScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix environment-aware Python module check",
        "MODULE=\"\$1\"",
        "case \"\$MODULE\" in",
        "    \"\"|*[!A-Za-z0-9_.]*)",
        "        echo \"Usage: pkg-check-python <python_module>\" >&2",
        "        exit 2",
        "        ;;",
        "esac",
        "# Heavy modules are probed with find_spec, never imported:",
        "# importing torch/cv2 just to check presence spikes RAM by",
        "# hundreds of MB and was part of the queued-install crash.",
        "HEAVY_CHECK=0",
        "case \"\$MODULE\" in",
        "    torch|torchvision|torchaudio|cv2|jupyterlab|notebook|transformers|whisper|sentence_transformers|chromadb|faiss|spacy|onnxruntime|xgboost|lightgbm|catboost|numpy|pandas|scipy|sklearn|skimage|matplotlib|seaborn|plotly|dask|pyarrow|polars|numba|librosa|statsmodels|streamlit|gradio|langchain|datasets|ai_edge_litert|tflite_runtime) HEAVY_CHECK=1 ;;",
        "esac",
        "# tokenizers 1.x imports fine alone but transformers 5.x requires",
        "# >=0.23.1,<0.24.0 and refuses to import against 1.x, so a bare",
        "# import check would call that broken combination \"installed\".",
        "TOKENIZERS_CHECK=0",
        "[ \"\$MODULE\" = \"tokenizers\" ] && TOKENIZERS_CHECK=1",
        "# Compiled-against-numpy modules: find_spec passes even when the",
        "# import dies on a numpy 2 ABI mismatch (old apt scipy/sklearn),",
        "# so these are really imported. Torch/cv2 stay find_spec (RAM).",
        "ABI_CHECK=0",
        "case \"\$MODULE\" in",
        "    numpy|pandas|scipy|sklearn|skimage|matplotlib|numba|statsmodels|seaborn|h5py|pyarrow|cv2|gensim|spacy) ABI_CHECK=1 ;;",
        "esac",
        "FOUND=\"\"",
        "for py in \"\${CONDA_PREFIX:+\$CONDA_PREFIX/bin/python}\" \"\$(command -v python3 2>/dev/null)\" \\",
        "    /usr/bin/python3 /usr/local/bin/python3 \\",
        "    /home/ubuntu/miniforge3/bin/python /home/ubuntu/miniconda3/bin/python /home/ubuntu/anaconda3/bin/python \\",
        "    /root/miniforge3/bin/python /root/miniconda3/bin/python /root/anaconda3/bin/python /opt/conda/bin/python \\",
        "    /home/ubuntu/miniforge3/envs/*/bin/python /home/ubuntu/miniconda3/envs/*/bin/python /home/ubuntu/anaconda3/envs/*/bin/python \\",
        "    /root/miniforge3/envs/*/bin/python /root/miniconda3/envs/*/bin/python /root/anaconda3/envs/*/bin/python \\",
        "    /opt/conda/envs/*/bin/python /home/ubuntu/.conda/envs/*/bin/python /root/.conda/envs/*/bin/python; do",
        "    [ -n \"\$py\" ] && [ -x \"\$py\" ] || continue",
        "    if [ \$TOKENIZERS_CHECK -eq 1 ]; then",
        "        \"\$py\" -c 'import sys,tokenizers; v=tuple(int(x) for x in tokenizers.__version__.split(\".\")[:3]); v=(v+(0,0,0))[:3]; sys.exit(0 if (0,23,1)<=v<(0,24,0) else 1)' >/dev/null 2>&1 && { FOUND=\"\$py\"; break; }",
        "    elif [ \$ABI_CHECK -eq 1 ]; then",
        "        \"\$py\" -c 'import importlib,sys; importlib.import_module(sys.argv[1])' \"\$MODULE\" >/dev/null 2>&1 && { FOUND=\"\$py\"; break; }",
        "    elif [ \$HEAVY_CHECK -eq 1 ]; then",
        "        \"\$py\" -c 'import importlib.util,sys; sys.exit(0 if importlib.util.find_spec(sys.argv[1]) else 1)' \"\$MODULE\" >/dev/null 2>&1 && { FOUND=\"\$py\"; break; }",
        "    elif \"\$py\" -c \"import \$MODULE\" >/dev/null 2>&1; then",
        "        FOUND=\"\$py\"",
        "        break",
        "    fi",
        "done",
        "if [ -n \"\$FOUND\" ]; then",
        "    echo \"[AnLix] \$MODULE available in \$FOUND\"",
        "    exit 0",
        "fi",
        "echo \"[AnLix] \$MODULE is not available in any Python environment\" >&2",
        "exit 1\n"
    ).joinToString("\n")

    private fun getPkgInstallPythonScript(): String {
        val aliasCases = PackageCompat.MODULE_ALIASES.entries.joinToString("\n") { (pip, mod) ->
            "        $pip) MODULE_NAME=\"$mod\" ;;"
        }
        return listOf(
            "#!/bin/bash",
            "# AnLix Smart Multi-Environment Python Package Installer",
            "PIP_PKG=\"\$1\"",
            "APT_PKG=\"\$2\"",
            "MODULE_NAME=\"\$3\"",
            "if [ -z \"\$PIP_PKG\" ]; then",
            "    echo \"Usage: pkg-install-python <pip_package_name> [apt_package_name] [module_name]\"",
            "    exit 1",
            "fi",
            "# PIP_PKG may carry a version spec (tokenizers>=0.23.1,<0.24.0,",
            "# because tokenizers 1.x breaks transformers). pip receives the",
            "# full spec; governor matching, module resolution and wrapper",
            "# paths must use the bare package name.",
            "PIP_NAME=\"\$PIP_PKG\"",
            "PIP_NAME=\"\${PIP_NAME%%<*}\"",
            "PIP_NAME=\"\${PIP_NAME%%>*}\"",
            "PIP_NAME=\"\${PIP_NAME%%=*}\"",
            "PIP_NAME=\"\${PIP_NAME%%!*}\"",
            "PIP_NAME=\"\${PIP_NAME%%~*}\"",
            "PIP_NAME=\"\${PIP_NAME%%;*}\"",
            "PIP_NAME=\"\${PIP_NAME%%\\[*}\"",
            "# Auto-resolve Python import module name if not explicitly provided",
            "if [ -z \"\$MODULE_NAME\" ]; then",
            "    case \"\$PIP_NAME\" in",
            aliasCases,
            "        *) MODULE_NAME=\"\${PIP_NAME//-/_}\" ;;",
            "    esac",
            "fi",
            "# --- Governor (crash round 2) -------------------------------------",
            "# The queue/runtime normally export ANLIX_GOV_*; classify here too so",
            "# a manual `pkg-install-python torch` in a terminal is also governed.",
            "# Keep these lists in sync with model/InstallGovernor.kt.",
            "export PIP_CACHE_DIR=\"\${PIP_CACHE_DIR:-/home/ubuntu/.cache/pip}\"",
            "export PIP_DISABLE_PIP_VERSION_CHECK=\"\${PIP_DISABLE_PIP_VERSION_CHECK:-1}\"",
            "mkdir -p \"\$PIP_CACHE_DIR\" 2>/dev/null || true",
            "set -o pipefail",
            "if [ -z \"\$ANLIX_GOV_HEAVY\" ]; then",
            "    case \"\$PIP_NAME\" in",
            "        torch|torchvision|torchaudio|opencv-python*|jupyterlab|transformers|sentence-transformers|openai-whisper|whisper|chromadb|faiss*|spacy|onnxruntime*|xgboost|lightgbm|catboost|tensorflow*)",
            "            ANLIX_GOV_HEAVY=1; ANLIX_GOV_SINGLE_ENV=\"\${ANLIX_GOV_SINGLE_ENV:-1}\" ;;",
            "        numpy|pandas|scipy|scikit-learn|scikit-image|matplotlib|seaborn|plotly|dask|pyarrow|polars|numba|librosa|statsmodels|streamlit|gradio|langchain|datasets|tokenizers|ai-edge-litert|tflite*)",
            "            ANLIX_GOV_HEAVY=1 ;;",
            "    esac",
            "    export ANLIX_GOV_HEAVY ANLIX_GOV_SINGLE_ENV",
            "fi",
            "if [ \"\$ANLIX_GOV_HEAVY\" = \"1\" ]; then",
            "    export OMP_NUM_THREADS=\"\${OMP_NUM_THREADS:-2}\" OPENBLAS_NUM_THREADS=\"\${OPENBLAS_NUM_THREADS:-2}\"",
            "    export MKL_NUM_THREADS=\"\${MKL_NUM_THREADS:-2}\" NUMEXPR_NUM_THREADS=\"\${NUMEXPR_NUM_THREADS:-2}\"",
            "    export MALLOC_ARENA_MAX=\"\${MALLOC_ARENA_MAX:-2}\" TOKENIZERS_PARALLELISM=\"\${TOKENIZERS_PARALLELISM:-false}\"",
            "    echo -e \"\\033[1;34m[AnLix]\\033[0m Heavy package: thread caps on, shared pip cache, single-env=\${ANLIX_GOV_SINGLE_ENV:-0}\"",
            "fi",
            "# Shared pip cache (no --no-cache-dir anywhere below): the same wheel",
            "# is downloaded once and reused by every env. Heavy packages must use",
            "# a prebuilt wheel; an sdist fallback spawns a compiler on the phone.",
            "PIP_ARGS=(--prefer-binary --default-timeout=60 --retries 3)",
            "if [ \"\$ANLIX_GOV_HEAVY\" = \"1\" ] && [ \"\$ANLIX_GOV_ALLOW_SDIST\" != \"1\" ]; then",
            "    PIP_ARGS+=(--only-binary=:all:)",
            "fi",
            "anlix_pip_fail_msg() {",
            "    if [ \"\$ANLIX_GOV_HEAVY\" = \"1\" ] && [ \"\$ANLIX_GOV_ALLOW_SDIST\" != \"1\" ]; then",
            "        echo -e \"\\033[1;31m[AnLix]\\033[0m No prebuilt wheel for \$PIP_PKG on this device; refusing to build from source (compiler builds can crash the phone). Set ANLIX_GOV_ALLOW_SDIST=1 to force it.\"",
            "    fi",
            "}",
            "anlix_pip_install() {",
            "    local pip_bin=\"\$1\"; shift",
            "    # Present-but-broken (files deleted under dpkg, or numpy ABI):",
            "    # plain pip install says 'already satisfied' and fixes nothing.",
            "    if [ \"\$ANLIX_PIP_REPAIR\" = \"1\" ]; then",
            "        \"\$pip_bin\" install \"\${PIP_ARGS[@]}\" --force-reinstall --no-deps \"\$@\" \"\$PIP_PKG\" 2>&1 || { anlix_pip_fail_msg; return 1; }",
            "    else",
            "        \"\$pip_bin\" install \"\${PIP_ARGS[@]}\" \"\$@\" \"\$PIP_PKG\" 2>&1 || { anlix_pip_fail_msg; return 1; }",
            "    fi",
            "}",
            "anlix_pip_install_py() {",
            "    local py=\"\$1\"; shift",
            "    if [ \"\$ANLIX_PIP_REPAIR\" = \"1\" ]; then",
            "        \"\$py\" -m pip install \"\${PIP_ARGS[@]}\" --force-reinstall --no-deps \"\$@\" \"\$PIP_PKG\" 2>&1 || { anlix_pip_fail_msg; return 1; }",
            "    else",
            "        \"\$py\" -m pip install \"\${PIP_ARGS[@]}\" \"\$@\" \"\$PIP_PKG\" 2>&1 || { anlix_pip_fail_msg; return 1; }",
            "    fi",
            "}",
            "anlix_abi_sensitive() {",
            "    case \"\$PIP_NAME\" in",
            "        numpy|pandas|scipy|scikit-learn|scikit-image|matplotlib|numba|statsmodels|seaborn|h5py|pyarrow|opencv-python*|gensim|spacy|dask) return 0 ;;",
            "        *) return 1 ;;",
            "    esac",
            "}",
            "anlix_repair_flag_for() {",
            "    # 1 when the module is present in that env but does not import.",
            "    if anlix_module_present \"\$1\" && ! anlix_module_ok \"\$1\"; then echo 1; else echo 0; fi",
            "}",
            "anlix_module_present() {",
            "    # find_spec, never import: checking torch/cv2 must not spike RAM.",
            "    [ -n \"\$1\" ] && [ -x \"\$1\" ] && \"\$1\" -c 'import importlib.util,sys; sys.exit(0 if importlib.util.find_spec(sys.argv[1]) else 1)' \"\$MODULE_NAME\" >/dev/null 2>&1",
            "}",
            "anlix_module_ok() {",
            "    # Present is not enough for tokenizers: 1.x is present and imports,",
            "    # but breaks transformers (needs >=0.23.1,<0.24.0). The skip and",
            "    # verify checks below must not treat 1.x as done, or a reinstall",
            "    # would skip the very env that needs the pinned repair.",
            "    if [ \"\$PIP_NAME\" = \"tokenizers\" ]; then",
            "        [ -n \"\$1\" ] && [ -x \"\$1\" ] && \"\$1\" -c 'import sys,tokenizers; v=tuple(int(x) for x in tokenizers.__version__.split(\".\")[:3]); v=(v+(0,0,0))[:3]; sys.exit(0 if (0,23,1)<=v<(0,24,0) else 1)' >/dev/null 2>&1",
            "    elif anlix_abi_sensitive; then",
            "        # find_spec passes a scipy compiled against numpy 1.x even",
            "        # when numpy 2.x makes its import die; really import it.",
            "        [ -n \"\$1\" ] && [ -x \"\$1\" ] && \"\$1\" -c 'import importlib,sys; importlib.import_module(sys.argv[1])' \"\$MODULE_NAME\" >/dev/null 2>&1",
            "    else",
            "        anlix_module_present \"\$1\"",
            "    fi",
            "}",
            "# Primary env for single-env mode: first conda base, else system python.",
            "PRIMARY_CONDA=\"\"",
            "for conda_base in /home/ubuntu/miniforge3 /home/ubuntu/miniconda3 /root/miniconda3 /opt/conda /home/ubuntu/anaconda3 /root/anaconda3; do",
            "    if [ -x \"\$conda_base/bin/python\" ]; then PRIMARY_CONDA=\"\$conda_base\"; break; fi",
            "done",
            "echo -e \"\\033[1;36m[AnLix]\\033[0m Starting installation of \\033[1;32m\$PIP_PKG\\033[0m...\"",
            "INSTALLED_ANY=0",
            "APT_USED=0",
            "SYSTEM_CLAIMED=0",
            "# Ubuntu 24.04 apt builds of the numpy stack are compiled",
            "# against numpy 1.x. Once a pip numpy 2.x shadows them, the apt",
            "# copy imports with an ABI error, so install from pip instead",
            "# (its resolver picks a numpy-2-compatible build).",
            "SKIP_APT=0",
            "if anlix_abi_sensitive && [ \"\$PIP_NAME\" != \"numpy\" ] && [ -x /usr/bin/python3 ] && /usr/bin/python3 -c 'import numpy,sys; sys.exit(0 if int(numpy.__version__.split(\".\")[0])>=2 else 1)' >/dev/null 2>&1; then",
            "    SKIP_APT=1",
            "    echo -e \"\\033[1;33m[AnLix]\\033[0m numpy 2.x is active; the apt build of \$PIP_PKG is compiled against numpy 1.x, installing from pip instead...\"",
            "fi",
            "# 1. System APT installation when a valid apt target is provided",
            "if [ \$SKIP_APT -eq 0 ] && [ -n \"\$APT_PKG\" ] && [ \"\$APT_PKG\" != \"-\" ]; then",
            "    echo -e \"\\033[1;34m[AnLix]\\033[0m Checking APT package \$APT_PKG...\"",
            "    if [ -x /usr/local/bin/pkg-install ]; then",
            "        if /usr/local/bin/pkg-install \"\$APT_PKG\"; then",
            "            INSTALLED_ANY=1",
            "            APT_USED=1",
            "            SYSTEM_CLAIMED=1",
            "            echo -e \"\\033[1;32m[AnLix]\\033[0m Installed via APT: \$APT_PKG\"",
            "        fi",
            "    else",
            "        export DEBIAN_FRONTEND=noninteractive",
            "        APT_LOG=\$(mktemp /tmp/anlix-pkg-py.XXXXXX 2>/dev/null || echo /tmp/anlix-pkg-py.log)",
            "        if sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends \"\$APT_PKG\" 2>&1 | tee \"\$APT_LOG\"; then",
            "            INSTALLED_ANY=1",
            "            APT_USED=1",
            "            SYSTEM_CLAIMED=1",
            "            echo -e \"\\033[1;32m[AnLix]\\033[0m Installed via APT: \$APT_PKG\"",
            "        elif grep -qiE 'unable to locate package|has no installation candidate|no installation candidate|failed to fetch|404  not found|hash sum mismatch' \"\$APT_LOG\" && ! grep -qiE 'no space left|out of memory|cannot allocate memory' \"\$APT_LOG\"; then",
            "            # Only a stale-lists-looking failure earns update+retry;",
            "            # OOM/disk failures must not trigger a second transaction.",
            "            echo -e \"\\033[1;33m[AnLix]\\033[0m Package lists look stale; updating and retrying APT install once...\"",
            "            sudo apt-get -o DPkg::Lock::Timeout=60 update 2>&1 || true",
            "            if sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends \"\$APT_PKG\" 2>&1; then",
            "                INSTALLED_ANY=1",
            "                APT_USED=1",
            "                SYSTEM_CLAIMED=1",
            "                echo -e \"\\033[1;32m[AnLix]\\033[0m Installed via APT: \$APT_PKG\"",
            "            fi",
            "        fi",
            "        rm -f \"\$APT_LOG\"",
            "    fi",
            "fi",
            "# 2. If not installed via APT, fallback to system pip3",
            "if [ \$INSTALLED_ANY -eq 0 ]; then",
            "    echo -e \"\\033[1;34m[AnLix]\\033[0m Installing \$PIP_PKG via pip3...\"",
            "    if ! command -v pip3 >/dev/null 2>&1; then",
            "        echo -e \"\\033[1;33m[AnLix]\\033[0m pip3 not found, installing python3-pip...\"",
            "        if [ -x /usr/local/bin/pkg-install ]; then",
            "            /usr/local/bin/pkg-install python3-pip python3-setuptools python3-wheel || true",
            "        else",
            "            sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends python3-pip python3-setuptools python3-wheel || true",
            "        fi",
            "    fi",
            "    if command -v pip3 >/dev/null 2>&1; then",
            "        ANLIX_PIP_REPAIR=\"\$(anlix_repair_flag_for /usr/bin/python3)\"",
            "        if anlix_pip_install pip3 --break-system-packages; then",
            "            INSTALLED_ANY=1",
            "            SYSTEM_CLAIMED=1",
            "            echo -e \"\\033[1;32m[AnLix]\\033[0m Installed via pip3: \$PIP_PKG\"",
            "        else",
            "            # Ubuntu ships some Python libs as apt packages with no RECORD file, so",
            "            # pip cannot replace them and aborts. Layering into /usr/local works.",
            "            echo -e \"\\033[1;33m[AnLix]\\033[0m pip3 refused to replace an apt-owned copy, retrying with --ignore-installed...\"",
            "            if anlix_pip_install pip3 --break-system-packages --ignore-installed; then",
            "                INSTALLED_ANY=1",
            "                SYSTEM_CLAIMED=1",
            "                echo -e \"\\033[1;32m[AnLix]\\033[0m Installed via pip3: \$PIP_PKG\"",
            "            fi",
            "        fi",
            "    fi",
            "fi",
            "# 2b. apt/pip reporting success is not proof: dpkg may believe",
            "# the package is installed while its files are gone ('already",
            "# the newest version'), or the apt build may not import under",
            "# numpy 2. Verify the system import and repair in place:",
            "# apt --reinstall first, then a pip layer in /usr/local which",
            "# shadows the broken apt copy without touching dpkg files.",
            "if [ \$SYSTEM_CLAIMED -eq 1 ] && [ -x /usr/bin/python3 ] && ! anlix_module_ok /usr/bin/python3; then",
            "    echo -e \"\\033[1;33m[AnLix]\\033[0m \$PIP_PKG was reported installed but does not import in system Python; repairing...\"",
            "    if [ \$APT_USED -eq 1 ] && [ -n \"\$APT_PKG\" ] && [ \"\$APT_PKG\" != \"-\" ]; then",
            "        sudo apt-get -o DPkg::Lock::Timeout=60 install -y --reinstall --no-install-recommends \"\$APT_PKG\" 2>&1 || true",
            "    fi",
            "    if ! anlix_module_ok /usr/bin/python3 && command -v pip3 >/dev/null 2>&1; then",
            "        echo -e \"\\033[1;33m[AnLix]\\033[0m Repairing \$PIP_PKG from pip (layered over the apt copy)...\"",
            "        ANLIX_PIP_REPAIR=1 anlix_pip_install pip3 --break-system-packages --ignore-installed || true",
            "    fi",
            "    ANLIX_PIP_REPAIR=0",
            "fi",
            "# 3. Synchronize with Conda environments. Single-env mode syncs ONLY",
            "# the primary env (first conda base); multi-env sync re-ran pip, its",
            "# resolver and import checks once per env for the same wheel.",
            "SEEN_DIRS=\" \"",
            "for conda_base in /home/ubuntu/miniforge3 /home/ubuntu/miniconda3 /root/miniconda3 /opt/conda /home/ubuntu/anaconda3 /root/anaconda3; do",
            "    if [ \"\$ANLIX_GOV_SINGLE_ENV\" = \"1\" ] && [ \"\$conda_base\" != \"\$PRIMARY_CONDA\" ]; then",
            "        continue",
            "    fi",
            "    if [ -d \"\$conda_base\" ]; then",
            "        SEEN_DIRS=\"\$SEEN_DIRS\$conda_base \"",
            "        if anlix_module_ok \"\$conda_base/bin/python\"; then",
            "            echo -e \"\\033[1;32m[AnLix]\\033[0m \$PIP_PKG is already available in Conda: \$conda_base\"",
            "            INSTALLED_ANY=1",
            "            continue",
            "        fi",
            "        if [ -x \"\$conda_base/bin/pip\" ]; then",
            "            echo -e \"\\033[1;34m[AnLix]\\033[0m Installing \$PIP_PKG into Conda (\$conda_base)...\"",
            "            ANLIX_PIP_REPAIR=\"\$(anlix_repair_flag_for \"\$conda_base/bin/python\")\"",
            "            if anlix_pip_install \"\$conda_base/bin/pip\"; then",
            "                INSTALLED_ANY=1",
            "            fi",
            "        fi",
            "    fi",
            "done",
            "# Custom Conda environments (skipped entirely in single-env mode)",
            "if [ \"\$ANLIX_GOV_SINGLE_ENV\" != \"1\" ]; then",
            "for env_pip in /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /opt/conda/envs/*/bin/pip /home/ubuntu/anaconda3/envs/*/bin/pip /root/anaconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do",
            "    if [ -x \"\$env_pip\" ]; then",
            "        ENV_DIR=\"\$(dirname \"\$(dirname \"\$env_pip\")\")\"",
            "        if [[ \"\$SEEN_DIRS\" != *\" \$ENV_DIR \"* ]]; then",
            "            SEEN_DIRS=\"\$SEEN_DIRS\$ENV_DIR \"",
            "            if anlix_module_ok \"\$ENV_DIR/bin/python\"; then",
            "                continue",
            "            fi",
            "            ANLIX_PIP_REPAIR=\"\$(anlix_repair_flag_for \"\$ENV_DIR/bin/python\")\" anlix_pip_install \"\$env_pip\" || true",
            "        fi",
            "    fi",
            "done",
            "fi",
            "# Active CONDA_PREFIX if set (multi-env mode only; single-env already",
            "# synced the primary conda base, or system python when no conda)",
            "if [ \"\$ANLIX_GOV_SINGLE_ENV\" != \"1\" ] && [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then",
            "    if ! anlix_module_ok \"\$CONDA_PREFIX/bin/python\"; then",
            "        ANLIX_PIP_REPAIR=\"\$(anlix_repair_flag_for \"\$CONDA_PREFIX/bin/python\")\" anlix_pip_install \"\$CONDA_PREFIX/bin/pip\" || true",
            "    fi",
            "fi",
            "# 3b. The interactive shell runs PATH python3 first; make sure it has the module too",
            "DEFAULT_PY=\"\$(command -v python3 2>/dev/null)\"",
            "if [ \"\$ANLIX_GOV_SINGLE_ENV\" != \"1\" ] && [ -n \"\$DEFAULT_PY\" ] && [ -x \"\$DEFAULT_PY\" ] && ! anlix_module_ok \"\$DEFAULT_PY\"; then",
            "    if \"\$DEFAULT_PY\" -m pip --version >/dev/null 2>&1; then",
            "        echo -e \"\\033[1;34m[AnLix]\\033[0m Installing \$PIP_PKG into default Python (\$DEFAULT_PY)...\"",
            "        ANLIX_PIP_REPAIR=\"\$(anlix_repair_flag_for \"\$DEFAULT_PY\")\"",
            "        anlix_pip_install_py \"\$DEFAULT_PY\" --break-system-packages || \\",
            "            anlix_pip_install_py \"\$DEFAULT_PY\" --break-system-packages --ignore-installed || true",
            "        ANLIX_PIP_REPAIR=0",
            "    fi",
            "fi",
            "# 4. Verify imports through the shared environment-aware checker",
            "VERIFIED=0",
            "VERIFIED_MSG=\"\"",
            "if [ -x /usr/local/bin/pkg-check-python ]; then",
            "    if CHECK_OUT=\"\$(/usr/local/bin/pkg-check-python \"\$MODULE_NAME\" 2>&1)\"; then",
            "        VERIFIED=1",
            "        VERIFIED_MSG=\"\$CHECK_OUT\"",
            "    fi",
            "fi",
            "if [ \$VERIFIED -eq 0 ]; then",
            "    for py in \"\$(command -v python3 2>/dev/null)\" /usr/bin/python3 /home/ubuntu/miniforge3/bin/python /home/ubuntu/miniconda3/bin/python /root/miniconda3/bin/python /opt/conda/bin/python /home/ubuntu/anaconda3/bin/python /root/anaconda3/bin/python /home/ubuntu/miniforge3/envs/*/bin/python /home/ubuntu/miniconda3/envs/*/bin/python /root/miniconda3/envs/*/bin/python /opt/conda/envs/*/bin/python /home/ubuntu/anaconda3/envs/*/bin/python /root/anaconda3/envs/*/bin/python /home/ubuntu/.conda/envs/*/bin/python /root/.conda/envs/*/bin/python; do",
            "        [ -x \"\$py\" ] || continue",
            "        if anlix_module_ok \"\$py\"; then VERIFIED=1; VERIFIED_MSG=\"\$py (find_spec)\"; break; fi",
            "    done",
            "fi",
            "if [ \$VERIFIED -eq 0 ] && [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/python\" ]; then",
            "    if anlix_module_ok \"\$CONDA_PREFIX/bin/python\"; then",
            "        VERIFIED=1",
            "        VERIFIED_MSG=\"\$CONDA_PREFIX (conda)\"",
            "    fi",
            "fi",
            "if [ \$VERIFIED -eq 1 ]; then",
            "    WRAPPER_EXISTS=0",
            "    for c in \"/usr/local/bin/\$PIP_NAME\" \"/usr/bin/\$PIP_NAME\" \"/home/ubuntu/.local/bin/\$PIP_NAME\" \"/root/.local/bin/\$PIP_NAME\" \"/home/ubuntu/miniforge3/bin/\$PIP_NAME\" \"/root/miniconda3/bin/\$PIP_NAME\" \"/opt/conda/bin/\$PIP_NAME\" /home/ubuntu/miniforge3/envs/*/bin/\$PIP_NAME /root/miniconda3/envs/*/bin/\$PIP_NAME; do",
            "        [ -x \"\$c\" ] && WRAPPER_EXISTS=1 && break",
            "    done",
            "    if [ \$WRAPPER_EXISTS -eq 0 ]; then",
            "        MOD_NAME=\"\$MODULE_NAME\"",
            "        cat << 'EOF' > \"/usr/local/bin/\$PIP_NAME\"",
            "#!/bin/bash",
            "PY=\"\"",
            "if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/python\" ]; then",
            "    PY=\"\$CONDA_PREFIX/bin/python\"",
            "elif [ -x /home/ubuntu/miniforge3/bin/python ]; then",
            "    PY=\"/home/ubuntu/miniforge3/bin/python\"",
            "elif [ -x /root/miniconda3/bin/python ]; then",
            "    PY=\"/root/miniconda3/bin/python\"",
            "elif command -v python3 >/dev/null 2>&1; then",
            "    PY=\"\$(command -v python3)\"",
            "fi",
            "is_installed() {",
            "    [ -n \"\$PY\" ] && \"\$PY\" -c \"import MOD_NAME_TAG\" >/dev/null 2>&1",
            "}",
            "get_version() {",
            "    [ -n \"\$PY\" ] && \"\$PY\" -c \"import MOD_NAME_TAG as _m; print(getattr(_m, '__version__', 'installed'))\" 2>/dev/null",
            "}",
            "case \"\$1\" in",
            "    -v|--version|version)",
            "        if is_installed; then",
            "            echo \"PKG_NAME_TAG \$(get_version)\"",
            "            exit 0",
            "        else",
            "            echo -e \"\\033[1;31m[AnLix]\\033[0m PKG_NAME_TAG is not installed in active Python (\$PY).\"",
            "            exit 1",
            "        fi",
            "        ;;",
            "    -c)",
            "        shift",
            "        if is_installed; then",
            "            exec \"\$PY\" -c \"import MOD_NAME_TAG; \$*\"",
            "        else",
            "            echo -e \"\\033[1;31m[AnLix]\\033[0m PKG_NAME_TAG is not installed in active Python (\$PY).\"",
            "            exit 1",
            "        fi",
            "        ;;",
            "    *)",
            "        if is_installed; then",
            "            VER=\"\$(get_version)\"",
            "            echo -e \"\\033[1;36m┌─[AnLix]─[PKG_NAME_TAG]\\033[0m\"",
            "            echo -e \"\\033[1;36m│\\033[0m Version:       \$VER\"",
            "            echo -e \"\\033[1;36m│\\033[0m Active Python: \$PY\"",
            "            echo -e \"\\033[1;36m│\\033[0m Starting Python interactive shell with MOD_NAME_TAG imported...\"",
            "            echo -e \"\\033[1;36m└──────────────────────────────────────────────\\033[0m\"",
            "            exec \"\$PY\" -i -c \"import MOD_NAME_TAG; print('>>> PKG_NAME_TAG', '\$VER', 'imported. Type exit() to quit.')\"",
            "        else",
            "            echo -e \"\\033[1;31m[AnLix]\\033[0m PKG_NAME_TAG is not installed in active Python (\$PY).\"",
            "            exit 1",
            "        fi",
            "        ;;",
            "esac",
            "EOF",
            "        sed -i \"s/MOD_NAME_TAG/\$MOD_NAME/g\" \"/usr/local/bin/\$PIP_NAME\" 2>/dev/null || true",
            "        sed -i \"s/PKG_NAME_TAG/\$PIP_NAME/g\" \"/usr/local/bin/\$PIP_NAME\" 2>/dev/null || true",
            "        chmod 755 \"/usr/local/bin/\$PIP_NAME\" 2>/dev/null || true",
            "    fi",
            "    echo -e \"\\033[1;32m[AnLix]\\033[0m ✓ \$PIP_PKG installation complete and verified (\$VERIFIED_MSG)!\\n\"",
            "    exit 0",
            "else",
            "    echo -e \"\\033[1;31m[AnLix]\\033[0m ✗ \$PIP_PKG installation could not be verified.\\n\"",
            "    exit 1",
            "fi\n"
        ).joinToString("\n")
    }

    private fun getCondaSyncPackagesScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix Conda Environment Package Synchronizer",
        "TARGET_ENV=\"\$1\"",
        "if [ -z \"\$TARGET_ENV\" ]; then",
        "    if [ -n \"\$CONDA_DEFAULT_ENV\" ] && [ \"\$CONDA_DEFAULT_ENV\" != \"base\" ]; then",
        "        TARGET_ENV=\"\$CONDA_DEFAULT_ENV\"",
        "    else",
        "        echo \"Usage: conda-sync-packages <conda_environment_name>\"",
        "        echo \"Existing custom environments:\"",
        "        ls -1 /home/ubuntu/miniforge3/envs 2>/dev/null || echo \"(none found)\"",
        "        exit 1",
        "    fi",
        "fi",
        "ENV_PIP=\"\"",
        "ENV_PYTHON=\"\"",
        "if [ -x \"/home/ubuntu/miniforge3/envs/\$TARGET_ENV/bin/pip\" ]; then",
        "    ENV_PIP=\"/home/ubuntu/miniforge3/envs/\$TARGET_ENV/bin/pip\"",
        "    ENV_PYTHON=\"/home/ubuntu/miniforge3/envs/\$TARGET_ENV/bin/python\"",
        "elif [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then",
        "    ENV_PIP=\"\$CONDA_PREFIX/bin/pip\"",
        "    ENV_PYTHON=\"\$CONDA_PREFIX/bin/python\"",
        "fi",
        "if [ -z \"\$ENV_PIP\" ] || [ ! -x \"\$ENV_PIP\" ]; then",
        "    echo \"Could not find pip for environment '\$TARGET_ENV'.\"",
        "    exit 1",
        "fi",
        "export PIP_CACHE_DIR=\"\${PIP_CACHE_DIR:-/home/ubuntu/.cache/pip}\"",
        "export OMP_NUM_THREADS=\"\${OMP_NUM_THREADS:-2}\" OPENBLAS_NUM_THREADS=\"\${OPENBLAS_NUM_THREADS:-2}\" MKL_NUM_THREADS=\"\${MKL_NUM_THREADS:-2}\"",
        "echo -e \"\\033[1;36m[AnLix]\\033[0m Syncing essential packages to \\033[1;33m\$TARGET_ENV\\033[0m...\"",
        "for pkg in numpy pandas scipy matplotlib ipykernel; do",
        "    if [ -x \"\$ENV_PYTHON\" ] && \"\$ENV_PYTHON\" -c 'import importlib.util,sys; sys.exit(0 if importlib.util.find_spec(sys.argv[1]) else 1)' \"\$pkg\" >/dev/null 2>&1; then",
        "        echo -e \"\\033[1;32m[AnLix]\\033[0m \$pkg already exists in \$TARGET_ENV\"",
        "        continue",
        "    fi",
        "    echo -e \"Syncing \$pkg...\"",
        "    \"\$ENV_PIP\" install --prefer-binary --only-binary=:all: --default-timeout=60 --retries 3 \"\$pkg\" 2>/dev/null || true",
        "done",
        "echo -e \"\\033[1;32m[AnLix]\\033[0m ✓ Sync complete for environment '\$TARGET_ENV'!\\n\"\n"
    ).joinToString("\n")

    private fun getInstallCondaScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix Automated Miniforge3 / Conda Installer & Configurator",
        "# NOTE: Do NOT use 'set -e' — proot/mobile has transient errors that should not abort installation",
        "",
        "INSTALL_DIR=\"/home/ubuntu/miniforge3\"",
        "CONDA_BIN=\"\$INSTALL_DIR/bin/conda\"",
        "TMP_INSTALLER=\"/home/ubuntu/.miniforge_installer.sh\"",
        "export OMP_NUM_THREADS=\"\${OMP_NUM_THREADS:-2}\" OPENBLAS_NUM_THREADS=\"\${OPENBLAS_NUM_THREADS:-2}\" MKL_NUM_THREADS=\"\${MKL_NUM_THREADS:-2}\" MALLOC_ARENA_MAX=\"\${MALLOC_ARENA_MAX:-2}\"",
        "",
        "echo -e \"\\033[1;36m[AnLix] [  5%] Preparing Miniforge3 / Conda installer...\\033[0m\"",
        "",
        "# 1. Fast Path: If already installed, immediately configure, auto-activate and exit successfully",
        "for cand in /home/ubuntu/miniforge3 /home/ubuntu/miniconda3 /home/ubuntu/anaconda3 /root/miniconda3 /root/miniforge3 /root/anaconda3 /opt/conda /opt/anaconda3; do",
        "    if [ -x \"\$cand/bin/conda\" ] || [ -x \"\$cand/condabin/conda\" ]; then",
        "        INSTALL_DIR=\"\$cand\"",
        "        CONDA_BIN=\"\$cand/bin/conda\"",
        "        break",
        "    fi",
        "done",
        "",
        "if [ -x \"\$CONDA_BIN\" ] || [ -x \"\$INSTALL_DIR/bin/conda\" ]; then",
        "    echo -e \"\\033[1;32m[AnLix] [ 80%] Conda already installed at \$INSTALL_DIR. Configuring...\\033[0m\"",
        "    mkdir -p /usr/local/bin /home/ubuntu /root",
        "    cat > /usr/local/bin/conda << EOF_WRAP",
        "#!/bin/sh",
        "exec \"\$CONDA_BIN\" \"\\\$@\"",
        "EOF_WRAP",
        "    chmod +x /usr/local/bin/conda 2>/dev/null || true",
        "    if [ -x \"\$INSTALL_DIR/bin/mamba\" ]; then",
        "        cat > /usr/local/bin/mamba << EOF_MAMBA",
        "#!/bin/sh",
        "exec \"\$INSTALL_DIR/bin/mamba\" \"\\\$@\"",
        "EOF_MAMBA",
        "        chmod +x /usr/local/bin/mamba 2>/dev/null || true",
        "    fi",
        "    cat << 'EOF_RC' > /home/ubuntu/.condarc",
        RuntimeGuards.CONDARC.trimEnd(),
        "EOF_RC",
        "    cp -f /home/ubuntu/.condarc /root/.condarc 2>/dev/null || true",
        "    \"\$CONDA_BIN\" init bash 2>/dev/null || true",
        "    echo -e \"\\033[1;32m[AnLix] [100%] ✓ Miniforge3 / Conda installed successfully and activated!\\033[0m\"",
        "    exit 0",
        "fi",
        "",
        "# 2. Ensure downloader exists",
        "if ! command -v curl >/dev/null 2>&1 && ! command -v wget >/dev/null 2>&1; then",
        "    echo -e \"\\033[1;33m[AnLix] [  8%] Installing network tools...\\033[0m\"",
        "    export DEBIAN_FRONTEND=noninteractive",
        "    sudo apt-get -o DPkg::Lock::Timeout=60 -o Acquire::ForceIPv4=true update -y || true",
        "    sudo apt-get -o DPkg::Lock::Timeout=60 -o Acquire::ForceIPv4=true install -y --no-install-recommends curl ca-certificates || true",
        "fi",
        "",
        "# 3. Clean previous incomplete downloads",
        "rm -f \"\$TMP_INSTALLER\" /tmp/miniforge.sh /tmp/Miniforge3-Linux-aarch64.sh",
        "",
        "# 4. Download with live percentage reporting",
        "export URL1=\"https://github.com/conda-forge/miniforge/releases/latest/download/Miniforge3-Linux-aarch64.sh\"",
        "export URL2=\"https://repo.anaconda.com/miniconda/Miniconda3-latest-Linux-aarch64.sh\"",
        "export CONDA_DST=\"\$TMP_INSTALLER\"",
        "DOWNLOAD_OK=0",
        "",
        "echo -e \"\\033[1;36m[AnLix] [ 10%] Downloading Conda installer (ARM64)...\\033[0m\"",
        "",
        "# Try Python 3 streaming downloader for clean, live percentage feedback",
        "if command -v python3 >/dev/null 2>&1; then",
        "    python3 -c '",
        "import os, sys, time, urllib.request",
        "urls = [u for u in [os.environ.get(\"URL1\", \"\"), os.environ.get(\"URL2\", \"\")] if u]",
        "dst = os.environ.get(\"CONDA_DST\", \"/home/ubuntu/.miniforge_installer.sh\")",
        "done = False",
        "for url in urls:",
        "    try:",
        "        host = url.split(\"/\")[2] if len(url.split(\"/\")) > 2 else \"mirror\"",
        "        print(f\"[AnLix] [ 12%] Connecting to mirror: {host}...\", flush=True)",
        "        req = urllib.request.Request(url, headers={\"User-Agent\": \"Mozilla/5.0 (Linux; Android)\"})",
        "        with urllib.request.urlopen(req, timeout=30) as resp, open(dst, \"wb\") as out:",
        "            total = int(resp.headers.get(\"content-length\", 0))",
        "            downloaded = 0",
        "            last_pct = 12",
        "            last_t = time.time()",
        "            while True:",
        "                chunk = resp.read(1048576)",
        "                if not chunk: break",
        "                out.write(chunk)",
        "                downloaded += len(chunk)",
        "                now = time.time()",
        "                if total > 0:",
        "                    pct = int(12 + (downloaded / total) * 46)",
        "                    if pct >= last_pct + 4 or (now - last_t) >= 2.0:",
        "                        mb = downloaded // 1048576",
        "                        tot_mb = total // 1048576",
        "                        print(f\"[AnLix] [ {pct}%] Downloading Conda installer: {mb}MB / {tot_mb}MB ({pct}%)...\", flush=True)",
        "                        last_pct = pct",
        "                        last_t = now",
        "            done = True",
        "            break",
        "    except Exception as e:",
        "        print(f\"[AnLix] Mirror download notice: {e}\", flush=True)",
        "        continue",
        "if not done:",
        "    sys.exit(1)",
        "' && DOWNLOAD_OK=1",
        "fi",
        "",
        "# Fallback to curl or wget if Python downloader was not used or failed",
        "if [ \"\$DOWNLOAD_OK\" -ne 1 ]; then",
        "    if command -v curl >/dev/null 2>&1; then",
        "        echo -e \"\\033[1;36m[AnLix] [ 20%] Downloading installer via curl...\\033[0m\"",
        "        # No curl -k fallback: an unverified TLS download of an",
        "        # installer that is then executed is a MITM code-exec path.",
        "        if curl -# -fL --retry 3 --connect-timeout 20 \"\$URL1\" -o \"\$TMP_INSTALLER\" 2>&1; then",
        "            DOWNLOAD_OK=1",
        "        elif curl -# -fL --retry 3 --connect-timeout 20 \"\$URL2\" -o \"\$TMP_INSTALLER\" 2>&1; then",
        "            DOWNLOAD_OK=1",
        "        fi",
        "    elif command -v wget >/dev/null 2>&1; then",
        "        echo -e \"\\033[1;36m[AnLix] [ 20%] Downloading installer via wget...\\033[0m\"",
        "        if wget --tries=3 --timeout=20 -O \"\$TMP_INSTALLER\" \"\$URL1\" 2>&1; then",
        "            DOWNLOAD_OK=1",
        "        elif wget --tries=3 --timeout=20 -O \"\$TMP_INSTALLER\" \"\$URL2\" 2>&1; then",
        "            DOWNLOAD_OK=1",
        "        fi",
        "    fi",
        "fi",
        "",
        "if [ \"\$DOWNLOAD_OK\" -ne 1 ] || [ ! -f \"\$TMP_INSTALLER\" ]; then",
        "    echo -e \"\\033[1;31m[AnLix] Failed to download Conda installer. Check network connection.\\033[0m\"",
        "    exit 1",
        "fi",
        "",
        "FILE_SIZE=\$(wc -c < \"\$TMP_INSTALLER\" 2>/dev/null || echo 0)",
        "if [ \"\$FILE_SIZE\" -lt 20000000 ]; then",
        "    echo -e \"\\033[1;31m[AnLix] Downloaded installer is incomplete (\$FILE_SIZE bytes).\\033[0m\"",
        "    rm -f \"\$TMP_INSTALLER\"",
        "    exit 1",
        "fi",
        "",
        "echo -e \"\\033[1;36m[AnLix] [ 60%] Installer downloaded successfully (\$((FILE_SIZE / 1048576))MB).\\033[0m\"",
        "",
        "# 5. Run the installer",
        "echo -e \"\\033[1;36m[AnLix] [ 65%] Unpacking Conda packages into \$INSTALL_DIR (this may take 1-2 minutes)...\\033[0m\"",
        "mkdir -p \"\$INSTALL_DIR\" /home/ubuntu /root",
        "bash \"\$TMP_INSTALLER\" -b -p \"\$INSTALL_DIR\" -u",
        "rm -f \"\$TMP_INSTALLER\"",
        "",
        "# 6. Verify installation",
        "if [ ! -x \"\$CONDA_BIN\" ] && [ ! -f \"\$CONDA_BIN\" ]; then",
        "    echo -e \"\\033[1;31m[AnLix] Installation finished but \$CONDA_BIN not found.\\033[0m\"",
        "    exit 1",
        "fi",
        "",
        "chmod +x \"\$CONDA_BIN\" 2>/dev/null || true",
        "chmod -R u+rx \"\$INSTALL_DIR/bin\" 2>/dev/null || true",
        "echo -e \"\\033[1;36m[AnLix] [ 85%] Extracting Conda package binaries complete.\\033[0m\"",
        "",
        "# 7. Configure Conda & Auto-activation",
        "echo -e \"\\033[1;36m[AnLix] [ 88%] Configuring Conda & auto-activation...\\033[0m\"",
        "mkdir -p /home/ubuntu /root /usr/local/bin",
        "cat << 'EOF' > /home/ubuntu/.condarc",
        RuntimeGuards.CONDARC.trimEnd(),
        "EOF",
        "cp -f /home/ubuntu/.condarc /root/.condarc 2>/dev/null || true",
        "",
        "# Global command wrappers in /usr/local/bin",
        "cat > /usr/local/bin/conda << 'EOF_WRAP'",
        "#!/bin/sh",
        "exec /home/ubuntu/miniforge3/bin/conda \"$@\"",
        "EOF_WRAP",
        "chmod +x /usr/local/bin/conda 2>/dev/null || true",
        "",
        "if [ -x \"\$INSTALL_DIR/bin/mamba\" ]; then",
        "    cat > /usr/local/bin/mamba << 'EOF_MAMBA'",
        "#!/bin/sh",
        "exec /home/ubuntu/miniforge3/bin/mamba \"$@\"",
        "EOF_MAMBA",
        "    chmod +x /usr/local/bin/mamba 2>/dev/null || true",
        "fi",
        "",
        "# Run conda init",
        "\"\$CONDA_BIN\" init bash 2>/dev/null || true",
        "",
        "# Clean any legacy auto-activate block to prevent stray fi",
        "sed -i '/# >>> AnLix: Auto-activate Conda environment >>>/,/# <<< AnLix: Auto-activate Conda environment <<</d' /home/ubuntu/.bashrc /root/.bashrc 2>/dev/null || true",
        "sed -i '/# AnLix: Auto-activate Conda environment/,/fi/d' /home/ubuntu/.bashrc /root/.bashrc 2>/dev/null || true",
        "",
        "# Inject conda initialize block into /home/ubuntu/.bashrc if missing",
        "if ! grep -q \"conda initialize\" /home/ubuntu/.bashrc 2>/dev/null; then",
        "    cat >> /home/ubuntu/.bashrc << 'BASHRC_EOF'",
        "",
        "# >>> conda initialize >>>",
        "# !! Contents within this block are managed by 'conda init' !!",
        "if [ -f \"/home/ubuntu/miniforge3/etc/profile.d/conda.sh\" ]; then",
        "    . \"/home/ubuntu/miniforge3/etc/profile.d/conda.sh\"",
        "else",
        "    __conda_setup=\"\$('/home/ubuntu/miniforge3/bin/conda' 'shell.bash' 'hook' 2> /dev/null)\"",
        "    if [ \$? -eq 0 ]; then",
        "        eval \"\$__conda_setup\"",
        "    else",
        "        export PATH=\"/home/ubuntu/miniforge3/bin:\$PATH\"",
        "    fi",
        "    unset __conda_setup",
        "fi",
        "# <<< conda initialize <<<",
        "BASHRC_EOF",
        "fi",
        "",
        "# Inject cleanly bounded AnLix auto-activate block",
        "if ! grep -q \"AnLix: Auto-activate Conda environment\" /home/ubuntu/.bashrc 2>/dev/null; then",
        "    cat >> /home/ubuntu/.bashrc << 'BASHRC_AA'",
        "",
        "# >>> AnLix: Auto-activate Conda environment >>>",
        "if [ -z \"\$CONDA_DEFAULT_ENV\" ] && type conda >/dev/null 2>&1; then",
        "    if ! grep -q \"conda-manager default-env\" \"\$HOME/.bashrc\" 2>/dev/null; then",
        "        conda activate base 2>/dev/null || true",
        "    fi",
        "fi",
        "# <<< AnLix: Auto-activate Conda environment <<<",
        "BASHRC_AA",
        "fi",
        "",
        "# Mirror only the conda blocks to /root/.bashrc; copying the whole",
        "# file destroyed root's own profile/aliases.",
        "touch /root/.bashrc 2>/dev/null || true",
        "if ! grep -q \"conda initialize\" /root/.bashrc 2>/dev/null; then",
        "    sed -n '/# >>> conda initialize >>>/,/# <<< conda initialize <<</p' /home/ubuntu/.bashrc >> /root/.bashrc 2>/dev/null || true",
        "fi",
        "if ! grep -q \"AnLix: Auto-activate Conda environment\" /root/.bashrc 2>/dev/null; then",
        "    sed -n '/# >>> AnLix: Auto-activate Conda environment >>>/,/# <<< AnLix: Auto-activate Conda environment <<</p' /home/ubuntu/.bashrc >> /root/.bashrc 2>/dev/null || true",
        "fi",
        "",
        "echo -e \"\\033[1;36m[AnLix] [ 95%] Finalizing Conda setup...\\033[0m\"",
        "echo -e \"\\033[1;32m[AnLix] [100%] ✓ Miniforge3 / Conda installed successfully and activated!\\033[0m\\n\"",
        "exit 0\n"
    ).joinToString("\n")

    private fun getInstallJupyterScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix Automated JupyterLab & Notebook Installer",
        "echo -e \"\\033[1;36m[AnLix]\\033[0m Installing JupyterLab & Notebook...\"",
        "true # apt/dpkg locks are flock-based; never delete them (DPkg::Lock::Timeout waits)",
        "export DEBIAN_FRONTEND=noninteractive",
        "export PYTHONUNBUFFERED=1",
        "export PIP_CACHE_DIR=\"\${PIP_CACHE_DIR:-/home/ubuntu/.cache/pip}\" PIP_DISABLE_PIP_VERSION_CHECK=1",
        "export OMP_NUM_THREADS=\"\${OMP_NUM_THREADS:-2}\" OPENBLAS_NUM_THREADS=\"\${OPENBLAS_NUM_THREADS:-2}\" MALLOC_ARENA_MAX=\"\${MALLOC_ARENA_MAX:-2}\"",
        "PIP_BIN_ARGS=\"\"",
        "if [ \"\$ANLIX_GOV_ALLOW_SDIST\" != \"1\" ]; then PIP_BIN_ARGS=\"--only-binary=:all:\"; fi",
        "if ! command -v pip3 >/dev/null 2>&1 && ! command -v pip >/dev/null 2>&1 && ! python3 -m pip --version >/dev/null 2>&1; then",
        "    echo -e \"\\033[1;34m[AnLix]\\033[0m Installing python3-pip...\"",
        "    sudo apt-get -o DPkg::Lock::Timeout=60 -o Acquire::ForceIPv4=true install -y --no-install-recommends python3-pip 2>&1 || {",
        "        sudo apt-get -o DPkg::Lock::Timeout=60 -o Acquire::ForceIPv4=true update -y 2>&1 || true",
        "        sudo apt-get -o DPkg::Lock::Timeout=60 -o Acquire::ForceIPv4=true install -y --no-install-recommends python3-pip 2>&1 || true",
        "    }",
        "fi",
        "# 1. Debian system packages lacking pip RECORD files are layered",
        "# over with --ignore-installed below; never hand-delete dpkg-owned",
        "# /usr/lib files (dpkg would still believe them installed).",
        "# 2. Single-pass fast install with pre-compiled wheels & bytecode skip for mobile flash speed",
        "echo -e \"\\033[1;34m[AnLix]\\033[0m Installing Notebook, JupyterLab & IPykernel via Pip...\"",
        "PIP_CMD=\"pip3\"",
        "if ! command -v pip3 >/dev/null 2>&1; then",
        "    if command -v pip >/dev/null 2>&1; then",
        "        PIP_CMD=\"pip\"",
        "    else",
        "        PIP_CMD=\"python3 -m pip\"",
        "    fi",
        "fi",
        "\$PIP_CMD install --break-system-packages --prefer-binary --no-compile --default-timeout=60 --retries 3 \$PIP_BIN_ARGS notebook jupyterlab ipykernel 2>&1",
        "PIP_EXIT=\$?",
        "# Debian-owned deps (idna/urllib3) have no pip RECORD file, so pip",
        "# aborts trying to uninstall them; layer over them instead of",
        "# touching the apt copy. This is why the first install used to",
        "# fail and only a manual Retry (partial state) sometimes worked.",
        "if [ \$PIP_EXIT -ne 0 ]; then",
        "    echo -e \"\\033[1;33m[AnLix]\\033[0m Retrying with --ignore-installed (apt-owned Python libs cannot be uninstalled by pip)...\"",
        "    \$PIP_CMD install --break-system-packages --ignore-installed --prefer-binary --no-compile --default-timeout=60 --retries 3 \$PIP_BIN_ARGS notebook jupyterlab ipykernel 2>&1",
        "    PIP_EXIT=\$?",
        "fi",
        "# 3. Register Conda Python kernels for base and all custom conda environments",
        "if [ -x /home/ubuntu/miniforge3/bin/python ]; then",
        "    echo -e \"\\033[1;34m[AnLix]\\033[0m Registering Conda base kernel...\"",
        "    /home/ubuntu/miniforge3/bin/python -m ipykernel install --user --name conda_base --display-name \"Python (Conda)\" 2>/dev/null || true",
        "fi",
        "for env_dir in /home/ubuntu/miniforge3/envs/* /root/miniconda3/envs/*; do",
        "    if [ -x \"\$env_dir/bin/python\" ]; then",
        "        env_name=\$(basename \"\$env_dir\")",
        "        echo -e \"\\033[1;34m[AnLix]\\033[0m Registering Conda kernel for '\$env_name'...\"",
        "        \"\$env_dir/bin/python\" -m ipykernel install --user --name \"\$env_name\" --display-name \"Python (\$env_name)\" 2>/dev/null || true",
        "    fi",
        "done",
        "# 4. Apply AnLix touch & menu fix for Jupyter Notebook 7",
        "if [ -x /usr/local/bin/fix-jupyter-mobile ]; then",
        "    /usr/local/bin/fix-jupyter-mobile >/dev/null 2>&1 || true",
        "fi",
        "# 5. Verification: ensure notebook or jupyter module is functional",
        "# find_spec verification: importing notebook/jupyterlab spikes RAM",
        "if [ \$PIP_EXIT -eq 0 ] || python3 -c 'import importlib.util,sys; sys.exit(0 if importlib.util.find_spec(\"notebook\") or importlib.util.find_spec(\"jupyterlab\") else 1)' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import importlib.util,sys; sys.exit(0 if importlib.util.find_spec(\"notebook\") else 1)' 2>/dev/null) || ([ -x /root/miniconda3/bin/python ] && /root/miniconda3/bin/python -c 'import importlib.util,sys; sys.exit(0 if importlib.util.find_spec(\"notebook\") else 1)' 2>/dev/null); then",
        "    echo -e \"\\033[1;32m[AnLix]\\033[0m ✓ JupyterLab & Notebook installed successfully!\"",
        "    echo -e \"\\033[1;36m[AnLix]\\033[0m Run \\033[1;33mjupyter notebook\\033[0m or \\033[1;33mjupyter-start\\033[0m in terminal to launch.\"",
        "    exit 0",
        "else",
        "    echo -e \"\\033[1;31m[AnLix]\\033[0m ✗ Jupyter installation failed.\"",
        "    exit 1",
        "fi\n"
    ).joinToString("\n")

    private fun getJupyterNotebookDispatcherScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix Smart Jupyter Notebook Dispatcher",
        "if [ -x /usr/local/bin/fix-jupyter-mobile ]; then",
        "    /usr/local/bin/fix-jupyter-mobile >/dev/null 2>&1 || true",
        "fi",
        "(",
        "    ANLIX_TOKEN=\"\$(cat /etc/anlix/jupyter-token 2>/dev/null)\"",
        "    TARGET_URL=\"http://127.0.0.1:8888/tree?token=\$ANLIX_TOKEN\"",
        "    for i in \$(seq 1 50); do",
        "        sleep 0.3",
        "        if grep -q \":22B8\" /proc/net/tcp /proc/net/tcp6 2>/dev/null || curl -s -I \"http://127.0.0.1:8888\" >/dev/null 2>&1; then",
        "            /usr/local/bin/xdg-open \"\$TARGET_URL\" >/dev/null 2>&1",
        "            exit 0",
        "        fi",
        "    done",
        "    /usr/local/bin/xdg-open \"\$TARGET_URL\" >/dev/null 2>&1",
        ") &",
        "if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/python\" ] && \"\$CONDA_PREFIX/bin/python\" -c \"import notebook\" 2>/dev/null; then",
        "    exec \"\$CONDA_PREFIX/bin/python\" -m notebook --allow-root --no-browser --ip=127.0.0.1 --JupyterNotebookApp.expose_app_in_browser=True --LabApp.expose_app_in_browser=True \"$@\"",
        "elif [ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c \"import notebook\" 2>/dev/null; then",
        "    exec /home/ubuntu/miniforge3/bin/python -m notebook --allow-root --no-browser --ip=127.0.0.1 --JupyterNotebookApp.expose_app_in_browser=True --LabApp.expose_app_in_browser=True \"$@\"",
        "elif [ -x /root/miniconda3/bin/python ] && /root/miniconda3/bin/python -c \"import notebook\" 2>/dev/null; then",
        "    exec /root/miniconda3/bin/python -m notebook --allow-root --no-browser --ip=127.0.0.1 --JupyterNotebookApp.expose_app_in_browser=True --LabApp.expose_app_in_browser=True \"$@\"",
        "fi",
        "for p in /home/ubuntu/miniforge3/envs/*/bin/python /root/miniconda3/envs/*/bin/python /opt/conda/envs/*/bin/python; do",
        "    if [ -x \"\$p\" ] && \"\$p\" -c \"import notebook\" 2>/dev/null; then",
        "        exec \"\$p\" -m notebook --allow-root --no-browser --ip=127.0.0.1 --JupyterNotebookApp.expose_app_in_browser=True --LabApp.expose_app_in_browser=True \"$@\"",
        "    fi",
        "done",
        "if python3 -c \"import notebook\" 2>/dev/null; then",
        "    exec python3 -m notebook --allow-root --no-browser --ip=127.0.0.1 --JupyterNotebookApp.expose_app_in_browser=True --LabApp.expose_app_in_browser=True \"$@\"",
        "elif python3 -c \"import jupyterlab\" 2>/dev/null; then",
        "    exec python3 -m jupyterlab --allow-root --no-browser --ip=127.0.0.1 --LabApp.expose_app_in_browser=True --JupyterNotebookApp.expose_app_in_browser=True \"$@\"",
        "fi",
        "echo -e \"\\033[1;31m[AnLix]\\033[0m Jupyter Notebook is not installed yet.\"",
        "echo -e \"Run \\033[1;33minstall-jupyter\\033[0m in terminal or install 'JupyterLab & Notebook' from 'Libraries & Packages' in the app.\"",
        "exit 1\n"
    ).joinToString("\n")

    private fun getJupyterLabDispatcherScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix Smart JupyterLab Dispatcher",
        "if [ -x /usr/local/bin/fix-jupyter-mobile ]; then",
        "    /usr/local/bin/fix-jupyter-mobile >/dev/null 2>&1 || true",
        "fi",
        "(",
        "    ANLIX_TOKEN=\"\$(cat /etc/anlix/jupyter-token 2>/dev/null)\"",
        "    TARGET_URL=\"http://127.0.0.1:8888/lab?token=\$ANLIX_TOKEN\"",
        "    for i in \$(seq 1 50); do",
        "        sleep 0.3",
        "        if grep -q \":22B8\" /proc/net/tcp /proc/net/tcp6 2>/dev/null || curl -s -I \"http://127.0.0.1:8888\" >/dev/null 2>&1; then",
        "            /usr/local/bin/xdg-open \"\$TARGET_URL\" >/dev/null 2>&1",
        "            exit 0",
        "        fi",
        "    done",
        "    /usr/local/bin/xdg-open \"\$TARGET_URL\" >/dev/null 2>&1",
        ") &",
        "if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/python\" ] && \"\$CONDA_PREFIX/bin/python\" -c \"import jupyterlab\" 2>/dev/null; then",
        "    exec \"\$CONDA_PREFIX/bin/python\" -m jupyterlab --allow-root --no-browser --ip=127.0.0.1 --LabApp.expose_app_in_browser=True --JupyterNotebookApp.expose_app_in_browser=True \"$@\"",
        "elif [ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c \"import jupyterlab\" 2>/dev/null; then",
        "    exec /home/ubuntu/miniforge3/bin/python -m jupyterlab --allow-root --no-browser --ip=127.0.0.1 --LabApp.expose_app_in_browser=True --JupyterNotebookApp.expose_app_in_browser=True \"$@\"",
        "elif [ -x /root/miniconda3/bin/python ] && /root/miniconda3/bin/python -c \"import jupyterlab\" 2>/dev/null; then",
        "    exec /root/miniconda3/bin/python -m jupyterlab --allow-root --no-browser --ip=127.0.0.1 --LabApp.expose_app_in_browser=True --JupyterNotebookApp.expose_app_in_browser=True \"$@\"",
        "fi",
        "for p in /home/ubuntu/miniforge3/envs/*/bin/python /root/miniconda3/envs/*/bin/python /opt/conda/envs/*/bin/python; do",
        "    if [ -x \"\$p\" ] && \"\$p\" -c \"import jupyterlab\" 2>/dev/null; then",
        "        exec \"\$p\" -m jupyterlab --allow-root --no-browser --ip=127.0.0.1 --LabApp.expose_app_in_browser=True --JupyterNotebookApp.expose_app_in_browser=True \"$@\"",
        "    fi",
        "done",
        "if python3 -c \"import jupyterlab\" 2>/dev/null; then",
        "    exec python3 -m jupyterlab --allow-root --no-browser --ip=127.0.0.1 --LabApp.expose_app_in_browser=True --JupyterNotebookApp.expose_app_in_browser=True \"$@\"",
        "elif python3 -c \"import notebook\" 2>/dev/null; then",
        "    exec python3 -m notebook --allow-root --no-browser --ip=127.0.0.1 --JupyterNotebookApp.expose_app_in_browser=True --LabApp.expose_app_in_browser=True \"$@\"",
        "fi",
        "echo -e \"\\033[1;31m[AnLix]\\033[0m JupyterLab is not installed yet.\"",
        "echo -e \"Run \\033[1;33minstall-jupyter\\033[0m in terminal or install 'JupyterLab & Notebook' from 'Libraries & Packages' in the app.\"",
        "exit 1\n"
    ).joinToString("\n")

    private fun getJupyterDispatcherScript(): String = listOf(
        "#!/bin/bash",
        "# AnLix Smart Jupyter Dispatcher",
        "SUB=\"\$1\"",
        "case \"\$SUB\" in",
        "    notebook|notevook|notbook|notebuk|notenook|notebok|nb)",
        "        shift",
        "        exec /usr/local/bin/jupyter-notebook \"$@\"",
        "        ;;",
        "    lab|jupyterlab|jlab)",
        "        shift",
        "        exec /usr/local/bin/jupyter-lab \"$@\"",
        "        ;;",
        "esac",
        "if [ \$# -eq 0 ] || [ \"\$1\" = \"-h\" ] || [ \"\$1\" = \"--help\" ]; then",
        "    echo -e \"\\033[1;36m[AnLix] Jupyter Utility\\033[0m\"",
        "    echo -e \"  Launch Notebook:  \\033[1;33mjupyter notebook\\033[0m\"",
        "    echo -e \"  Launch Lab:       \\033[1;33mjupyter lab\\033[0m\"",
        "    echo -e \"  Display version:  \\033[1;33mjupyter --version\\033[0m\"",
        "    echo \"\"",
        "fi",
        "if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/python\" ] && \"\$CONDA_PREFIX/bin/python\" -c \"import jupyter_core\" 2>/dev/null; then",
        "    exec \"\$CONDA_PREFIX/bin/python\" -m jupyter \"$@\"",
        "elif [ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c \"import jupyter_core\" 2>/dev/null; then",
        "    exec /home/ubuntu/miniforge3/bin/python -m jupyter \"$@\"",
        "elif [ -x /root/miniconda3/bin/python ] && /root/miniconda3/bin/python -c \"import jupyter_core\" 2>/dev/null; then",
        "    exec /root/miniconda3/bin/python -m jupyter \"$@\"",
        "fi",
        "for p in /home/ubuntu/miniforge3/envs/*/bin/python /root/miniconda3/envs/*/bin/python /opt/conda/envs/*/bin/python; do",
        "    if [ -x \"\$p\" ] && \"\$p\" -c \"import jupyter_core\" 2>/dev/null; then",
        "        exec \"\$p\" -m jupyter \"$@\"",
        "    fi",
        "done",
        "if python3 -c \"import jupyter_core\" 2>/dev/null; then",
        "    exec python3 -m jupyter \"$@\"",
        "fi",
        "echo -e \"\\033[1;31m[AnLix]\\033[0m Jupyter is not installed yet.\"",
        "echo -e \"Run \\033[1;33minstall-jupyter\\033[0m in terminal or install 'JupyterLab & Notebook' from 'Libraries & Packages' in the app.\"",
        "exit 1\n"
    ).joinToString("\n")

    data class PythonCliConfig(
        val cmdName: String,
        val displayName: String,
        val importModule: String,
        val moduleAlias: String,
        val pipName: String
    )

    private val pythonCliConfigs = listOf(
        PythonCliConfig("numpy", "NumPy", "numpy", "np", "numpy"),
        PythonCliConfig("pandas", "Pandas", "pandas", "pd", "pandas"),
        PythonCliConfig("scipy", "SciPy", "scipy", "sp", "scipy"),
        PythonCliConfig("sklearn", "Scikit-Learn", "sklearn", "sklearn", "scikit-learn"),
        PythonCliConfig("scikit-learn", "Scikit-Learn", "sklearn", "sklearn", "scikit-learn"),
        PythonCliConfig("torch", "PyTorch", "torch", "torch", "torch"),
        PythonCliConfig("pytorch", "PyTorch", "torch", "torch", "torch"),
        PythonCliConfig("matplotlib", "Matplotlib", "matplotlib", "plt", "matplotlib"),
        PythonCliConfig("seaborn", "Seaborn", "seaborn", "sns", "seaborn"),
        PythonCliConfig("polars", "Polars", "polars", "pl", "polars"),
        PythonCliConfig("sympy", "SymPy", "sympy", "sp", "sympy")
    )

    private fun getPythonCliWrapperScript(cfg: PythonCliConfig): String = listOf(
        "#!/bin/bash",
        "# AnLix Smart Python CLI Utility for ${cfg.displayName}",
        "PY=\"\"",
        "if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/python\" ]; then",
        "    PY=\"\$CONDA_PREFIX/bin/python\"",
        "elif [ -x /home/ubuntu/miniforge3/bin/python ]; then",
        "    PY=\"/home/ubuntu/miniforge3/bin/python\"",
        "elif [ -x /root/miniconda3/bin/python ]; then",
        "    PY=\"/root/miniconda3/bin/python\"",
        "elif command -v python3 >/dev/null 2>&1; then",
        "    PY=\"\$(command -v python3)\"",
        "fi",
        "",
        "is_installed() {",
        "    [ -n \"\$PY\" ] && \"\$PY\" -c \"import ${cfg.importModule}\" >/dev/null 2>&1",
        "}",
        "",
        "get_version() {",
        "    [ -n \"\$PY\" ] && \"\$PY\" -c \"import ${cfg.importModule} as _m; print(getattr(_m, '__version__', 'installed'))\" 2>/dev/null",
        "}",
        "",
        "case \"\$1\" in",
        "    -v|--version|version)",
        "        if is_installed; then",
        "            VER=\"\$(get_version)\"",
        "            echo \"${cfg.displayName} \$VER\"",
        "            exit 0",
        "        else",
        "            echo -e \"\\033[1;31m[AnLix]\\033[0m ${cfg.displayName} is not installed in active Python (\$PY).\"",
        "            echo -e \"Install it from 'Libraries & Packages' or run: \\033[1;33mpip3 install ${cfg.pipName}\\033[0m\"",
        "            exit 1",
        "        fi",
        "        ;;",
        "    -h|--help|help)",
        "        echo \"${cfg.displayName} CLI Utility (${cfg.cmdName})\"",
        "        echo \"Usage: ${cfg.cmdName} [OPTIONS]\"",
        "        echo \"  -v, --version    Show installed ${cfg.displayName} version\"",
        "        echo \"  -i, --info       Show package location, Python path, and environment\"",
        "        echo \"  -c '<code>'      Execute Python code with ${cfg.displayName} pre-imported as ${cfg.moduleAlias}\"",
        "        echo \"  -h, --help       Show this help message\"",
        "        echo \"  (no args)        Show status and launch interactive Python with ${cfg.displayName} imported\"",
        "        exit 0",
        "        ;;",
        "    -c)",
        "        shift",
        "        if is_installed; then",
        "            exec \"\$PY\" -c \"import ${cfg.importModule} as ${cfg.moduleAlias}; \$*\"",
        "        else",
        "            echo -e \"\\033[1;31m[AnLix]\\033[0m ${cfg.displayName} is not installed in active Python (\$PY).\"",
        "            exit 1",
        "        fi",
        "        ;;",
        "    -i|--info|info)",
        "        if is_installed; then",
        "            VER=\"\$(get_version)\"",
        "            LOC=\"\$(\"\$PY\" -c \"import ${cfg.importModule} as _m; print(getattr(_m, '__file__', ''))\" 2>/dev/null)\"",
        "            echo -e \"\\033[1;36m┌─[AnLix]─[${cfg.displayName}]\\033[0m\"",
        "            echo -e \"\\033[1;36m│\\033[0m \\033[1;32mVersion:\\033[0m       \$VER\"",
        "            echo -e \"\\033[1;36m│\\033[0m \\033[1;34mLocation:\\033[0m      \$LOC\"",
        "            echo -e \"\\033[1;36m│\\033[0m \\033[1;34mActive Python:\\033[0m \$PY\"",
        "            [ -n \"\$CONDA_DEFAULT_ENV\" ] && echo -e \"\\033[1;36m│\\033[0m \\033[1;33mConda Env:\\033[0m     \$CONDA_DEFAULT_ENV\"",
        "            echo -e \"\\033[1;36m│\\033[0m Python usage:\"",
        "            echo -e \"\\033[1;36m│\\033[0m   python3 -c 'import ${cfg.importModule} as ${cfg.moduleAlias}'\"",
        "            echo -e \"\\033[1;36m└──────────────────────────────────────────────\\033[0m\"",
        "            exit 0",
        "        else",
        "            echo -e \"\\033[1;31m[AnLix]\\033[0m ${cfg.displayName} is not installed in active Python (\$PY).\"",
        "            exit 1",
        "        fi",
        "        ;;",
        "    *)",
        "        if is_installed; then",
        "            VER=\"\$(get_version)\"",
        "            echo -e \"\\033[1;36m┌─[AnLix]─[${cfg.displayName}]\\033[0m\"",
        "            echo -e \"\\033[1;36m│\\033[0m \\033[1;32mVersion:\\033[0m       \$VER\"",
        "            echo -e \"\\033[1;36m│\\033[0m \\033[1;34mActive Python:\\033[0m \$PY\"",
        "            [ -n \"\$CONDA_DEFAULT_ENV\" ] && echo -e \"\\033[1;36m│\\033[0m \\033[1;33mConda Env:\\033[0m     \$CONDA_DEFAULT_ENV\"",
        "            echo -e \"\\033[1;36m│\\033[0m Starting Python interactive shell with ${cfg.displayName} imported...\"",
        "            echo -e \"\\033[1;36m└──────────────────────────────────────────────\\033[0m\"",
        "            exec \"\$PY\" -i -c \"import ${cfg.importModule} as ${cfg.moduleAlias}; print('>>> ${cfg.displayName}', '\$VER', 'imported as ${cfg.moduleAlias}. Type exit() to quit.')\"",
        "        else",
        "            echo -e \"\\033[1;31m[AnLix]\\033[0m ${cfg.displayName} is not installed in active Python (\$PY).\"",
        "            echo -e \"Install it from 'Libraries & Packages' or run: \\033[1;33mpip3 install ${cfg.pipName}\\033[0m\"",
        "            exit 1",
        "        fi",
        "        ;;",
        "esac\n"
    ).joinToString("\n")

    private fun getAnLixRmPyScript(): String = listOf(
        "#!/usr/bin/env python3",
        "import sys",
        "import os",
        "import stat",
        "",
        "# Never recursively delete system roots, even via force-rm: the",
        "# smart-rm fallback bypasses /bin/rm --preserve-root protections.",
        "PROTECTED = {",
        "    '/', '/bin', '/boot', '/dev', '/etc', '/home', '/home/ubuntu',",
        "    '/lib', '/lib64', '/opt', '/proc', '/root', '/run', '/sbin',",
        "    '/srv', '/sys', '/usr', '/usr/bin', '/usr/lib', '/usr/local',",
        "    '/usr/local/bin', '/var', '/var/lib', '/var/lib/dpkg',",
        "}",
        "",
        "def force_remove_path(target):",
        "    real = os.path.abspath(os.path.expanduser(target))",
        "    if real in PROTECTED:",
        "        print(f'[AnLix] Refusing to delete protected path: {real}', file=sys.stderr)",
        "        return",
        "    if not os.path.exists(target) and not os.path.islink(target):",
        "        return",
        "    if os.path.islink(target) or not os.path.isdir(target):",
        "        try:",
        "            os.chmod(target, stat.S_IWUSR | stat.S_IRUSR)",
        "        except Exception:",
        "            pass",
        "        try:",
        "            os.unlink(target)",
        "        except Exception:",
        "            pass",
        "        return",
        "    for root, dirs, files in os.walk(target, topdown=False, followlinks=False):",
        "        for fname in files:",
        "            fpath = os.path.join(root, fname)",
        "            try:",
        "                os.chmod(fpath, stat.S_IWUSR | stat.S_IRUSR)",
        "            except Exception:",
        "                pass",
        "            try:",
        "                os.unlink(fpath)",
        "            except Exception:",
        "                pass",
        "        for dname in dirs:",
        "            dpath = os.path.join(root, dname)",
        "            try:",
        "                os.chmod(dpath, stat.S_IWUSR | stat.S_IRUSR | stat.S_IXUSR)",
        "            except Exception:",
        "                pass",
        "            try:",
        "                os.rmdir(dpath)",
        "            except Exception:",
        "                pass",
        "    try:",
        "        os.chmod(target, stat.S_IWUSR | stat.S_IRUSR | stat.S_IXUSR)",
        "    except Exception:",
        "        pass",
        "    try:",
        "        os.rmdir(target)",
        "    except Exception:",
        "        pass",
        "",
        "if __name__ == '__main__':",
        "    for arg in sys.argv[1:]:",
        "        if not arg.startswith('-'):",
        "            force_remove_path(os.path.expanduser(arg))\n"
    ).joinToString("\n")

    private fun getSmartRmScript(): String = listOf(
        "#!/bin/bash",
        "# Smart rm wrapper: delegates to /bin/rm first.",
        "# On recursive failure due to read-only dirs or broken symlinks,",
        "# falls back to python3 bottom-up unlinker. Uses /bin/rm internally",
        "# to avoid recursive self-calls.",
        "TMP_ERR=\"/tmp/.ml_rm_err.\$\$\"",
        "/bin/rm \"$@\" 2>\"\$TMP_ERR\"",
        "EXIT_CODE=\$?",
        "if [ \$EXIT_CODE -eq 0 ]; then",
        "    /bin/rm -f \"\$TMP_ERR\" 2>/dev/null",
        "    exit 0",
        "fi",
        "IS_RECURSIVE=0",
        "for arg in \"$@\"; do",
        "    case \"\$arg\" in",
        "        -*r*|-*R*|--recursive)",
        "            IS_RECURSIVE=1",
        "            ;;",
        "    esac",
        "done",
        "if [ \$IS_RECURSIVE -eq 1 ] && [ -x /usr/bin/python3 ] && [ -f /usr/local/bin/anlix-rm.py ]; then",
        "    /bin/rm -f \"\$TMP_ERR\" 2>/dev/null",
        "    exec /usr/bin/python3 /usr/local/bin/anlix-rm.py \"$@\"",
        "fi",
        "cat \"\$TMP_ERR\" >&2",
        "/bin/rm -f \"\$TMP_ERR\" 2>/dev/null",
        "exit \$EXIT_CODE\n"
    ).joinToString("\n")

    private fun getForceRmScript(): String = listOf(
        "#!/bin/bash",
        "if [ \$# -eq 0 ]; then",
        "    echo \"Usage: force-rm <file_or_directory> [...]\"",
        "    exit 1",
        "fi",
        "if [ -x /usr/local/bin/anlix-rm.py ]; then",
        "    exec /usr/bin/python3 /usr/local/bin/anlix-rm.py \"$@\"",
        "else",
        "    for item in \"$@\"; do",
        "        [ -e \"\$item\" ] || [ -L \"\$item\" ] || continue",
        "        chmod -R u+w \"\$item\" 2>/dev/null || true",
        "        /bin/rm -rf \"\$item\" 2>/dev/null || true",
        "    done",
        "fi\n"
    ).joinToString("\n")

    private fun getFixPermissionsScript(): String = listOf(
        "#!/bin/bash",
        "echo -e \"\\033[1;36m[AnLix]\\033[0m Repairing file and directory permissions...\"",
        "chmod 1777 /dev/shm /run/shm /tmp 2>/dev/null || true",
        "if [ -x /usr/bin/python3 ]; then",
        "    python3 -c '",
        "import os, stat",
        "def fix_tree(root_dir):",
        "    if not os.path.isdir(root_dir):",
        "        return",
        "    for root, dirs, files in os.walk(root_dir, topdown=True, followlinks=False):",
        "        try:",
        "            os.chmod(root, stat.S_IRWXU | stat.S_IRGRP | stat.S_IXGRP | stat.S_IROTH | stat.S_IXOTH)",
        "        except Exception:",
        "            pass",
        "        for f in files:",
        "            fp = os.path.join(root, f)",
        "            if not os.path.islink(fp):",
        "                try:",
        "                    mode = os.stat(fp).st_mode",
        "                    os.chmod(fp, mode | stat.S_IRUSR | stat.S_IWUSR)",
        "                except Exception:",
        "                    pass",
        "fix_tree(\"/home/ubuntu\")",
        "fix_tree(\"/root\")",
        "' 2>/dev/null",
        "else",
        "    chmod -R u+rwX,go-w /home/ubuntu /root 2>/dev/null || true",
        "fi",
        "chmod 755 /home/ubuntu /root /home/ubuntu/go /root/go /home/ubuntu/.local /home/ubuntu/.cargo 2>/dev/null || true",
        "chmod -R go-w /home/ubuntu/go /root/go 2>/dev/null || true",
        "echo -e \"\\033[1;32m[AnLix]\\033[0m Permissions restored successfully ✓\"\n"
    ).joinToString("\n")

    private val isInstallingToolsFlag = AtomicBoolean(false)

    /** True while the essential-tools background install is running. */
    val isInstallingTools: Boolean get() = isInstallingToolsFlag.get()

    private var essentialToolsJob: kotlinx.coroutines.Job? = null

    fun cancelEssentialToolsInstall() {
        if (isInstallingToolsFlag.get()) {
            Log.d(TAG, "Cancelling background essential tools install for user priority task...")
            // The flag stays set until the job actually finishes (its
            // finally clears it): clearing it here let a second essential
            // install start while the first guest tree was still dying.
            essentialToolsJob?.cancel()
            cleanupAptLocks()
        }
    }

    private fun installEssentialToolsInBackground() {
        val marker = File(rootfsDir, TOOLS_MARKER)
        if (marker.exists()) return
        // A user install owns the package writer; essential tools retry on
        // the next session instead of competing with it.
        if (installBusyProvider?.invoke() == true) return
        if (!isInstallingToolsFlag.compareAndSet(false, true)) return
        if (!hasInternet()) {
            isInstallingToolsFlag.set(false)
            Log.d(TAG, "No network connection; deferred auto-install of essential tools")
            return
        }

        essentialToolsJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                // Wait 4 seconds after session starts so interactive terminal loads immediately without apt lock contention
                delay(4000)
                if (installBusyProvider?.invoke() == true) {
                    Log.d(TAG, "Essential tools deferred: user install in progress")
                    return@launch
                }
                if (marker.exists()) {
                    isInstallingToolsFlag.set(false)
                    return@launch
                }
                Log.d(TAG, "Starting background auto-installation of essential tools...")
                ensureRealDirectory(File(rootfsDir, "etc/anlix"))

                // Stages stay separate on purpose. A single `update || true && install`
                // chain half-installs on a flaky mobile connection and then looks
                // permanent, so nothing may claim success before the probe below.
                val aptOpts = "-o DPkg::Lock::Timeout=20 -o Acquire::ForceIPv4=true -o Acquire::Retries=2"
                val updateCmd = "true # apt/dpkg locks are flock-based; never delete them (DPkg::Lock::Timeout waits); " +
                        "(apt-get $aptOpts update || apt-get $aptOpts update)"
                val installCmd = "apt-get $aptOpts install -y --no-install-recommends $ESSENTIAL_UBUNTU_PACKAGES"

                val update = runCommand(updateCmd, timeoutSeconds = 150L)
                if (update.first != 0) {
                    Log.w(TAG, "Essential tools: apt update exit ${update.first}: ${update.second.take(300)}")
                    AnLixLog.write(context, "tools", "WARN", "apt update exit ${update.first}")
                }

                // runCommand owns both the deadline and the dpkg repair that an
                // interrupted install may need, so no outer timeout wraps this.
                val install = runCommand(installCmd, timeoutSeconds = ESSENTIAL_TOOLS_TIMEOUT_SECONDS)
                if (install.first != 0) {
                    Log.w(TAG, "Essential tools: install exit ${install.first}: ${install.second.take(500)}")
                    AnLixLog.write(context, "tools", "ERROR", "install exit ${install.first}")
                    return@launch
                }

                // The marker is the reason the set is never retried, so it may only be
                // written once the guest actually has the binaries.
                val probe = runCommand(
                    "for b in $ESSENTIAL_UBUNTU_PROBES; do [ -x \"\$b\" ] || exit 1; done; echo ok",
                    timeoutSeconds = 30L
                )
                if (probe.first == 0) {
                    safeWriteFile(marker, "1")
                    Log.i(TAG, "Essential Ubuntu tools auto-installed and verified ✓")
                    AnLixLog.write(context, "tools", "INFO", "Essential set installed and verified")
                } else {
                    Log.w(TAG, "Essential tools probe failed (exit ${probe.first}); will retry next session")
                    AnLixLog.write(context, "tools", "WARN", "Post-install probe failed (exit ${probe.first})")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Background auto-install exception: ${e.message}")
                AnLixLog.write(context, "tools", "ERROR", "Background install threw: ${e.message}")
            } finally {
                isInstallingToolsFlag.set(false)
            }
        }
    }

    /**
     * AnLix Ultimate Mobile UX for Jupyter Notebook & JupyterLab.
     * Features:
     * - Colab-style per-cell play button ([ ▶ ]) in cell gutters with running spinner & success checkmark
     * - Floating Mobile Quick-Action Dock ([▶ Run], [▶+ Next], [＋ Code], [＋ Text], [⏹ Stop], [⟳ Restart], [⌨ Keys])
     * - Mobile Coding Virtual Key Strip (Tab, :, (), [], {}, ", ', =, _, #, def, print(), Esc)
     * - 44px+ touch targets and readable CodeMirror mobile typography
     * - Lumino menu/menubar touch event dispatcher & popup blocker bypass
     */
    /**
     * The touch patch injected into Jupyter templates. The canonical copy is
     * assets/scripts/jupyter-mobile-patch.js (also used by the Dev Browser);
     * the inline copy below is only a fallback if the asset cannot be read.
     * They previously drifted apart (~600 vs ~1200 lines).
     */
    private fun getMobileJupyterTouchScript(): String {
        try {
            val js = context.assets.open("scripts/jupyter-mobile-patch.js")
                .bufferedReader().use { it.readText() }
            if (js.isNotBlank() && !js.contains("</script")) {
                return "<script id=\"anlix-touch-patch\">\n$js\n</script>"
            }
        } catch (e: Exception) {
            Log.w(TAG, "Jupyter patch asset unreadable, using inline fallback: ${e.message}")
        }
        return getInlineMobileJupyterTouchScript()
    }

    private fun getInlineMobileJupyterTouchScript(): String = listOf(
        "<script id=\"anlix-touch-patch\">",
        "/* AnLix Ultimate Mobile UX for Jupyter Notebook & JupyterLab */",
        "(function() {",
        "    if (window.__ml_touch_init) return;",
        "    window.__ml_touch_init = true;",
        "",
        "    // 1. Polyfill window.open to bypass mobile popup blockers",
        "    var origOpen = window.open;",
        "    window.open = function(url, target, features) {",
        "        if (!url) {",
        "            var fakeWin = {",
        "                opener: null,",
        "                location: {",
        "                    set href(val) { if (val) window.location.href = val; },",
        "                    get href() { return window.location.href; }",
        "                },",
        "                focus: function() {},",
        "                close: function() {}",
        "            };",
        "            try {",
        "                var w = origOpen ? origOpen.call(window, '', target, features) : null;",
        "                if (w) return w;",
        "            } catch(e) {}",
        "            return fakeWin;",
        "        }",
        "        try {",
        "            var w = origOpen ? origOpen.call(window, url, target, features) : null;",
        "            if (!w) { window.location.href = url; }",
        "            return w;",
        "        } catch(e) {",
        "            window.location.href = url;",
        "            return null;",
        "        }",
        "    };",
        "",
        "    // Helper: Execute a command via JupyterLab / Notebook 7 Lumino command registry",
        "    function runJupyterCmd(cmd, args) {",
        "        var app = window.jupyterapp || window.jupyterlab;",
        "        if (app && app.commands) {",
        "            try {",
        "                return app.commands.execute(cmd, args);",
        "            } catch(e) {",
        "                console.warn('[AnLix] Command failed:', cmd, e);",
        "            }",
        "        }",
        "        return null;",
        "    }",
        "",
        "    // Helper: Get currently active / focused cell",
        "    function getActiveCell() {",
        "        return document.querySelector('.jp-Cell.jp-mod-active') ||",
        "               document.querySelector('.cell.selected') ||",
        "               document.querySelector('.jp-Cell.jp-mod-selected') ||",
        "               document.querySelector('.jp-CodeCell:focus-within') ||",
        "               document.querySelector('.jp-Cell:focus-within') ||",
        "               document.querySelector('.jp-Cell');",
        "    }",
        "",
        "    // Helper: Execute active or specific cell with visual feedback",
        "    function executeCell(cellElem, btnElem) {",
        "        if (!cellElem) cellElem = getActiveCell();",
        "        if (cellElem) {",
        "            var editor = cellElem.querySelector('.cm-content') ||",
        "                         cellElem.querySelector('textarea') ||",
        "                         cellElem.querySelector('.cm-editor') ||",
        "                         cellElem;",
        "            try {",
        "                editor.focus();",
        "                editor.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));",
        "                editor.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));",
        "                editor.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true }));",
        "            } catch(e) {}",
        "",
        "            document.querySelectorAll('.jp-Cell.jp-mod-active, .cell.selected').forEach(function(c) {",
        "                if (c !== cellElem) c.classList.remove('jp-mod-active', 'selected');",
        "            });",
        "            cellElem.classList.add('jp-mod-active');",
        "        }",
        "",
        "        if (btnElem) {",
        "            btnElem.classList.add('ml-running');",
        "            btnElem.classList.remove('ml-success');",
        "            var icon = btnElem.querySelector('.ml-play-icon');",
        "            if (icon) icon.textContent = '⟳';",
        "        }",
        "",
        "        var executed = false;",
        "        var app = window.jupyterapp || window.jupyterlab;",
        "        if (app && app.commands) {",
        "            try {",
        "                app.commands.execute('notebook:run-cell');",
        "                executed = true;",
        "            } catch(e) {",
        "                try {",
        "                    app.commands.execute('notebook:run-cell-and-select-next');",
        "                    executed = true;",
        "                } catch(e2) {}",
        "            }",
        "        }",
        "",
        "        if (!executed) {",
        "            var tbRun = document.querySelector('button[data-command=\"notebook:run-cell\"]') ||",
        "                        document.querySelector('button[data-command=\"notebook:run-cell-and-select-next\"]') ||",
        "                        document.querySelector('.jp-ToolbarButtonComponent[data-command*=\"run\"]') ||",
        "                        document.querySelector('button[title*=\"Run this cell\"]') ||",
        "                        document.querySelector('button[title*=\"run the selected cells\"]') ||",
        "                        document.querySelector('#run_int') ||",
        "                        document.querySelector('button[data-jupyter-action*=\"run\"]');",
        "            if (tbRun) {",
        "                tbRun.click();",
        "                executed = true;",
        "            }",
        "        }",
        "",
        "        if (!executed) {",
        "            var target = document.activeElement || (cellElem && cellElem.querySelector('.cm-content')) || document;",
        "            try {",
        "                target.dispatchEvent(new KeyboardEvent('keydown', {",
        "                    key: 'Enter',",
        "                    code: 'Enter',",
        "                    keyCode: 13,",
        "                    which: 13,",
        "                    shiftKey: true,",
        "                    bubbles: true,",
        "                    cancelable: true",
        "                }));",
        "            } catch(e) {}",
        "        }",
        "",
        "        if (btnElem && cellElem) {",
        "            var checkCount = 0;",
        "            var interval = setInterval(function() {",
        "                checkCount++;",
        "                var promptText = (cellElem.querySelector('.jp-InputPrompt') || cellElem.querySelector('.prompt.input_prompt') || {}).textContent || '';",
        "                var isRunning = promptText.indexOf('*') !== -1 || cellElem.classList.contains('jp-mod-running');",
        "                if (!isRunning || checkCount > 50) {",
        "                    clearInterval(interval);",
        "                    btnElem.classList.remove('ml-running');",
        "                    btnElem.classList.add('ml-success');",
        "                    var icon = btnElem.querySelector('.ml-play-icon');",
        "                    if (icon) icon.textContent = '✓';",
        "                    setTimeout(function() {",
        "                        btnElem.classList.remove('ml-success');",
        "                        if (icon) icon.textContent = '▶';",
        "                    }, 1200);",
        "                }",
        "            }, 300);",
        "        }",
        "    }",
        "",
        "    // Insert text at cursor in active CodeMirror editor (for virtual keys)",
        "    function insertCodeText(text, offsetBack) {",
        "        var cell = getActiveCell();",
        "        var editor = (cell && cell.querySelector('.cm-content')) || document.activeElement;",
        "        if (!editor) return;",
        "        try {",
        "            editor.focus();",
        "            if (document.execCommand) {",
        "                document.execCommand('insertText', false, text);",
        "            } else {",
        "                editor.dispatchEvent(new InputEvent('beforeinput', {",
        "                    bubbles: true,",
        "                    cancelable: true,",
        "                    inputType: 'insertText',",
        "                    data: text",
        "                }));",
        "            }",
        "            if (offsetBack && window.getSelection) {",
        "                var sel = window.getSelection();",
        "                if (sel && sel.rangeCount > 0) {",
        "                    var range = sel.getRangeAt(0);",
        "                    range.setStart(range.startContainer, Math.max(0, range.startOffset - offsetBack));",
        "                    range.collapse(true);",
        "                    sel.removeAllRanges();",
        "                    sel.addRange(range);",
        "                }",
        "            }",
        "        } catch(e) {",
        "            console.warn('[AnLix] Insert text failed:', e);",
        "        }",
        "    }",
        "",
        "    // 2. Colab-Style Per-Cell Play Button Injection",
        "    function attachPlayButtons() {",
        "        var cells = document.querySelectorAll('.jp-Cell, .jp-CodeCell, .cell.code_cell');",
        "        for (var i = 0; i < cells.length; i++) {",
        "            var cell = cells[i];",
        "            if (cell.dataset.mlPlayAttached === 'true') continue;",
        "",
        "            var promptElem = cell.querySelector('.jp-InputPrompt') || cell.querySelector('.prompt.input_prompt');",
        "            var inputWrapper = cell.querySelector('.jp-Cell-inputWrapper') || cell.querySelector('.input_area');",
        "",
        "            if (!promptElem && !inputWrapper) continue;",
        "",
        "            cell.dataset.mlPlayAttached = 'true';",
        "",
        "            var btn = document.createElement('div');",
        "            btn.className = 'ml-cell-play-btn';",
        "            btn.title = 'Run cell';",
        "            btn.innerHTML = '<span class=\"ml-play-icon\">▶</span>';",
        "",
        "            (function(c, b) {",
        "                function onRun(ev) {",
        "                    ev.preventDefault();",
        "                    ev.stopPropagation();",
        "                    executeCell(c, b);",
        "                }",
        "                b.addEventListener('click', onRun);",
        "                b.addEventListener('touchend', onRun);",
        "            })(cell, btn);",
        "",
        "            if (promptElem) {",
        "                promptElem.insertBefore(btn, promptElem.firstChild);",
        "            } else if (inputWrapper) {",
        "                inputWrapper.insertBefore(btn, inputWrapper.firstChild);",
        "            }",
        "        }",
        "    }",
        "",
        "    // 3. Floating Mobile Action Dock (Run, Add, Stop, Restart, Keys)",
        "    function injectFloatingToolbar() {",
        "        if (document.getElementById('ml-floating-toolbar')) return;",
        "        if (!document.body) return;",
        "",
        "        var p = window.location.pathname || '';",
        "        var isNotebookPage = p.indexOf('/notebooks/') !== -1 || p.indexOf('/lab') !== -1 || document.querySelector('.jp-Notebook') !== null;",
        "        if (!isNotebookPage) return;",
        "",
        "        // Create Keyboard Strip",
        "        var keyStrip = document.createElement('div');",
        "        keyStrip.id = 'ml-keys-strip';",
        "        keyStrip.innerHTML = [",
        "            '<button class=\"ml-key-btn\" id=\"ml-k-tab\" title=\"Indent 4 spaces\">Tab</button>',",
        "            '<button class=\"ml-key-btn\" id=\"ml-k-colon\">:</button>',",
        "            '<button class=\"ml-key-btn\" id=\"ml-k-paren\">( )</button>',",
        "            '<button class=\"ml-key-btn\" id=\"ml-k-bracket\">[ ]</button>',",
        "            '<button class=\"ml-key-btn\" id=\"ml-k-brace\">{ }</button>',",
        "            '<button class=\"ml-key-btn\" id=\"ml-k-quote\">\"</button>',",
        "            '<button class=\"ml-key-btn\" id=\"ml-k-squote\">\'</button>',",
        "            '<button class=\"ml-key-btn\" id=\"ml-k-equal\">=</button>',",
        "            '<button class=\"ml-key-btn\" id=\"ml-k-under\">_</button>',",
        "            '<button class=\"ml-key-btn\" id=\"ml-k-hash\">#</button>',",
        "            '<button class=\"ml-key-btn\" id=\"ml-k-def\">def </button>',",
        "            '<button class=\"ml-key-btn\" id=\"ml-k-print\">print()</button>',",
        "            '<button class=\"ml-key-btn ml-k-esc\" id=\"ml-k-esc\">Esc</button>'",
        "        ].join('');",
        "        document.body.appendChild(keyStrip);",
        "",
        "        // Bind virtual key actions",
        "        document.getElementById('ml-k-tab').addEventListener('click', function(e) { e.preventDefault(); insertCodeText('    '); });",
        "        document.getElementById('ml-k-colon').addEventListener('click', function(e) { e.preventDefault(); insertCodeText(':'); });",
        "        document.getElementById('ml-k-paren').addEventListener('click', function(e) { e.preventDefault(); insertCodeText('()', 1); });",
        "        document.getElementById('ml-k-bracket').addEventListener('click', function(e) { e.preventDefault(); insertCodeText('[]', 1); });",
        "        document.getElementById('ml-k-brace').addEventListener('click', function(e) { e.preventDefault(); insertCodeText('{}', 1); });",
        "        document.getElementById('ml-k-quote').addEventListener('click', function(e) { e.preventDefault(); insertCodeText('\"\"', 1); });",
        "        document.getElementById('ml-k-squote').addEventListener('click', function(e) { e.preventDefault(); insertCodeText('\'\'', 1); });",
        "        document.getElementById('ml-k-equal').addEventListener('click', function(e) { e.preventDefault(); insertCodeText(' = '); });",
        "        document.getElementById('ml-k-under').addEventListener('click', function(e) { e.preventDefault(); insertCodeText('_'); });",
        "        document.getElementById('ml-k-hash').addEventListener('click', function(e) { e.preventDefault(); insertCodeText('# '); });",
        "        document.getElementById('ml-k-def').addEventListener('click', function(e) { e.preventDefault(); insertCodeText('def '); });",
        "        document.getElementById('ml-k-print').addEventListener('click', function(e) { e.preventDefault(); insertCodeText('print()', 1); });",
        "        document.getElementById('ml-k-esc').addEventListener('click', function(e) {",
        "            e.preventDefault();",
        "            var target = document.activeElement || document;",
        "            target.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', keyCode: 27, which: 27, bubbles: true }));",
        "        });",
        "",
        "        // Create Toolbar",
        "        var bar = document.createElement('div');",
        "        bar.id = 'ml-floating-toolbar';",
        "        bar.innerHTML = [",
        "            '<div id=\"ml-bar-inner\">',",
        "            '  <button class=\"ml-bar-btn ml-btn-run\" id=\"ml-action-run\">▶ Run</button>',",
        "            '  <button class=\"ml-bar-btn\" id=\"ml-action-next\">▶+ Next</button>',",
        "            '  <button class=\"ml-bar-btn ml-btn-add\" id=\"ml-action-add-code\">＋ Code</button>',",
        "            '  <button class=\"ml-bar-btn ml-btn-add\" id=\"ml-action-add-text\">＋ Text</button>',",
        "            '  <button class=\"ml-bar-btn ml-btn-stop\" id=\"ml-action-stop\">⏹ Stop</button>',",
        "            '  <button class=\"ml-bar-btn\" id=\"ml-action-restart\">⟳ Restart</button>',",
        "            '  <button class=\"ml-bar-btn ml-btn-toggle\" id=\"ml-action-keys\">⌨ Keys</button>',",
        "            '</div>',",
        "            '<button class=\"ml-bar-btn ml-btn-collapse\" id=\"ml-action-collapse\" title=\"Collapse / Expand Toolbar\">⚡</button>'",
        "        ].join('');",
        "        document.body.appendChild(bar);",
        "",
        "        // Bind Toolbar actions",
        "        document.getElementById('ml-action-run').addEventListener('click', function(e) {",
        "            e.preventDefault();",
        "            executeCell(getActiveCell(), null);",
        "        });",
        "",
        "        document.getElementById('ml-action-next').addEventListener('click', function(e) {",
        "            e.preventDefault();",
        "            if (!runJupyterCmd('notebook:run-cell-and-select-next')) {",
        "                executeCell(getActiveCell(), null);",
        "            }",
        "        });",
        "",
        "        document.getElementById('ml-action-add-code').addEventListener('click', function(e) {",
        "            e.preventDefault();",
        "            if (!runJupyterCmd('notebook:insert-cell-below')) {",
        "                var btn = document.querySelector('button[data-command=\"notebook:insert-cell-below\"]') ||",
        "                          document.querySelector('button[title*=\"Insert a cell below\"]');",
        "                if (btn) btn.click();",
        "            }",
        "            setTimeout(attachPlayButtons, 200);",
        "        });",
        "",
        "        document.getElementById('ml-action-add-text').addEventListener('click', function(e) {",
        "            e.preventDefault();",
        "            if (runJupyterCmd('notebook:insert-cell-below')) {",
        "                setTimeout(function() {",
        "                    runJupyterCmd('notebook:change-cell-to-markdown');",
        "                }, 100);",
        "            } else {",
        "                var btn = document.querySelector('button[data-command=\"notebook:insert-cell-below\"]');",
        "                if (btn) btn.click();",
        "            }",
        "            setTimeout(attachPlayButtons, 200);",
        "        });",
        "",
        "        document.getElementById('ml-action-stop').addEventListener('click', function(e) {",
        "            e.preventDefault();",
        "            if (!runJupyterCmd('notebook:interrupt-kernel')) {",
        "                var btn = document.querySelector('button[data-command=\"notebook:interrupt-kernel\"]') ||",
        "                          document.querySelector('button[title*=\"Interrupt the kernel\"]');",
        "                if (btn) btn.click();",
        "            }",
        "        });",
        "",
        "        document.getElementById('ml-action-restart').addEventListener('click', function(e) {",
        "            e.preventDefault();",
        "            if (!runJupyterCmd('notebook:restart-kernel')) {",
        "                var btn = document.querySelector('button[data-command=\"notebook:restart-kernel\"]') ||",
        "                          document.querySelector('button[title*=\"Restart the kernel\"]');",
        "                if (btn) btn.click();",
        "            }",
        "        });",
        "",
        "        document.getElementById('ml-action-keys').addEventListener('click', function(e) {",
        "            e.preventDefault();",
        "            var ks = document.getElementById('ml-keys-strip');",
        "            if (ks) {",
        "                ks.classList.toggle('ml-visible');",
        "            }",
        "        });",
        "",
        "        document.getElementById('ml-action-collapse').addEventListener('click', function(e) {",
        "            e.preventDefault();",
        "            var inner = document.getElementById('ml-bar-inner');",
        "            if (inner) {",
        "                inner.classList.toggle('ml-collapsed');",
        "            }",
        "        });",
        "    }",
        "",
        "    // 4. Fallback API functions for Tree / Dashboard",
        "    function createNotebookFallback() {",
        "        var base = (window.jupyterConfigData && window.jupyterConfigData.baseUrl) || '/';",
        "        if (!base.endsWith('/')) base += '/';",
        "        fetch(base + 'api/contents/', {",
        "            method: 'POST',",
        "            headers: { 'Content-Type': 'application/json' },",
        "            body: JSON.stringify({ type: 'notebook' })",
        "        })",
        "        .then(function(r) { return r.json(); })",
        "        .then(function(data) {",
        "            if (data && data.path) {",
        "                window.location.href = base + 'notebooks/' + encodeURI(data.path);",
        "            }",
        "        })",
        "        .catch(function(err) {",
        "            console.error('[AnLix] Failed to create notebook via API:', err);",
        "        });",
        "    }",
        "",
        "    function createFolderFallback() {",
        "        var base = (window.jupyterConfigData && window.jupyterConfigData.baseUrl) || '/';",
        "        if (!base.endsWith('/')) base += '/';",
        "        fetch(base + 'api/contents/', {",
        "            method: 'POST',",
        "            headers: { 'Content-Type': 'application/json' },",
        "            body: JSON.stringify({ type: 'directory' })",
        "        })",
        "        .then(function() {",
        "            if (window.jupyterapp && window.jupyterapp.commands) {",
        "                window.jupyterapp.commands.execute('filebrowser:create-new-directory');",
        "            } else {",
        "                window.location.reload();",
        "            }",
        "        })",
        "        .catch(function(err) {",
        "            console.error('[AnLix] Failed to create folder via API:', err);",
        "        });",
        "    }",
        "",
        "    // 5. Dashboard Action Toolbar on /tree or /",
        "    function addMobileDashboardToolbar() {",
        "        if (document.getElementById('anlix-touch-bar')) return;",
        "        if (!document.body) return;",
        "        var p = window.location.pathname || '';",
        "        if (p.indexOf('/tree') === -1 && p !== '/' && !p.endsWith('/')) return;",
        "",
        "        var bar = document.createElement('div');",
        "        bar.id = 'anlix-touch-bar';",
        "        bar.innerHTML = [",
        "            '<button class=\"ml-dash-btn ml-btn-nb\" id=\"ml-action-new-nb\">＋ Notebook</button>',",
        "            '<button class=\"ml-dash-btn ml-btn-folder\" id=\"ml-action-new-folder\">＋ Folder</button>',",
        "            '<button class=\"ml-dash-btn ml-btn-lab\" id=\"ml-action-open-lab\">⚡ Open Lab</button>'",
        "        ].join('');",
        "        document.body.appendChild(bar);",
        "",
        "        document.getElementById('ml-action-new-nb').addEventListener('click', function(ev) {",
        "            ev.preventDefault(); ev.stopPropagation();",
        "            if (!runJupyterCmd('notebook:create-new', { isLauncher: true })) {",
        "                createNotebookFallback();",
        "            }",
        "        });",
        "",
        "        document.getElementById('ml-action-new-folder').addEventListener('click', function(ev) {",
        "            ev.preventDefault(); ev.stopPropagation();",
        "            if (!runJupyterCmd('filebrowser:create-new-directory')) {",
        "                createFolderFallback();",
        "            }",
        "        });",
        "",
        "        document.getElementById('ml-action-open-lab').addEventListener('click', function(ev) {",
        "            ev.preventDefault(); ev.stopPropagation();",
        "            var base = (window.jupyterConfigData && window.jupyterConfigData.baseUrl) || '/';",
        "            if (!base.endsWith('/')) base += '/';",
        "            window.location.href = base + 'lab';",
        "        });",
        "    }",
        "",
        "    // 6. Touch handler for Lumino Menus & MenuBars",
        "    var startX = 0, startY = 0;",
        "    document.addEventListener('touchstart', function(e) {",
        "        if (e.touches && e.touches.length === 1) {",
        "            startX = e.touches[0].clientX;",
        "            startY = e.touches[0].clientY;",
        "        }",
        "    }, { capture: true, passive: true });",
        "",
        "    document.addEventListener('touchend', function(e) {",
        "        var touch = e.changedTouches && e.changedTouches[0];",
        "        if (!touch) return;",
        "        var dx = Math.abs(touch.clientX - startX);",
        "        var dy = Math.abs(touch.clientY - startY);",
        "        if (dx > 15 || dy > 15) return;",
        "",
        "        var target = e.target;",
        "        if (!target) return;",
        "",
        "        var menuItem = target.closest('.lm-Menu-item');",
        "        if (menuItem) {",
        "            e.preventDefault();",
        "            e.stopPropagation();",
        "",
        "            var rect = menuItem.getBoundingClientRect();",
        "            var cx = rect.left + rect.width / 2;",
        "            var cy = rect.top + rect.height / 2;",
        "",
        "            menuItem.dispatchEvent(new MouseEvent('mousemove', {",
        "                bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy",
        "            }));",
        "",
        "            setTimeout(function() {",
        "                menuItem.dispatchEvent(new MouseEvent('mouseup', {",
        "                    bubbles: true, cancelable: true, view: window, button: 0, clientX: cx, clientY: cy",
        "                }));",
        "                menuItem.dispatchEvent(new MouseEvent('click', {",
        "                    bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy",
        "                }));",
        "",
        "                var labelElem = menuItem.querySelector('.lm-Menu-itemLabel');",
        "                var text = (labelElem ? labelElem.textContent : menuItem.textContent || '').trim().toLowerCase();",
        "                var cmd = menuItem.getAttribute('data-command');",
        "",
        "                if (cmd) {",
        "                    runJupyterCmd(cmd);",
        "                } else if (text.indexOf('python 3') !== -1 || text.indexOf('ipykernel') !== -1 || text === 'notebook') {",
        "                    if (!runJupyterCmd('notebook:create-new', { isLauncher: true })) {",
        "                        createNotebookFallback();",
        "                    }",
        "                } else if (text.indexOf('folder') !== -1) {",
        "                    if (!runJupyterCmd('filebrowser:create-new-directory')) {",
        "                        createFolderFallback();",
        "                    }",
        "                } else if (text.indexOf('terminal') !== -1) {",
        "                    runJupyterCmd('terminal:create-new');",
        "                } else if (text.indexOf('console') !== -1) {",
        "                    runJupyterCmd('console:create');",
        "                } else if (text.indexOf('file') !== -1) {",
        "                    runJupyterCmd('filebrowser:create-new-file');",
        "                }",
        "            }, 40);",
        "            return;",
        "        }",
        "",
        "        var menuBarItem = target.closest('.lm-MenuBar-item');",
        "        if (menuBarItem) {",
        "            var rectB = menuBarItem.getBoundingClientRect();",
        "            var bx = rectB.left + rectB.width / 2;",
        "            var by = rectB.top + rectB.height / 2;",
        "            menuBarItem.dispatchEvent(new MouseEvent('mousedown', {",
        "                bubbles: true, cancelable: true, view: window, button: 0, clientX: bx, clientY: by",
        "            }));",
        "            return;",
        "        }",
        "    }, { capture: true, passive: false });",
        "",
        "    // 7. Inject Mobile CSS",
        "    function injectMobileStyles() {",
        "        if (document.getElementById('anlix-jupyter-style')) return;",
        "        var st = document.createElement('style');",
        "        st.id = 'anlix-jupyter-style';",
        "        st.textContent = [",
        "            '/* AnLix Jupyter Mobile Styles */',",
        "            '.ml-cell-play-btn { display: inline-flex !important; align-items: center !important; justify-content: center !important; width: 30px !important; height: 30px !important; min-width: 30px !important; min-height: 30px !important; border-radius: 50% !important; background: linear-gradient(135deg, #2ea043, #238636) !important; color: #ffffff !important; box-shadow: 0 2px 6px rgba(0,0,0,0.35) !important; cursor: pointer !important; user-select: none !important; -webkit-user-select: none !important; touch-action: manipulation !important; transition: transform 0.15s ease, background 0.2s ease !important; margin-bottom: 4px !important; z-index: 10 !important; }',",
        "            '.ml-cell-play-btn:active { transform: scale(0.88) !important; background: linear-gradient(135deg, #1a7f37, #145a23) !important; }',",
        "            '.ml-cell-play-btn .ml-play-icon { font-size: 12px !important; font-weight: bold !important; margin-left: 2px !important; line-height: 1 !important; }',",
        "            '.ml-cell-play-btn.ml-running { background: linear-gradient(135deg, #f57c00, #e65100) !important; animation: ml-pulse 1.2s infinite ease-in-out !important; }',",
        "            '.ml-cell-play-btn.ml-running .ml-play-icon { display: inline-block !important; animation: ml-spin 1s linear infinite !important; margin-left: 0 !important; }',",
        "            '.ml-cell-play-btn.ml-success { background: linear-gradient(135deg, #2e7d32, #1b5e20) !important; }',",
        "            '@keyframes ml-spin { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }',",
        "            '@keyframes ml-pulse { 0%, 100% { box-shadow: 0 0 0 0 rgba(245,124,0,0.5); } 50% { box-shadow: 0 0 0 6px rgba(245,124,0,0); } }',",
        "            '.jp-InputPrompt, .prompt.input_prompt { display: flex !important; flex-direction: column !important; align-items: center !important; justify-content: flex-start !important; min-width: 44px !important; padding-top: 4px !important; touch-action: manipulation !important; }',",
        "            '.jp-Cell.jp-mod-active, .cell.selected { border-left: 4px solid #3fb950 !important; box-shadow: 0 0 10px rgba(63, 185, 80, 0.2) !important; }',",
        "            '#ml-floating-toolbar { position: fixed !important; bottom: 12px !important; left: 50% !important; transform: translateX(-50%) !important; display: flex !important; align-items: center !important; gap: 6px !important; padding: 6px 10px !important; background: rgba(20, 24, 33, 0.94) !important; backdrop-filter: blur(14px) !important; -webkit-backdrop-filter: blur(14px) !important; border: 1px solid rgba(255,255,255,0.15) !important; border-radius: 28px !important; box-shadow: 0 8px 24px rgba(0,0,0,0.55) !important; z-index: 20000 !important; max-width: 96vw !important; overflow-x: auto !important; -webkit-overflow-scrolling: touch !important; white-space: nowrap !important; }',",
        "            '#ml-bar-inner { display: flex !important; align-items: center !important; gap: 6px !important; }',",
        "            '#ml-bar-inner.ml-collapsed { display: none !important; }',",
        "            '.ml-bar-btn { display: inline-flex !important; align-items: center !important; justify-content: center !important; gap: 5px !important; padding: 7px 12px !important; min-height: 34px !important; border-radius: 17px !important; font-size: 12.5px !important; font-weight: 600 !important; font-family: system-ui, -apple-system, sans-serif !important; color: #ffffff !important; background: rgba(255,255,255,0.1) !important; border: 1px solid rgba(255,255,255,0.12) !important; cursor: pointer !important; touch-action: manipulation !important; user-select: none !important; }',",
        "            '.ml-bar-btn:active { transform: scale(0.92) !important; }',",
        "            '.ml-btn-run { background: linear-gradient(135deg, #2ea043, #238636) !important; border: none !important; padding: 7px 15px !important; box-shadow: 0 2px 8px rgba(46,160,67,0.4) !important; }',",
        "            '.ml-btn-add { background: rgba(46, 125, 50, 0.85) !important; border: none !important; }',",
        "            '.ml-btn-stop { background: rgba(211, 47, 47, 0.8) !important; border: none !important; }',",
        "            '.ml-btn-toggle { background: transparent !important; border: none !important; color: #7ee787 !important; }',",
        "            '.ml-btn-collapse { background: rgba(255,255,255,0.12) !important; border-radius: 50% !important; width: 32px !important; height: 32px !important; min-width: 32px !important; padding: 0 !important; border: none !important; color: #ffca28 !important; font-size: 14px !important; }',",
        "            '#ml-keys-strip { position: fixed !important; bottom: 58px !important; left: 50% !important; transform: translateX(-50%) !important; display: none; flex-wrap: nowrap !important; gap: 4px !important; padding: 5px 8px !important; background: rgba(18, 22, 30, 0.96) !important; backdrop-filter: blur(14px) !important; -webkit-backdrop-filter: blur(14px) !important; border: 1px solid rgba(255,255,255,0.12) !important; border-radius: 12px !important; box-shadow: 0 6px 20px rgba(0,0,0,0.45) !important; z-index: 20001 !important; max-width: 98vw !important; overflow-x: auto !important; -webkit-overflow-scrolling: touch !important; }',",
        "            '#ml-keys-strip.ml-visible { display: flex !important; }',",
        "            '.ml-key-btn { display: inline-flex !important; align-items: center !important; justify-content: center !important; min-width: 32px !important; height: 30px !important; padding: 0 7px !important; border-radius: 6px !important; font-size: 13px !important; font-family: monospace !important; font-weight: 600 !important; color: #eceff1 !important; background: rgba(255,255,255,0.1) !important; border: 1px solid rgba(255,255,255,0.16) !important; cursor: pointer !important; touch-action: manipulation !important; user-select: none !important; }',",
        "            '.ml-key-btn:active { background: #238636 !important; color: #fff !important; }',",
        "            '.ml-k-esc { color: #ff8a80 !important; }',",
        "            '.cm-editor, .CodeMirror { font-size: 14.5px !important; line-height: 1.55 !important; }',",
        "            '.jp-OutputArea-output, .output_subarea { overflow-x: auto !important; -webkit-overflow-scrolling: touch !important; max-width: 100% !important; }',",
        "            '#anlix-touch-bar { position: fixed; bottom: 24px; right: 18px; display: flex; flex-direction: column; gap: 10px; z-index: 10000; }',",
        "            '.ml-dash-btn { display: flex; align-items: center; justify-content: center; gap: 6px; padding: 11px 18px; border-radius: 24px; font-size: 14px; font-weight: 600; font-family: system-ui, -apple-system, sans-serif; box-shadow: 0 4px 14px rgba(0,0,0,0.35); border: none; cursor: pointer; transition: transform 0.15s ease; user-select: none; touch-action: manipulation; }',",
        "            '.ml-dash-btn:active { transform: scale(0.93); }',",
        "            '.ml-btn-nb { background: #2ea043; color: #fff; }',",
        "            '.ml-btn-folder { background: #388e3c; color: #fff; }',",
        "            '.ml-btn-lab { background: #f57c00; color: #fff; font-size: 12px; padding: 7px 14px; }',",
        "            '.lm-Menu-item { min-height: 44px !important; padding: 10px 18px !important; font-size: 15px !important; touch-action: manipulation !important; }',",
        "            '.lm-MenuBar-item { min-height: 38px !important; padding: 8px 14px !important; font-size: 14px !important; touch-action: manipulation !important; }'",
        "        ].join('\\n');",
        "        (document.head || document.documentElement).appendChild(st);",
        "    }",
        "",
        "    // 8. Initialization & MutationObserver",
        "    function initAll() {",
        "        injectMobileStyles();",
        "        attachPlayButtons();",
        "        injectFloatingToolbar();",
        "        addMobileDashboardToolbar();",
        "    }",
        "",
        "    if (document.readyState === 'loading') {",
        "        document.addEventListener('DOMContentLoaded', initAll);",
        "    } else {",
        "        initAll();",
        "    }",
        "",
        "    try {",
        "        var observer = new MutationObserver(function(mutations) {",
        "            attachPlayButtons();",
        "            injectFloatingToolbar();",
        "            addMobileDashboardToolbar();",
        "        });",
        "        observer.observe(document.body || document.documentElement, { childList: true, subtree: true });",
        "    } catch(e) {}",
        "",
        "    setInterval(function() {",
        "        attachPlayButtons();",
        "        injectFloatingToolbar();",
        "        addMobileDashboardToolbar();",
        "    }, 1500);",
        "",
        "})();",
        "</script>"
    ).joinToString("\n")

    /**
     * Generates /usr/local/bin/fix-jupyter-mobile script that patches Jupyter templates in PRoot.
     */
    /**
     * Generates /usr/local/bin/fix-jupyter-mobile script that patches Jupyter templates in PRoot.
     * Dynamically resolves any active Python runtime (Conda, envs, or system).
     */
    private fun getFixJupyterMobileScript(): String {
        val touchScript = getMobileJupyterTouchScript()
        val encodedPatch = java.util.Base64.getEncoder().encodeToString(touchScript.toByteArray(Charsets.UTF_8))
        return listOf(
            "#!/bin/bash",
            "# AnLix - Fix Jupyter Notebook 7 Touch, Cells & Menu Interaction on Android",
            "PY=\"\"",
            "if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/python\" ]; then",
            "    PY=\"\$CONDA_PREFIX/bin/python\"",
            "elif [ -x /home/ubuntu/miniforge3/bin/python ]; then",
            "    PY=\"/home/ubuntu/miniforge3/bin/python\"",
            "elif [ -x /root/miniconda3/bin/python ]; then",
            "    PY=\"/root/miniconda3/bin/python\"",
            "elif command -v python3 >/dev/null 2>&1; then",
            "    PY=\"\$(command -v python3)\"",
            "elif command -v python >/dev/null 2>&1; then",
            "    PY=\"\$(command -v python)\"",
            "else",
            "    for p in /home/ubuntu/miniforge3/envs/*/bin/python /root/miniconda3/envs/*/bin/python /opt/conda/envs/*/bin/python; do",
            "        if [ -x \"\$p\" ]; then",
            "            PY=\"\$p\"",
            "            break",
            "        fi",
            "    done",
            "fi",
            "",
            "if [ -z \"\$PY\" ]; then",
            "    exit 0",
            "fi",
            "",
            "\"\$PY\" -c '",
            "import os, base64, re",
            "",
            "PATCH = base64.b64decode(\"" + encodedPatch + "\").decode(\"utf-8\")",
            "patch_pattern = re.compile(r\"<script id=\\\"anlix-touch-patch\\\">.*?</script>\", re.DOTALL)",
            "",
            "search_roots = [",
            "    \"/home/ubuntu\",",
            "    \"/root\",",
            "    \"/usr\",",
            "    \"/opt\"",
            "]",
            "",
            "count = 0",
            "for root in search_roots:",
            "    if not os.path.exists(root):",
            "        continue",
            "    for root_dir, dirs, files in os.walk(root):",
            "        if \"/.git\" in root_dir or \"/__pycache__\" in root_dir or \"/include\" in root_dir or \"/share/doc\" in root_dir:",
            "            continue",
            "        for f in files:",
            "            if not f.endswith(\".html\"):",
            "                continue",
            "            full_path = os.path.join(root_dir, f)",
            "            is_candidate = (",
            "                (\"/templates\" in full_path and (\"notebook\" in full_path or \"nbclassic\" in full_path or \"jupyterlab_server\" in full_path or \"jupyter_server\" in full_path)) or",
            "                (\"jupyterlab\" in full_path and f == \"index.html\") or",
            "                (\"/lab/static\" in full_path and f == \"index.html\")",
            "            )",
            "            if not is_candidate:",
            "                continue",
            "            try:",
            "                with open(full_path, \"r\", encoding=\"utf-8\") as fp:",
            "                    content = fp.read()",
            "                new_content = None",
            "                if patch_pattern.search(content):",
            "                    new_content = patch_pattern.sub(lambda _m: PATCH, content)",
            "                elif \"</body>\" in content:",
            "                    new_content = content.replace(\"</body>\", PATCH + \"\\n</body>\")",
            "                if new_content and new_content != content:",
            "                    with open(full_path, \"w\", encoding=\"utf-8\") as fp:",
            "                        fp.write(new_content)",
            "                    count += 1",
            "                    print(f\"[AnLix] Patched: {full_path}\")",
            "            except Exception as e:",
            "                print(f\"[AnLix] Error patching {full_path}: {e}\")",
            "",
            "print(f\"[AnLix] Mobile touch patch completed: {count} templates patched.\")",
            "'\n"
        ).joinToString("\n")
    }

    /**
     * Bump when the mobile patch script changes; the marker
     * etc/anlix/.jupyter_patch_v<N> stores the patch hash plus each
     * candidate template's size/mtime, so an unchanged install skips
     * re-reading every template. Installing Jupyter later changes the
     * candidate list, which changes the fingerprint and re-runs the patch.
     */
    private val jupyterPatchVersion = 1

    /**
     * Public method to patch Jupyter Notebook 7 & JupyterLab templates.
     * Safe to call from any background coroutine.
     *
     * @param force bypass the marker guard (e.g. right after a Jupyter
     * install/reinstall repair).
     */
    fun patchJupyterTemplatesForMobile(force: Boolean = false) {
        patchJupyterTemplatesForMobile(rootfsDir, force)
    }

    /**
     * Known template locations only. The old version walked home/, root/,
     * usr/ and opt/ to depth 12 on every call — tens of thousands of
     * directory entries on a phone — to find a handful of HTML files whose
     * paths are fixed by the notebook/jupyterlab package layouts.
     */
    private fun jupyterTemplateCandidates(rootfsDir: File): List<File> {
        val prefixes = mutableListOf(
            "usr", "usr/local", "home/ubuntu/.local", "root/.local",
            "home/ubuntu/miniforge3", "home/ubuntu/miniconda3",
            "home/ubuntu/anaconda3", "root/miniforge3", "root/miniconda3",
            "root/anaconda3", "opt/conda", "opt/anaconda3"
        )
        for (base in listOf(
            "home/ubuntu/miniforge3", "home/ubuntu/miniconda3",
            "home/ubuntu/anaconda3", "root/miniforge3", "root/miniconda3",
            "root/anaconda3", "opt/conda", "opt/anaconda3",
            "home/ubuntu/.conda", "root/.conda"
        )) {
            File(rootfsDir, "$base/envs").listFiles()
                ?.filter { it.isDirectory }
                ?.forEach { prefixes.add("$base/envs/${it.name}") }
        }

        val templatePackages = listOf(
            "notebook", "nbclassic", "jupyterlab_server", "jupyter_server"
        )
        val candidates = LinkedHashMap<String, File>()
        fun addHtmlIn(dir: File) {
            dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".html") }
                ?.forEach { candidates[it.absolutePath] = it }
        }
        fun addFile(file: File) {
            if (file.isFile) candidates[file.absolutePath] = file
        }

        for (prefix in prefixes) {
            // <prefix>/lib/pythonX.Y/{site,dist}-packages/<pkg>/templates/*.html
            for (lib in listOf("lib", "lib64")) {
                File(rootfsDir, "$prefix/$lib").listFiles()
                    ?.filter { it.isDirectory && it.name.startsWith("python") }
                    ?.forEach { pyDir ->
                        for (pkgDirName in listOf("site-packages", "dist-packages")) {
                            val sitePackages = File(pyDir, pkgDirName)
                            for (pkg in templatePackages) {
                                addHtmlIn(File(sitePackages, "$pkg/templates"))
                            }
                            addFile(File(sitePackages, "jupyterlab/static/index.html"))
                            addFile(File(sitePackages, "lab/static/index.html"))
                        }
                    }
            }
            // <prefix>/share/jupyter/... (apt/pip data-files layout)
            for (pkg in templatePackages) {
                addHtmlIn(File(rootfsDir, "$prefix/share/jupyter/$pkg/templates"))
            }
            addFile(File(rootfsDir, "$prefix/share/jupyter/lab/static/index.html"))
        }
        return candidates.values.toList()
    }

    private fun jupyterPatchFingerprint(
        rootfsDir: File,
        patchScript: String,
        candidates: List<File>
    ): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(patchScript.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val files = candidates
            .map { "${it.absolutePath.removePrefix(rootfsDir.absolutePath)}:${it.length()}:${it.lastModified()}" }
            .sorted()
            .joinToString(",")
        return "$digest|$files"
    }

    /**
     * Patches Jupyter Notebook 7 & JupyterLab templates (tree.html, notebooks.html, index.html, etc.) to include
     * the AnLix touch and menu event fix, window.open polyfill, per-cell play buttons, and mobile quick action dock.
     */
    private fun patchJupyterTemplatesForMobile(rootfsDir: File, force: Boolean = false) {
        try {
            if (!File(rootfsDir, "usr").isDirectory) return
            val patchScript = getMobileJupyterTouchScript()
            val candidates = jupyterTemplateCandidates(rootfsDir)
            val marker = File(rootfsDir, "etc/anlix/.jupyter_patch_v$jupyterPatchVersion")
            if (!force && marker.isFile &&
                safeReadFile(marker).trim() ==
                jupyterPatchFingerprint(rootfsDir, patchScript, candidates)
            ) {
                return
            }

            val patchRegex = Regex("<script id=\"anlix-touch-patch\">.*?</script>", RegexOption.DOT_MATCHES_ALL)
            for (htmlFile in candidates) {
                try {
                    val content = htmlFile.readText()
                    val newContent = if (patchRegex.containsMatchIn(content)) {
                        // Lambda replacement: the patch contains
                        // backslashes/$ that Regex.replace would
                        // otherwise interpret and corrupt on re-patch.
                        patchRegex.replace(content) { patchScript }
                    } else if (content.contains("</body>")) {
                        content.replace("</body>", "$patchScript\n</body>")
                    } else null

                    if (newContent != null && newContent != content) {
                        writeFileIfChanged(htmlFile, newContent)
                        Log.i(TAG, "Patched Jupyter Mobile template: ${htmlFile.path}")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Notice: could not patch ${htmlFile.path}: ${e.message}")
                }
            }

            // Marker with the post-patch fingerprint (sizes/mtimes changed).
            safeWriteFile(
                marker,
                jupyterPatchFingerprint(
                    rootfsDir, patchScript, jupyterTemplateCandidates(rootfsDir)
                ) + "\n"
            )
        } catch (e: Exception) {
            Log.w(TAG, "Notice: patchJupyterTemplatesForMobile: ${e.message}")
        }
    }

    companion object {
        @Volatile
        private var instance: UbuntuRuntime? = null

        private const val PARITY_MARKER = ".parity_v1"
        private const val PARITY_MARKER_VERSION = "1"

        /** Relative to the rootfs; suppresses the one-time essential-tools install. */
        private const val TOOLS_MARKER = "etc/anlix/.tools_installed"
        private const val APT_INDEX_MARKER = "etc/anlix/.apt_index_seeded"

        // ~19 packages over a mobile connection, including a possible apt update
        private const val ESSENTIAL_TOOLS_TIMEOUT_SECONDS = 300L
        private const val APT_INDEX_TIMEOUT_SECONDS = 150L

        /**
         * The stock ubuntu-*-minimal tarball ships without the tools that make Ubuntu
         * usable, so the first session auto-installs them. Not delegated to the
         * on-demand smart wrappers: "command not found" on git or less is not
         * acceptable in a development environment.
         */
        private const val ESSENTIAL_UBUNTU_PACKAGES =
            "curl wget ca-certificates nano less vim-tiny git zip unzip file tree htop " +
                "patch rsync tmux net-tools man-db locales gnupg apt-transport-https " +
                "procps util-linux"

        /** Binaries whose presence proves the essential set really landed. */
        private const val ESSENTIAL_UBUNTU_PROBES =
            "/usr/bin/nano /usr/bin/less /usr/bin/git /usr/bin/gpg /usr/bin/file " +
                "/usr/bin/htop /usr/bin/tmux /usr/bin/netstat /usr/bin/man /usr/bin/vim.tiny"

        /** Guest commands whose interruption can leave dpkg half-configured. */
        private val APT_WORK_REGEX = Regex("\\b(apt|apt-get|dpkg|unattended-upgrade|unattended-upgr)\\b")

        // Package-writer detection lives in RuntimeGuards (unit-tested).

        /**
         * Set by PackageInstallationManager: true while a user install or
         * uninstall owns the package writer. Background apt work (essential
         * tools) defers instead of competing with it.
         */
        @Volatile
        var installBusyProvider: (() -> Boolean)? = null

        fun getInstance(context: Context): UbuntuRuntime {
            return instance ?: synchronized(this) {
                instance ?: UbuntuRuntime(context.applicationContext).also { instance = it }
            }
        }
    }
}
