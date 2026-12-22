package com.anlix.shell.ide.extension

import java.io.File

/**
 * Pure guard rules for the extension filesystem / exec bridge.
 *
 * Extensions are third-party code running in the editor realm. Even with the
 * user's fs permission they must never reach credential stores or the app's
 * own IPC files in the Linux home: `.anlix_req.*` / `.anlix_resp.*` carry
 * device-bridge requests (an extension writing one could drive `anlix`
 * commands), `.open_url*` triggers the browser, and `.ssh` / `.gnupg` /
 * `.aws` hold private keys. Size caps keep a hostile or buggy extension from
 * OOM-ing the IDE with one giant read/write or command output.
 */
object ExtensionFsGuard {

    /** Max bytes an extension may read in one fs.readFile call. */
    const val MAX_READ_BYTES: Long = 5L * 1024 * 1024

    /** Max UTF-8 bytes an extension may write in one fs.writeFile call. */
    const val MAX_WRITE_BYTES: Int = 5 * 1024 * 1024

    /** Max chars of exec stdout delivered to an extension callback. */
    const val MAX_EXEC_OUTPUT_CHARS: Int = 1024 * 1024

    /** Max chars of one spawned-process / kernel event payload. */
    const val MAX_EVENT_CHARS: Int = 256 * 1024

    private val DENIED_DIR_NAMES = setOf(
        ".ssh", ".gnupg", ".aws", ".jupyter", ".vnc",
        "credentials", ".credentials", "hooks", "autostart", "systemd"
    )

    private val DENIED_FILE_NAMES = setOf(
        ".bash_aliases", ".bashrc", ".bash_profile", ".bash_login",
        ".bash_logout", ".profile", ".zshrc", ".zprofile", ".zshenv",
        ".netrc", ".git-credentials", "credentials", "id_rsa", "id_ed25519",
        "vnc-password", "jupyter-token", "passwd"
    )

    private val DENIED_FILE_PREFIXES = listOf(
        ".anlix_req.", ".anlix_resp.", ".open_url", "open_url."
    )

    /**
     * True when [file] (already canonicalised by the caller) touches a denied
     * location. Any path segment named `.ssh`/`.gnupg`/`.aws` denies the
     * whole subtree; IPC trigger files are denied by name at any depth, so a
     * copy planted in a subdirectory is still refused.
     */
    fun isDeniedPath(file: File): Boolean {
        val segments = file.path.split(File.separatorChar).filter { it.isNotEmpty() }
        if (segments.any { it.lowercase() in DENIED_DIR_NAMES }) return true
        val name = file.name.lowercase()
        return name == "open_url" || name in DENIED_FILE_NAMES ||
            name.startsWith("credential") ||
            DENIED_FILE_PREFIXES.any { name.startsWith(it) }
    }

    /** Truncates [text] to [maxChars], appending a visible marker. */
    fun capOutput(text: String, maxChars: Int = MAX_EXEC_OUTPUT_CHARS): String {
        if (text.length <= maxChars) return text
        return text.substring(0, maxChars) +
            "\n[AnLix: output truncated at $maxChars characters]"
    }

    /**
     * Appends [line] to [builder] without letting it grow past [maxChars].
     * Returns false once the cap is hit so the caller can stop collecting;
     * the process itself is left to finish/timeout on its own.
     */
    fun appendCapped(builder: StringBuilder, line: String, maxChars: Int = MAX_EXEC_OUTPUT_CHARS): Boolean {
        if (builder.length >= maxChars) return false
        val room = maxChars - builder.length
        if (line.length + 1 <= room) {
            builder.append(line).append('\n')
            return true
        }
        builder.append(line, 0, maxOf(0, room - 1)).append('\n')
        return false
    }
}
