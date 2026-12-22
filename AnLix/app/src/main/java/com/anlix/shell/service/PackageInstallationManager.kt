package com.anlix.shell.service

import android.content.Context
import android.content.SharedPreferences
import android.os.PowerManager
import android.os.StatFs
import android.util.Log
import android.widget.Toast
import com.anlix.shell.AnLixApp
import com.anlix.shell.model.GovernorPlan
import com.anlix.shell.model.HeavyClass
import com.anlix.shell.model.InstallGovernor
import com.anlix.shell.model.LinuxPackage
import com.anlix.shell.model.PackageCategory
import com.anlix.shell.model.PackageCompat
import com.anlix.shell.model.PackageRepository
import com.anlix.shell.runtime.UbuntuRuntime
import com.anlix.shell.util.AnLixLog
import com.anlix.shell.util.GuestLogMirror
import com.anlix.shell.util.InstallLogFormat
import com.anlix.shell.util.PackageProgressParser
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
        private const val CHECK_TIMEOUT_SECONDS = 30L
        private const val HISTORY_CAP = 30
        private const val MAX_ERROR_LOG_CHARS = 32 * 1024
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

        /** Existing manager without creating one (service lifecycle checks). */
        fun peekInstance(): PackageInstallationManager? = instance
    }

    // A failure inside install bookkeeping must never crash the app:
    // SupervisorJob alone still routes uncaught launch exceptions to the
    // default handler, which kills the process ("keeps stopping" after a
    // failed install). Log and swallow here; outcomes are recorded by
    // the install/uninstall finally blocks.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
                runCatching {
                    AnLixLog.write(
                        context, "install", "ERROR",
                        "uncaught in install scope: ${e.javaClass.simpleName}: ${e.message}"
                    )
                }
                Log.e(TAG, "Uncaught install-scope exception", e)
            }
    )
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

    // Crash-loop guard state. [pausedPackages] are held out of the queue
    // (interrupted too often, or held by a whole-queue pause) until the
    // user resumes or discards them; [queuePaused] additionally blocks
    // anything still in [installQueue] from starting.
    private val pausedPackages = ArrayDeque<LinuxPackage>()

    @Volatile
    private var queuePaused: Boolean = false

    @Volatile
    private var pausedReason: String? = null

    @Volatile
    private var pausedAt: Long = 0L

    /** Restored queues wait this long before the first resumed install. */
    @Volatile
    private var restoreResumeNotBeforeMs: Long = 0L

    /** Cooldown after a HEAVY/MEGA install before the next one starts. */
    @Volatile
    private var cooldownUntilMs: Long = 0L

    private var gateRetryJob: Job? = null

    /** Serializes installed_ids read-modify-write against catalog scans. */
    private val installedIdsLock = Any()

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

    @Volatile
    private var uninstallJob: Job? = null

    @Volatile
    private var uninstallCancelled: Boolean = false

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

    private val _progressEvents = MutableSharedFlow<InstallProgressUpdate>(replay = 0, extraBufferCapacity = 64)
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
        // Let the runtime defer its background essential-tools apt work
        // while a user install owns the package writer.
        UbuntuRuntime.installBusyProvider = { isAnyInstallInProgress() }
        runCatching {
            installedIds = getCachedInstalledIds(statePrefs)
            provenance.putAll(DownloadHistoryStore.loadProvenance(context))
            DownloadHistoryStore.loadHistory(context).forEach { history.addLast(it) }
        }
        publishSnapshot()
        restorePendingQueue()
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
        val installed: List<InstalledRow> = emptyList(),
        /** Crash-loop/memory guard: queue held until the user resumes it. */
        val queuePaused: Boolean = false,
        val pausedReason: String? = null,
        val pausedPackageIds: List<String> = emptyList(),
        val pausedAt: Long = 0L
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
     * Persists running+queued ids so a process kill (LMK, phantom-process
     * killer, OEM background restriction) does not silently lose the queue.
     * Called on every queue mutation; the record is tiny and commit()ed.
     */
    private fun persistPendingQueueLocked() = persistPendingQueue()

    private fun persistPendingQueue() {
        val running: LinuxPackage?
        val queuedIds: List<String>
        val pausedIds: List<String>
        synchronized(lock) {
            running = currentPackage
            queuedIds = installQueue.map { it.id }
            pausedIds = pausedPackages.map { it.id }
        }
        if (running == null && queuedIds.isEmpty() && pausedIds.isEmpty()) {
            DownloadHistoryStore.clearPendingQueue(context)
        } else {
            DownloadHistoryStore.savePendingQueue(
                context,
                running?.id,
                running?.let { installStartTimes[it.id] ?: System.currentTimeMillis() } ?: 0L,
                queuedIds,
                pausedIds
            )
        }
        persistPauseState()
    }

    /** Pause state is crash-survival state: commit()ed by the store. */
    private fun persistPauseState() {
        val state = synchronized(lock) {
            DownloadHistoryStore.QueuePauseState(
                paused = queuePaused,
                reason = pausedReason,
                pausedAt = pausedAt,
                pausedIds = pausedPackages.map { it.id } +
                    if (queuePaused) installQueue.map { it.id } else emptyList()
            )
        }
        DownloadHistoryStore.saveQueuePause(context, state)
    }

    private fun availMemMb(): Long = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE)
            as? android.app.ActivityManager
        val memInfo = android.app.ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        memInfo.availMem / (1024 * 1024)
    }.getOrDefault(-1L)

    private fun isLowMemory(): Boolean = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE)
            as? android.app.ActivityManager
        val memInfo = android.app.ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        memInfo.lowMemory
    }.getOrDefault(false)

    private fun governorPlan(pkg: LinuxPackage): GovernorPlan = InstallGovernor.plan(
        packageId = pkg.id,
        name = pkg.name,
        category = pkg.category.displayName,
        installCommand = pkg.installCommand,
        cores = Runtime.getRuntime().availableProcessors(),
        availMemMb = availMemMb(),
        freeBytes = runCatching {
            StatFs(context.filesDir.absolutePath).availableBytes
        }.getOrDefault(0L)
    )

    /**
     * Holds the whole queue until the user resumes it. Caller holds [lock]
     * or not; state is set under the lock and persisted after.
     */
    private fun pauseQueue(reason: String) {
        synchronized(lock) {
            queuePaused = true
            pausedReason = reason
            pausedAt = System.currentTimeMillis()
        }
        AnLixLog.write(context, "install", "WARN", "Install queue paused: $reason")
        persistPendingQueue()
        publishSnapshot()
    }

    /**
     * User pressed Resume on the paused banner: held packages go back to
     * the front of the queue (they were ahead of anything queued since),
     * their interruption counts reset (manual retry), and processing
     * restarts — still subject to the heavy memory gate, which re-pauses
     * with a fresh reason if memory is still too low.
     */
    fun resumePausedQueue(): Boolean {
        val resumedIds: List<String>
        synchronized(lock) {
            if (!queuePaused && pausedPackages.isEmpty()) return false
            resumedIds = pausedPackages.map { it.id }
            // Re-queue held packages ahead of the waiting queue, in order.
            val held = pausedPackages.toList()
            pausedPackages.clear()
            held.asReversed().forEach { installQueue.addFirst(it) }
            queuePaused = false
            pausedReason = null
            pausedAt = 0L
            restoreResumeNotBeforeMs = 0L
            installQueue.forEachIndexed { index, pkg ->
                pkg.isInstalling = true
                pkg.progressPercent = -1
                pkg.statusText = InstallQueueOps.queuedStatus(index + 1)
                publishQueued(pkg, index + 1)
            }
        }
        resumedIds.forEach { DownloadHistoryStore.clearAttempt(context, it) }
        AnLixLog.write(
            context, "install", "INFO",
            "User resumed paused install queue (${resumedIds.size} held package(s))"
        )
        persistPendingQueue()
        publishSnapshot()
        if (currentPackage == null && !isUninstallRunning) {
            synchronized(lock) { isQueueProcessing = true }
            processNextInQueue()
        }
        return true
    }

    /** User discarded one held package; it will not be retried. */
    fun discardPausedPackage(packageId: String): Boolean {
        val target: LinuxPackage
        synchronized(lock) {
            target = pausedPackages.firstOrNull { it.id == packageId }
                ?: installQueue.firstOrNull { it.id == packageId && queuePaused }
                ?: return false
            pausedPackages.removeAll { it.id == packageId }
            InstallQueueOps.remove(installQueue, packageId)
            if (pausedPackages.isEmpty() && installQueue.isEmpty()) {
                queuePaused = false
                pausedReason = null
                pausedAt = 0L
            }
            InstallQueueOps.renumber(installQueue).forEachIndexed { index, queuedPkg ->
                publishQueued(queuedPkg, index + 1)
            }
        }
        DownloadHistoryStore.clearAttempt(context, packageId)
        applyRevert(target)
        recordHistory(
            target, InstallPhase.CANCELLED,
            stage = InstallQueueOps.CANCELLED_STATUS, errorLog = null
        )
        persistPendingQueue()
        publishSnapshot()
        return true
    }

    /** User discarded everything the guard was holding. */
    fun discardPausedQueue(): Boolean {
        val ids = synchronized(lock) {
            (pausedPackages.map { it.id } +
                if (queuePaused) installQueue.map { it.id } else emptyList()).distinct()
        }
        if (ids.isEmpty()) return false
        ids.forEach { discardPausedPackage(it) }
        return true
    }

    /**
     * After process death the crash-loop guard decides what may resume:
     * the interrupted package is recorded as failed (never silently
     * retried), a first interruption resumes the rest only after a delay
     * and with enough free memory, and repeat interruptions pause the
     * queue until the user resumes it from Downloads. Resuming instantly
     * alongside session restore is what burned the queue one crash at a
     * time on memory-tight phones.
     */
    /** Why the previous process died, for the restore reason (B6). */
    private fun lastExitReason(): String? {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return null
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE)
                as? android.app.ActivityManager ?: return null
            val info = am.getHistoricalProcessExitReasons(context.packageName, 0, 1)
                .firstOrNull() ?: return null
            val label = when (info.reason) {
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE ->
                    "excessive resource use"
                android.app.ApplicationExitInfo.REASON_CRASH -> "crash"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
                android.app.ApplicationExitInfo.REASON_ANR -> "not responding"
                android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "closed by user"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "killed by signal"
                else -> "reason ${info.reason}"
            }
            label + (info.description?.takeIf { it.isNotBlank() }
                ?.let { ": ${it.take(120)}" } ?: "")
        }.getOrNull()
    }

    private fun restorePendingQueue() {
        val pending = runCatching { DownloadHistoryStore.loadPendingQueue(context) }.getOrNull()
        val pauseState = runCatching { DownloadHistoryStore.loadQueuePause(context) }.getOrNull()
        if (pending == null && pauseState == null) return
        DownloadHistoryStore.clearPendingQueue(context)

        val ledger = DownloadHistoryStore.loadAttemptLedger(context)
        val previouslyPausedIds = (
            (pending?.pausedIds ?: emptyList()) + (pauseState?.pausedIds ?: emptyList())
            ).toSet()
        val decision = InstallQueueOps.decideRestore(
            runningId = pending?.runningId,
            queuedIds = pending?.queuedIds ?: emptyList(),
            knownIds = catalogIndex.keys,
            ledger = ledger,
            now = System.currentTimeMillis(),
            availMemMb = availMemMb().takeIf { it >= 0L },
            exitReason = lastExitReason(),
            previouslyPaused = pauseState?.paused ?: false,
            previouslyPausedReason = pauseState?.reason,
            previouslyPausedIds = previouslyPausedIds
        )
        // The updated ledger includes this interruption; it must be on
        // disk before anything resumes, or the next kill loses the count.
        DownloadHistoryStore.saveAttemptLedger(context, decision.updatedLedger)

        synchronized(lock) {
            queuePaused = decision.queuePaused
            pausedReason = decision.pausedReason
            pausedAt = if (decision.queuePaused || decision.pausedIds.isNotEmpty()) {
                pauseState?.pausedAt?.takeIf { it > 0L } ?: System.currentTimeMillis()
            } else 0L

            decision.interruptedId?.let { runningId ->
                catalogIndex[runningId]?.let { pkg ->
                    pkg.isInstalling = false
                    pkg.progressPercent = -1
                    val stage = "Interrupted — app was closed during install"
                    pkg.statusText = stage
                    val heartbeat = pending?.takeIf { it.heartbeatAt > 0L }?.let {
                        " Last heartbeat: ${it.runningPercent}% (${it.runningStage}), " +
                            "${it.childCount} child processes, ${it.availMemMb} MB free."
                    } ?: ""
                    pkg.lastErrorLog =
                        "The app process ended while ${pkg.name} was installing " +
                            "(system memory pressure or background restriction)." +
                            heartbeat +
                            " Tap Install to retry; package state is repaired first."
                    installStartTimes[pkg.id] =
                        pending?.runningStartedAt?.takeIf { it > 0L }
                            ?: System.currentTimeMillis()
                    recordHistory(
                        pkg, InstallPhase.FAILED,
                        stage = stage, errorLog = pkg.lastErrorLog
                    )
                    installStartTimes.remove(pkg.id)
                }
            }
            decision.pausedIds.forEach { id ->
                val pkg = catalogIndex[id] ?: return@forEach
                if (pausedPackages.any { it.id == id } ||
                    installQueue.any { it.id == id } || currentPackage?.id == id
                ) return@forEach
                pkg.isInstalling = true
                pkg.progressPercent = -1
                pkg.statusText = "Paused — waiting for you to resume"
                pausedPackages.addLast(pkg)
            }
            decision.resumeIds.forEach { id ->
                val pkg = catalogIndex[id] ?: return@forEach
                if (installQueue.any { it.id == id } ||
                    pausedPackages.any { it.id == id } || currentPackage?.id == id
                ) return@forEach
                pkg.isInstalling = true
                pkg.progressPercent = -1
                installQueue.addLast(pkg)
            }
            installQueue.forEachIndexed { index, pkg ->
                pkg.statusText = InstallQueueOps.queuedStatus(index + 1)
                publishQueued(pkg, index + 1)
            }
        }

        if (decision.interruptedId != null || decision.pausedIds.isNotEmpty() ||
            decision.resumeIds.isNotEmpty()
        ) {
            AnLixLog.write(
                context, "install", "WARN",
                "Queue restore: interrupted=${decision.interruptedId ?: "none"}, " +
                    "resume=${decision.resumeIds}, paused=${decision.pausedIds}, " +
                    "queuePaused=${decision.queuePaused}" +
                    (decision.pausedReason?.let { ", reason=$it" } ?: "")
            )
        }
        persistPendingQueue()
        publishSnapshot()
        if (decision.resumeIds.isNotEmpty() && !decision.queuePaused) {
            // Delay first: session restore and the first heavy install
            // must not compete for the same RAM right after relaunch.
            restoreResumeNotBeforeMs =
                System.currentTimeMillis() + decision.resumeDelayMs
            synchronized(lock) { isQueueProcessing = true }
            processNextInQueue()
        }
    }

    /** Explicit user Stop: cancel queued + running installs and uninstall. */
    fun cancelAll() {
        val runningId: String?
        synchronized(lock) {
            val queued = installQueue.toList() + pausedPackages.toList()
            installQueue.clear()
            pausedPackages.clear()
            queuePaused = false
            pausedReason = null
            pausedAt = 0L
            queued.forEach { pkg ->
                applyRevert(pkg)
                recordHistory(
                    pkg, InstallPhase.CANCELLED,
                    stage = InstallQueueOps.CANCELLED_STATUS, errorLog = null
                )
            }
            runningId = currentPackage?.id
        }
        runningId?.let { cancelInstall(it) }
        uninstallTarget?.id?.let { cancelUninstall(it) }
        persistPendingQueue()
        publishSnapshot()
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
                val target = installQueue.firstOrNull { it.id == packageId }
                    ?: pausedPackages.firstOrNull { it.id == packageId }
                    ?: return false
                InstallQueueOps.remove(installQueue, packageId)
                pausedPackages.removeAll { it.id == packageId }
                if (pausedPackages.isEmpty() && installQueue.isEmpty() && queuePaused) {
                    queuePaused = false
                    pausedReason = null
                    pausedAt = 0L
                }
                InstallQueueOps.renumber(installQueue).forEachIndexed { index, queuedPkg ->
                    publishQueued(queuedPkg, index + 1)
                }
                applyRevert(target)
                recordHistory(
                    target, InstallPhase.CANCELLED,
                    stage = InstallQueueOps.CANCELLED_STATUS, errorLog = null
                )
                publishSnapshot()
                null
            }
        }
        // Dispatched after the lock is released: the aborted coroutine re-enters
        // this same lock through processNextInQueue(), so waiting on it here would
        // deadlock.
        runningJob?.cancel()
        persistPendingQueue()
        return true
    }

    /**
     * Enqueues a package for installation. Executes immediately if queue is idle.
     */
    fun enqueueInstall(
        pkg: LinuxPackage,
        onStarted: (() -> Unit)? = null,
        onQueued: ((Int) -> Unit)? = null,
        force: Boolean = false
    ) {
        // Every caller of enqueueInstall is a manual user action (Libraries
        // Install, Downloads Retry). A manual retry resets the package's
        // interruption count and un-holds it if the guard had paused it.
        // Already-installed guard at the manager door (B2): a stale
        // Libraries card must not re-run a full install.
        if (!force && (pkg.isInstalled || pkg.id in installedIds)) {
            showToast("${pkg.name} is already installed.")
            return
        }
        DownloadHistoryStore.clearAttempt(context, pkg.id)
        var startedNow = false
        var queuePos = -1
        synchronized(lock) {
            // The mirror of enqueueUninstall's guard, checked under the same
            // lock that claims the uninstall slot: apt/dpkg take one writer,
            // and a check outside the lock races the uninstall claim.
            if (isUninstallRunning) {
                showToast("Please wait until active operations finish...")
                return
            }
            if (currentPackage?.id == pkg.id || installQueue.any { it.id == pkg.id }) {
                Log.d(TAG, "${pkg.name} is already queued or installing.")
                showToast("${pkg.name} is already queued or installing.")
                return
            }
            val heldPaused = pausedPackages.any { it.id == pkg.id }
            // Re-queueing a held package does not grow the waiting total.
            val waitingAfter = installQueue.size + pausedPackages.size -
                if (heldPaused) 1 else 0
            if (!PackageCompat.canEnqueueInstall(waitingAfter) &&
                (isQueueProcessing || currentPackage != null || queuePaused)
            ) {
                showToast("Install queue is full (${PackageCompat.MAX_QUEUED_INSTALLS} waiting). Let some finish first.")
                return
            }
            val wasPaused = pausedPackages.removeAll { it.id == pkg.id }
            if (wasPaused && pausedPackages.isEmpty() && installQueue.isEmpty()) {
                queuePaused = false
                pausedReason = null
                pausedAt = 0L
            }
            // Always enter through the queue so the pause gate, restore
            // delay, cooldown and heavy memory gate apply uniformly —
            // including to the first package on an idle queue.
            installQueue.addLast(pkg)
            pkg.isInstalling = true
            pkg.progressPercent = -1
            pkg.statusText = InstallQueueOps.queuedStatus(installQueue.size)
            publishQueued(pkg, installQueue.size)
            if (currentPackage == null && !isUninstallRunning) {
                isQueueProcessing = true
                processNextInQueue()
            }
            startedNow = currentPackage?.id == pkg.id
            queuePos = installQueue.indexOfFirst { it.id == pkg.id } + 1
            persistPendingQueueLocked()
            publishSnapshot()
        }
        if (startedNow) {
            onStarted?.invoke()
        } else if (queuePos > 0) {
            if (queuePaused) {
                showToast("Install queue is paused. Resume it in Downloads.")
            }
            onQueued?.invoke(queuePos)
        }
    }

    private fun executeInstall(pkg: LinuxPackage) {
        // Every package re-ensures its protection: the FGS may have been
        // stopped between queue items and the wake lock is time-boxed, so a
        // long queue must not run unprotected after the first item.
        acquireWakeLock()
        startLinuxServiceIfNeeded()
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

        // A failed reinstall must not erase the previously installed state:
        // only a verified success changes it, and the next catalog scan is
        // the arbiter if the installer damaged the old copy.
        val wasInstalled = pkg.isInstalled || pkg.id in installedIds
        val wasActivated = pkg.isActivated

        // Register the job before starting it: a fast completion (or a
        // cancel) must never race the map insertion.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val parser = PackageProgressParser(pkg.name)
            var lastUpdateMs = 0L
            var outcome = InstallPhase.FAILED
            // Explicit outcome text for history: never read back from the
            // mutable statusText, which a later stage may have overwritten
            // (a FAILED row must never say "Installation complete").
            var outcomeStage: String? = null
            var outcomeErrorLog: String? = null
            val plan = runCatching { governorPlan(pkg) }.getOrNull()
            var watchdog: Job? = null
            val peakChildProcesses = java.util.concurrent.atomic.AtomicInteger(0)
            val lowestAvailMemMb = java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE)

            fun failInstall(status: String, log: String, toast: String = status) {
                outcome = InstallPhase.FAILED
                outcomeStage = status
                outcomeErrorLog = log
                pkg.isInstalling = false
                pkg.isInstalled = wasInstalled
                pkg.isActivated = wasActivated
                pkg.progressPercent = -1
                pkg.statusText = status
                pkg.lastErrorLog = InstallLogFormat.preview(log, MAX_ERROR_LOG_CHARS)
                if (!wasInstalled) {
                    runCatching {
                        mutateInstalledIds(pkg.id, installed = false, viaAnLix = false) {
                            if (pkg.id == "miniconda") putBoolean("conda_active", false)
                        }
                    }
                }
                runCatching { emitProgress(pkg, isFailed = true) }
                runCatching { showToast(toast) }
            }

            try {
                // Memory gate: a heavy installer next to desktop/Jupyter/
                // sessions is what gets the whole app LMK-killed
                // mid-transaction. HEAVY/MEGA below the governor threshold
                // pauses the queue (processNextInQueue normally catches
                // this before starting; this is the second line of defence)
                // instead of the old warn-and-continue. LIGHT only warns.
                run {
                    val freeMb = availMemMb()
                    if (plan != null && plan.heavyClass != HeavyClass.LIGHT &&
                        freeMb in 0 until plan.minAvailMemMb
                    ) {
                        AnLixLog.write(
                            context, "install", "WARN",
                            "${pkg.id} held by memory gate: ${freeMb}MB free, " +
                                "needs ${plan.minAvailMemMb}MB (${plan.heavyClass})"
                        )
                        // Put it back at the head and pause; not a failure,
                        // so no FAILED history row is recorded for it.
                        outcome = InstallPhase.QUEUED
                        outcomeStage = "Paused — low memory"
                        synchronized(lock) {
                            if (currentPackage?.id == pkg.id) currentPackage = null
                            if (installQueue.none { it.id == pkg.id }) {
                                installQueue.addFirst(pkg)
                            }
                            pkg.isInstalling = true
                            pkg.progressPercent = -1
                            pkg.statusText = "Paused — low memory"
                        }
                        pauseQueue(
                            "Only $freeMb MB memory is free; ${pkg.name} needs about " +
                                "${plan.minAvailMemMb} MB free to install safely. " +
                                "Close sessions or the desktop, then tap Resume."
                        )
                        showToast("Install queue paused: low memory (${freeMb} MB free).")
                        return@launch
                    }
                    if (isLowMemory() || freeMb in 0 until 600) {
                        AnLixLog.write(
                            context, "install", "WARN",
                            "${pkg.id} starting under memory pressure: ${freeMb}MB available"
                        )
                        showToast(
                            "Low memory (${freeMb} MB free). Close desktop/sessions " +
                                "if ${pkg.name} fails."
                        )
                    }
                }

                // Storage preflight: an apt transaction that runs out of
                // space mid-unpack leaves dpkg half-configured.
                val freeBytes = runCatching {
                    StatFs(context.filesDir.absolutePath).availableBytes
                }.getOrNull()
                if (freeBytes != null) {
                    val freeMb = freeBytes / (1024 * 1024)
                    val requiredBytes = plan?.minFreeBytes
                        ?: PackageCompat.STORAGE_STOP_BYTES
                    when (PackageCompat.storageDecision(freeBytes, requiredBytes)) {
                        PackageCompat.StorageDecision.STOP_TOO_LOW -> {
                            failInstall(
                                "Not enough free storage (${freeMb} MB free)",
                                "Install stopped before starting: only ${freeMb} MB free; " +
                                    "${pkg.name} needs about ${requiredBytes / (1024 * 1024)} MB. " +
                                    "Free space and retry."
                            )
                            return@launch
                        }
                        PackageCompat.StorageDecision.WARN_LOW -> {
                            pkg.statusText = "Low storage (${freeMb} MB free), continuing..."
                            showToast("Low storage: ${freeMb} MB free. ${pkg.name} may fail if it needs more.")
                            emitProgress(pkg)
                        }
                        PackageCompat.StorageDecision.OK -> Unit
                    }
                }

                // Priority 1: Immediately cancel any background essential tools install to avoid APT lock contention
                runtime.cancelEssentialToolsInstall()

                // Priority 2: repair half-configured packages — but only while
                // nothing is actually running. Lock files are never deleted;
                // DPkg::Lock::Timeout makes this install wait for a live apt.
                runtime.cleanupAptLocks()
                if (!runtime.isAptBusy()) {
                    runtime.runCommand(
                        "sudo dpkg --configure -a --force-confold 2>&1 | tail -10 || true",
                        timeoutSeconds = 180L,
                        repairAptOnFailure = false
                    )
                }

                // Priority 3: ensure pip.conf allows break-system-packages
                // WITHOUT overwriting it (chain3: the runtime also writes
                // prefer-binary/no-compile there; clobbering the file on
                // every install made the two writers fight). Also prevent
                // service auto-start during apt operations. One round-trip.
                runtime.runCommand(
                    "sudo mkdir -p /etc /usr/sbin; " +
                        "sudo touch /etc/pip.conf; " +
                        "grep -qs '^break-system-packages' /etc/pip.conf || " +
                        "(grep -qs '^\\[global\\]' /etc/pip.conf && sudo sed -i '/^\\[global\\]/a break-system-packages = true' /etc/pip.conf || " +
                        "printf '[global]\\nbreak-system-packages = true\\n' | sudo tee -a /etc/pip.conf >/dev/null); " +
                        "printf '%s\\n' '#!/bin/sh' 'exit 101' | sudo tee /usr/sbin/policy-rc.d >/dev/null 2>&1; " +
                        "sudo chmod +x /usr/sbin/policy-rc.d 2>/dev/null || true"
                )

                AnLixLog.write(
                    context, "install", "INFO",
                    "${pkg.id} starting; child processes=${runtime.childProcessCount()}" +
                        (plan?.let {
                            ", class=${it.heavyClass}, est=${it.estimatedMb}MB, " +
                                "minFreeMem=${it.minAvailMemMb}MB, cooldown=${it.cooldownMs}ms"
                        } ?: "")
                )
                // Watchdog: sample child processes + free memory while the
                // installer runs, persist a throttled heartbeat (the last
                // sample before an LMK kill is the crash evidence), and log
                // peaks at the end.
                watchdog = scope.launch {
                    while (isActive) {
                        delay(10_000L)
                        val children = runCatching { runtime.childProcessCount() }
                            .getOrDefault(-1)
                        val freeMb = availMemMb()
                        peakChildProcesses.accumulateAndGet(children) { a, b -> maxOf(a, b) }
                        if (freeMb >= 0) {
                            lowestAvailMemMb.accumulateAndGet(freeMb) { a, b -> minOf(a, b) }
                        }
                        DownloadHistoryStore.updatePendingHeartbeat(
                            context, pkg.id, pkg.progressPercent, pkg.statusText,
                            children, freeMb
                        )
                        if (plan != null && plan.heavyClass != HeavyClass.LIGHT &&
                            freeMb in 0 until plan.minAvailMemMb / 2
                        ) {
                            AnLixLog.write(
                                context, "install", "WARN",
                                "${pkg.id} watchdog: ${freeMb}MB free, " +
                                    "$children child processes, ${pkg.progressPercent}%"
                            )
                        }
                    }
                }
                val effectiveCommand = PackageRepository.getEffectiveInstallCommand(pkg)
                Log.d(TAG, "Starting install command for ${pkg.id}: ${effectiveCommand.take(80)}...")
                // Guest-visible live log (~/anlix-logs/install.log): header
                // now, every output line as it arrives, terminal record in
                // recordHistory. All fail-open; install never waits on it
                // beyond one small append per cleaned line.
                GuestLogMirror.appendInstallBlock(
                    context,
                    GuestLogMirror.installHeader("install", pkg.id, pkg.name, effectiveCommand)
                )
                val result = runtime.runCommand(effectiveCommand, timeoutSeconds = INSTALL_TIMEOUT_SECONDS) { line ->
                    GuestLogMirror.appendInstallLine(context, pkg.id, line)
                    val parsed = parser.parseLine(line)
                    val now = System.currentTimeMillis()
                    if (now - lastUpdateMs > 500 || parsed.percent >= 100) {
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

                if (result.first == -3 || cancelledIds.contains(pkg.id)) {
                    outcome = InstallPhase.CANCELLED
                    outcomeStage = InstallQueueOps.CANCELLED_STATUS
                    outcomeErrorLog = null
                    applyCancelOutcome(pkg, wasInstalled)
                    showToast("${pkg.name} installation cancelled.")
                    return@launch
                }

                // Spawn failure is its own error: the installer never ran, so
                // a post-check could only re-report the previous state.
                if (result.first == -1) {
                    AnLixLog.write(context, "install", "ERROR", "${pkg.id} installer could not start: ${result.second}")
                    failInstall(
                        failureStatusText("Install", result.first, failureReason(result.second)),
                        "Installer could not start.\nCommand: $effectiveCommand\nOutput:\n${InstallLogFormat.text(result.second)}"
                    )
                    return@launch
                }

                // Post-check runs even after a timeout (-2): the installer may
                // have finished the work before the deadline killed it. But
                // success still requires installer exit 0 AND check pass.
                val checkExit: Int
                val checkOutput: String
                if (pkg.id == "miniconda") {
                    val detected = runtime.isCondaInstalled() || runtime.runCommand(
                        "[ -x /home/ubuntu/miniforge3/bin/conda ] || [ -x /home/ubuntu/miniconda3/bin/conda ] || [ -x /home/ubuntu/anaconda3/bin/conda ] || [ -x /root/miniconda3/bin/conda ] || [ -x /root/miniforge3/bin/conda ] || [ -x /root/anaconda3/bin/conda ] || [ -x /opt/conda/bin/conda ]",
                        timeoutSeconds = CHECK_TIMEOUT_SECONDS
                    ).first == 0
                    checkExit = if (detected) 0 else 1
                    checkOutput = if (detected) "conda binary found" else "conda binary not found"
                } else {
                    val checkResult = runtime.runCommand(
                        pkg.runtimeCheckCommand,
                        timeoutSeconds = CHECK_TIMEOUT_SECONDS
                    )
                    checkExit = checkResult.first
                    checkOutput = checkResult.second
                }

                when (PackageCompat.installGate(result.first, checkExit)) {
                    PackageCompat.InstallGate.SUCCESS -> {
                        outcome = InstallPhase.DONE
                        outcomeErrorLog = null
                        pkg.isInstalling = false
                        pkg.isInstalled = true
                        pkg.progressPercent = 100
                        pkg.lastErrorLog = null
                        if (pkg.id == "miniconda") {
                            pkg.isActivated = true
                            pkg.statusText = "Active & Ready (base)"
                            outcomeStage = pkg.statusText
                            mutateInstalledIds(pkg.id, installed = true, viaAnLix = true) {
                                putBoolean("conda_active", true)
                            }
                            emitProgress(pkg)
                            showToast("Miniconda3 installed and activated successfully! (base) is active.")
                            scope.launch {
                                runCatching { runtime.configureCondaEnvironment() }
                                    .onFailure {
                                        AnLixLog.write(
                                            context, "install", "ERROR",
                                            "conda configure failed: ${it.message}"
                                        )
                                    }
                            }
                        } else {
                            pkg.statusText = "Installed and ready"
                            outcomeStage = pkg.statusText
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
                            showToast("${pkg.name} installed successfully.")
                        }
                    }
                    PackageCompat.InstallGate.INSTALLER_FAILED_BUT_PRESENT -> {
                        // Present but not proven: do not claim success on a
                        // failed/timed-out installer.
                        AnLixLog.write(
                            context, "install", "ERROR",
                            "${pkg.id} installer exit ${result.first} but check passed"
                        )
                        failInstall(
                            failureStatusText("Install", result.first, failureReason(result.second)) +
                                " (package check passes; reinstall to verify)",
                            "Install command exited with code ${result.first} although the package check passes.\n" +
                                "Command: $effectiveCommand\nOutput:\n${InstallLogFormat.text(result.second)}\n\n" +
                                "Package check output:\n${InstallLogFormat.text(checkOutput)}",
                            "${pkg.name} installer did not finish cleanly (exit ${result.first}); not marked installed."
                        )
                    }
                    else -> {
                        val checkReason = failureReason(checkOutput) ?: failureReason(result.second)
                        AnLixLog.write(
                            context, "install", "ERROR",
                            "${pkg.id} install gate failed (installer ${result.first}, check $checkExit)"
                        )
                        failInstall(
                            if (result.first == 0) {
                                if (checkReason.isNullOrBlank()) "Install completed, check failed"
                                else "Check failed: $checkReason"
                            } else {
                                failureStatusText("Install", result.first, failureReason(result.second))
                            },
                            "Install command exited with code ${result.first}.\nCommand: $effectiveCommand\n" +
                                "Output:\n${InstallLogFormat.text(result.second)}\n\n" +
                                "Package check exited with code $checkExit.\nCommand: ${pkg.runtimeCheckCommand}\n" +
                                "Output:\n${InstallLogFormat.text(checkOutput)}",
                            "Failed to install ${pkg.name}."
                        )
                    }
                }
            } catch (ce: CancellationException) {
                Log.i(TAG, "Install cancelled by user: ${pkg.name}")
                outcome = InstallPhase.CANCELLED
                outcomeStage = InstallQueueOps.CANCELLED_STATUS
                outcomeErrorLog = null
                applyCancelOutcome(pkg, wasInstalled)
                throw ce
            } catch (e: Throwable) {
                // Throwable, not Exception: an OutOfMemoryError during a
                // heavy npm/pip install previously bypassed this handler,
                // left a "Starting installation..." FAILED row, and the
                // uncaught error killed the process.
                if (e is CancellationException) throw e
                Log.e(TAG, "Exception during install of ${pkg.name}: ${e.message}", e)
                runCatching {
                    AnLixLog.write(context, "install", "ERROR", "${pkg.id} threw ${e.javaClass.simpleName}: ${e.message}")
                }
                val oom = e is OutOfMemoryError
                runCatching {
                    failInstall(
                        if (oom) "Install failed: out of memory — close sessions/desktop and retry"
                        else "Error: ${e.message}",
                        "Exception during install:\n${e.stackTraceToString().take(8000)}",
                        "Error installing ${pkg.name}: ${e.message}"
                    )
                }
                if (outcomeStage == null) {
                    outcome = InstallPhase.FAILED
                    outcomeStage = if (oom) "Install failed: out of memory" else "Install failed"
                    outcomeErrorLog = e.message
                }
            } finally {
                watchdog?.cancel()
                if (peakChildProcesses.get() > 0 ||
                    lowestAvailMemMb.get() != Long.MAX_VALUE
                ) {
                    AnLixLog.write(
                        context, "install", "INFO",
                        "${pkg.id} watchdog peaks: ${peakChildProcesses.get()} child " +
                            "processes, lowest free memory " +
                            (if (lowestAvailMemMb.get() == Long.MAX_VALUE) "unknown"
                            else "${lowestAvailMemMb.get()}MB") +
                            ", outcome=$outcome"
                    )
                }
                installJobs.remove(pkg.id, coroutineContext[Job])
                synchronized(lock) {
                    if (currentPackage?.id == pkg.id) currentPackage = null
                }
                // QUEUED means the memory gate held it before it ran: it is
                // back in the queue, not a terminal outcome.
                if (outcome != InstallPhase.QUEUED) {
                    runCatching {
                        recordHistory(
                            pkg, outcome,
                            stage = outcomeStage, errorLog = outcomeErrorLog
                        )
                    }
                }
                if (outcome == InstallPhase.DONE) {
                    runCatching { DownloadHistoryStore.clearAttempt(context, pkg.id) }
                }
                // Let memory settle after a heavy install before the next
                // one starts; processNextInQueue enforces the wait.
                if (plan != null && plan.heavyClass != HeavyClass.LIGHT &&
                    outcome != InstallPhase.QUEUED && plan.cooldownMs > 0
                ) {
                    cooldownUntilMs = System.currentTimeMillis() + plan.cooldownMs
                }
                installStartTimes.remove(pkg.id)
                runCatching { processNextInQueue() }
                    .onFailure {
                        synchronized(lock) {
                            isQueueProcessing = false
                            currentPackage = null
                        }
                        runCatching { releaseWakeLock() }
                        runCatching { publishSnapshot() }
                    }
                runCatching { persistPendingQueue() }
            }
        }
        installJobs[pkg.id] = job
        job.invokeOnCompletion { cause ->
            // A job cancelled before its body ever ran never reaches the
            // finally that advances the queue; without this the queue wedges
            // with isQueueProcessing stuck true.
            if (cause is CancellationException && installJobs.remove(pkg.id, job)) {
                synchronized(lock) {
                    if (currentPackage?.id == pkg.id) currentPackage = null
                }
                applyCancelOutcome(pkg)
                runCatching {
                    recordHistory(
                        pkg, InstallPhase.CANCELLED,
                        stage = InstallQueueOps.CANCELLED_STATUS, errorLog = null
                    )
                }
                installStartTimes.remove(pkg.id)
                processNextInQueue()
                persistPendingQueue()
            }
        }
        job.start()
    }

    /**
     * Starts the next queued install if every gate allows it: whole-queue
     * pause, restore delay, heavy cooldown, and the governor memory gate.
     * A gate that is only time-based schedules a retry; the memory gate
     * pauses the queue with a reason instead of warn-and-continue.
     */
    private fun processNextInQueue() {
        synchronized(lock) {
            if (currentPackage != null || isUninstallRunning) return
            if (installQueue.isEmpty()) {
                isQueueProcessing = false
                releaseWakeLock()
                AnLixApp.notifyScreenKeepOnChanged()
                updateServiceNotification(null)
                persistPendingQueueLocked()
                publishSnapshot()
                return
            }
            if (queuePaused) {
                isQueueProcessing = false
                releaseWakeLock()
                persistPendingQueueLocked()
                publishSnapshot()
                return
            }
            // Governor ordering for waiting packages only; the running
            // install is never reordered. Stable for ids it does not know.
            val orderedIds = runCatching {
                InstallGovernor.orderQueue(installQueue.map { it.id })
            }.getOrNull()
            if (orderedIds != null && orderedIds.size == installQueue.size &&
                orderedIds.toSet() == installQueue.map { it.id }.toSet()
            ) {
                val byId = installQueue.associateBy { it.id }
                val reordered = orderedIds.mapNotNull { byId[it] }
                if (reordered != installQueue.toList()) {
                    installQueue.clear()
                    installQueue.addAll(reordered)
                }
            }
            val now = System.currentTimeMillis()
            val waitUntil = maxOf(restoreResumeNotBeforeMs, cooldownUntilMs)
            if (now < waitUntil) {
                isQueueProcessing = true
                installQueue.forEachIndexed { index, queuedPkg ->
                    queuedPkg.statusText = InstallQueueOps.queuedStatus(index + 1)
                    publishQueued(queuedPkg, index + 1)
                }
                scheduleGateRetry(waitUntil - now)
                publishSnapshot()
                return
            }
            val nextPkg = installQueue.first()
            val plan = runCatching { governorPlan(nextPkg) }.getOrNull()
            if (plan != null && plan.heavyClass != HeavyClass.LIGHT) {
                val freeMb = availMemMb()
                if (freeMb in 0 until plan.minAvailMemMb) {
                    // Hard gate: starting a heavy installer into low memory
                    // is what gets the whole app killed mid-transaction.
                    isQueueProcessing = false
                    releaseWakeLock()
                    val reason = "Only $freeMb MB memory is free; ${nextPkg.name} " +
                        "needs about ${plan.minAvailMemMb} MB free to install safely. " +
                        "Close sessions or the desktop, then tap Resume."
                    // pauseQueue persists + publishes; lock is reentrant.
                    pauseQueue(reason)
                    showToast("Install queue paused: low memory (${freeMb} MB free).")
                    return
                }
            }
            installQueue.removeFirst()
            installQueue.forEachIndexed { index, queuedPkg ->
                queuedPkg.statusText = InstallQueueOps.queuedStatus(index + 1)
                publishQueued(queuedPkg, index + 1)
            }
            isQueueProcessing = true
            currentPackage = nextPkg
            persistPendingQueueLocked()
            executeInstall(nextPkg)
        }
    }

    /** One pending gate retry at a time; re-checks every gate when it fires. */
    private fun scheduleGateRetry(delayMs: Long) {
        if (gateRetryJob?.isActive == true) return
        gateRetryJob = scope.launch {
            delay(delayMs.coerceAtLeast(250L))
            processNextInQueue()
        }
    }

    /**
     * Aborts the uninstall running right now, if it is for [packageId].
     * The package keeps its installed state; a half-finished purge is
     * reported as cancelled, never as removed.
     */
    fun cancelUninstall(packageId: String): Boolean {
        val job: Job? = synchronized(lock) {
            if (!isUninstallRunning || uninstallTarget?.id != packageId) return false
            uninstallCancelled = true
            uninstallJob
        }
        job?.cancel()
        return true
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
        if (PackageCompat.isSharedToolchain(pkg.id)) {
            showToast("Warning: ${pkg.name} is a shared toolchain; other installed packages may stop working without it.")
        }
        val claimed = synchronized(lock) {
            // Paused queue counts too (B3): uninstalling under a held queue
            // lets Resume restart installs into the uninstall's dpkg work.
            if (isUninstallRunning || isQueueProcessing || currentPackage != null ||
                queuePaused || pausedPackages.isNotEmpty() || installQueue.isNotEmpty()
            ) {
                false
            } else {
                isUninstallRunning = true
                uninstallTarget = pkg
                uninstallCancelled = false
                uninstallStartedAt = System.currentTimeMillis()
                true
            }
        }
        if (!claimed) {
            showToast("Please wait until active operations finish...")
            onFinished?.invoke(false)
            return
        }
        val finishedOnce = AtomicBoolean(false)
        val finish: (Boolean) -> Unit = { ok ->
            if (finishedOnce.compareAndSet(false, true)) onFinished?.invoke(ok)
        }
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

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val parser = PackageProgressParser(pkg.name)
            var lastUpdateMs = 0L

            fun failUninstall(status: String, log: String, toast: String) {
                pkg.isInstalled = true
                pkg.isUninstalling = false
                pkg.progressPercent = -1
                pkg.statusText = status
                pkg.lastErrorLog = InstallLogFormat.preview(log, MAX_ERROR_LOG_CHARS)
                recordHistory(
                    pkg, InstallPhase.FAILED, InstallOperation.UNINSTALL,
                    stage = status, errorLog = log
                )
                emitProgress(pkg, isFailed = true, isUninstalling = false)
                showToast(toast)
                finish(false)
            }

            try {
                runtime.cleanupAptLocks()
                if (pkg.id != "jupyterlab" && pkg.id != "miniconda") {
                    runtime.runCommand(
                        "sudo dpkg --configure -a 2>/dev/null || true",
                        timeoutSeconds = 120L
                    )
                }

                val uninstallCmd = PackageRepository.getUninstallCommand(pkg)
                Log.d(TAG, "Executing uninstall: $uninstallCmd")
                GuestLogMirror.appendInstallBlock(
                    context,
                    GuestLogMirror.installHeader("uninstall", pkg.id, pkg.name, uninstallCmd)
                )

                val result = runtime.runCommand(uninstallCmd, timeoutSeconds = UNINSTALL_TIMEOUT_SECONDS) { line ->
                    GuestLogMirror.appendInstallLine(context, pkg.id, line)
                    val parsed = parser.parseLine(line)
                    val now = System.currentTimeMillis()
                    if (now - lastUpdateMs > 500) {
                        lastUpdateMs = now
                        pkg.progressPercent = parsed.percent
                        pkg.statusText = if (parsed.percent > 0) "Purging... (${parsed.percent}%)" else "Removing files..."
                        emitProgress(pkg, isUninstalling = true)
                    }
                }

                if (result.first == -3 || uninstallCancelled) {
                    pkg.isInstalled = true
                    pkg.isUninstalling = false
                    pkg.progressPercent = -1
                    pkg.statusText = InstallQueueOps.CANCELLED_STATUS
                    pkg.lastErrorLog = null
                    recordHistory(
                        pkg, InstallPhase.CANCELLED, InstallOperation.UNINSTALL,
                        stage = InstallQueueOps.CANCELLED_STATUS, errorLog = null
                    )
                    emitProgress(pkg, isUninstalling = false)
                    showToast("${pkg.name} uninstall cancelled.")
                    finish(false)
                    return@launch
                }

                // Spawn failure is distinct: nothing ran, nothing was removed.
                if (result.first == -1) {
                    AnLixLog.write(context, "install", "ERROR", "${pkg.id} uninstall could not start: ${result.second}")
                    failUninstall(
                        failureStatusText("Uninstall", result.first, failureReason(result.second)),
                        "Uninstall could not start.\nCommand: $uninstallCmd\nOutput:\n${InstallLogFormat.text(result.second)}",
                        "Failed to uninstall ${pkg.name}: could not start."
                    )
                    return@launch
                }

                val checkResult = runtime.runCommand(
                    pkg.runtimeCheckCommand,
                    timeoutSeconds = CHECK_TIMEOUT_SECONDS
                )
                // Success requires purge exit 0 AND the check no longer
                // finding the package. A check that timed out or never
                // spawned (sentinel) proves nothing.
                when (PackageCompat.uninstallGate(result.first, checkResult.first)) {
                    PackageCompat.UninstallGate.SUCCESS -> {
                        // Host-side conda purge only once removal is proven:
                        // purging first destroys the installation even when
                        // the uninstall then fails or is abandoned.
                        if (pkg.id == "miniconda") {
                            runtime.purgeCondaFromHost()
                        }
                        pkg.isInstalled = false
                        pkg.isUninstalling = false
                        pkg.progressPercent = -1
                        pkg.statusText = "Ready to install"
                        pkg.lastErrorLog = null
                        if (pkg.id == "miniconda") pkg.isActivated = false
                        mutateInstalledIds(pkg.id, installed = false, viaAnLix = false) {
                            if (pkg.id == "miniconda") putBoolean("conda_active", false)
                        }
                        recordHistory(
                            pkg, InstallPhase.DONE, InstallOperation.UNINSTALL,
                            stage = "Uninstalled and cleaned", errorLog = null
                        )
                        emitProgress(pkg, isUninstalling = false)
                        showToast("${pkg.name} uninstalled and cleaned successfully.")
                        finish(true)
                    }
                    else -> {
                        val reason = failureReason(result.second)
                        AnLixLog.write(
                            context, "install", "ERROR",
                            "${pkg.id} uninstall gate failed (purge ${result.first}, check ${checkResult.first}): ${reason ?: "no output"}"
                        )
                        val status = when (PackageCompat.uninstallGate(result.first, checkResult.first)) {
                            PackageCompat.UninstallGate.STILL_PRESENT ->
                                "Uninstall reported success but package is still present"
                            PackageCompat.UninstallGate.PURGE_FAILED_BUT_ABSENT ->
                                failureStatusText("Uninstall", result.first, reason) +
                                    " (package no longer found; retry to finish cleanup)"
                            PackageCompat.UninstallGate.CHECK_INCONCLUSIVE ->
                                "Uninstall check could not run (exit ${checkResult.first}); package state unknown"
                            else -> failureStatusText("Uninstall", result.first, reason)
                        }
                        failUninstall(
                            status,
                            "Uninstall command exited with code ${result.first}; package check exited with code ${checkResult.first}.\n" +
                                "Command: $uninstallCmd\nOutput:\n${InstallLogFormat.text(result.second)}\n\n" +
                                "Check output:\n${InstallLogFormat.text(checkResult.second)}",
                            "Failed to uninstall ${pkg.name}."
                        )
                    }
                }
            } catch (ce: CancellationException) {
                Log.i(TAG, "Uninstall cancelled by user: ${pkg.name}")
                pkg.isInstalled = true
                pkg.isUninstalling = false
                pkg.progressPercent = -1
                pkg.statusText = InstallQueueOps.CANCELLED_STATUS
                pkg.lastErrorLog = null
                recordHistory(
                    pkg, InstallPhase.CANCELLED, InstallOperation.UNINSTALL,
                    stage = InstallQueueOps.CANCELLED_STATUS, errorLog = null
                )
                emitProgress(pkg, isUninstalling = false)
                showToast("${pkg.name} uninstall cancelled.")
                finish(false)
                throw ce
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                Log.e(TAG, "Uninstall failed for ${pkg.id}: ${e.message}", e)
                runCatching {
                    AnLixLog.write(context, "install", "ERROR", "${pkg.id} uninstall threw ${e.javaClass.simpleName}: ${e.message}")
                }
                runCatching {
                    failUninstall(
                        "Uninstall error: ${e.message}",
                        "Exception during uninstall:\n${e.stackTraceToString().take(8000)}",
                        "Failed to uninstall ${pkg.name}: ${e.message}"
                    )
                }
            } finally {
                synchronized(lock) {
                    isUninstallRunning = false
                    uninstallTarget = null
                    uninstallJob = null
                    uninstallCancelled = false
                }
                uninstallStartedAt = 0L
                runCatching { releaseWakeLock() }
                runCatching { updateServiceNotification(null) }
                runCatching { publishSnapshot() }
                // A queue resumed/queued while the uninstall ran starts now
                // (processNextInQueue re-checks pause/memory gates).
                if (synchronized(lock) { installQueue.isNotEmpty() } && !queuePaused) {
                    synchronized(lock) { isQueueProcessing = true }
                    runCatching { processNextInQueue() }
                }
            }
        }
        synchronized(lock) { uninstallJob = job }
        job.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                val wedged = synchronized(lock) {
                    if (isUninstallRunning && uninstallJob === job) {
                        isUninstallRunning = false
                        uninstallTarget = null
                        uninstallJob = null
                        uninstallCancelled = false
                        true
                    } else false
                }
                if (wedged) {
                    pkg.isInstalled = true
                    pkg.isUninstalling = false
                    pkg.progressPercent = -1
                    pkg.statusText = InstallQueueOps.CANCELLED_STATUS
                    runCatching {
                        recordHistory(
                            pkg, InstallPhase.CANCELLED, InstallOperation.UNINSTALL,
                            stage = InstallQueueOps.CANCELLED_STATUS, errorLog = null
                        )
                    }
                    releaseWakeLock()
                    updateServiceNotification(null)
                    publishSnapshot()
                    finish(false)
                }
            }
        }
        job.start()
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

    /** A user cancel is not a failure: no error log, previous installed state kept. */
    private fun applyCancelOutcome(pkg: LinuxPackage, wasInstalled: Boolean = pkg.isInstalled) {
        cancelledIds.remove(pkg.id)
        pkg.isInstalling = false
        pkg.isInstalled = wasInstalled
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
    private fun failureReason(log: String): String? = runCatching {
        val lines = InstallLogFormat.lines(log).filter { !it.startsWith("[AnLix]") }
        val reason = lines.lastOrNull { line ->
            ERROR_PREFIXES.any { line.startsWith(it) } ||
                ERROR_KEYWORDS.any { line.contains(it, ignoreCase = true) }
        }
            ?: lines.lastOrNull { !PROGRESS_FRAME.containsMatchIn(it) }
            ?: lines.lastOrNull()
        reason?.take(80)
    }.getOrNull()

    /**
     * Records a terminal outcome. [stage]/[errorLog] are explicit so the
     * row never inherits stale mutable status text; when omitted they fall
     * back to the package fields, and the stage is always sanitized
     * against the phase (FAILED never reads "Installation complete").
     */
    private fun recordHistory(
        pkg: LinuxPackage,
        phase: InstallPhase,
        operation: InstallOperation = InstallOperation.INSTALL,
        stage: String? = null,
        errorLog: String? = null
    ) {
        // Before the history save below: legacy migration copies persisted
        // history, so it must run before this record joins it, or the
        // terminal mirror append would duplicate the migrated copy.
        GuestLogMirror.prepare(context)
        val operationStartedAt = if (operation == InstallOperation.UNINSTALL) {
            uninstallStartedAt.takeIf { it > 0L }
        } else null
        val entry = QueueEntry(
            packageId = pkg.id,
            name = pkg.name,
            phase = phase,
            percent = if (phase == InstallPhase.DONE) 100 else pkg.progressPercent,
            stage = InstallQueueOps.sanitizedHistoryStage(
                phase.name, stage ?: pkg.statusText, operation.name
            ),
            queuePosition = 0,
            startedAt = installStartTimes[pkg.id] ?: operationStartedAt
                ?: System.currentTimeMillis(),
            finishedAt = System.currentTimeMillis(),
            errorLog = (errorLog ?: pkg.lastErrorLog)?.takeIf { it.isNotBlank() }?.let {
                runCatching { InstallLogFormat.preview(it, MAX_ERROR_LOG_CHARS) }
                    .getOrElse { _ -> it.take(MAX_ERROR_LOG_CHARS) }
            } ?: if (phase == InstallPhase.FAILED) {
                "Install failed but no installer output was captured. " +
                    "Stage: ${stage ?: pkg.statusText}. " +
                    "Retry; if it fails again, share logs from Downloads."
            } else null,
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
        GuestLogMirror.appendInstallBlock(
            context,
            GuestLogMirror.terminalRecord(
                operation = entry.operation.name,
                packageId = entry.packageId,
                packageName = entry.name,
                phase = entry.phase.name,
                stage = entry.stage,
                errorLog = entry.errorLog
            )
        )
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
        synchronized(installedIdsLock) {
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
        }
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
        synchronized(installedIdsLock) {
            installedIds = getCachedInstalledIds(statePrefs)
        }
        publishSnapshot()
        if (!runtime.isReady()) return
        // mutateInstalledIds keeps the set current while an operation runs, and a
        // batch check should not compete with apt for the guest's attention.
        if (isAnyInstallInProgress()) return
        val scanStartedAt = System.currentTimeMillis()
        if (!catalogScanInFlight.compareAndSet(false, true)) return
        scope.launch {
            try {
                // TTL alone hid external (terminal/Bridge) installs for up
                // to 15 minutes; a changed guest fingerprint rescans now.
                val fingerprint = com.anlix.shell.model.HostInstalledChecker
                    .fingerprint(runtime.rootfsDir)
                val fresh = scanStartedAt -
                    statePrefs.getLong("last_catalog_scan_at", 0L) < CATALOG_SCAN_TTL_MS
                if (fresh &&
                    statePrefs.getString("catalog_scan_fingerprint", null) == fingerprint
                ) {
                    return@launch
                }
                // Host-side scan: the old guest batch script spawned a PRoot
                // process tree just to answer "what is installed", competing
                // with the very installs it was reporting on.
                val scanResult = com.anlix.shell.model.HostInstalledChecker
                    .scan(runtime.rootfsDir, catalogIndex.values.toList())
                if (!scanResult.rootfsPresent) return@launch
                val scanned = scanResult.installedIds(installedIds)
                val supersededByOtherScan =
                    statePrefs.getLong("last_catalog_scan_at", 0L) > scanStartedAt
                if (!supersededByOtherScan) {
                    synchronized(installedIdsLock) {
                        if (installedIdsMutatedAt <= scanStartedAt) {
                            installedIds = scanned
                            statePrefs.edit()
                                .putStringSet("installed_ids", installedIds)
                                .putString("catalog_scan_fingerprint", fingerprint)
                                .putLong("last_catalog_scan_at", scanStartedAt)
                                .apply()
                        }
                    }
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

    @Volatile
    private var lastSnapshotPublishMs: Long = 0L

    /**
     * Progress ticks arrive several times a second; rebuilding the whole
     * queue snapshot (and re-rendering every queue row) on each one is main
     * -thread and GC pressure exactly when the guest is busiest. State
     * changes still publish immediately via publishSnapshot().
     */
    private fun publishSnapshotThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastSnapshotPublishMs < 1000L) return
        lastSnapshotPublishMs = now
        publishSnapshot()
    }

    private fun publishSnapshot() {
        lastSnapshotPublishMs = System.currentTimeMillis()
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
                // Held packages stay visible in Installing, after the
                // waiting queue, so the paused banner has rows to act on.
                queued = (installQueue.toList() + pausedPackages.toList())
                    .mapIndexed { index, pkg ->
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
                installed = buildInstalledRows(),
                queuePaused = queuePaused,
                pausedReason = pausedReason,
                pausedPackageIds = pausedPackages.map { it.id } +
                    if (queuePaused) installQueue.map { it.id } else emptyList(),
                pausedAt = pausedAt
            )
        }
        _queueSnapshot.value = snapshot
    }

    /** Keeps activeStates from growing forever across a long session. */
    private fun pruneActiveStates(keepId: String) {
        if (activeStates.size <= 64) return
        val iterator = activeStates.entries.iterator()
        while (iterator.hasNext() && activeStates.size > 64) {
            val entry = iterator.next()
            val update = entry.value
            if (entry.key != keepId && !update.isInstalling && !update.isUninstalling && !update.isQueued) {
                iterator.remove()
            }
        }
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
        if (update.isInstalling || update.isUninstalling || update.isQueued) {
            activeStates[pkg.id] = update
            pruneActiveStates(pkg.id)
        } else {
            // Terminal state: keeping it would let a later onResume replay
            // stale state over a fresher scan.
            activeStates.remove(pkg.id)
        }
        _progressEvents.tryEmit(update)
        publishSnapshotThrottled()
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
        runCatching { showToastUnsafe(msg) }
    }

    private fun showToastUnsafe(msg: String) {
        CoroutineScope(Dispatchers.Main).launch {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun getCachedInstalledIds(prefs: SharedPreferences): MutableSet<String> {
        val raw = prefs.getStringSet("installed_ids", null) ?: emptySet()
        return HashSet(raw)
    }
}
