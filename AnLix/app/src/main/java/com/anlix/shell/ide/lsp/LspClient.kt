package com.anlix.shell.ide.lsp

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One language-server process spoken to over stdio JSON-RPC.
 *
 * The process is a guest (PRoot) child started by the manager; this class
 * owns its pipes: a reader thread for framed messages, a drain thread for
 * stderr (an undrained pipe would block the server), and synchronized
 * writes. Requests are async with caller timeouts so the IDE never waits
 * on a slow or hung server.
 */
class LspClient(
    private val process: Process,
    private val tag: String,
    private val onNotification: (method: String, params: Any?) -> Unit,
    private val onExit: () -> Unit
) {
    class LspException(message: String) : Exception(message)

    private val nextId = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<Any?>>()
    private val writeLock = Any()
    private val stopped = AtomicBoolean(false)
    private val exitNotified = AtomicBoolean(false)

    @Volatile
    var isAlive: Boolean = true
        private set

    fun start() {
        Thread({ readLoop(process.inputStream) }, "anlix-lsp-$tag-reader").apply {
            isDaemon = true
            start()
        }
        Thread({ drainStderr(process.errorStream) }, "anlix-lsp-$tag-stderr").apply {
            isDaemon = true
            start()
        }
    }

    private fun readLoop(input: InputStream) {
        val decoder = LspFraming.Decoder()
        val chunk = ByteArray(16384)
        try {
            while (!stopped.get()) {
                val read = input.read(chunk)
                if (read < 0) break
                if (read == 0) continue
                for (body in decoder.feed(chunk, read)) {
                    handleMessage(body)
                }
            }
        } catch (e: Exception) {
            if (!stopped.get()) {
                Log.w(TAG, "lsp[$tag] reader ended: ${e.message}")
            }
        } finally {
            isAlive = false
            failAllPending("language server exited")
            if (exitNotified.compareAndSet(false, true)) {
                try {
                    onExit()
                } catch (ignored: Exception) {
                }
            }
        }
    }

    private fun drainStderr(input: InputStream) {
        try {
            val buffer = ByteArray(4096)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                // Drain only; server stderr can contain project paths and
                // is not shown to the user or written to shared logs.
            }
        } catch (ignored: Exception) {
        }
    }

    private fun handleMessage(body: String) {
        val message = try {
            LspJson.parse(body).asLspObject()
        } catch (e: Exception) {
            Log.w(TAG, "lsp[$tag] unparsable message dropped")
            return
        } ?: return
        val method = message["method"].asLspString()
        val id = message["id"]
        when {
            method != null && id != null -> handleServerRequest(id, method, message["params"])
            method != null -> {
                try {
                    onNotification(method, message["params"])
                } catch (e: Exception) {
                    Log.w(TAG, "lsp[$tag] notification handler failed: ${e.message}")
                }
            }
            id != null -> {
                val numericId = id.asLspInt()?.toLong()
                val deferred = numericId?.let { pending.remove(it) } ?: return
                val error = message["error"].asLspObject()
                if (error != null) {
                    val text = error["message"].asLspString() ?: "server error"
                    deferred.completeExceptionally(LspException(text))
                } else {
                    deferred.complete(message["result"])
                }
            }
        }
    }

    /** Requests the server sends us; answer the few that matter. */
    private fun handleServerRequest(id: Any, method: String, params: Any?) {
        val response: Map<String, Any?> = when (method) {
            "workspace/configuration" -> {
                val items = params.asLspObject()?.get("items").asLspArray().orEmpty()
                LspMessages.resultResponse(id, items.map { null })
            }
            "window/workDoneProgress/create",
            "client/registerCapability",
            "client/unregisterCapability" ->
                LspMessages.resultResponse(id, null)
            // The IDE never lets a server edit files on its own.
            "workspace/applyEdit" ->
                LspMessages.resultResponse(id, mapOf("applied" to false))
            else -> LspMessages.errorResponse(id, -32601, "method not supported: $method")
        }
        writeMessage(response)
    }

    suspend fun request(method: String, params: Any?, timeoutMs: Long): Any? {
        if (!isAlive || stopped.get()) throw LspException("language server is not running")
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<Any?>()
        pending[id] = deferred
        try {
            writeMessage(LspMessages.request(id, method, params))
        } catch (e: Exception) {
            pending.remove(id)
            throw LspException("could not write to language server: ${e.message}")
        }
        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (result == null && !deferred.isCompleted) {
            pending.remove(id)
            throw LspException("$method timed out")
        }
        return deferred.await()
    }

    fun notify(method: String, params: Any?) {
        if (!isAlive || stopped.get()) return
        try {
            writeMessage(LspMessages.notification(method, params))
        } catch (e: Exception) {
            Log.w(TAG, "lsp[$tag] notify $method failed: ${e.message}")
        }
    }

    private fun writeMessage(message: Map<String, Any?>) {
        val bytes = LspFraming.encode(LspJson.stringify(message))
        synchronized(writeLock) {
            val out = process.outputStream
            out.write(bytes)
            out.flush()
        }
    }

    private fun failAllPending(reason: String) {
        val waiting = pending.values.toList()
        pending.clear()
        for (deferred in waiting) {
            deferred.completeExceptionally(LspException(reason))
        }
    }

    /**
     * Graceful stop: shutdown request, exit notification, close stdin
     * (servers exit on EOF), then destroy, then force-destroy. Blocking;
     * call from a background dispatcher. Safe to call twice.
     */
    suspend fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        val wasAlive = isAlive
        isAlive = false
        if (wasAlive) {
            try {
                withTimeoutOrNull(SHUTDOWN_TIMEOUT_MS) {
                    val id = nextId.getAndIncrement()
                    val deferred = CompletableDeferred<Any?>()
                    pending[id] = deferred
                    writeMessage(LspMessages.request(id, "shutdown", null))
                    deferred.await()
                }
            } catch (ignored: Exception) {
            }
            try {
                writeMessage(LspMessages.notification("exit", null))
            } catch (ignored: Exception) {
            }
        }
        failAllPending("language server stopped")
        try {
            process.outputStream.close()
        } catch (ignored: Exception) {
        }
        try {
            if (!process.waitFor(EXIT_GRACE_MS, TimeUnit.MILLISECONDS)) {
                process.destroy()
                if (!process.waitFor(EXIT_GRACE_MS, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(EXIT_GRACE_MS, TimeUnit.MILLISECONDS)
                }
            }
        } catch (ignored: Exception) {
            try {
                process.destroyForcibly()
            } catch (ignored2: Exception) {
            }
        }
        try {
            process.inputStream.close()
        } catch (ignored: Exception) {
        }
        try {
            process.errorStream.close()
        } catch (ignored: Exception) {
        }
    }

    companion object {
        private const val TAG = "LspClient"
        private const val SHUTDOWN_TIMEOUT_MS = 1500L
        private const val EXIT_GRACE_MS = 1500L
    }
}
