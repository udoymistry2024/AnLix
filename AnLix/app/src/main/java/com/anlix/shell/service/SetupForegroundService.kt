package com.anlix.shell.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.anlix.shell.R
import com.anlix.shell.runtime.SetupRepository
import com.anlix.shell.runtime.SetupState
import com.anlix.shell.runtime.UbuntuRuntime
import com.anlix.shell.ui.SetupActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Runs the first-run Ubuntu installation in a foreground service so extraction
 * survives the user leaving SetupActivity. Progress is published through
 * [progress] for any observer and persisted in [SetupRepository].
 */
class SetupForegroundService : Service() {

    companion object {
        private const val TAG = "SetupService"
        private const val ACTION_START = "com.anlix.shell.action.START_SETUP"
        private const val CHANNEL_ID = "anlix_setup"
        private const val NOTIFICATION_ID = 4301

        data class Progress(
            val running: Boolean,
            val percent: Int,
            val message: String,
            val error: String? = null
        )

        private val _progress = MutableStateFlow(Progress(false, 0, "", null))
        val progress: StateFlow<Progress> = _progress.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, SetupForegroundService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var setupJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastPercent = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService() obliges us to call startForeground()
        // promptly on EVERY start, including an invalid action or a
        // duplicate start; skipping it crashes with
        // ForegroundServiceDidNotStartInTimeException.
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(
                _progress.value.percent,
                _progress.value.message.ifEmpty { "Starting Ubuntu setup..." }
            ),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
        )
        if (intent?.action != ACTION_START) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (setupJob?.isActive == true) return START_NOT_STICKY

        _progress.value = Progress(true, 0, "Starting Ubuntu setup...")
        SetupRepository.setState(this, SetupState.EXTRACTING, "Starting Ubuntu setup...")
        acquireWakeLock()

        setupJob = scope.launch { runSetup() }
        return START_NOT_STICKY
    }

    private suspend fun runSetup() {
        val runtime = UbuntuRuntime.getInstance(this)
        var lastMessage = "Starting Ubuntu setup..."
        var lastError: String? = null

        val success = try {
            runtime.performSetup(
            onProgress = { progress, message ->
                val percent = (progress * 100).toInt().coerceIn(0, 100)
                lastMessage = message
                _progress.value = Progress(true, percent, message)
                SetupRepository.setState(
                    this,
                    if (progress >= 0.85f) SetupState.CONFIGURING else SetupState.EXTRACTING,
                    message
                )
                if (percent != lastPercent) {
                    lastPercent = percent
                    updateNotification(percent, message)
                }
            },
            onError = { error ->
                lastError = error
            }
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // Service destroyed mid-setup: record the interruption instead
            // of leaving the state stuck at EXTRACTING, then propagate.
            SetupRepository.setState(this, SetupState.FAILED, "Setup was interrupted. Tap Retry to try again.")
            _progress.value = Progress(false, lastPercent.coerceAtLeast(0), lastMessage, "Setup was interrupted.")
            releaseWakeLock()
            throw ce
        } catch (e: Exception) {
            Log.e(TAG, "Setup threw: ${e.message}", e)
            lastError = e.message ?: "Setup failed unexpectedly. Tap Retry to try again."
            false
        }

        if (success) {
            getSharedPreferences("anlix_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("setup_complete", true).apply()
            SetupRepository.setState(this, SetupState.COMPLETE, "Ubuntu 24.04 ready")
            _progress.value = Progress(false, 100, "Ubuntu 24.04 ready!", null)
            Log.i(TAG, "Setup completed")
        } else {
            val error = lastError ?: "Setup failed unexpectedly. Tap Retry to try again."
            SetupRepository.setState(this, SetupState.FAILED, error)
            _progress.value = Progress(false, lastPercent.coerceAtLeast(0), lastMessage, error)
            Log.e(TAG, "Setup failed: $error")
        }

        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        Log.d(TAG, "Setup service destroyed")
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "AnLix::SetupWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock release failed: ${e.message}")
        }
        wakeLock = null
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Ubuntu setup",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Installing the Ubuntu 24.04 environment"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(percent: Int, message: String): android.app.Notification {
        val openSetup = PendingIntent.getActivity(
            this,
            0,
            Intent(this, SetupActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal_small)
            .setContentTitle("Installing Ubuntu 24.04")
            .setContentText(message)
            .setContentIntent(openSetup)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent.coerceIn(0, 100), false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(percent: Int, message: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(percent, message))
    }
}
