package com.mobilelinux.service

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
import com.mobilelinux.R
import com.mobilelinux.terminal.SessionRepository
import com.mobilelinux.terminal.TerminalManager
import com.mobilelinux.ui.MainActivity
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
    private var lastActivityAt: Long = 0L

    // Notification
    private val NOTIFICATION_ID = 1001
    private val CHANNEL_ID = "anlix_channel"
    private var lastNotificationSignature: String? = null

    // Terminal manager reference
    lateinit var terminalManager: TerminalManager

    // Status update job
    private var statusJob: Job? = null

    // Terminal → phone command channels, hosted here so they outlive the UI
    private var browserUrlObserver: com.mobilelinux.util.BrowserUrlTriggerObserver? = null
    private var deviceBridgeObserver: com.mobilelinux.util.DeviceBridgeObserver? = null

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

        Log.d(TAG, "LinuxService started with foreground notification")
    }

    private fun startBridgeObservers() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val runtime = com.mobilelinux.runtime.UbuntuRuntime.getInstance(this@LinuxService)
                val shmDir = runtime.ensureSharedMemoryReady()
                val dirs = com.mobilelinux.util.RootfsIpcPaths.watchDirs(shmDir, runtime.rootfsDir)
                withContext(Dispatchers.Main) {
                    browserUrlObserver = com.mobilelinux.util.BrowserUrlTriggerObserver(
                        this@LinuxService, dirs
                    ).apply { start() }
                    deviceBridgeObserver = com.mobilelinux.util.DeviceBridgeObserver(
                        this@LinuxService, lifecycleScope, { runtime }, dirs
                    ).apply { start() }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Bridge observers not started: ${e.message}")
                com.mobilelinux.util.AnLixLog.write(this@LinuxService, "bridge", "ERROR", "observers: ${e.message}")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        Log.d(TAG, "onStartCommand: ${intent?.action}")

        when (intent?.action) {
            ACTION_KILL_ALL -> {
                terminalManager.killAllSessions()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_NEW_SESSION -> {
                markActive()
                terminalManager.createSession()
                updateNotification()
            }
            ACTION_UPDATE_STATUS -> {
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
        super.onDestroy()
        Log.d(TAG, "LinuxService destroyed")

        statusJob?.cancel()
        terminalManager.onSessionActivity = null
        deviceBridgeObserver?.stop()
        browserUrlObserver?.stop()
        deviceBridgeObserver = null
        browserUrlObserver = null

        if (wakeLock.isHeld) {
            wakeLock.release()
        }

        terminalManager.killAllSessions()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val count = terminalManager.getAliveSessionCount()
        if (count == 0) {
            Log.d(TAG, "No sessions running — stopping service on task removed")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        Log.d(TAG, "App swiped from recents — keeping $count session(s) alive in background")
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
                wakeLock.acquire()
                Log.d(TAG, "Wake lock acquired (session activity)")
            } catch (e: Exception) {
                Log.w(TAG, "WakeLock acquire error: ${e.message}")
            }
        }
    }

    private fun releaseWakeLockIfIdle() {
        if (!wakeLock.isHeld) return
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

        val content = customStatusText ?: if (sessionCount == 0) "Ubuntu environment ready"
        else "$sessionCount session${if (sessionCount > 1) "s" else ""} running"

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
        val signature = "$count|${customStatusText ?: ""}"
        if (signature == lastNotificationSignature) return
        lastNotificationSignature = signature
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(count))
    }

    private fun startStatusUpdates() {
        statusJob = lifecycleScope.launch {
            while (isActive) {
                delay(IDLE_CHECK_INTERVAL_MS)
                updateNotification()
                releaseWakeLockIfIdle()
            }
        }
    }

    companion object {
        const val ACTION_KILL_ALL = "com.mobilelinux.KILL_ALL"
        const val ACTION_NEW_SESSION = "com.mobilelinux.NEW_SESSION"
        const val ACTION_UPDATE_STATUS = "com.mobilelinux.UPDATE_STATUS"
        const val ACTION_RESTORE_SESSIONS = "com.mobilelinux.RESTORE_SESSIONS"
        const val EXTRA_STATUS_TEXT = "extra_status_text"

        private const val WAKE_LOCK_IDLE_TIMEOUT_MS = 5 * 60 * 1000L
        private const val IDLE_CHECK_INTERVAL_MS = 15_000L

        @Volatile
        private var customStatusText: String? = null

        fun updateCustomStatus(context: Context, status: String?) {
            customStatusText = status
            try {
                val intent = Intent(context, LinuxService::class.java).apply {
                    action = ACTION_UPDATE_STATUS
                    putExtra(EXTRA_STATUS_TEXT, status)
                }
                context.startService(intent)
            } catch (ignored: Exception) {}
        }

        fun start(context: Context) {
            val intent = Intent(context, LinuxService::class.java)
            context.startForegroundService(intent)
        }

        /** Starts the service and asks it to recreate persisted sessions (boot auto-start). */
        fun startForRestore(context: Context) {
            val intent = Intent(context, LinuxService::class.java).apply {
                action = ACTION_RESTORE_SESSIONS
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, LinuxService::class.java).apply {
                action = ACTION_KILL_ALL
            }
            context.startService(intent)
        }
    }
}
