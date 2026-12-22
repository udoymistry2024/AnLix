package com.anlix.shell.util

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * On-device log for the parts of AnLix that a user cannot see: extraction, setup,
 * proot spawn failures, apt repair, the device bridge and volume imports. Without it
 * a bug on a phone is unreportable, because adb is not attached.
 *
 * Files live in filesDir/logs and are capped, so a long-running install cannot fill
 * internal storage — which is where the rootfs also lives.
 */
object AnLixLog {

    private const val MAX_FILE_BYTES = 2L * 1024L * 1024L
    private const val KEEP_ROTATIONS = 3
    private const val MAX_LOG_FILES = 4
    private const val MAX_MESSAGE_LENGTH = 500

    private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var writesSincePrune = 0

    private val writerExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AnLixLog").apply { isDaemon = true }
    }

    /**
     * Queues one line off the caller's thread. Spawn and command paths must not pay
     * for disk I/O, and a StrictMode hit on the main thread is worse than a lost line.
     */
    fun write(context: Context, tag: String, level: String, message: String) {
        val appContext = context.applicationContext
        try {
            writerExecutor.execute { append(appContext, tag, level, message) }
        } catch (ignored: Exception) {}
    }

    /** One log line, pure so it can be unit tested without a Context. */
    fun line(tag: String, level: String, message: String, now: Long = System.currentTimeMillis()): String {
        val stamp = synchronized(timeFormat) { timeFormat.format(Date(now)) }
        val flattened = com.anlix.shell.runtime.RuntimeGuards.redactSecrets(message)
            .replace('\n', ' ').replace('\r', ' ').take(MAX_MESSAGE_LENGTH)
        return "$stamp [$level] $tag: $flattened"
    }

    fun logDir(context: Context): File {
        val dir = File(context.filesDir, "logs")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun currentDate(now: Long = System.currentTimeMillis()): String =
        synchronized(dayFormat) { dayFormat.format(Date(now)) }

    /**
     * Appends one line. Call this from an IO dispatcher — it is synchronous by design
     * so that a crash immediately after the write still leaves the line on disk.
     */
    @Synchronized
    fun append(
        context: Context,
        tag: String,
        level: String,
        message: String,
        now: Long = System.currentTimeMillis()
    ) {
        // Legacy migration first: it copies the primary trail, so running it
        // after this line lands would mirror the line twice. Fail-open.
        GuestLogMirror.prepare(context)
        val formatted = line(tag, level, message, now)
        try {
            val dir = logDir(context)
            val file = File(dir, "anlix-${currentDate(now)}.log")
            var rotated = false
            if (file.length() > MAX_FILE_BYTES) {
                rotate(file)
                rotated = true
            }
            file.appendText(formatted + "\n")
            // Listing+sorting the directory on every line is wasteful; the
            // file count only grows on rotation or a new day.
            if (rotated || ++writesSincePrune >= 100) {
                writesSincePrune = 0
                prune(dir)
            }
        } catch (ignored: Exception) {
            // Logging must never be the reason a feature fails.
        }
        // Guest-visible copy (~/anlix-logs/anlix.log) so Bridge SSH can read
        // it live; separate fail-open path, primary above is authoritative.
        GuestLogMirror.appendEvent(context, formatted, now)
    }

    /** anlix.log → anlix.log.1 → .2 → .3, oldest dropped. */
    private fun rotate(file: File) {
        try {
            val oldest = File("${file.absolutePath}.$KEEP_ROTATIONS")
            if (oldest.exists()) oldest.delete()
            for (index in KEEP_ROTATIONS - 1 downTo 1) {
                val from = File("${file.absolutePath}.$index")
                if (from.exists()) from.renameTo(File("${file.absolutePath}.${index + 1}"))
            }
            file.renameTo(File("${file.absolutePath}.1"))
        } catch (ignored: Exception) {}
    }

    /** Caps the trail at MAX_LOG_FILES, so worst-case on-disk size stays bounded. */
    private fun prune(dir: File) {
        try {
            val logs = dir.listFiles { f: File -> f.isFile && f.name.startsWith("anlix-") }
                ?.sortedByDescending { it.lastModified() }
                ?: return
            logs.drop(MAX_LOG_FILES).forEach { it.delete() }
        } catch (ignored: Exception) {}
    }

    /** Tail of the newest log, for an in-app status row or a crash dialog. */
    fun readRecent(context: Context, maxBytes: Int = 64 * 1024): String {
        return try {
            val newest = logDir(context).listFiles { f: File -> f.isFile && f.name.startsWith("anlix-") }
                ?.maxByOrNull { it.lastModified() } ?: return ""
            if (maxBytes <= 0) return ""
            // Read only the tail instead of the whole (up to 2 MB) file.
            java.io.RandomAccessFile(newest, "r").use { raf ->
                val length = raf.length()
                val start = maxOf(0L, length - maxBytes)
                raf.seek(start)
                val buffer = ByteArray((length - start).toInt())
                raf.readFully(buffer)
                String(buffer, Charsets.UTF_8)
            }
        } catch (ignored: Exception) {
            ""
        }
    }

    /** Flattens the current log into cacheDir so it can be shared as one file. */
    fun exportForSharing(context: Context): File? {
        return try {
            val dir = logDir(context)
            val logs = dir.listFiles { f: File -> f.isFile && f.name.startsWith("anlix-") }
                ?.sortedBy { it.lastModified() }
                ?: return null
            if (logs.isEmpty()) return null
            val out = File(context.cacheDir, "anlix-debug-log.txt")
            out.bufferedWriter().use { writer ->
                writer.write("# AnLix debug log — ${currentDate()} (${logs.size} file(s))\n\n")
                logs.forEach { log ->
                    writer.write("=== ${log.name} ===\n")
                    runCatching {
                        log.bufferedReader().use { reader -> reader.copyTo(writer) }
                    }
                    writer.write("\n")
                }
            }
            out
        } catch (ignored: Exception) {
            null
        }
    }
}
