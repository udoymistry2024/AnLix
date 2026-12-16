package com.mobilelinux.service

import android.content.Context
import android.content.SharedPreferences
import android.os.PowerManager
import android.util.Log
import android.widget.Toast
import com.mobilelinux.AnLixApp
import com.mobilelinux.model.LinuxPackage
import com.mobilelinux.model.PackageCategory
import com.mobilelinux.model.PackageCompat
import com.mobilelinux.model.PackageRepository
import com.mobilelinux.runtime.UbuntuRuntime
import com.mobilelinux.util.AnLixLog
import com.mobilelinux.util.InstallLogFormat
import com.mobilelinux.util.PackageProgressParser
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Singleton manager for robust, persistent package installations and uninstalls.
 *
 * Runs on an Application-level CoroutineScope backed by a PowerManager WakeLock
 * and the LinuxService foreground service. Ensures package installations never stop
 * when the user navigates away from the Libraries screen or minimizes the app.
 */
class PackageInstallationManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "PkgInstallManager"
        private const val INSTALL_TIMEOUT_SECONDS = 1800L
        private const val UNINSTALL_TIMEOUT_SECONDS = 600L
        private const val HISTORY_CAP = 30
        private const val CATALOG_SCAN_TTL_MS = 15 * 60_000L
        private const val CATALOG_SCAN_TIMEOUT_SECONDS = 120L

        // What makes a log line worth showing as the failure reason. "E:" and "Err:" are
        // apt's own prefixes and are matched case-sensitively; a case-insensitive "e:"
        // would match the tail of "note:".
        private val ERROR_PREFIXES = listOf("E:", "Err:")
        private val ERROR_KEYWORDS = listOf(
            "error:", "failed", "could not resolve", "temporary failure", "no module named",
            "connection timed out", "not found", "unable to locate", "permission denied",
            "no space left", "hash mismatch", "uninstall-no-record-file", "externally-managed"
        )
        /** A bar repaint, e.g. "Progress (2): 14.4/14.4 MB" or "2.7 MB/s". */
        private val PROGRESS_FRAME = Regex("""\d[\d.]*\s?(?:/\d|B/s|%/s)""")

        @Volatile
        private var instance: PackageInstallationManager? = null

        fun getInstance(context: Context): PackageInstallationManager {
            return instance ?: synchronized(this) {
                instance ?: PackageInstallationManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runtime: UbuntuRuntime = UbuntuRuntime.getInstance(context)

    // WakeLock to keep mobile CPU alive during long package downloads & extractions
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val wakeLock = powerManager.newWakeLock(
        PowerManager.PARTIAL_WAKE_LOCK,
        "AnLix::PackageInstallationWakeLock"
    ).apply {
        setReferenceCounted(false)
    }

    // Thread-safe queues
    private val installQueue = ArrayDeque<LinuxPackage>()
    private val lock = Any()

    // Running installs, so the user can abort one. Cancelling the coroutine makes
    // UbuntuRuntime.runCommand reach its destroyForcibly()/exit -3 path.
    private val installJobs = ConcurrentHashMap<String, Job>()
    private val cancelledIds = ConcurrentHashMap.newKeySet<String>()
    private val installStartTimes = ConcurrentHashMap<String, Long>()
    private val history = ArrayDeque<QueueEntry>()
    private val provenance = ConcurrentHashMap<String, Long>()
    private val catalogScanInFlight = AtomicBoolean(false)

    /** The uninstall in flight, if any. Installs and uninstalls never overlap. */
    @Volatile
    private var uninstallTarget: LinuxPackage? = null

    @Volatile
    private var uninstallStartedAt: Long = 0L

    /** Cached from prefs so the Installed tab is correct before the first scan lands. */
    @Volatile
    private var installedIds: Set<String> = emptySet()

    /** When the set last changed hands, so a slow scan cannot overwrite a fresh install. */
    @Volatile
    private var installedIdsMutatedAt: Long = 0L

    @Volatile
    var currentPackage: LinuxPackage? = null
        private set

    @Volatile
    var isQueueProcessing: Boolean = false
        private set

    @Volatile
    var isUninstallRunning: Boolean = false
        private set

    // Real-time state cache for quick UI sync upon returning to LibrariesActivity
    val activeStates = ConcurrentHashMap<String, InstallProgressUpdate>()

    private val _progressEvents = MutableSharedFlow<InstallProgressUpdate>(replay = 10, extraBufferCapacity = 64)
    val progressEvents: SharedFlow<InstallProgressUpdate> = _progressEvents.asSharedFlow()

    private val _queueSnapshot = MutableStateFlow(QueueSnapshot.EMPTY)
    val queueSnapshot: StateFlow<QueueSnapshot> = _queueSnapshot.asStateFlow()

    private val statePrefs: SharedPreferences =
        context.getSharedPreferences("packages_state_cache", Context.MODE_PRIVATE)

    private val catalogIndex: Map<String, LinuxPackage> by lazy {
        PackageRepository.getCuratedPackages().associateBy { it.id }
    }

    init {
        // The Installed and Error tabs have to survive process death, so both are
        // restored here and published before any screen collects the snapshot.
        runCatching {
            installedIds = getCachedInstalledIds(statePrefs)
            provenance.putAll(DownloadHistoryStore.loadProvenance(context))
            DownloadHistoryStore.loadHistory(context).forEach { history.addLast(it) }
        }
        publishSnapshot()
    }

    enum class InstallPhase { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

    enum class InstallOperation { INSTALL, UNINSTALL }

    data class QueueEntry(
        val packageId: String,
        val name: String,
        val phase: InstallPhase,
        val percent: Int,
        val stage: String,
        val queuePosition: Int,
        val startedAt: Long,
        val finishedAt: Long? = null,
        val errorLog: String? = null,
        val operation: InstallOperation = InstallOperation.INSTALL
    )

    /**
     * One row of the Installed tab. Built from the persisted installed-id set, not
     * from LinuxPackage.isInstalled, which is false for everything after process death.
     */
    data class InstalledRow(
        val packageId: String,
        val name: String,
        val categoryLabel: String,
        val viaAnLix: Boolean,
        val installedAt: Long?
    )

    data class QueueSnapshot(
        val running: QueueEntry?,
        val queued: List<QueueEntry>,
        val history: List<QueueEntry>,
        val uninstalling: QueueEntry? = null,
        val installed: List<InstalledRow> = emptyList()
    ) {
        // Deliberately excludes the uninstall: the Libraries badge means "pending
        // downloads", and an uninstall is not something still to come.
        val activeCount: Int get() = (if (running != null) 1 else 0) + queued.size

        companion object {
            val EMPTY = QueueSnapshot(null, emptyList(), emptyList())
        }
    }

    data class InstallProgressUpdate(
        val packageId: String,
        val percent: Int,
        val stage: String,
        val isInstalling: Boolean,
        val isInstalled: Boolean,
        val isUninstalling: Boolean = false,
        val isFailed: Boolean = false,
        val isActivated: Boolean = false,
        val isQueued: Boolean = false,
        val queuePosition: Int = 0
    )

    fun isAnyInstallInProgress(): Boolean {
        return isQueueProcessing || currentPackage != null || isUninstallRunning
    }

    fun getQueuedPackages(): List<LinuxPackage> = synchronized(lock) {
        installQueue.toList()
    }

    /**
     * Drops a queued package, or aborts the install that is running right now.
     * Cancelling a running install reaches the destroyForcibly()/exit -3 path
     * that UbuntuRuntime.runCommand already implements.
     */
    fun cancelInstall(packageId: String): Boolean {
        val runningJob: Job? = synchronized(lock) {
            if (currentPackage?.id == packageId) {
                cancelledIds += packageId
                installJobs[packageId]
            } else {
                val target = installQueue.firstOrNull { it.id == packageId } ?: return false
                if (!InstallQueueOps.remove(installQueue, packageId)) return false
                InstallQueueOps.renumber(installQueue).forEachIndexed { index, queuedPkg ->
                    publishQueued(queuedPkg, index + 1)
                }
                applyRevert(target)
                recordHistory(target, InstallPhase.CANCELLED)
                publishSnapshot()
                null
            }
        }
        // Dispatched after the lock is released: the aborted coroutine re-enters
        // this same lock through processNextInQueue(), so waiting on it here would
        // deadlock.
        runningJob?.cancel()
        return true
    }

    /**
     * Enqueues a package for installation. Executes immediately if queue is idle.
     */
    fun enqueueInstall(
        pkg: LinuxPackage,
        onStarted: (() -> Unit)? = null,
        onQueued: ((Int) -> Unit)? = null
    ) {
        // The mirror of enqueueUninstall's guard: apt and dpkg take one writer.
        if (isUninstallRunning) {
            showToast("Please wait until active operations finish...")
            return
        }
        synchronized(lock) {
            if (currentPackage?.id == pkg.id || installQueue.any { it.id == pkg.id }) {
                Log.d(TAG, "${pkg.name} is already queued or installing.")
                return
            }

            if (!isQueueProcessing && currentPackage == null) {
                isQueueProcessing = true
                currentPackage = pkg
                acquireWakeLock()
                startLinuxServiceIfNeeded()
                executeInstall(pkg)
                onStarted?.invoke()
            } else {
                installQueue.addLast(pkg)
                val queuePos = installQueue.size
                pkg.isInstalling = true
                pkg.progressPercent = -1
                pkg.statusText = InstallQueueOps.queuedStatus(queuePos)
                publishQueued(pkg, queuePos)
                publishSnapshot()
                onQueued?.invoke(queuePos)
            }
        }
    }

    private fun executeInstall(pkg: LinuxPackage) {
        cancelledIds.remove(pkg.id)
        installStartTimes[pkg.id] = System.currentTimeMillis()
        pkg.isInstalling = true
        pkg.progressPercent = 5
        pkg.statusText = "Starting installation..."

        val initialUpdate = InstallProgressUpdate(
            packageId = pkg.id,
            percent = 5,
            stage = pkg.statusText,
            isInstalling = true,
            isInstalled = false
        )
        activeStates[pkg.id] = initialUpdate
        _progressEvents.tryEmit(initialUpdate)
        publishSnapshot()

        AnLixApp.notifyScreenKeepOnChanged()

        val job = scope.launch {
            val parser = PackageProgressParser(pkg.name)
            var lastUpdateMs = 0L

            try {
                // Priority 1: Immediately cancel any background essential tools install to avoid APT lock contention
                runtime.cancelEssentialToolsInstall()

                // Priority 2: reset locks left by an interrupted installer and repair
                // half-configured packages — but only while nothing is actually running.
                // A live apt (the user's own terminal, or a sibling job) is not ours to
                // kill; DPkg::Lock::Timeout makes this install wait for it instead.
                runtime.cleanupAptLocks()
                if (!runtime.isAptBusy()) {
                    runtime.runCommand(
                        "sudo dpkg --configure -a --force-confold 2>&1 | tail -10 || true",
                        timeoutSeconds = 180L,
                        repairAptOnFailure = false
                    )
                }

                // Priority 3: Ensure pip.conf break-system-packages
                runtime.runCommand("sudo mkdir -p /etc && printf '[global]\\nbreak-system-packages = true\\n' | sudo tee /etc/pip.conf >/dev/null 2>&1 || true")

                // Prevent service auto-start during apt operations inside PRoot
                runtime.runCommand("sudo mkdir -p /usr/sbin && printf '%s\\n' '#!/bin/sh' 'exit 101' | sudo tee /usr/sbin/policy-rc.d >/dev/null 2>&1 && sudo chmod +x /usr/sbin/policy-rc.d 2>/dev/null || true")

                val effectiveCommand = PackageRepository.getEffectiveInstallCommand(pkg)
                Log.d(TAG, "Starting install command for ${pkg.id}: ${effectiveCommand.take(80)}...")
                val result = runtime.runCommand(effectiveCommand, timeoutSeconds = INSTALL_TIMEOUT_SECONDS) { line ->
                    val parsed = parser.parseLine(line)
                    val now = System.currentTimeMillis()
                    if (parsed.percent != pkg.progressPercent || now - lastUpdateMs > 250) {
                        lastUpdateMs = now
                        pkg.progressPercent = parsed.percent
                        pkg.statusText = if (parsed.percent > 0) {
                            "${parsed.stage} (${parsed.percent}%)"
                        } else {
                            parsed.stage
                        }
                        emitProgress(pkg)
                        updateServiceNotification("Installing ${pkg.name} (${pkg.progressPercent}%)")
                    }
                }

                val isSuccessExit = result.first == 0
                val isCondaDetected = (pkg.id == "miniconda") && (
                    runtime.isCondaInstalled() || withContext(Dispatchers.IO) {
                        runtime.runCommand(
                            "[ -x /home/ubuntu/miniforge3/bin/conda ] || [ -x /home/ubuntu/miniconda3/bin/conda ] || [ -x /home/ubuntu/anaconda3/bin/conda ] || [ -x /root/miniconda3/bin/conda ] || [ -x /root/miniforge3/bin/conda ] || [ -x /root/anaconda3/bin/conda ] || [ -x /opt/conda/bin/conda ]"
                        ).first == 0
                    }
                )

                if (result.first == -3 || cancelledIds.contains(pkg.id)) {
                    applyCancelOutcome(pkg)
                    showToast("${pkg.name} installation cancelled.")
                } else if (pkg.id == "miniconda") {
                    if (isCondaDetected) {
                        pkg.isInstalling = false
                        pkg.isInstalled = true
                        pkg.isActivated = true
                        pkg.progressPercent = 100
                        pkg.statusText = "Active & Ready (base)"
                        mutateInstalledIds(pkg.id, installed = true, viaAnLix = true) {
                            putBoolean("conda_active", true)
                        }

                        emitProgress(pkg)
                        showToast("Miniconda3 installed and activated successfully! (base) is active.")

                        scope.launch {
                            runtime.configureCondaEnvironment()
                        }
                    } else {
                        pkg.isInstalling = false
                        pkg.isInstalled = false
                        pkg.isActivated = false
                        pkg.progressPercent = -1
                        pkg.statusText = if (isSuccessExit) "Install completed but binary missing"
                            else failureStatusText("Install", result.first, failureReason(result.second))
                        pkg.lastErrorLog = InstallLogFormat.text(result.second)
                        mutateInstalledIds(pkg.id, installed = false, viaAnLix = false) {
                            putBoolean("conda_active", false)
                        }

                        emitProgress(pkg, isFailed = true)
                        showToast(if (isSuccessExit) "Conda installation finished, but binary not found." else "Failed to install Conda. Exit code: ${result.first}")
                    }
                } else if (result.first != -2 && result.first != -3) {
                    val checkResult = runtime.runCommand(pkg.runtimeCheckCommand)
                    if (checkResult.first == 0) {
                        pkg.isInstalling = false
                        pkg.isInstalled = true
                        pkg.progressPercent = 100
                        pkg.statusText = "Installed and ready"
                        mutateInstalledIds(pkg.id, installed = true, viaAnLix = true)

                        if (pkg.id == "xfce4-desktop" || pkg.id == "jupyterlab" || pkg.id == "jupyter" || pkg.category == PackageCategory.DESKTOP_APPS) {
                            try {
                                runtime.installCommandWrappers()
                                if (pkg.id == "jupyterlab" || pkg.id == "jupyter") {
                                    runtime.patchJupyterTemplatesForMobile()
                                }
                            } catch (ignored: Exception) {}
                        }

                        emitProgress(pkg)
                        if (isSuccessExit) {
                            showToast("${pkg.name} installed successfully.")
                        } else {
                            showToast("${pkg.name} installed successfully (installer exit code ${result.first}).")
                        }
                    } else {
                        pkg.isInstalling = false
                        pkg.isInstalled = false
                        pkg.progressPercent = -1
                        // The check output usually names the real reason, e.g. the module the
                        // installer failed to place.
                        val checkReason = failureReason(checkResult.second) ?: failureReason(result.second)
                        pkg.statusText = if (checkReason.isNullOrBlank())
                            "Install completed, check failed"
                        else
                            "Check failed: $checkReason"
                        pkg.lastErrorLog = "Install command exited with code ${result.first}.\nCommand: ${effectiveCommand}\nOutput:\n${InstallLogFormat.text(result.second)}\n\nPackage check failed after installation.\nCommand: ${pkg.runtimeCheckCommand}\nOutput:\n${InstallLogFormat.text(checkResult.second)}"
                        AnLixLog.write(context, "install", "ERROR", "${pkg.id} installed but check failed (exit ${result.first})")
                        mutateInstalledIds(pkg.id, installed = false, viaAnLix = false)

                        emitProgress(pkg, isFailed = true)
                        showToast("${pkg.name} install process completed, but package check failed.")
                    }
                } else {
                    Log.e(TAG, "Install error for ${pkg.id} (code ${result.first}): ${result.second}")
                    AnLixLog.write(
                        context, "install", "ERROR",
                        "${pkg.id} exit ${result.first}: ${failureReason(result.second) ?: "no output"}"
                    )
                    pkg.isInstalling = false
                    pkg.isInstalled = false
                    pkg.progressPercent = -1
                    pkg.lastErrorLog = InstallLogFormat.text(result.second)
                    val errorSnippet = failureReason(result.second)
                    pkg.statusText = failureStatusText("Install", result.first, errorSnippet)

                    emitProgress(pkg, isFailed = true)
                    showToast(pkg.statusText)
                }
            } catch (ce: CancellationException) {
                Log.i(TAG, "Install cancelled by user: ${pkg.name}")
                applyCancelOutcome(pkg)
                throw ce
            } catch (e: Exception) {
                Log.e(TAG, "Exception during install of ${pkg.name}: ${e.message}", e)
                AnLixLog.write(context, "install", "ERROR", "${pkg.id} threw ${e.javaClass.simpleName}: ${e.message}")
                pkg.isInstalling = false
                pkg.progressPercent = -1
                pkg.statusText = "Error: ${e.message}"
                pkg.lastErrorLog = "Exception during install:\n${e.stackTraceToString()}"
                emitProgress(pkg, isFailed = true)
                showToast("Error installing ${pkg.name}: ${e.message}")
            } finally {
                installJobs.remove(pkg.id)
                currentPackage = null
                recordTerminalState(pkg)
                installStartTimes.remove(pkg.id)
                processNextInQueue()
            }
        }
        installJobs[pkg.id] = job
    }

    private fun processNextInQueue() {
        synchronized(lock) {
            if (installQueue.isNotEmpty()) {
                val nextPkg = installQueue.removeFirst()
                // Everything left in line shifts up one position
                installQueue.forEachIndexed { index, queuedPkg ->
                    queuedPkg.statusText = InstallQueueOps.queuedStatus(index + 1)
                    publishQueued(queuedPkg, index + 1)
                }
                currentPackage = nextPkg
                executeInstall(nextPkg)
            } else {
                isQueueProcessing = false
                currentPackage = null
                releaseWakeLock()
                AnLixApp.notifyScreenKeepOnChanged()
                updateServiceNotification(null)
                publishSnapshot()
            }
        }
    }

    /**
     * Executes clean uninstall of a package.
     */
    fun enqueueUninstall(pkg: LinuxPackage, onFinished: ((Boolean) -> Unit)? = null) {
        if (PackageCompat.isProtected(pkg.id)) {
            showToast("${pkg.name} is a protected system component and cannot be uninstalled.")
            onFinished?.invoke(false)
            return
        }
        if (isUninstallRunning || isQueueProcessing) {
            showToast("Please wait until active operations finish...")
            return
        }

        isUninstallRunning = true
        uninstallTarget = pkg
        uninstallStartedAt = System.currentTimeMillis()
        pkg.isUninstalling = true
        pkg.progressPercent = 10
        pkg.statusText = "Starting uninstallation..."
        publishSnapshot()

        val initialUpdate = InstallProgressUpdate(
            packageId = pkg.id,
            percent = 10,
            stage = pkg.statusText,
            isInstalling = false,
            isInstalled = false,
            isUninstalling = true
        )
        activeStates[pkg.id] = initialUpdate
        _progressEvents.tryEmit(initialUpdate)

        acquireWakeLock()
        startLinuxServiceIfNeeded()
        updateServiceNotification("Uninstalling ${pkg.name}...")

        scope.launch {
            val parser = PackageProgressParser(pkg.name)
            var lastUpdateMs = 0L

            try {
                runtime.cleanupAptLocks()
                if (pkg.id != "jupyterlab" && pkg.id != "miniconda") {
                    runtime.runCommand(
                        "sudo dpkg --configure -a 2>/dev/null || true",
                        timeoutSeconds = 120L
                    )
                }

                if (pkg.id == "miniconda") {
                    runtime.purgeCondaFromHost()
                }

                val uninstallCmd = PackageRepository.getUninstallCommand(pkg)
                Log.d(TAG, "Executing uninstall: $uninstallCmd")

                val result = runtime.runCommand(uninstallCmd, timeoutSeconds = UNINSTALL_TIMEOUT_SECONDS) { line ->
                    val parsed = parser.parseLine(line)
                    val now = System.currentTimeMillis()
                    if (now - lastUpdateMs > 250) {
                        lastUpdateMs = now
                        pkg.progressPercent = parsed.percent
                        pkg.statusText = if (parsed.percent > 0) "Purging... (${parsed.percent}%)" else "Removing files..."
                        emitProgress(pkg, isUninstalling = true)
                    }
                }

                val isSuccessExit = result.first == 0
                val checkResult = runtime.runCommand(pkg.runtimeCheckCommand)
                val isTrulyRemoved = checkResult.first != 0

                if (isTrulyRemoved) {
                    pkg.isInstalled = false
                    pkg.isUninstalling = false
                    pkg.progressPercent = -1
                    pkg.statusText = "Ready to install"
                    pkg.lastErrorLog = null
                    if (pkg.id == "miniconda") pkg.isActivated = false
                    mutateInstalledIds(pkg.id, installed = false, viaAnLix = false) {
                        if (pkg.id == "miniconda") putBoolean("conda_active", false)
                    }
                    recordHistory(pkg, InstallPhase.DONE, InstallOperation.UNINSTALL)

                    emitProgress(pkg, isUninstalling = false)
                    showToast("${pkg.name} uninstalled and cleaned successfully.")
                    onFinished?.invoke(true)
                } else {
                    Log.e(TAG, "Uninstall failed for ${pkg.id} (code ${result.first}): ${result.second}")
                    pkg.isInstalled = true
                    pkg.isUninstalling = false
                    pkg.progressPercent = -1
                    val uninstallReason = failureReason(result.second)
                    pkg.statusText = if (isSuccessExit) {
                        "Uninstall reported success but package is still present"
                    } else {
                        failureStatusText("Uninstall", result.first, uninstallReason)
                    }
                    pkg.lastErrorLog = "Uninstall command exited with code ${result.first} but the package is still installed.\nOutput:\n${InstallLogFormat.text(result.second)}"
                    recordHistory(pkg, InstallPhase.FAILED, InstallOperation.UNINSTALL)
                    AnLixLog.write(
                        context, "install", "ERROR",
                        "${pkg.id} uninstall exit ${result.first}: ${uninstallReason ?: "no output"}"
                    )

                    emitProgress(pkg, isFailed = true, isUninstalling = false)
                    showToast("Failed to uninstall ${pkg.name}: package is still installed.")
                    onFinished?.invoke(false)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Uninstall failed for ${pkg.id}: ${e.message}", e)
                pkg.isUninstalling = false
                pkg.progressPercent = -1
                pkg.statusText = "Uninstall error: ${e.message}"
                pkg.lastErrorLog = "Exception during uninstall:\n${e.stackTraceToString()}"
                recordHistory(pkg, InstallPhase.FAILED, InstallOperation.UNINSTALL)
                AnLixLog.write(context, "install", "ERROR", "${pkg.id} uninstall threw ${e.javaClass.simpleName}: ${e.message}")
                emitProgress(pkg, isFailed = true, isUninstalling = false)
                showToast("Failed to uninstall ${pkg.name}: ${e.message}")
                onFinished?.invoke(false)
            } finally {
                isUninstallRunning = false
                uninstallTarget = null
                uninstallStartedAt = 0L
                releaseWakeLock()
                updateServiceNotification(null)
                publishSnapshot()
            }
        }
    }

    private fun publishQueued(pkg: LinuxPackage, position: Int) {
        val update = InstallProgressUpdate(
            packageId = pkg.id,
            percent = -1,
            stage = pkg.statusText,
            isInstalling = true,
            isInstalled = false,
            isQueued = true,
            queuePosition = position
        )
        activeStates[pkg.id] = update
        _progressEvents.tryEmit(update)
    }

    /** Dropped before it ever started, so the package is installable again. */
    private fun applyRevert(pkg: LinuxPackage) {
        pkg.isInstalling = false
        pkg.progressPercent = -1
        pkg.statusText = InstallQueueOps.REVERTED_STATUS
        pkg.lastErrorLog = null
        emitProgress(pkg)
    }

    /** A user cancel is not a failure: no error log, and the package stays installable. */
    private fun applyCancelOutcome(pkg: LinuxPackage) {
        cancelledIds.remove(pkg.id)
        pkg.isInstalling = false
        pkg.progressPercent = -1
        pkg.statusText = InstallQueueOps.CANCELLED_STATUS
        pkg.lastErrorLog = null
        emitProgress(pkg)
    }

    /** A raw exit code means nothing to a user; name what the run actually did. */
    private fun failureStatusText(operation: String, code: Int, reason: String?): String {
        val headline = when (code) {
            -2 -> "$operation timed out"
            -1 -> "$operation could not start"
            else -> "$operation failed (exit $code)"
        }
        return if (reason.isNullOrBlank()) headline else "$headline: $reason"
    }

    /**
     * The one line a user needs from a failed run. pip and apt repaint their bars with
     * carriage returns, so the search runs over cleaned frames: an error word first, then
     * the last line that is not wrapper chatter or a byte counter.
     */
    private fun failureReason(log: String): String? {
        val lines = InstallLogFormat.lines(log).filter { !it.startsWith("[AnLix]") }
        val reason = lines.lastOrNull { line ->
            ERROR_PREFIXES.any { line.startsWith(it) } ||
                ERROR_KEYWORDS.any { line.contains(it, ignoreCase = true) }
        }
            ?: lines.lastOrNull { !PROGRESS_FRAME.containsMatchIn(it) }
            ?: lines.lastOrNull()
        return reason?.take(80)
    }

    private fun recordTerminalState(pkg: LinuxPackage) {
        val phase = when {
            InstallQueueOps.isCancelled(pkg.statusText) -> InstallPhase.CANCELLED
            pkg.isInstalled -> InstallPhase.DONE
            else -> InstallPhase.FAILED
        }
        recordHistory(pkg, phase)
    }

    private fun recordHistory(
        pkg: LinuxPackage,
        phase: InstallPhase,
        operation: InstallOperation = InstallOperation.INSTALL
    ) {
        val operationStartedAt = if (operation == InstallOperation.UNINSTALL) {
            uninstallStartedAt.takeIf { it > 0L }
        } else null
        val entry = QueueEntry(
            packageId = pkg.id,
            name = pkg.name,
            phase = phase,
            percent = if (phase == InstallPhase.DONE) 100 else pkg.progressPercent,
            stage = pkg.statusText,
            queuePosition = 0,
            startedAt = installStartTimes[pkg.id] ?: operationStartedAt
                ?: System.currentTimeMillis(),
            finishedAt = System.currentTimeMillis(),
            errorLog = pkg.lastErrorLog,
            operation = operation
        )
        synchronized(lock) {
            // Keyed by operation: an uninstall failure must not erase the install
            // failure recorded earlier for the same package.
            history.removeAll { it.packageId == pkg.id && it.operation == operation }
            history.addFirst(entry)
            while (history.size > HISTORY_CAP) history.removeLast()
            DownloadHistoryStore.saveHistory(context, history.toList())
        }
        publishSnapshot()
    }

    /** Error tab: drop one recorded outcome. */
    fun forgetError(entry: QueueEntry) {
        synchronized(lock) {
            if (!history.remove(entry)) return
            DownloadHistoryStore.saveHistory(context, history.toList())
        }
        publishSnapshot()
    }

    /** Error tab: drop every recorded failure; successes stay where they are. */
    fun clearErrors() {
        synchronized(lock) {
            history.removeAll { it.phase == InstallPhase.FAILED }
            DownloadHistoryStore.saveHistory(context, history.toList())
        }
        publishSnapshot()
    }

    /**
     * The only place installed_ids is written. One door is what lets the Installed
     * tab track progress during a session instead of waiting for the next scan.
     */
    private fun mutateInstalledIds(
        packageId: String,
        installed: Boolean,
        viaAnLix: Boolean,
        extra: (SharedPreferences.Editor.() -> Unit)? = null
    ) {
        val ids = getCachedInstalledIds(statePrefs)
        if (installed) ids += packageId else ids -= packageId
        if (installed && viaAnLix) {
            provenance.putIfAbsent(packageId, System.currentTimeMillis())
        } else if (!installed) {
            provenance.remove(packageId)
        }
        installedIds = ids
        installedIdsMutatedAt = System.currentTimeMillis()
        statePrefs.edit().putStringSet("installed_ids", ids).apply {
            extra?.invoke(this)
        }.apply()
        DownloadHistoryStore.saveProvenance(context, provenance)
        publishSnapshot()
    }

    /**
     * Refreshes the installed-id set with one batch check over the whole catalog.
     * Cached behind a TTL and single-flight so repeated visits to the Downloads
     * screen never storm the guest, and skipped entirely while apt is busy.
     *
     * This is a read-only refresh: unlike the Libraries scan it never touches
     * LinuxPackage flags (that would clobber an in-flight install) or conda_active.
     */
    fun refreshInstalledCache() {
        // The Libraries scan may have rewritten the cache since our last read.
        installedIds = getCachedInstalledIds(statePrefs)
        publishSnapshot()
        if (!runtime.isReady()) return
        // mutateInstalledIds keeps the set current while an operation runs, and a
        // batch check should not compete with apt for the guest's attention.
        if (isAnyInstallInProgress()) return
        val scanStartedAt = System.currentTimeMillis()
        if (scanStartedAt - statePrefs.getLong("last_catalog_scan_at", 0L) < CATALOG_SCAN_TTL_MS) return
        if (!catalogScanInFlight.compareAndSet(false, true)) return
        scope.launch {
            try {
                val result = runtime.runCommand(
                    PackageRepository.getFastBatchCheckScript(),
                    timeoutSeconds = CATALOG_SCAN_TIMEOUT_SECONDS
                )
                // A failed scan must not wipe the set the Installed tab reads, and
                // neither may a result that predates an install/uninstall that finished
                // while the guest was answering, or one that predates a Libraries scan
                // that already rewrote the cache. Skipping the TTL stamp too means the
                // next visit retries instead of trusting stale data.
                val supersededByOtherScan =
                    statePrefs.getLong("last_catalog_scan_at", 0L) > scanStartedAt
                if (result.first == 0 && !supersededByOtherScan &&
                    installedIdsMutatedAt <= scanStartedAt
                ) {
                    installedIds = result.second.lines()
                        .filter { it.startsWith("INSTALLED:") }
                        .map { it.substringAfter("INSTALLED:").trim() }
                        .toSet()
                    statePrefs.edit()
                        .putStringSet("installed_ids", installedIds)
                        .putLong("last_catalog_scan_at", scanStartedAt)
                        .apply()
                }
            } catch (ignored: Exception) {
            } finally {
                catalogScanInFlight.set(false)
                publishSnapshot()
            }
        }
    }

    private fun buildInstalledRows(): List<InstalledRow> =
        installedIds.map { id ->
            val pkg = catalogIndex[id]
            val installedAt = provenance[id]
            InstalledRow(
                packageId = id,
                name = pkg?.name ?: id,
                categoryLabel = pkg?.category?.displayName ?: "Library",
                viaAnLix = installedAt != null,
                installedAt = installedAt
            )
        }

    private fun publishSnapshot() {
        val snapshot = synchronized(lock) {
            QueueSnapshot(
                running = currentPackage?.let {
                    QueueEntry(
                        packageId = it.id,
                        name = it.name,
                        phase = InstallPhase.RUNNING,
                        percent = it.progressPercent,
                        stage = it.statusText,
                        queuePosition = 0,
                        startedAt = installStartTimes[it.id] ?: System.currentTimeMillis()
                    )
                },
                queued = installQueue.toList().mapIndexed { index, pkg ->
                    QueueEntry(
                        packageId = pkg.id,
                        name = pkg.name,
                        phase = InstallPhase.QUEUED,
                        percent = -1,
                        stage = pkg.statusText,
                        queuePosition = index + 1,
                        startedAt = 0L
                    )
                },
                history = history.toList(),
                uninstalling = uninstallTarget?.let {
                    QueueEntry(
                        packageId = it.id,
                        name = it.name,
                        phase = InstallPhase.RUNNING,
                        percent = it.progressPercent,
                        stage = it.statusText,
                        queuePosition = 0,
                        startedAt = uninstallStartedAt.takeIf { at -> at > 0L }
                            ?: System.currentTimeMillis(),
                        operation = InstallOperation.UNINSTALL
                    )
                },
                installed = buildInstalledRows()
            )
        }
        _queueSnapshot.value = snapshot
    }

    private fun emitProgress(pkg: LinuxPackage, isFailed: Boolean = false, isUninstalling: Boolean = false) {
        val update = InstallProgressUpdate(
            packageId = pkg.id,
            percent = pkg.progressPercent,
            stage = pkg.statusText,
            isInstalling = pkg.isInstalling,
            isInstalled = pkg.isInstalled,
            isUninstalling = isUninstalling || pkg.isUninstalling,
            isFailed = isFailed,
            isActivated = pkg.isActivated,
            isQueued = false
        )
        activeStates[pkg.id] = update
        _progressEvents.tryEmit(update)
        publishSnapshot()
    }

    private fun acquireWakeLock() {
        try {
            if (!wakeLock.isHeld) {
                wakeLock.acquire(2 * 60 * 60 * 1000L) // 2 hours max safety limit
                Log.d(TAG, "Acquired installer WakeLock")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire installer WakeLock: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock.isHeld) {
                wakeLock.release()
                Log.d(TAG, "Released installer WakeLock")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not release installer WakeLock: ${e.message}")
        }
    }

    private fun startLinuxServiceIfNeeded() {
        try {
            LinuxService.start(context)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to ensure LinuxService is started: ${e.message}")
        }
    }

    private fun updateServiceNotification(status: String?) {
        try {
            LinuxService.updateCustomStatus(context, status)
        } catch (ignored: Exception) {}
    }

    private fun showToast(msg: String) {
        CoroutineScope(Dispatchers.Main).launch {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun getCachedInstalledIds(prefs: SharedPreferences): MutableSet<String> {
        val raw = prefs.getStringSet("installed_ids", null) ?: emptySet()
        return HashSet(raw)
    }
}
