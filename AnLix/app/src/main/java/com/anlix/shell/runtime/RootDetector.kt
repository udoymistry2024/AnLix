package com.anlix.shell.runtime

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Detects whether the device is rooted and which root management app is available.
 *
 * Results are cached: root state does not change while the app runs, and the
 * uncached version spawned `su`/`which` processes on every session creation
 * (twice per session), which could also hang forever on a root-manager
 * permission dialog because waitFor() had no timeout.
 */
object RootDetector {

    private const val TAG = "RootDetector"
    private const val SU_TIMEOUT_SECONDS = 5L

    private val ROOT_PATHS = arrayOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/system/su",
        "/system/bin/.ext/.su",
        "/system/usr/we-need-root/su-backup",
        "/system/xbin/mu"
    )

    private val ROOT_MANAGEMENT_APPS = arrayOf(
        "com.topjohnwu.magisk",
        "eu.chainfire.supersu",
        "com.noshufou.android.su",
        "com.koushikdutta.superuser",
        "com.zachspong.temprootremovejb",
        "com.ramdroid.appquarantine"
    )

    @Volatile
    private var cachedIsRooted: Boolean? = null

    @Volatile
    private var cachedCanExecuteAsRoot: Boolean? = null

    @Volatile
    private var rootedStampMs: Long = 0L

    @Volatile
    private var canExecuteStampMs: Long = 0L

    /** Cache lifetime: long enough to avoid per-session su spawns, short
     *  enough that granting root in the manager app takes effect soon. */
    private const val CACHE_TTL_MS = 60_000L

    private fun rootedFresh(): Boolean =
        System.currentTimeMillis() - rootedStampMs < CACHE_TTL_MS

    private fun canExecuteFresh(): Boolean =
        System.currentTimeMillis() - canExecuteStampMs < CACHE_TTL_MS

    /**
     * Returns true if the device appears to be rooted. Cached after the
     * first check; call [invalidateCache] if the user toggles root mode.
     */
    fun isRooted(): Boolean {
        if (rootedFresh()) cachedIsRooted?.let { return it }
        val result = checkSuBinary() || checkRootCloaking()
        cachedIsRooted = result
        rootedStampMs = System.currentTimeMillis()
        return result
    }

    /**
     * Returns true if we can actually execute commands as root.
     * Bounded by a timeout so a stuck su permission dialog cannot hang
     * session creation; a timeout is treated as "no root" and not cached,
     * so a later attempt after granting permission can succeed.
     */
    fun canExecuteAsRoot(): Boolean {
        if (canExecuteFresh()) cachedCanExecuteAsRoot?.let { return it }
        var process: Process? = null
        return try {
            process = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            // Drain stdout on a side thread so a full pipe cannot deadlock
            // the wait, and so the timeout below is meaningful.
            var firstLine: String? = null
            val reader = Thread {
                try {
                    firstLine = process.inputStream.bufferedReader().readLine()
                } catch (ignored: Exception) {
                }
            }
            reader.isDaemon = true
            reader.start()
            val finished = process.waitFor(SU_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                Log.w(TAG, "su check timed out after ${SU_TIMEOUT_SECONDS}s")
                process.destroyForcibly()
                return false
            }
            reader.join(500)
            val result = firstLine?.contains("uid=0") == true
            // Only cache success: caching "no" would hide a grant the user
            // just made in the root manager for a full TTL.
            if (result) {
                cachedCanExecuteAsRoot = true
                canExecuteStampMs = System.currentTimeMillis()
            }
            result
        } catch (e: Exception) {
            Log.d(TAG, "Root execution test failed: ${e.message}")
            try { process?.destroyForcibly() } catch (ignored: Exception) {}
            false
        }
    }

    /** Drops cached results (e.g. after the user toggles root mode). */
    fun invalidateCache() {
        cachedIsRooted = null
        cachedCanExecuteAsRoot = null
        rootedStampMs = 0L
        canExecuteStampMs = 0L
    }

    private fun checkSuBinary(): Boolean {
        for (path in ROOT_PATHS) {
            if (File(path).exists()) {
                Log.d(TAG, "Found su binary at: $path")
                return true
            }
        }
        return false
    }

    private fun checkRootCloaking(): Boolean {
        var process: Process? = null
        return try {
            process = Runtime.getRuntime().exec(arrayOf("which", "su"))
            var firstLine: String? = null
            val reader = Thread {
                try {
                    firstLine = process.inputStream.bufferedReader().readLine()
                } catch (ignored: Exception) {
                }
            }
            reader.isDaemon = true
            reader.start()
            val finished = process.waitFor(SU_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return false
            }
            reader.join(500)
            firstLine?.isNotEmpty() == true
        } catch (e: Exception) {
            try { process?.destroyForcibly() } catch (ignored: Exception) {}
            false
        }
    }

    /**
     * Checks if root management apps are installed.
     */
    fun checkRootManagementApp(context: Context): Boolean {
        val pm = context.packageManager
        for (pkg in ROOT_MANAGEMENT_APPS) {
            try {
                pm.getPackageInfo(pkg, 0)
                Log.d(TAG, "Root management app found: $pkg")
                return true
            } catch (e: Exception) {
                // not installed
            }
        }
        return false
    }

    /**
     * Returns device ABI to select correct proot binary.
     */
    fun getDeviceAbi(): String {
        val supportedAbis = android.os.Build.SUPPORTED_ABIS
        return when {
            supportedAbis.contains("arm64-v8a") -> "aarch64"
            supportedAbis.contains("x86_64") -> "x86_64"
            supportedAbis.contains("armeabi-v7a") -> "armv7"
            else -> "aarch64" // fallback
        }
    }
}
