package com.anlix.shell.ide.extension

import android.content.Context
import android.util.Log
import com.anlix.shell.runtime.UbuntuRuntime
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages persistent background interactive kernel sessions (e.g. Python for Jupyter Notebooks)
 * running inside the Ubuntu PRoot userland environment.
 */
class KernelSessionManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "KernelSessionManager"
        private const val READY_TIMEOUT_MS = 20_000L
        private const val EXECUTE_TIMEOUT_MS = 180_000L

        @Volatile
        private var instance: KernelSessionManager? = null

        fun getInstance(context: Context): KernelSessionManager {
            return instance ?: synchronized(this) {
                instance ?: KernelSessionManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val sessions = ConcurrentHashMap<String, ActiveKernelSession>()

    class ActiveKernelSession(
        val sessionId: String,
        val process: Process,
        val writer: BufferedWriter,
        val reader: BufferedReader
    ) {
        val pendingCallbacks = ConcurrentHashMap<String, (JSONObject) -> Unit>()

        @Volatile
        var isAlive: Boolean = true
    }

    private fun ensureKernelScriptInstalled(): Boolean {
        try {
            val runtime = UbuntuRuntime.getInstance(context)
            val rootfs = runtime.rootfsDir
            val target = File(rootfs, "usr/local/bin/kernel_runner.py")
            val assetBytes = context.assets.open("scripts/kernel_runner.py").use { it.readBytes() }
            // Compare content, not just size: a same-length update must install.
            val upToDate = target.isFile &&
                target.length() == assetBytes.size.toLong() &&
                target.readBytes().contentEquals(assetBytes)
            if (!upToDate) {
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, "kernel_runner.py.tmp")
                tmp.writeBytes(assetBytes)
                tmp.setReadable(true, false)
                tmp.setExecutable(true, false)
                if (!tmp.renameTo(target)) {
                    target.writeBytes(assetBytes)
                    tmp.delete()
                    target.setReadable(true, false)
                    target.setExecutable(true, false)
                }
            }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to install kernel_runner.py to rootfs", e)
            return false
        }
    }

    fun startSession(sessionId: String, onReady: (Boolean, String) -> Unit) {
        scope.launch {
            try {
                ensureKernelScriptInstalled()
                // A duplicate id replaces the old session instead of leaking it.
                sessions[sessionId]?.let { stop(sessionId) }
                val runtime = UbuntuRuntime.getInstance(context)
                val process = runtime.createSessionProcess(
                    sessionId = "kernel_$sessionId",
                    execCommand = "python3 -u /usr/local/bin/kernel_runner.py",
                    mergeStderr = false
                )

                val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
                val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))

                val session = ActiveKernelSession(sessionId, process, writer, reader)
                sessions[sessionId] = session

                // onReady fires only on the runner's {"event":"ready"} line,
                // on process exit before that, or on timeout — exactly once.
                val readyDelivered = AtomicBoolean(false)
                fun deliverReady(ok: Boolean, msg: String) {
                    if (readyDelivered.compareAndSet(false, true)) onReady(ok, msg)
                }

                scope.launch {
                    delay(READY_TIMEOUT_MS)
                    if (!readyDelivered.get()) {
                        deliverReady(false, "Kernel did not become ready in time")
                        stop(sessionId)
                    }
                }

                // Drain stderr so a chatty runtime cannot fill the pipe and
                // block the kernel; warnings belong in the log, not the protocol.
                scope.launch {
                    try {
                        BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { err ->
                            var errLine: String?
                            while (err.readLine().also { errLine = it } != null) {
                                Log.w(TAG, "kernel[$sessionId] stderr: $errLine")
                            }
                        }
                    } catch (ignored: Exception) {
                    }
                }

                // Reader loop
                scope.launch {
                    try {
                        var line: String? = null
                        while (session.isAlive && reader.readLine().also { line = it } != null) {
                            val lineStr = line?.trim() ?: continue
                            if (lineStr.isEmpty()) continue
                            try {
                                val json = JSONObject(lineStr)
                                if (json.optString("event") == "ready") {
                                    deliverReady(true, "Kernel ready")
                                    continue
                                }
                                val id = json.optString("id", "")
                                val callback = session.pendingCallbacks.remove(id)
                                callback?.invoke(json)
                            } catch (e: Exception) {
                                Log.e(TAG, "Failed to parse kernel line: $lineStr", e)
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Kernel reader closed for $sessionId: ${e.message}")
                    } finally {
                        session.isAlive = false
                        sessions.remove(sessionId, session)
                        deliverReady(false, "Kernel process exited before becoming ready")
                        failPending(session, "Kernel session ended")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start kernel session $sessionId", e)
                onReady(false, e.message ?: "Failed to start kernel")
            }
        }
    }

    /** Rejects every pending callback so callers never hang on a dead session. */
    private fun failPending(session: ActiveKernelSession, reason: String) {
        val pending = session.pendingCallbacks.entries.toList()
        session.pendingCallbacks.clear()
        for ((reqId, callback) in pending) {
            try {
                val err = JSONObject()
                err.put("id", reqId)
                err.put("status", "error")
                err.put("error", reason)
                callback(err)
            } catch (ignored: Exception) {
            }
        }
    }

    fun execute(sessionId: String, code: String, reqId: String, onResult: (JSONObject) -> Unit) {
        execute(sessionId, code, reqId, onResult, retriesLeft = 1)
    }

    private fun execute(
        sessionId: String,
        code: String,
        reqId: String,
        onResult: (JSONObject) -> Unit,
        retriesLeft: Int
    ) {
        val session = sessions[sessionId]
        if (session == null || !session.isAlive) {
            if (retriesLeft <= 0) {
                // Bounded: a kernel that cannot start must error, not loop forever.
                val err = JSONObject()
                err.put("id", reqId)
                err.put("status", "error")
                err.put("error", "Kernel session is not running")
                onResult(err)
                return
            }
            startSession(sessionId) { ok, msg ->
                if (ok) {
                    execute(sessionId, code, reqId, onResult, retriesLeft - 1)
                } else {
                    val err = JSONObject()
                    err.put("id", reqId)
                    err.put("status", "error")
                    err.put("error", "Kernel session start failed: $msg")
                    onResult(err)
                }
            }
            return
        }

        session.pendingCallbacks[reqId] = onResult
        scheduleCallbackTimeout(session, reqId)
        scope.launch {
            try {
                val req = JSONObject()
                req.put("action", "execute")
                req.put("id", reqId)
                req.put("code", code)
                synchronized(session.writer) {
                    session.writer.write(req.toString())
                    session.writer.newLine()
                    session.writer.flush()
                }
            } catch (e: Exception) {
                session.pendingCallbacks.remove(reqId)
                val err = JSONObject()
                err.put("id", reqId)
                err.put("status", "error")
                err.put("error", e.message ?: "Write failed")
                onResult(err)
            }
        }
    }

    private fun scheduleCallbackTimeout(session: ActiveKernelSession, reqId: String) {
        scope.launch {
            delay(EXECUTE_TIMEOUT_MS)
            val callback = session.pendingCallbacks.remove(reqId) ?: return@launch
            val err = JSONObject()
            err.put("id", reqId)
            err.put("status", "error")
            err.put("error", "Kernel execution timed out")
            try {
                callback(err)
            } catch (ignored: Exception) {
            }
        }
    }

    fun restart(sessionId: String, reqId: String, onResult: (JSONObject) -> Unit) {
        val session = sessions[sessionId]
        if (session == null || !session.isAlive) {
            startSession(sessionId) { ok, _ ->
                val res = JSONObject()
                res.put("id", reqId)
                res.put("status", if (ok) "ok" else "error")
                onResult(res)
            }
            return
        }

        session.pendingCallbacks[reqId] = onResult
        scheduleCallbackTimeout(session, reqId)
        scope.launch {
            try {
                val req = JSONObject()
                req.put("action", "restart")
                req.put("id", reqId)
                synchronized(session.writer) {
                    session.writer.write(req.toString())
                    session.writer.newLine()
                    session.writer.flush()
                }
            } catch (e: Exception) {
                session.pendingCallbacks.remove(reqId)
                val err = JSONObject()
                err.put("id", reqId)
                err.put("status", "error")
                onResult(err)
            }
        }
    }

    fun stop(sessionId: String) {
        val session = sessions.remove(sessionId) ?: return
        session.isAlive = false
        try {
            synchronized(session.writer) {
                session.writer.write("{\"action\":\"exit\"}\n")
                session.writer.flush()
            }
        } catch (ignored: Exception) {}
        try {
            com.anlix.shell.util.ProcessTree.killTree(session.process, graceMs = 0L)
        } catch (ignored: Exception) {}
        runCatching { session.writer.close() }
        runCatching { session.reader.close() }
        runCatching { session.process.inputStream.close() }
        runCatching { session.process.errorStream.close() }
        runCatching { session.process.outputStream.close() }
        failPending(session, "Kernel session stopped")
    }

    data class ManagedProcess(
        val processId: String,
        val process: Process,
        val writer: BufferedWriter,
        val reader: BufferedReader,
        val errorReader: BufferedReader
    ) {
        @Volatile
        var isAlive: Boolean = true
    }

    private val managedProcesses = ConcurrentHashMap<String, ManagedProcess>()

    fun spawnProcess(
        processId: String,
        command: String,
        workingDir: String? = null,
        onOutput: (processId: String, event: String, data: String) -> Unit
    ) {
        scope.launch {
            try {
                // A duplicate id replaces (and kills) the previous process.
                managedProcesses[processId]?.let { killProcess(processId) }
                val runtime = UbuntuRuntime.getInstance(context)
                val process = runtime.createSessionProcess(
                    sessionId = "proc_$processId",
                    execCommand = command,
                    initialWorkingDir = workingDir,
                    mergeStderr = false
                )

                val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
                val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
                val errReader = BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8))

                val mp = ManagedProcess(processId, process, writer, reader, errReader)
                managedProcesses[processId] = mp

                onOutput(processId, "spawned", "Process started")

                // Stdout reader
                scope.launch {
                    try {
                        var line: String? = null
                        while (mp.isAlive && reader.readLine().also { line = it } != null) {
                            val l = line ?: continue
                            onOutput(processId, "stdout", l)
                        }
                    } catch (ignored: Exception) {
                    } finally {
                        if (mp.isAlive) {
                            // EOF on stdout can precede actual exit; wait so the
                            // real exit code is reported instead of a fake 0.
                            val code = try {
                                process.waitFor()
                            } catch (_: Exception) {
                                try { process.exitValue() } catch (_: Exception) { -1 }
                            }
                            mp.isAlive = false
                            managedProcesses.remove(processId, mp)
                            onOutput(processId, "exit", code.toString())
                        }
                    }
                }

                // Stderr reader
                scope.launch {
                    try {
                        var line: String? = null
                        while (mp.isAlive && errReader.readLine().also { line = it } != null) {
                            val l = line ?: continue
                            onOutput(processId, "stderr", l)
                        }
                    } catch (ignored: Exception) {}
                }

            } catch (e: Exception) {
                Log.e(TAG, "Failed to spawn process $processId: ${e.message}", e)
                onOutput(processId, "error", e.message ?: "Failed to spawn process")
            }
        }
    }

    fun writeProcessStdin(processId: String, data: String): Boolean {
        val mp = managedProcesses[processId] ?: return false
        return try {
            synchronized(mp.writer) {
                mp.writer.write(data)
                mp.writer.flush()
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    fun killProcess(processId: String): Boolean {
        val mp = managedProcesses.remove(processId) ?: return false
        mp.isAlive = false
        try {
            com.anlix.shell.util.ProcessTree.killTree(mp.process, graceMs = 0L)
        } catch (ignored: Exception) {}
        // Closing the streams is what releases the reader coroutines and
        // file descriptors; destroy() alone left both hanging whenever a
        // guest child kept stdout open.
        runCatching { mp.writer.close() }
        runCatching { mp.reader.close() }
        runCatching { mp.errorReader.close() }
        runCatching { mp.process.inputStream.close() }
        runCatching { mp.process.errorStream.close() }
        runCatching { mp.process.outputStream.close() }
        return true
    }

    /** Stops every kernel session and spawned process owned by an extension. */
    fun stopExtension(extensionId: String) {
        val prefix = "ext_${extensionId}_"
        for (id in sessions.keys.filter { it.startsWith(prefix) }) {
            stop(id)
        }
        for (id in managedProcesses.keys.filter { it.startsWith(prefix) }) {
            killProcess(id)
        }
    }

    fun stopAll() {
        for (id in sessions.keys) {
            stop(id)
        }
        for (id in managedProcesses.keys) {
            killProcess(id)
        }
    }
}
