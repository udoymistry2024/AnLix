package com.anlix.shell.util

import android.content.Context
import com.anlix.shell.runtime.RuntimeGuards
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Live, guest-readable mirror of the two logs support actually needs:
 *
 *  - the AnLix event log ([AnLixLog], primary copy in filesDir/logs), and
 *  - Libraries install/uninstall output + terminal error records (primary
 *    copy is only the in-memory lastErrorLog plus the capped history in
 *    SharedPreferences, which is why failures used to need Share logs).
 *
 * The mirror lives at guest `~/anlix-logs/` — host side that is
 * `filesDir/ubuntu-rootfs/home/ubuntu/anlix-logs`, inside the rootfs tree
 * PRoot/chroot already exposes, so no extra bind mount is needed and the
 * Muse Bridge user (`ubuntu`, home /home/ubuntu) can simply
 * `tail -F ~/anlix-logs/install.log` over SSH while an install runs.
 *
 * Safety rules, in order:
 *  - Fail-open: every entry point swallows its own failures. A broken,
 *    deleted or guest-corrupted mirror must never break logging, an
 *    install, or the app.
 *  - The guest owns its home, so it can delete these files, replace them
 *    with symlinks/directories, or fill them with junk. Symlinks are never
 *    followed (a link named install.log pointing at ~/.ssh/authorized_keys
 *    must not receive log appends): link/directory squatters on a managed
 *    name are removed and recreated as regular files, appends use
 *    NOFOLLOW_LINKS, and a symlinked home/ubuntu or anlix-logs parent
 *    aborts the mirror instead of writing through it.
 *  - Bounded: anlix.log 1 MiB + .1, install.log 2 MiB + .1 — 6 MiB of
 *    managed files total, plus a small README. Stray extra rotations
 *    (anlix.log.2, …) are pruned so the cap cannot be dodged by renaming.
 *  - Secrets are redacted with [RuntimeGuards.redactSecrets] on everything
 *    mirrored, including migrated legacy logs, and install output is
 *    cleaned with [InstallLogFormat] so progress-bar repaints do not bury
 *    the failure line.
 *  - Nothing is created before the rootfs exists: creating
 *    filesDir/ubuntu-rootfs early would fight rootfs extraction/promotion.
 *    Until `ubuntu-rootfs/usr` is present the mirror is a no-op and the
 *    legacy migration stays pending; the primary logs keep everything.
 */
object GuestLogMirror {

    const val GUEST_DIR = "/home/ubuntu/anlix-logs"
    const val EVENT_FILE = "anlix.log"
    const val INSTALL_FILE = "install.log"
    const val README_FILE = "README.txt"

    const val MAX_EVENT_BYTES = 1L * 1024L * 1024L
    const val MAX_INSTALL_BYTES = 2L * 1024L * 1024L

    /** anlix.log + anlix.log.1 + install.log + install.log.1. */
    const val MAX_MANAGED_BYTES = 2 * MAX_EVENT_BYTES + 2 * MAX_INSTALL_BYTES

    private const val MAX_INSTALL_LINE_CHARS = 2_000
    private const val MAX_README_BYTES = 4_096L

    // Host-side markers (filesDir/logs, not guest-visible): the guest
    // deleting the mirror must not trigger a re-migration that duplicates
    // the legacy logs, so "already migrated" cannot live in the guest.
    private const val EVENT_MARKER = ".guest-mirror-event-v1"
    private const val INSTALL_MARKER = ".guest-mirror-install-v1"

    private val lock = Any()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val stampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    /**
     * Supplies the legacy install-history text for one-time migration.
     * Registered by AnLixApp (which can see DownloadHistoryStore) so this
     * util does not depend on the service layer. Null = not registered yet:
     * install migration stays pending instead of being marked done empty.
     */
    @Volatile
    private var installHistoryProvider: (() -> String)? = null

    /** filesDir path whose migration is fully done in this process. */
    @Volatile
    private var migratedForPath: String? = null

    fun setInstallHistoryProvider(provider: (() -> String)?) {
        installHistoryProvider = provider
    }

    // ------------------------------------------------------------------
    // Pure decisions (unit-tested without Android or a filesystem)
    // ------------------------------------------------------------------

    /** Host directory behind guest [GUEST_DIR]. */
    fun mirrorDir(filesDir: File): File =
        File(filesDir, "ubuntu-rootfs/home/ubuntu/anlix-logs")

