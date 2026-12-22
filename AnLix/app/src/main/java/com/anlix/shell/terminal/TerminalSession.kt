package com.anlix.shell.terminal

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import java.util.UUID

/**
 * Represents a single terminal session (one proot/chroot process).
 */
@Parcelize
data class TerminalSession(
    val id: String = UUID.randomUUID().toString(),
    var name: String = "Terminal",
    var isAlive: Boolean = false,
    var errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    var workingDir: String? = null
) : Parcelable {

    companion object {
        fun createNamed(name: String) = TerminalSession(
            id = UUID.randomUUID().toString(),
            name = name
        )
    }
}

/**
 * Holds the running state of a session: process + I/O streams.
 */
class SessionProcess(
    val session: TerminalSession,
    val process: Process
) {
    val terminalBuffer = TerminalBuffer()
    var readerJob: kotlinx.coroutines.Job? = null
    var writerJob: kotlinx.coroutines.Job? = null

    /**
     * Ordered input queue drained by a dedicated writer coroutine, so
     * sendInput never blocks the caller (main thread key handling or the
     * output reader delivering a cursor-position response) on a full PTY.
     */
    // Bounded: a huge paste into a guest that is not reading stdin must
    // apply backpressure (trySend fails) instead of growing the heap
    // until the LMK kills the app and every session with it.
    val inputQueue = kotlinx.coroutines.channels.Channel<ByteArray>(256)
    var onProcessExited: (() -> Unit)? = null

    @Volatile
    var isKilled: Boolean = false
        private set

    val outputStream get() = process.outputStream  // write to stdin
    val inputStream get() = process.inputStream    // read from stdout
    val errorStream get() = process.errorStream    // read from stderr

    val isAlive: Boolean get() = try {
        process.exitValue()
        false
    } catch (e: IllegalThreadStateException) {
        true
    }

    fun kill() {
        isKilled = true
        readerJob?.cancel()
        writerJob?.cancel()
        inputQueue.close()
        try {
            outputStream.close()
        } catch (ignored: Exception) {}
        try {
            inputStream.close()
        } catch (ignored: Exception) {}
        try {
            errorStream.close()
        } catch (ignored: Exception) {}
        // Whole tree, not just proot: guest children would orphan (A2).
        // kill() may run on the main thread, so no grace wait here; the
        // descendant snapshot+SIGKILL still reaps the tree.
        com.anlix.shell.util.ProcessTree.killTree(process, graceMs = 0L)
    }
}
