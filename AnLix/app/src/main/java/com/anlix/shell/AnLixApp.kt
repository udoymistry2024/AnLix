package com.anlix.shell

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.util.Log
import com.anlix.shell.terminal.TerminalManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Global Application class for AnLix.
 *
 * Implements hardware-aware memory tuning and lifecycle optimizations:
 * - Dynamic device RAM detection (adjusts scrollback and cache limits for 6GB, 8GB, 12GB+ devices)
 * - Proactive ComponentCallbacks2 onTrimMemory / onLowMemory handling
 * - Background singleton pre-warming to minimize cold-start latency
 */
class AnLixApp : Application() {

    companion object {
        private const val TAG = "AnLixApp"

        /** Screens that own terminal sessions (for trim gating). */
        private val TERMINAL_UI_ACTIVITIES = setOf(
            "MainActivity", "CodeIdeActivity", "DesktopActivity"
        )

        @Volatile
        lateinit var instance: AnLixApp
            private set

        var totalRamMb: Long = 4096L
            private set

        var isLowRamDevice: Boolean = false
            private set

        private var currentActivityRef: java.lang.ref.WeakReference<android.app.Activity>? = null

        fun updateWindowKeepScreenOn(activity: android.app.Activity?) {
            if (activity == null || activity.isFinishing || activity.isDestroyed) return
            try {
                val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(activity)
                val keepScreenOnPref = prefs.getBoolean("pref_keep_screen_on", false)
                // peekInstance(), never getInstance(): this runs on every
                // activity creation, and creating the manager restores the
                // pending install queue. Merely opening a screen (e.g. the
                // session-restore page after a crash) must not resume
                // installs into the memory pressure that just killed us.
                val isInstalling = try {
                    com.anlix.shell.service.PackageInstallationManager.peekInstance()
                        ?.isAnyInstallInProgress() ?: false
                } catch (e: Exception) {
                    false
                }

                if (keepScreenOnPref || isInstalling) {
                    activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            } catch (e: Exception) {
                Log.w(TAG, "updateWindowKeepScreenOn error: ${e.message}")
            }
        }

        fun notifyScreenKeepOnChanged() {
            currentActivityRef?.get()?.let { act ->
                act.runOnUiThread {
                    updateWindowKeepScreenOn(act)
                }
            }
        }

        /**
         * Suggested scrollback capacity tailored to device RAM tier:
         * - Devices <= 3GB RAM: 1,000 lines (entry Unisoc/MediaTek phones;
         *   each session buffer is cols x lines of cells, and several
         *   sessions multiply it)
         * - Devices <= 6GB RAM: 2,000 lines
         * - Devices 8GB - 12GB RAM: 4,000 lines
         * - Devices > 12GB RAM: 8,000 lines
         */
        val optimalScrollbackLimit: Int
            get() = when {
                totalRamMb <= 3072L -> 1000
                totalRamMb <= 6144L -> 2000
                totalRamMb <= 12288L -> 4000
                else -> 8000
            }

        /**
         * Hard cap on concurrent terminal sessions. Every session is a
         * PRoot process tree plus a scrollback buffer, so an unbounded
         * session count is an OOM kill on budget phones, not a feature.
         * [isLowRamDevice] (Android's low-RAM device class) caps at the
         * 4GB tier even if totalMem reports more.
         */
        val maxTerminalSessions: Int
            get() = when {
                totalRamMb <= 3072L -> 3
                isLowRamDevice || totalRamMb <= 4096L -> 4
                totalRamMb <= 6144L -> 6
                totalRamMb <= 8192L -> 8
                else -> 12
            }

        /**
         * Hard cap on dev-browser tabs. Each tab is a live WebView with its
         * own renderer state; inactive tabs are paused, but their memory is
         * not freed until the tab is closed.
         */
        val maxBrowserTabs: Int
            get() = when {
                totalRamMb <= 3072L -> 4
                isLowRamDevice || totalRamMb <= 4096L -> 6
                totalRamMb <= 6144L -> 8
                totalRamMb <= 8192L -> 10
                else -> 12
            }
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Strong reference to the preference listener. SharedPreferences keeps
     * listeners in a WeakHashMap, so the previous anonymous lambda could be
     * garbage-collected and the keep-screen-on toggle silently stopped
     * working.
     */
    private val keepScreenOnListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "pref_keep_screen_on") {
                notifyScreenKeepOnChanged()
            }
        }