    /** True when appending [incomingBytes] to a [currentBytes] file must rotate first. */
    fun shouldRotate(currentBytes: Long, incomingBytes: Long, maxBytes: Long): Boolean =
        currentBytes > 0 && currentBytes + incomingBytes > maxBytes

    /** Managed names are exactly the two logs, their .1 rotations, and the README. */
    fun isManagedName(name: String): Boolean =
        name == EVENT_FILE || name == "$EVENT_FILE.1" ||
            name == INSTALL_FILE || name == "$INSTALL_FILE.1" ||
            name == README_FILE

    /**
     * Extra rotations of a managed log (anlix.log.2, install.log.7, …) are
     * pruned: keeping them would let the directory grow past the cap.
     * Unrelated guest files are never touched.
     */
    fun isStrayRotation(name: String): Boolean {
        for (base in listOf(EVENT_FILE, INSTALL_FILE)) {
            if (name.startsWith("$base.")) {
                val suffix = name.removePrefix("$base.").toIntOrNull()
                if (suffix != null && suffix >= 2) return true
            }
        }
        return false
    }

    /** Last [maxChars] of [text], aligned to a line boundary when possible. */
    fun tailText(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        val tail = text.takeLast(maxChars)
        val firstNewline = tail.indexOf('\n')
        return if (firstNewline in 0 until tail.length - 1) {
            tail.substring(firstNewline + 1)
        } else {
            tail
        }
    }

    /**
     * One raw installer output segment -> mirror lines: ANSI/progress-bar
     * frames dropped, secrets redacted, runaway lines capped. Blank input
     * (a pure progress repaint) yields no lines at all.
     */
    fun sanitizeInstallLines(raw: String): List<String> =
        InstallLogFormat.lines(raw).map { line ->
            val redacted = RuntimeGuards.redactSecrets(line)
            if (redacted.length <= MAX_INSTALL_LINE_CHARS) redacted
            else redacted.take(MAX_INSTALL_LINE_CHARS) + " …[line truncated]"
        }

    /** A whole install/error block, cleaned and redacted like live lines. */
    fun sanitizeInstallBlock(raw: String): String =
        RuntimeGuards.redactSecrets(InstallLogFormat.text(raw))

    /** Event lines carry only a time in the primary log; the mirror adds the date. */
    fun formatEventLine(line: String, now: Long = System.currentTimeMillis()): String {
        val date = synchronized(dateFormat) { dateFormat.format(Date(now)) }
        return "$date ${RuntimeGuards.redactSecrets(line)}"
    }

    fun formatInstallLine(
        packageId: String,
        line: String,
        now: Long = System.currentTimeMillis()
    ): String {
        val time = synchronized(timeFormat) { timeFormat.format(Date(now)) }
        return "[$time] [$packageId] $line"
    }

    fun installHeader(
        operation: String,
        packageId: String,
        packageName: String,
        command: String?,
        now: Long = System.currentTimeMillis()
    ): String {
        val stamp = synchronized(stampFormat) { stampFormat.format(Date(now)) }
        val head = "\n===== $stamp $operation $packageName ($packageId) =====\n"
        return if (command.isNullOrBlank()) head
        else head + "Command: ${RuntimeGuards.redactSecrets(command)}\n"
    }

    /**
     * Terminal outcome of one install/uninstall, appended to install.log.
     * The error log may repeat live output already mirrored above it; it is
     * kept anyway because preflight/check failures never produced live
     * lines, and this is the curated record the Error tab shows.
     */
    fun terminalRecord(
        operation: String,
        packageId: String,
        packageName: String,
        phase: String,
        stage: String,
        errorLog: String?,
        now: Long = System.currentTimeMillis()
    ): String {
        val stamp = synchronized(stampFormat) { stampFormat.format(Date(now)) }
        val head = "\n----- $stamp result: ${operation.lowercase()} " +
            "$packageName ($packageId) ${phase.lowercase()} — $stage -----\n"
        // Redact here as well as in appendInstallBlock: the record must be
        // safe even if a future caller writes it somewhere else.
        return RuntimeGuards.redactSecrets(
            if (errorLog.isNullOrBlank()) head
            else head + "Error log:\n" + errorLog.trimEnd('\n') + "\n"
        )
    }

    fun readmeText(): String = """
        AnLix logs (managed by the AnLix app — safe to read, delete or truncate;
        deleted files are recreated on the next log line, nothing here is the
        only copy of anything the app needs).

          anlix.log    AnLix event log (setup, bridge, install summaries)
          install.log  Libraries install/uninstall output, live, plus the
                       terminal result and error log of each operation
          *.log.1      previous rotation

        Follow a running install:   tail -F ~/anlix-logs/install.log
        Follow app events:          tail -F ~/anlix-logs/anlix.log

        Size is capped (anlix.log 1 MiB, install.log 2 MiB, one rotation
        each). Secrets are redacted before mirroring, best-effort.
        """.trimIndent() + "\n"

