package com.mobilelinux.util

import android.content.Context
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.mobilelinux.device.DeviceCommands
import com.mobilelinux.device.DeviceControl
import com.mobilelinux.runtime.UbuntuRuntime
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
    private val mainHandler = Handler(Looper.getMainLooper())
    private val observers = mutableListOf<FileObserver>()
    private val control = DeviceControl(context, runtimeProvider)

    @Volatile private var isRunning = false
    @Volatile private var inFlight = false

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            scanForRequests()
            if (isRunning) mainHandler.postDelayed(this, POLL_INTERVAL_MS)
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
                        if (path != null && path.startsWith(RootfsIpcPaths.REQUEST_PREFIX)) {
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
        mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
        AnLixLog.write(context, tag, "INFO", "bridge watching ${watchDirs.joinToString()}")
    }

    fun stop() {
        isRunning = false
        mainHandler.removeCallbacks(pollRunnable)
        observers.forEach { runCatching { it.stopWatching() } }
        observers.clear()
    }

    private fun scanForRequests() {
        if (inFlight) return
        for (dir in watchDirs) {
            val files = runCatching {
                dir.listFiles { file: File -> file.name.startsWith(RootfsIpcPaths.REQUEST_PREFIX) }
            }.getOrNull() ?: continue
            for (file in files) {
                if (file.length() > 0L) {
                    handleRequestFile(file)
                    return
                }
            }
        }
    }

    private fun handleRequestFile(file: File) {
        if (inFlight) return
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
        inFlight = true
        AnLixLog.write(context, tag, "INFO", "request ${request.argv.joinToString(" ")}")
        scope.launch {
            val outcome = try {
                when (val decision = DeviceCommands.decide(request.argv)) {
                    is DeviceCommands.Decision.Immediate ->
                        DeviceControl.Outcome.Text(decision.exit, decision.text)
                    is DeviceCommands.Decision.Execute ->
                        control.execute(decision.action, decision.args)
                }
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
            inFlight = false
        }
    }

    /** tmp + rename, so the guest never polls a half-written reply. */
    private fun writeResponse(file: File, exit: Int, body: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        val wrote = runCatching {
            tmp.writeText(RootfsIpcPaths.encodeResponse(exit, body))
            tmp.setReadable(true, false)
            tmp.renameTo(file) || runCatching {
                file.writeText(RootfsIpcPaths.encodeResponse(exit, body))
            }.isSuccess
        }.getOrDefault(false)
        if (!wrote) AnLixLog.write(context, tag, "ERROR", "cannot write reply to ${file.absolutePath}")
        runCatching { if (tmp.exists()) tmp.delete() }
    }

    companion object {
        private const val POLL_INTERVAL_MS = 700L
    }
}
