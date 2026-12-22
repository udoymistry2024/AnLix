package com.anlix.shell.util

import com.anlix.shell.runtime.ParityEnv
import java.io.File

/**
 * The single definition of the guest↔Android file channel. Both sides must agree on
 * these names and on the directory preference order, so they live in one place
 * instead of being duplicated between the generated shell scripts and the observer.
 *
 * Wire format (deliberately line-based, not JSON): bash has no JSON writer, and
 * quoting hell is how a device command silently corrupts its own arguments.
 *
 *   request  ANLIX-REQ <session>\n<argv0>\n<argv1>…
 *   response ANLIX-RESP <exit-code>\n<output…>
 *
 * Requests are written to `<name>.tmp` then renamed, so the observer only ever sees
 * a complete file (MOVED_TO) and never a partial one.
 */
object RootfsIpcPaths {

    const val URL_TRIGGER = ".open_url"
    const val REQUEST_PREFIX = ".anlix_req."
    const val RESPONSE_PREFIX = ".anlix_resp."
    const val REQUEST_HEADER = "ANLIX-REQ"
    const val RESPONSE_HEADER = "ANLIX-RESP"

    /**
     * Guest-side paths in write-preference order. /sdcard/Download is
     * deliberately absent: it is world-readable/writable shared storage, so
     * any other app could spoof bridge requests there, and watchDirs never
     * watched it anyway (dead, dangerous entry).
     */
    val GUEST_DIRS: List<String> = listOf(
        "/dev/shm",
        "/run/shm",
        "/tmp",
        ParityEnv.GUEST_HOME
    )

    fun requestName(session: String): String = "${REQUEST_PREFIX}${sanitize(session)}"

    /**
     * True only for a published request file. The guest stages its request in
     * a `.tmp` sibling first; claiming that staging file (it shares the
     * prefix) deleted it before the CLI could rename it, which surfaced as
     * "anlix: cannot write /dev/shm/.anlix_req.shared" from SSH sessions.
     */
    fun isRequestName(name: String): Boolean =
        name.startsWith(REQUEST_PREFIX) && !name.endsWith(".tmp")

    fun responseName(session: String): String = "${RESPONSE_PREFIX}${sanitize(session)}"

    /** Session ids come from the guest env; keep them to something a filename can hold. */
    fun sanitize(raw: String?): String {
        val cleaned = (raw ?: "")
            .map { if (it.isLetterOrDigit() || it == '_' || it == '-') it else '_' }
            .joinToString("")
        return if (cleaned.isBlank()) "shared" else cleaned.take(48)
    }

    /**
     * Android-side directories mirroring [GUEST_DIRS]: the host shm dir PRoot bind
     * mounts at /dev/shm, plus the rootfs paths behind /tmp and /home/ubuntu.
     */
    fun watchDirs(shmDir: File, rootfsDir: File): List<File> = listOf(
        shmDir,
        File(rootfsDir, "tmp"),
        File(rootfsDir, "home/ubuntu")
    )

    fun encodeRequest(session: String, argv: List<String>): String =
        (listOf("$REQUEST_HEADER $session") + argv).joinToString("\n") + "\n"

    fun encodeResponse(exitCode: Int, output: String): String =
        "$RESPONSE_HEADER $exitCode\n$output"

    data class Request(val session: String, val argv: List<String>)

    /** Null for anything that is not a well-formed request, including stale files. */
    fun parseRequest(text: String): Request? {
        val lines = text.trimEnd('\n', '\r').split('\n')
        val header = lines.firstOrNull()?.trim() ?: return null
        if (!header.startsWith(REQUEST_HEADER)) return null
        val session = header.removePrefix(REQUEST_HEADER).trim().let {
            if (it.isBlank()) "shared" else it
        }
        val argv = lines.drop(1).map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
        return Request(sanitize(session), argv)
    }

    data class Response(val exitCode: Int, val output: String)

    fun parseResponse(text: String): Response? {
        val trimmed = text.trimEnd('\n', '\r')
        if (trimmed.isEmpty()) return null
        val newline = trimmed.indexOf('\n')
        val header = if (newline < 0) trimmed else trimmed.substring(0, newline)
        val body = if (newline < 0) "" else trimmed.substring(newline + 1)
        if (!header.startsWith(RESPONSE_HEADER)) return null
        val code = header.removePrefix(RESPONSE_HEADER).trim().toIntOrNull() ?: return null
        return Response(code, body)
    }
}