    // ------------------------------------------------------------------
    // Context entry points (all fail-open)
    // ------------------------------------------------------------------

    /**
     * Runs the one-time legacy migration if it is still pending. Callers
     * that are about to write the primary copy (AnLixLog, recordHistory)
     * call this first, so migration cannot copy a record and then have the
     * live path append the same record a second time.
     */
    fun prepare(context: Context) {
        migrateLegacy(context.applicationContext.filesDir)
    }

    fun migrateLegacy(context: Context) {
        migrateLegacy(context.applicationContext.filesDir)
    }

    fun appendEvent(context: Context, formattedLine: String, now: Long = System.currentTimeMillis()) {
        appendEventTo(context.applicationContext.filesDir, formattedLine, now)
    }

    fun appendInstallLine(context: Context, packageId: String, rawLine: String) {
        appendInstallLineTo(context.applicationContext.filesDir, packageId, rawLine)
    }

    fun appendInstallBlock(context: Context, block: String) {
        appendInstallBlockTo(context.applicationContext.filesDir, block)
    }

    // ------------------------------------------------------------------
    // Filesystem core (filesDir-parameterised so unit tests can drive it)
    // ------------------------------------------------------------------

    fun appendEventTo(filesDir: File, formattedLine: String, now: Long = System.currentTimeMillis()) {
        try {
            synchronized(lock) {
                val dir = ensureMirrorDir(filesDir) ?: return
                ensureMigratedLocked(filesDir, dir)
                appendManaged(
                    dir, EVENT_FILE, MAX_EVENT_BYTES,
                    (formatEventLine(formattedLine, now) + "\n").toByteArray(Charsets.UTF_8)
                )
            }
        } catch (ignored: Exception) {
            // Fail-open: the primary log already has the line.
        }
    }

    fun appendInstallLineTo(filesDir: File, packageId: String, rawLine: String) {
        try {
            val lines = sanitizeInstallLines(rawLine)
            if (lines.isEmpty()) return
            synchronized(lock) {
                val dir = ensureMirrorDir(filesDir) ?: return
                ensureMigratedLocked(filesDir, dir)
                val text = lines.joinToString("\n") { formatInstallLine(packageId, it) } + "\n"
                appendManaged(
                    dir, INSTALL_FILE, MAX_INSTALL_BYTES,
                    text.toByteArray(Charsets.UTF_8)
                )
            }
        } catch (ignored: Exception) {
        }
    }

    /** Headers and terminal records; [block] is cleaned/redacted here. */
    fun appendInstallBlockTo(filesDir: File, block: String) {
        try {
            val clean = sanitizeInstallBlock(block)
            if (clean.isBlank()) return
            synchronized(lock) {
                val dir = ensureMirrorDir(filesDir) ?: return
                ensureMigratedLocked(filesDir, dir)
                appendManaged(
                    dir, INSTALL_FILE, MAX_INSTALL_BYTES,
                    (clean.trimEnd('\n') + "\n").toByteArray(Charsets.UTF_8)
                )
            }
        } catch (ignored: Exception) {
        }
    }

    fun migrateLegacy(filesDir: File) {
        try {
            synchronized(lock) {
                val dir = ensureMirrorDir(filesDir) ?: return
                ensureMigratedLocked(filesDir, dir)
            }
        } catch (ignored: Exception) {
        }
    }

    /**
     * Identity of the current rootfs tree (extraction marker timestamp).
     * Markers store it so a rootfs reinstall — which wipes ~/anlix-logs
     * with the old tree — re-migrates the legacy logs into the new tree,
     * while a guest merely deleting the mirror does not.
     */
    private fun rootfsStamp(filesDir: File): String =
        File(filesDir, "ubuntu-rootfs/.rootfs_extracted").lastModified().toString()

    private fun markerDone(markerDir: File, name: String, stamp: String): Boolean =
        try {
            File(markerDir, name).readText().trim() == stamp
        } catch (ignored: Exception) {
            false
        }

