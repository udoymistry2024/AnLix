package com.anlix.shell.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.anlix.shell.R
import com.anlix.shell.terminal.SessionRepository
import com.anlix.shell.terminal.TerminalManager
import com.anlix.shell.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service that keeps Ubuntu sessions alive in the background.
 *
 * Features:
 * - Holds a PARTIAL_WAKE_LOCK only while sessions are actually busy; the lock
 *   is released after [WAKE_LOCK_IDLE_TIMEOUT_MS] without activity
 * - Shows persistent notification with session count
 * - Survives app minimize / task swipe
 * - Configured as START_STICKY; restores persisted sessions if the OS
 *   restarts the service after killing the process (null intent)
 */
class LinuxService : LifecycleService() {

    private val TAG = "LinuxService"

    // Wake lock
    private lateinit var wakeLock: PowerManager.WakeLock

    // Written from session reader threads, read by the idle monitor.
    @Volatile
    private var lastActivityAt: Long = 0L

    @Volatile
    private var destroyed: Boolean = false

    // Notification
    private val NOTIFICATION_ID = 1001
    private val CHANNEL_ID = "anlix_channel"
    private var lastNotificationSignature: String? = null

    // Terminal manager reference
    lateinit var terminalManager: TerminalManager

    // Status update job
    private var statusJob: Job? = null

    // Terminal → phone command channels, hosted here so they outlive the UI
    private var browserUrlObserver: com.anlix.shell.util.BrowserUrlTriggerObserver? = null
    private var deviceBridgeObserver: com.anlix.shell.util.DeviceBridgeObserver? = null

    // Binder for UI components
    private val binder = LinuxBinder()

    inner class LinuxBinder : Binder() {
        fun getService(): LinuxService = this@LinuxService
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "LinuxService created")
        instance = this

        terminalManager = TerminalManager.getInstance(this)

