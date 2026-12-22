package com.anlix.shell.util

import android.content.Context
import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import com.anlix.shell.ui.DevBrowserActivity
import java.io.File

/**
 * FileObserver IPC trigger for terminal-to-browser redirection.
 * Watches /dev/shm and /tmp for a trigger file (.open_url) written by xdg-open or CLI tools.
 * When written, immediately launches DevBrowserActivity with that URL.
 */
class BrowserUrlTriggerObserver(
    private val context: Context,
    private val watchDirs: List<File>
) {

    private val TAG = "BrowserUrlObserver"
    private val mainHandler = Handler(Looper.getMainLooper())
    // Polling + file reads happen off the main thread; only the browser
    // launch is posted back to it.
    private var pollThread: HandlerThread? = null
    private var pollHandler: Handler? = null

    private fun ensurePollThread(): Handler {
        val existing = pollHandler
        if (existing != null && pollThread?.isAlive == true) return existing
        val thread = HandlerThread("BrowserUrlPoll").apply { start() }
        pollThread = thread
        return Handler(thread.looper).also { pollHandler = it }
    }
    private val observers = mutableListOf<FileObserver>()
    @Volatile private var isRunning = false

    @Volatile private var pollDelayMs: Long = 2_500L

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            var found = false
            for (dir in watchDirs) {
                try {
                    val trigger1 = File(dir, ".open_url")
                    if (trigger1.exists() && trigger1.length() > 0) {
                        found = true
                        handleTriggerFile(trigger1)
                    }
                    val trigger2 = File(dir, "open_url")
                    if (trigger2.exists() && trigger2.length() > 0) {
                        found = true
                        handleTriggerFile(trigger2)
                    }
                } catch (ignored: Exception) {}
            }
            // Idle backoff (L1): FileObserver is primary; polling is only a
            // fallback, so idle checks stretch to 30s.
            pollDelayMs = if (found) 2_500L
            else (pollDelayMs * 2).coerceAtMost(30_000L)
            if (isRunning) {
                pollHandler?.postDelayed(this, pollDelayMs)
            }
        }
    }

    fun start() {
        if (isRunning) return
        isRunning = true

        for (dir in watchDirs) {
            try {
                if (!dir.exists()) {
                    dir.mkdirs()
                }
                val mask = @Suppress("DEPRECATION") (
                    FileObserver.CLOSE_WRITE or
                    FileObserver.MOVED_TO or
                    FileObserver.CREATE or
                    FileObserver.MODIFY
                )
                val observer = @Suppress("DEPRECATION") object : FileObserver(dir.absolutePath, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path == ".open_url" || path == "open_url") {
                            val triggerFile = File(dir, path)
                            handleTriggerFile(triggerFile)
                        }
                    }
                }
                observer.startWatching()
                observers.add(observer)
                Log.d(TAG, "Watching for browser open triggers in: ${dir.absolutePath}")
            } catch (e: Exception) {
                Log.w(TAG, "Could not start FileObserver for ${dir.absolutePath}: ${e.message}")
            }
        }

        // Start fallback polling check every 1.2s
        ensurePollThread().postDelayed(pollRunnable, 2500L)
    }

    @Volatile private var lastTriggeredUrl: String = ""
    @Volatile private var lastTriggeredTime: Long = 0L

    private fun cleanupAllTriggers() {
        for (dir in watchDirs) {
            try {
                File(dir, ".open_url").delete()
                File(dir, "open_url").delete()
                File(dir, ".open_url.tmp").delete()
            } catch (ignored: Exception) {}
        }
    }

    private fun handleTriggerFile(file: File) {
        try {
            if (!file.exists()) return
            if (java.nio.file.Files.isSymbolicLink(file.toPath())) {
                file.delete()
                return
            }
            if (file.length() > MAX_TRIGGER_BYTES) {
                Log.w(TAG, "Oversized URL trigger dropped (${file.length()} bytes)")
                cleanupAllTriggers()
                return
            }
            val url = file.readText().trim()
            if (url.isEmpty()) {
                // Just created by the shell; CLOSE_WRITE / the next poll
                // will retry once bytes arrive. Never sleep on any thread.
                return
            }
            // Only web URLs may be opened: a guest-writable trigger file
            // must not launch arbitrary schemes/intents.
            val scheme = url.substringBefore(':', "").lowercase()
            val resolvedUrl = when (scheme) {
                "http", "https" -> url
                // Guest xdg-open sends file:///home/ubuntu/... — map the
                // guest path to the host rootfs path before opening.
                "file" -> mapGuestFileUrl(url) ?: run {
                    Log.w(TAG, "Refusing unmappable guest file URL trigger")
                    cleanupAllTriggers()
                    return
                }
                else -> {
                    Log.w(TAG, "Refusing non-web URL trigger scheme: $scheme")
                    cleanupAllTriggers()
                    return
                }
            }

            // Immediately wipe all triggers in all watch dirs so other observers/polls don't double fire
            cleanupAllTriggers()

            // Debounce identical trigger within 2.5s
            val now = System.currentTimeMillis()
            if (resolvedUrl == lastTriggeredUrl && (now - lastTriggeredTime) < 2500L) {
                Log.d(TAG, "Ignoring duplicate URL trigger within 2.5s: $url")
                return
            }
            lastTriggeredUrl = resolvedUrl
            lastTriggeredTime = now

            Log.i(TAG, "Detected URL trigger from terminal: $url")
            mainHandler.post {
                try {
                    DevBrowserActivity.openUrl(context, resolvedUrl)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to launch browser for $url", e)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error handling trigger file: ${e.message}")
        }
    }

    /** Map a guest file:// URL to a host file:// URL, or null if outside
     *  the guest home/root/shared-storage areas the browser may open. */
    private fun mapGuestFileUrl(url: String): String? {
        val guestPath = try {
            java.net.URI(url).path ?: return null
        } catch (e: Exception) { return null }
        val rootfs = File(context.filesDir, "ubuntu-rootfs")
        val hostFile = when {
            guestPath.startsWith("/home/ubuntu/") || guestPath == "/home/ubuntu" ->
                File(rootfs, guestPath.removePrefix("/"))
            guestPath.startsWith("/root/") || guestPath == "/root" ->
                File(rootfs, guestPath.removePrefix("/"))
            guestPath.startsWith("/sdcard/") ->
                File(android.os.Environment.getExternalStorageDirectory(),
                    guestPath.removePrefix("/sdcard/"))
            else -> return null
        }
        val canonical = try { hostFile.canonicalFile } catch (e: Exception) { return null }
        return "file://" + canonical.absolutePath
    }

    companion object {
        private const val MAX_TRIGGER_BYTES = 8L * 1024L
    }

    fun stop() {
        isRunning = false
        pollHandler?.removeCallbacks(pollRunnable)
        pollThread?.quitSafely()
        pollThread = null
        pollHandler = null
        for (observer in observers) {
            try {
                observer.stopWatching()
            } catch (ignored: Exception) {}
        }
        observers.clear()
    }
}