    /**
     * Copies pre-mirror logs once: filesDir/logs/anlix-*.log (tail, capped
     * to one mirror file) into anlix.log, and the persisted install-history
     * error logs into install.log. Each source has its own host-side
     * marker, written only after its copy lands, so a crash mid-migration
     * re-copies (a duplicate) rather than losing the legacy record.
     */
    private fun ensureMigratedLocked(filesDir: File, dir: File) {
        val stamp = rootfsStamp(filesDir)
        val cacheKey = filesDir.absolutePath + "@" + stamp
        if (migratedForPath == cacheKey) return
        val markerDir = File(filesDir, "logs")
        var eventDone = markerDone(markerDir, EVENT_MARKER, stamp)
        var installDone = markerDone(markerDir, INSTALL_MARKER, stamp)
        if (eventDone && installDone) {
            migratedForPath = cacheKey
            return
        }
        try {
            if (!eventDone) {
                val legacy = legacyEventText(markerDir)
                if (legacy.isNotBlank()) {
                    appendManaged(
                        dir, EVENT_FILE, MAX_EVENT_BYTES,
                        legacy.toByteArray(Charsets.UTF_8)
                    )
                }
                markerDir.mkdirs()
                File(markerDir, EVENT_MARKER).writeText(stamp + "\n")
                eventDone = true
            }
            if (!installDone) {
                val provider = installHistoryProvider
                if (provider != null) {
                    val legacy = sanitizeInstallBlock(provider())
                    if (legacy.isNotBlank()) {
                        val header = "===== Migrated install history (before guest log mirror) =====\n"
                        appendManaged(
                            dir, INSTALL_FILE, MAX_INSTALL_BYTES,
                            (header + legacy.trimEnd('\n') + "\n").toByteArray(Charsets.UTF_8)
                        )
                    }
                    markerDir.mkdirs()
                    File(markerDir, INSTALL_MARKER).writeText(stamp + "\n")
                    installDone = true
                }
            }
            if (eventDone && installDone) {
                migratedForPath = cacheKey
            }
        } catch (ignored: Exception) {
            // Leave markers unwritten: the next append retries migration.
        }
    }

    /** Concatenated primary event logs, oldest first, tail-capped and redacted. */
    private fun legacyEventText(logDir: File): String {
        val files = logDir.listFiles { f: File ->
            f.isFile && f.name.startsWith("anlix-") && f.name.contains(".log")
        }?.sortedBy { it.lastModified() }.orEmpty()
        if (files.isEmpty()) return ""
        val combined = StringBuilder()
        for (file in files) {
            // Read only a bounded tail per file; the primary trail can be
            // 4 x 2 MiB and only the newest mirror-file-worth is kept.
            combined.append(readTail(file, MAX_EVENT_BYTES.toInt()))
            if (!combined.endsWith("\n")) combined.append('\n')
        }
        val redacted = RuntimeGuards.redactSecrets(combined.toString())
        val capped = tailText(redacted, MAX_EVENT_BYTES.toInt() - 256)
        val truncated = if (capped.length < redacted.length) {
            "[earlier event log truncated to fit the mirror cap]\n"
        } else {
            ""
        }
        return "===== Migrated AnLix event log (before guest log mirror) =====\n" +
            truncated + capped
    }