    /** True once any Activity exists; startup cleanup must not race it. */
    @Volatile
    private var activityCreated = false

    /**
     * True once a terminal-bearing screen has been created. onTrimMemory
     * must not initialise TerminalManager just to trim zero sessions.
     */
    @Volatile
    private var terminalUiSeen = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        installCrashLogger()
        // Guest log mirror (~/anlix-logs): register where legacy install
        // history comes from, then migrate old logs off the main thread.
        // No-op until the rootfs exists; first log/install retries then.
        com.anlix.shell.util.GuestLogMirror.setInstallHistoryProvider {
            com.anlix.shell.service.DownloadHistoryStore.legacyInstallLogText(this)
        }
        appScope.launch {
            com.anlix.shell.util.GuestLogMirror.migrateLegacy(this@AnLixApp)
        }
        logPreviousExitReason()

        // Global Keep-Screen-On lifecycle listener & SharedPreferences observer
        try {
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
            prefs.registerOnSharedPreferenceChangeListener(keepScreenOnListener)

            registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {
                    activityCreated = true
                    if (activity.javaClass.simpleName in TERMINAL_UI_ACTIVITIES) {
                        terminalUiSeen = true
                    }
                    updateWindowKeepScreenOn(activity)
                }

                override fun onActivityStarted(activity: android.app.Activity) {
                    updateWindowKeepScreenOn(activity)
                }

                override fun onActivityResumed(activity: android.app.Activity) {
                    currentActivityRef = java.lang.ref.WeakReference(activity)
                    updateWindowKeepScreenOn(activity)
                }

                override fun onActivityPaused(activity: android.app.Activity) {
                    if (currentActivityRef?.get() === activity) {
                        currentActivityRef = null
                    }
                }

                override fun onActivityStopped(activity: android.app.Activity) {}
                override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
                override fun onActivityDestroyed(activity: android.app.Activity) {}
            })
        } catch (e: Exception) {
            Log.w(TAG, "ActivityLifecycleCallbacks error: ${e.message}")
        }

        // Only make sure the proot temp dir exists here. Wiping it in
        // onCreate raced the first terminal session, which creates its
        // sockets in the same directory; stale-artifact cleanup runs in
        // the background below (guarded) and before the first session.
        try {
            java.io.File(cacheDir, "proot_tmp").mkdirs()
        } catch (ignored: Exception) {}

        detectDeviceMemory()

        // Background singleton & runtime pre-warming to keep main thread completely unblocked
        appScope.launch {
            try {
                Log.d(TAG, "Pre-warming runtime components for ${totalRamMb}MB RAM device...")
                val runtime = com.anlix.shell.runtime.UbuntuRuntime.getInstance(this@AnLixApp)
                if (!activityCreated) {
                    runtime.cleanupStaleProotArtifacts()
                } else {
                    Log.d(TAG, "Skipping startup cleanup; UI already started (first session cleans up)")
                }
                com.anlix.shell.model.PackageRepository.getCuratedPackages()
                Log.d(TAG, "Pre-warming completed.")
            } catch (e: Exception) {
                Log.w(TAG, "Background pre-warming notice: ${e.message}")
            }
        }
    }

    /**
     * Persists the last uncaught exception (bounded to 5 files) so users can
     * report crash causes without adb logcat access.
     */
    private fun installCrashLogger() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val dir = File(filesDir, "crash")
                if (dir.exists() || dir.mkdirs()) {
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                    val report = buildString {
                        append("time=").append(Date()).append('\n')
                        append("thread=").append(thread.name).append('\n')
                        append(Log.getStackTraceString(throwable))
                    }
                    File(dir, "crash-$stamp.txt").writeText(report)
                    dir.listFiles()
                        ?.sortedByDescending { it.lastModified() }
                        ?.drop(5)
                        ?.forEach { it.delete() }
                }
            } catch (ignored: Exception) {
            }
            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    /**
     * LMK, phantom-process and native kills never reach the uncaught
     * -exception logger. ApplicationExitInfo is the only record of why the
     * previous process died, so persist it next to the crash logs where a
     * user report can include it. No personal data: reason, status, time,
     * and the system's own description string.
     */
    private fun logPreviousExitReason() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return
        appScope.launch {
            try {
                val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                    ?: return@launch
                val exits = am.getHistoricalProcessExitReasons(packageName, 0, 3)
                if (exits.isEmpty()) return@launch
                val dir = File(filesDir, "crash")
                if (!dir.exists() && !dir.mkdirs()) return@launch
                val marker = File(dir, "last-exit-seen.txt")
                val newest = exits.maxOf { it.timestamp }
                val seen = runCatching { marker.readText().trim().toLong() }.getOrDefault(0L)
                if (newest <= seen) return@launch
                val report = buildString {
                    exits.sortedByDescending { it.timestamp }.forEach { info ->
                        append("time=").append(Date(info.timestamp)).append('\n')
                        append("reason=").append(info.reason).append('\n')
                        append("status=").append(info.status).append('\n')
                        append("importance=").append(info.importance).append('\n')
                        append("description=").append(info.description ?: "").append('\n')
                        append("---\n")
                    }
                }
                File(dir, "exit-info-$newest.txt").writeText(report)
                marker.writeText(newest.toString())
                dir.listFiles()
                    ?.filter { it.name.startsWith("exit-info-") }
                    ?.sortedByDescending { it.lastModified() }
                    ?.drop(5)
                    ?.forEach { it.delete() }
                Log.i(TAG, "Previous exit recorded: ${exits.first().reason} ${exits.first().description}")
            } catch (e: Exception) {
                Log.w(TAG, "Exit-info log notice: ${e.message}")
            }
        }
    }

    private fun detectDeviceMemory() {
        try {
            val actManager = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (actManager != null) {
                val memInfo = ActivityManager.MemoryInfo()
                actManager.getMemoryInfo(memInfo)
                totalRamMb = memInfo.totalMem / (1024 * 1024)
                // Device class only: memInfo.lowMemory is a transient
                // "under pressure right now" flag, and letting it set this
                // would permanently cap a big phone that happened to be
                // busy at process start.
                isLowRamDevice = actManager.isLowRamDevice || totalRamMb <= 4096L
                Log.i(TAG, "Detected total RAM: ${totalRamMb} MB (isLowRam: $isLowRamDevice)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not query memory info: ${e.message}")
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Log.d(TAG, "onTrimMemory called with level: $level")

        when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                // Severe memory pressure — aggressively trim inactive buffers.
                // No System.gc(): explicit GC under memory pressure causes
                // jank/ANR and the runtime collects on its own schedule.
                trimSessionsIfPresent(maxLines = 800)
            }
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE -> {
                trimSessionsIfPresent(maxLines = 1500)
            }
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                trimSessionsIfPresent(maxLines = 2500)
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Log.w(TAG, "onLowMemory received from Android OS!")
        trimSessionsIfPresent(maxLines = 500)
    }

    /**
     * Trims scrollback only if terminal UI has actually been created.
     * TerminalManager.getInstance() would otherwise initialise the whole
     * session machinery during a memory-pressure callback just to trim
     * zero sessions.
     */
    private fun trimSessionsIfPresent(maxLines: Int) {
        if (!terminalUiSeen) return
        // RAM tier (L2): low-RAM phones keep half the scrollback.
        val tiered = if (isLowRamDevice) maxLines / 2 else maxLines
        try {
            TerminalManager.getInstance(this).trimAllSessionsMemory(maxLines = tiered)
        } catch (e: Exception) {
            Log.w(TAG, "trimSessionsIfPresent notice: ${e.message}")
        }
    }
}
