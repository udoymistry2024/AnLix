package com.anlix.shell.util

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import com.anlix.shell.BuildConfig
import com.anlix.shell.service.DownloadHistoryStore
import com.anlix.shell.service.PackageInstallationManager.InstallPhase
import com.anlix.shell.service.QueueTabModel
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One shareable debug report for support: crash logs, previous-exit records,
 * recent download failures and the tail of the AnLix event log in a single
 * text file. Before this, the crash folder was unreachable without adb and the
 * Settings export covered only the event log, so a crash on a user's phone
 * could not be reported at all.
 *
 * The bundle is capped near 1 MB so it survives messengers and email; sections
 * are written most-important first and the event-log tail absorbs truncation.
 */
object DebugReportExport {

    private const val MAX_TOTAL_CHARS = 1_000_000
    private const val MAX_CRASH_FILE_CHARS = 32_000
    private const val MAX_FAILURES = 10
    private const val MAX_FAILURE_LOG_CHARS = 4_000
    private const val EVENT_LOG_TAIL_BYTES = 384 * 1024

    /** Subfolder of cacheDir; must stay in sync with res/xml/file_paths.xml. */
    private const val REPORT_DIR = "debug-reports"

    private val stampFormat = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
    private val readableFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US)

    /**
     * Builds the report file in cacheDir. Blocking disk I/O — call off the main
     * thread. Returns null only if the file itself cannot be written; missing
     * sections are reported as "(none)" instead of failing the whole export.
     */
    @Synchronized
    fun buildBundle(context: Context): File? {
        val appContext = context.applicationContext
        return try {
            val dir = File(appContext.cacheDir, REPORT_DIR)
            if (!dir.exists() && !dir.mkdirs()) return null
            // Keep the newest few; deleting all raced a share sheet that
            // was still reading the previous bundle (S8).
            dir.listFiles()?.sortedByDescending { it.lastModified() }
                ?.drop(2)?.forEach { it.delete() }
            val now = Date()
            val out = File(
                dir,
                "anlix-debug-report-${stampFormat.format(now)}-${System.nanoTime()}.txt"
            )
            out.writeText(render(appContext, now))
            out
        } catch (ignored: Exception) {
            null
        }
    }

    /**
     * Opens the system share sheet for a built report. The FileProvider URI is
     * readable only by the app the user picks, via the grant flag.
     */
    fun share(context: Context, report: File): Boolean {
        return try {
            val uri = FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", report
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "AnLix debug report")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(send, "Share debug log"))
            true
        } catch (ignored: Exception) {
            false
        }
    }

    private fun render(context: Context, now: Date): String {
        val body = StringBuilder()
        body.append("AnLix debug report\n")
        body.append("Generated: ").append(readableFormat.format(now)).append('\n')
        body.append("App version: ").append(BuildConfig.VERSION_NAME)
            .append(" (build ").append(BuildConfig.VERSION_CODE).append(")\n")
        body.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append('\n')
        body.append("Android: ").append(Build.VERSION.RELEASE)
            .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")

        appendCrashSection(context, body)
        appendDownloadFailures(context, body)
        appendEventLog(context, body)
        return body.toString()
    }

    /** Crash stack traces and previous-exit records from filesDir/crash. */
    private fun appendCrashSection(context: Context, body: StringBuilder) {
        body.append("\n===== Crash logs =====\n")
        val crashDir = File(context.filesDir, "crash")
        val files = crashDir.listFiles { f: File ->
            f.isFile && (f.name.startsWith("crash-") || f.name.startsWith("exit-info-"))
        }?.sortedByDescending { it.lastModified() }.orEmpty()
        if (files.isEmpty()) {
            body.append("(none recorded)\n")
            return
        }
        files.forEach { file ->
            body.append("\n--- ").append(file.name).append(" ---\n")
            // The top of a stack trace names the failure, so keep the head.
            val text = runCatching { file.readText() }.getOrDefault("(unreadable)")
            appendCapped(body, headCapped(text, MAX_CRASH_FILE_CHARS))
            body.append('\n')
        }
    }

    /** Recent failed downloads with their captured logs, newest first. */
    private fun appendDownloadFailures(context: Context, body: StringBuilder) {
        body.append("\n===== Download failures =====\n")
        val failures = runCatching { DownloadHistoryStore.loadHistory(context) }
            .getOrDefault(emptyList())
            .filter { it.phase == InstallPhase.FAILED }
            .sortedByDescending { it.finishedAt ?: it.startedAt }
            .take(MAX_FAILURES)
        if (failures.isEmpty()) {
            body.append("(none recorded)\n")
            return
        }
        failures.forEach { entry ->
            body.append('\n').append(entry.name)
                .append(" (").append(entry.packageId).append(", ")
                .append(entry.operation.name.lowercase()).append(") — ")
                .append(QueueTabModel.displayStage(entry))
            entry.finishedAt?.takeIf { it > 0 }?.let {
                body.append(" · ").append(readableFormat.format(Date(it)))
            }
            body.append('\n')
            val log = entry.errorLog?.takeIf { it.isNotBlank() }
            if (log == null) {
                body.append("(no log captured)\n")
            } else {
                // Failure reasons sit at the end of an install log: keep the tail.
                appendCapped(body, tailCapped(log, MAX_FAILURE_LOG_CHARS))
                body.append('\n')
            }
        }
    }

    /** Tail of the newest AnLix event log; absorbs whatever budget is left. */
    private fun appendEventLog(context: Context, body: StringBuilder) {
        body.append("\n===== AnLix event log (tail) =====\n")
        val tail = AnLixLog.readRecent(context, EVENT_LOG_TAIL_BYTES)
        if (tail.isBlank()) {
            body.append("(no log lines written yet)\n")
            return
        }
        appendCapped(body, tail)
        body.append('\n')
    }

    /** Appends as much of [text] as the total budget allows, noting any cut. */
    private fun appendCapped(body: StringBuilder, text: String) {
        val remaining = MAX_TOTAL_CHARS - body.length
        if (remaining <= 0) return
        if (text.length <= remaining) {
            body.append(text)
        } else {
            body.append(text.take(remaining))
            body.append("\n[... truncated to keep the report shareable ...]")
        }
    }

    private fun headCapped(text: String, maxChars: Int): String =
        if (text.length <= maxChars) text
        else text.take(maxChars) + "\n[... truncated ...]"

    private fun tailCapped(text: String, maxChars: Int): String =
        if (text.length <= maxChars) text
        else "[... truncated ...]\n" + text.takeLast(maxChars)
}