        // Wake lock is acquired on demand (see markActive) and released by the
        // idle monitor once nothing has happened for WAKE_LOCK_IDLE_TIMEOUT_MS.
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "AnLix::LinuxWakeLock"
        ).apply {
            setReferenceCounted(false)
        }
        terminalManager.onSessionActivity = { markActive() }

        // Create notification channel
        createNotificationChannel()

        // Start as foreground service with proper Android 14/15 type
        startServiceForeground(buildNotification(0))

        // Start periodic notification updates + wake lock idle accounting
        startStatusUpdates()

        // Device bridge + browser triggers live here, not in an Activity: `anlix` and
        // xdg-open must keep answering after the terminal UI is gone.
        startBridgeObservers()

        // Muse Bridge: toggle on means "whenever AnLix runs, Muse can
        // connect" — the service is the thing that runs, so it owns sshd.
        ClaudeBridgeManager.maybeStart(this)

        Log.d(TAG, "LinuxService started with foreground notification")
    }

    private fun startBridgeObservers() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val runtime = com.anlix.shell.runtime.UbuntuRuntime.getInstance(this@LinuxService)
                val shmDir = runtime.ensureSharedMemoryReady()
                val dirs = com.anlix.shell.util.RootfsIpcPaths.watchDirs(shmDir, runtime.rootfsDir)
                withContext(Dispatchers.Main) {
                    // The service may have been destroyed while the IO work
                    // ran; starting observers then would leak them past
                    // onDestroy (nothing would ever stop them).
                    if (destroyed) return@withContext
                    browserUrlObserver = com.anlix.shell.util.BrowserUrlTriggerObserver(
                        this@LinuxService, dirs
                    ).apply { start() }
                    deviceBridgeObserver = com.anlix.shell.util.DeviceBridgeObserver(
                        this@LinuxService, lifecycleScope, { runtime }, dirs
                    ).apply { start() }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Bridge observers not started: ${e.message}")
                com.anlix.shell.util.AnLixLog.write(this@LinuxService, "bridge", "ERROR", "observers: ${e.message}")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        Log.d(TAG, "onStartCommand: ${intent?.action}")

        when (intent?.action) {
            ACTION_KILL_ALL -> {
                // Explicit user stop: installs stop too, not just sessions;
                // leaving the queue running without the FGS is how it got
                // killed mid-transaction. The bridge process stops too; its
                // toggle stays as the user left it and reopening AnLix
                // brings it back.
                ClaudeBridgeManager.stop()
                PackageInstallationManager.peekInstance()?.cancelAll()
                terminalManager.killAllSessions(clearPersisted = true)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_NEW_SESSION -> {
                markActive()
                // Process spawn must not block the main thread.
                lifecycleScope.launch(Dispatchers.IO) {
                    terminalManager.createSession()
                    withContext(Dispatchers.Main) { updateNotification() }
                }
            }
            ACTION_UPDATE_STATUS -> {
                if (intent.hasExtra(EXTRA_STATUS_TEXT)) {
                    customStatusText = intent.getStringExtra(EXTRA_STATUS_TEXT)
                }
                updateNotification()
            }
            ACTION_RESTORE_SESSIONS -> {
                restorePersistedSessions()
            }
        }

        // A null intent means the system recreated a START_STICKY service after
        // killing the process — bring the user's sessions back automatically.
        if (intent == null) {
            restorePersistedSessions()
        }

        return START_STICKY  // Restart if killed by OS
    }

    override fun onDestroy() {
        destroyed = true
        if (instance === this) instance = null
        super.onDestroy()
        Log.d(TAG, "LinuxService destroyed")

        statusJob?.cancel()
        ClaudeBridgeManager.stop()
        terminalManager.onSessionActivity = null
        deviceBridgeObserver?.stop()
        browserUrlObserver?.stop()
        deviceBridgeObserver = null
        browserUrlObserver = null

        if (wakeLock.isHeld) {
            wakeLock.release()
        }

        // Keep the persisted session list: onDestroy also runs when the
        // system reclaims the service, and those sessions must be
        // restorable. Only the explicit Stop action clears it.
        terminalManager.killAllSessions(clearPersisted = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val count = terminalManager.getAliveSessionCount()
        val installBusy =
            PackageInstallationManager.peekInstance()?.isAnyInstallInProgress() == true
        if (count == 0 && !installBusy && !ClaudeBridgeManager.isEnabled(this)) {
            Log.d(TAG, "No sessions running — stopping service on task removed")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        Log.d(TAG, "App swiped from recents — keeping $count session(s), installBusy=$installBusy")
        markActive()
        startServiceForeground(buildNotification(count))
    }

    // =========================================================================
    // Wake lock policy
    // =========================================================================

    /**
     * Keeps the CPU awake while Linux work is happening. The idle monitor
     * releases the lock after [WAKE_LOCK_IDLE_TIMEOUT_MS] of silence, so a
     * forgotten background session stops draining the battery.
     */
    private fun markActive() {
        lastActivityAt = SystemClock.elapsedRealtime()
        if (!wakeLock.isHeld) {
            try {
                // Safety timeout in case the idle monitor never runs; the
                // monitor normally releases it after 5 idle minutes and the
                // next activity re-acquires it.
                wakeLock.acquire(WAKE_LOCK_MAX_HOLD_MS)
                Log.d(TAG, "Wake lock acquired (session activity)")
            } catch (e: Exception) {
                Log.w(TAG, "WakeLock acquire error: ${e.message}")
            }
        }
    }

    private fun releaseWakeLockIfIdle() {
        if (!wakeLock.isHeld) return
        // A running bridge must stay reachable; CPU sleep would make sshd
        // answer only when the phone happens to wake.
        if (ClaudeBridgeManager.isRunning()) return
        if (terminalManager.getAliveSessionCount() == 0) {
            wakeLock.release()
            Log.d(TAG, "Wake lock released (no live sessions)")
            return
        }
        val idleMs = SystemClock.elapsedRealtime() - lastActivityAt
        if (idleMs >= WAKE_LOCK_IDLE_TIMEOUT_MS) {
            wakeLock.release()
            Log.d(TAG, "Wake lock released after ${idleMs / 1000}s of idle time")
        }
    }

    private fun restorePersistedSessions() {
        if (terminalManager.sessions.value.isNotEmpty()) return
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (terminalManager.sessions.value.isNotEmpty()) return@launch
                val specs = SessionRepository.load(this@LinuxService)
                if (specs.isEmpty()) return@launch
                Log.d(TAG, "Restoring ${specs.size} session(s) from previous run")
                terminalManager.restoreSessionsAsync(specs)
                withContext(Dispatchers.Main) { updateNotification() }
            } catch (e: Exception) {
                Log.w(TAG, "Session restore failed: ${e.message}")
            }
        }
    }

    private fun startServiceForeground(notification: Notification) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, 0)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // =========================================================================
    // Notification
    // =========================================================================

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AnLix Runtime",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps Linux sessions running in the background"
            setShowBadge(false)
            enableVibration(false)
            enableLights(false)
            setSound(null, null)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(sessionCount: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val killIntent = PendingIntent.getService(
            this, 1,
            Intent(this, LinuxService::class.java).apply { action = ACTION_KILL_ALL },
            PendingIntent.FLAG_IMMUTABLE
        )

        val newSessionIntent = PendingIntent.getService(
            this, 2,
            Intent(this, LinuxService::class.java).apply { action = ACTION_NEW_SESSION },
            PendingIntent.FLAG_IMMUTABLE
        )

        val bridge = ClaudeBridgeManager.status.value
        val bridgeText = if (bridge.state == BridgeState.RUNNING) {
            "Muse Bridge on port ${bridge.port}"
        } else null
        val content = customStatusText ?: listOfNotNull(
            if (sessionCount == 0) null
            else "$sessionCount session${if (sessionCount > 1) "s" else ""} running",
            bridgeText
        ).joinToString(" · ").ifEmpty { "Ubuntu environment ready" }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AnLix")
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(R.drawable.ic_add_session, "New Session", newSessionIntent)
            .addAction(R.drawable.ic_stop, "Stop", killIntent)
            .build()
    }

    fun updateNotification() {
        val count = terminalManager.getAliveSessionCount()
        val bridge = ClaudeBridgeManager.status.value
        val signature = "$count|${customStatusText ?: ""}|${bridge.state}|${bridge.port}"
        if (signature == lastNotificationSignature) return
        lastNotificationSignature = signature
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(count))
    }

    @Volatile private var zeroSessionSinceMs: Long = 0L

    private fun startStatusUpdates() {
        statusJob = lifecycleScope.launch {
            while (isActive) {
                delay(IDLE_CHECK_INTERVAL_MS)
                updateNotification()
                releaseWakeLockIfIdle()
                // 0-session FGS stop: a foreground service with no sessions
                // and no install is pure battery/notification cost. Grace
                // period covers boot/restore races.
                val installBusy = PackageInstallationManager.peekInstance()
                    ?.isAnyInstallInProgress() == true
                if (ClaudeBridgeManager.isRunning()) markActive()
                if (terminalManager.getAliveSessionCount() == 0 && !installBusy &&
                    !ClaudeBridgeManager.isEnabled(this@LinuxService)
                ) {
                    if (zeroSessionSinceMs == 0L) {
                        zeroSessionSinceMs = SystemClock.elapsedRealtime()
                    } else if (SystemClock.elapsedRealtime() - zeroSessionSinceMs >
                        ZERO_SESSION_STOP_MS
                    ) {
                        Log.d(TAG, "No sessions or installs — stopping foreground service")
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        break
                    }
                } else {
                    zeroSessionSinceMs = 0L
                }
            }
        }
    }

    companion object {
        const val ACTION_KILL_ALL = "com.anlix.shell.KILL_ALL"
        const val ACTION_NEW_SESSION = "com.anlix.shell.NEW_SESSION"
        const val ACTION_UPDATE_STATUS = "com.anlix.shell.UPDATE_STATUS"
        const val ACTION_RESTORE_SESSIONS = "com.anlix.shell.RESTORE_SESSIONS"
        const val EXTRA_STATUS_TEXT = "extra_status_text"

        private const val WAKE_LOCK_IDLE_TIMEOUT_MS = 5 * 60 * 1000L
        private const val WAKE_LOCK_MAX_HOLD_MS = 10 * 60 * 1000L
        private const val IDLE_CHECK_INTERVAL_MS = 15_000L
        private const val ZERO_SESSION_STOP_MS = 60_000L

        @Volatile
        private var customStatusText: String? = null

        @Volatile
        private var instance: LinuxService? = null

        /** Repaint the notification (e.g. bridge state changed). */
        fun refreshNotification() {
            instance?.updateNotification()
        }

        fun updateCustomStatus(context: Context, status: String?) {
            customStatusText = status
            // Never startService() from the background just to repaint a
            // notification (IllegalStateException on Android 8+, swallowed
            // before). If the service is running, update it directly; if
            // not, the text is picked up when it next starts.
            instance?.updateNotification()
        }

        fun start(context: Context) {
            try {
                val intent = Intent(context, LinuxService::class.java)
                context.startForegroundService(intent)
            } catch (e: Exception) {
                // ForegroundServiceStartNotAllowedException from background
                // on Android 12+ must not crash the caller.
                Log.w("LinuxService", "Could not start foreground service: ${e.message}")
            }
        }

        /** Starts the service and asks it to recreate persisted sessions (boot auto-start). */
        fun startForRestore(context: Context) {
            try {
                val intent = Intent(context, LinuxService::class.java).apply {
                    action = ACTION_RESTORE_SESSIONS
                }
                context.startForegroundService(intent)
            } catch (e: Exception) {
                Log.w("LinuxService", "Could not start service for restore: ${e.message}")
            }
        }

        fun stop(context: Context) {
            val running = instance
            if (running != null) {
                ClaudeBridgeManager.stop()
                PackageInstallationManager.peekInstance()?.cancelAll()
                running.terminalManager.killAllSessions(clearPersisted = true)
                running.stopForeground(android.app.Service.STOP_FOREGROUND_REMOVE)
                running.stopSelf()
                return
            }
            try {
                val intent = Intent(context, LinuxService::class.java).apply {
                    action = ACTION_KILL_ALL
                }
                context.startForegroundService(intent)
            } catch (ignored: Exception) {
                // Not running and cannot be started from background: there
                // is nothing to stop.
            }
        }
    }
}