    private fun readTail(file: File, maxBytes: Int): String {
        return try {
            java.io.RandomAccessFile(file, "r").use { raf ->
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

    /**
     * Returns the mirror directory, creating/repairing it, or null when the
     * rootfs does not exist yet or a parent component is a symlink (never
     * write through a guest-planted link). A regular file or symlink
     * squatting on the anlix-logs name itself is replaced.
     */
    private fun ensureMirrorDir(filesDir: File): File? {
        val rootfs = File(filesDir, "ubuntu-rootfs")
        // No rootfs yet (first setup): creating ubuntu-rootfs/home/... here
        // would fight extraction/promotion. Primary logs cover this phase
        // and migration copies them once the guest exists.
        if (!File(rootfs, "usr").isDirectory) return null
        val home = File(rootfs, "home")
        val ubuntuHome = File(home, "ubuntu")
        for (component in listOf(rootfs, home, ubuntuHome)) {
            if (Files.isSymbolicLink(component.toPath())) return null
        }
        if (!ubuntuHome.isDirectory) {
            if (ubuntuHome.exists()) return null
            if (!ubuntuHome.mkdirs() && !ubuntuHome.isDirectory) return null
        }
        val dir = File(ubuntuHome, "anlix-logs")
        if (Files.isSymbolicLink(dir.toPath()) || (dir.exists() && !dir.isDirectory)) {
            // Delete the link/file itself, never its target.
            try {
                Files.deleteIfExists(dir.toPath())
            } catch (ignored: Exception) {
                return null
            }
        }
        if (!dir.isDirectory) {
            if (!dir.mkdirs() && !dir.isDirectory) return null
            makeGuestAccessible(dir, directory = true)
            writeReadme(dir)
            pruneStrayRotations(dir)
        }
        return dir
    }

    private fun writeReadme(dir: File) {
        try {
            val readme = File(dir, README_FILE)
            val needsWrite = Files.isSymbolicLink(readme.toPath()) ||
                (readme.exists() && !readme.isFile) ||
                !readme.exists() ||
                readme.length() > MAX_README_BYTES
            if (!needsWrite) return
            removeSquatter(readme)
            Files.newOutputStream(
                readme.toPath(),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS
            ).use { it.write(readmeText().toByteArray(Charsets.UTF_8)) }
            makeGuestAccessible(readme, directory = false)
        } catch (ignored: Exception) {
        }
    }

    private fun pruneStrayRotations(dir: File) {
        try {
            dir.listFiles()?.forEach { file ->
                if (isStrayRotation(file.name)) removeSquatter(file)
            }
        } catch (ignored: Exception) {
        }
    }

    /**
     * Removes a symlink (the link only), a regular file, or a directory
     * tree squatting on a managed name. Directory removal goes through the
     * mount/symlink-guarded delete so a planted mountpoint or link inside
     * cannot redirect the delete outside the mirror.
     */
    private fun removeSquatter(file: File) {
        try {
            when {
                Files.isSymbolicLink(file.toPath()) -> Files.deleteIfExists(file.toPath())
                file.isDirectory -> RuntimeGuards.deleteTreeGuarded(file)
                file.exists() -> Files.deleteIfExists(file.toPath())
            }
        } catch (ignored: Exception) {
        }
    }

    /**
     * Appends [bytes] to a managed file, rotating name -> name.1 first when
     * the cap would be exceeded. Incoming blocks larger than the cap keep
     * only their tail (the failure reason sits at the end). The file is
     * opened, written and closed per append: a guest `tail -F` sees each
     * line immediately, a guest deletion is healed by the next append, and
     * no stale handle can keep writing into an unlinked inode.
     */
    private fun appendManaged(dir: File, name: String, maxBytes: Long, bytes: ByteArray) {
        val payload = if (bytes.size > maxBytes) {
            val marker = "[earlier output truncated to fit the mirror cap]\n"
                .toByteArray(Charsets.UTF_8)
            val keep = (maxBytes - marker.size).toInt().coerceAtLeast(0)
            marker + bytes.copyOfRange(bytes.size - keep, bytes.size)
        } else {
            bytes
        }
        val file = File(dir, name)
        if (Files.isSymbolicLink(file.toPath()) || (file.exists() && !file.isFile)) {
            removeSquatter(file)
        }
        val existed = file.isFile
        if (existed && shouldRotate(file.length(), payload.size.toLong(), maxBytes)) {
            rotate(dir, name)
        }
        Files.newOutputStream(
            file.toPath(),
            StandardOpenOption.CREATE, StandardOpenOption.APPEND,
            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS
        ).use { out ->
            out.write(payload)
            out.flush()
        }
        if (!existed || !file.canRead()) makeGuestAccessible(file, directory = false)
    }

    /** name -> name.1, replacing any previous rotation; truncates if rename fails. */
    private fun rotate(dir: File, name: String) {
        val file = File(dir, name)
        val rotated = File(dir, "$name.1")
        removeSquatter(rotated)
        val renamed = try {
            Files.move(file.toPath(), rotated.toPath())
            true
        } catch (ignored: Exception) {
            false
        }
        if (!renamed) {
            // Enforce the cap even when the rename is refused (guest holding
            // the file open, odd filesystem): start the file over.
            try {
                Files.newOutputStream(
                    file.toPath(),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS
                ).use { }
            } catch (ignored: Exception) {
            }
        }
        pruneStrayRotations(dir)
        writeReadme(dir)
    }

    /**
     * The guest `ubuntu` user must read these in both PRoot (fake uid) and
     * rooted chroot (real uid 1000, while files are created by the app uid).
     * World bits are safe here: every parent up to filesDir is app-private,
     * so no other Android app can reach the files; inside the guest only
     * ubuntu/root exist. Writable so the user can clear logs from SSH.
     */
    private fun makeGuestAccessible(file: File, directory: Boolean) {
        try {
            file.setReadable(true, false)
            file.setWritable(true, false)
            if (directory) file.setExecutable(true, false)
        } catch (ignored: Exception) {
        }
    }
}
