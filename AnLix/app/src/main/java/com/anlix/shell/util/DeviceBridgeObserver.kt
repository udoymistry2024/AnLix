package com.anlix.shell.util

import android.content.Context
import android.os.FileObserver
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.anlix.shell.device.DeviceCommands
import com.anlix.shell.device.DeviceControl
import com.anlix.shell.runtime.UbuntuRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File

/**
 * Answers `anlix` requests written by the guest CLI.
 *
 * Same shape as [BrowserUrlTriggerObserver], which this replaces for the URL path too:
 * a FileObserver for immediacy plus a slow poll, because PRoot's bind layer does not
 * always deliver inotify events for files created by the guest.
 *
 * It lives in LinuxService rather than an Activity so the bridge keeps working when the
 * terminal is closed — a phone-control channel that dies with the UI is not a channel.
 */
class DeviceBridgeObserver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val runtimeProvider: () -> UbuntuRuntime,
    private val watchDirs: List<File>
) {

    private val tag = "DeviceBridge"
    // Polling scans directories; that must not happen on the main thread.
    private var pollThread: HandlerThread? = null
    private var pollHandler: Handler? = null

    private fun ensurePollThread(): Handler {
        val existing = pollHandler
        if (existing != null && pollThread?.isAlive == true) return existing
        val thread = HandlerThread("DeviceBridgePoll").apply { start() }
        pollThread = thread
        return Handler(thread.looper).also { pollHandler = it }
    }
    private val observers = mutableListOf<FileObserver>()
    private val control = DeviceControl(context, runtimeProvider)

    @Volatile private var isRunning = false

    // Atomic claim: FileObserver callbacks and the poller race each other.
    private val inFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile private var pollDelayMs: Long = POLL_INTERVAL_MS

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val found = scanForRequests()
            // Idle backoff (L1): FileObserver is primary.
            pollDelayMs = if (found) POLL_INTERVAL_MS
            else (pollDelayMs * 2).coerceAtMost(30_000L)
            if (isRunning) pollHandler?.postDelayed(this, pollDelayMs)
        }
    }

    fun start() {
        if (isRunning) return
        isRunning = true
        for (dir in watchDirs) {
            try {
                if (!dir.exists()) dir.mkdirs()
                val mask = @Suppress("DEPRECATION") (
                    FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.CREATE or FileObserver.MODIFY
                    )
                val observer = @Suppress("DEPRECATION") object : FileObserver(dir.absolutePath, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        // Never claim the guest's staging file: it also starts
                        // with REQUEST_PREFIX, and deleting it mid-write made
                        // the CLI report "cannot write" (found live via SSH).
                        if (path != null && RootfsIpcPaths.isRequestName(path)) {
                            handleRequestFile(File(dir, path))
                        }
                    }
                }
                observer.startWatching()
                observers.add(observer)
            } catch (e: Exception) {
                Log.w(tag, "FileObserver failed for ${dir.absolutePath}: ${e.message}")
            }
        }
        ensurePollThread().postDelayed(pollRunnable, POLL_INTERVAL_MS)
        AnLixLog.write(context, tag, "INFO", "bridge watching ${watchDirs.joinToString()}")
    }

    fun stop() {
        isRunning = false
        pollHandler?.removeCallbacks(pollRunnable)
        pollThread?.quitSafely()
        pollThread = null
        pollHandler = null
        observers.forEach { runCatching { it.stopWatching() } }
        observers.clear()
    }

    private fun scanForRequests(): Boolean {
        if (inFlight.get()) return true
        var found = false
        for (dir in watchDirs) {
            val files = runCatching {
                dir.listFiles { file: File -> RootfsIpcPaths.isRequestName(file.name) }
            }.getOrNull() ?: continue
            for (file in files) {
                if (file.length() > 0L) {
                    handleRequestFile(file)
                    return true
                }
            }
        }
        return found
    }

    private fun handleRequestFile(file: File) {
        if (!inFlight.compareAndSet(false, true)) return
        var launched = false
        try {
            // Never follow a symlink planted in the guest-writable dir:
            // reading it could exfiltrate, and the response path derived
            // from it could overwrite a private file.
            if (java.nio.file.Files.isSymbolicLink(file.toPath())) {
                runCatching { file.delete() }
                return
            }
            if (file.length() > MAX_REQUEST_BYTES) {
                AnLixLog.write(context, tag, "WARN", "oversized request dropped (${file.length()} bytes)")
                runCatching { file.delete() }
                return
            }
            val text = runCatching { file.readText() }.getOrNull()
            val request = text?.let { RootfsIpcPaths.parseRequest(it) }
            if (request == null) {
                // Either a partial write the poll will catch later, or a stale leftover.
                if (text.isNullOrEmpty() && file.length() == 0L) return
                runCatching { file.delete() }
                return
            }
            runCatching { file.delete() }
            val responseFile = File(
                file.parentFile,
                RootfsIpcPaths.RESPONSE_PREFIX + file.name.removePrefix(RootfsIpcPaths.REQUEST_PREFIX)
            )
            AnLixLog.write(context, tag, "INFO", "request ${request.argv.joinToString(" ")}")
            launched = true
            scope.launch {
                try {
                    val outcome = try {
                        when (val decision = DeviceCommands.decide(request.argv)) {
                            is DeviceCommands.Decision.Immediate ->
                                DeviceControl.Outcome.Text(decision.exit, decision.text)
                            is DeviceCommands.Decision.Execute ->
                                control.execute(decision.action, decision.args)
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Log.w(tag, "Command failed: ${e.message}")
                        AnLixLog.write(context, tag, "ERROR", "execute ${request.argv}: ${e.message}")
                        DeviceControl.Outcome.Text(1, "anlix: ${e.message ?: "the bridge could not run this command"}")
                    }
                    val body = when (outcome) {
                        is DeviceControl.Outcome.Text -> outcome.body
                        is DeviceControl.Outcome.Handoff -> {
                            runCatching { context.startActivity(outcome.intent) }
                                .onFailure { AnLixLog.write(context, tag, "WARN", "panel start failed: ${it.message}") }
                            control.presentHandoffNotification(outcome)
                            outcome.body
                        }
                    }
                    val exit = when (outcome) {
                        is DeviceControl.Outcome.Text -> outcome.exit
                        is DeviceControl.Outcome.Handoff -> outcome.exit
                    }
                    writeResponse(responseFile, exit, body)
                } finally {
                    // Chain15: any failure above must release the bridge,
                    // or every later anlix command is silently ignored.
                    inFlight.set(false)
                }
            }
        } finally {
            if (!launched) inFlight.set(false)
        }
    }

    /** tmp + rename, so the guest never polls a half-written reply. */
    private fun writeResponse(file: File, exit: Int, body: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        val wrote = runCatching {
            // A planted symlink at either path must be removed, never
            // followed: writeText through it would overwrite its target
            // (and setReadable would make that target world-readable).
            if (java.nio.file.Files.isSymbolicLink(tmp.toPath())) tmp.delete()
            if (java.nio.file.Files.isSymbolicLink(file.toPath())) file.delete()
            tmp.writeText(RootfsIpcPaths.encodeResponse(exit, body))
            tmp.setReadable(true, false)
            tmp.renameTo(file) || run {
                file.delete()
                tmp.renameTo(file)
            }
        }.getOrDefault(false)
        if (!wrote) AnLixLog.write(context, tag, "ERROR", "cannot write reply to ${file.absolutePath}")
        runCatching { if (tmp.exists()) tmp.delete() }
    }

    companion object {
        private const val POLL_INTERVAL_MS = 2000L
        private const val MAX_REQUEST_BYTES = 64L * 1024L
    }
}
