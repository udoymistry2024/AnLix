package com.anlix.shell.util

import com.anlix.shell.runtime.RuntimeGuards
import java.io.File

/**
 * Kills a process AND its descendants (A2). destroy()/destroyForcibly()
 * reach only the direct proot child; guest children (apt, Xvnc, shells)
 * are reparented and keep running, holding locks and the phantom-process
 * budget. Descendants are snapshotted from /proc BEFORE signalling,
 * because once the parent dies the parent links are gone.
 */
object ProcessTree {

    fun pidOf(process: Process): Long = runCatching {
        process.javaClass.getMethod("pid").invoke(process) as Long
    }.getOrDefault(-1L)

    fun descendantPids(rootPid: Long): List<Int> {
        if (rootPid <= 0) return emptyList()
        val statByPid = HashMap<Long, String>()
        File("/proc").listFiles()?.forEach { dir ->
            val pid = dir.name.toLongOrNull() ?: return@forEach
            runCatching { File(dir, "stat").readText() }.getOrNull()
                ?.let { statByPid[pid] = it }
        }
        return RuntimeGuards.descendantPids(rootPid, statByPid)
    }

    /**
     * SIGTERM the root, wait [graceMs], SIGKILL survivors. Blocking; call
     * off the main thread when graceMs > 0.
     */
    fun killTree(process: Process, graceMs: Long = 2_000L) {
        val rootPid = pidOf(process)
        // Never signal ourselves: a wrong/reflected pid must not turn a
        // session teardown into an app suicide.
        if (rootPid == android.os.Process.myPid().toLong()) return
        val descendants = runCatching { descendantPids(rootPid) }
            .getOrDefault(emptyList())
            .filter { it > 1 && it != android.os.Process.myPid() }
        try {
            process.destroy()
            if (graceMs > 0 &&
                !process.waitFor(graceMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            ) {
                process.destroyForcibly()
            } else if (graceMs <= 0L) {
                process.destroyForcibly()
            }
        } catch (ignored: Exception) {
            try { process.destroyForcibly() } catch (ignored: Exception) {}
        }
        // Deepest first is not required for SIGKILL, but kill leaves before
        // parents so nothing respawns a child between signals.
        descendants.asReversed().forEach { pid ->
            try {
                android.system.Os.kill(pid, android.system.OsConstants.SIGKILL)
            } catch (ignored: Exception) {}
        }
    }
}
