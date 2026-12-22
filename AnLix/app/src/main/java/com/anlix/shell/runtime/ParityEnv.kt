package com.anlix.shell.runtime

/**
 * Ubuntu-parity environment rules shared by the PRoot and chroot launch paths.
 *
 * Deliberately free of Android APIs: the guest environment was previously duplicated in
 * buildProotCommand() and buildChrootCommand(), which drifted apart and could not be tested.
 */
object ParityEnv {

    const val FALLBACK_TIMEZONE = "Etc/UTC"
    const val HOSTNAME = "anlix"
    const val GUEST_HOME = "/home/ubuntu"
    const val GUEST_SHELL = "/usr/bin/bash"
    const val GUEST_TMPDIR = "/tmp"
    const val GUEST_BROWSER = "/usr/local/bin/xdg-open"
    const val XDG_RUNTIME_DIR = "/run/user/1000"
    const val ZONEINFO_ROOT = "/usr/share/zoneinfo"

    /** Preferred order; only a binary that really exists in the rootfs is exported. */
    val EDITOR_CANDIDATES = listOf("/usr/bin/nano", "/usr/bin/vim.tiny", "/usr/bin/vim", "/usr/bin/vi")
    val PAGER_CANDIDATES = listOf("/usr/bin/less", "/usr/bin/more")

    /** Shared with the storage bridge: host staging dir ↔ guest mount point. */
    const val VOLUME_BIND_NAME = "anlix-volumes"
    const val GUEST_MOUNT_ROOT = "/mnt"

    private const val MAX_SEGMENT_LENGTH = 32
    private val areaPattern = Regex("[A-Za-z]{1,32}")
    private val locationPattern = Regex("[A-Za-z0-9_+-]{1,32}")
    private val shellSafeValue = Regex("[A-Za-z0-9_./:+@=,-]+")

    /**
     * Accepts an IANA identifier such as `Asia/Dhaka` or `America/Argentina/Buenos_Aires`
     * and rejects traversal or oversized input, so the value can be turned into a path
     * and written into /etc/timezone without further checks.
     */
    fun normalizeTimezoneId(raw: String?): String {
        val candidate = raw?.trim()?.trim('/') ?: return FALLBACK_TIMEZONE
        if (candidate.isEmpty()) return FALLBACK_TIMEZONE
        val segments = candidate.split('/')
        if (segments.size !in 2..3) return FALLBACK_TIMEZONE
        if (!segments[0].matches(areaPattern)) return FALLBACK_TIMEZONE
        for (index in 1 until segments.size) {
            if (!segments[index].matches(locationPattern)) return FALLBACK_TIMEZONE
        }
        return segments.joinToString("/")
    }

    /** Guest-visible path of the zoneinfo file for [raw], always absolute and validated. */
    fun zoneinfoPath(raw: String?): String = "$ZONEINFO_ROOT/${normalizeTimezoneId(raw)}"

    /** Canonical id used for both /etc/timezone and the exported TZ variable. */
    fun timezoneId(raw: String?): String = normalizeTimezoneId(raw)

    fun timezoneFileContent(raw: String?): String = normalizeTimezoneId(raw) + "\n"

    fun guestPath(rootfsDirPath: String, guestPath: String): String =
        rootfsDirPath.trimEnd('/') + guestPath

    /** First candidate for which [exists] reports true — keeps EDITOR/PAGER honest. */
    fun firstExisting(candidates: List<String>, exists: (String) -> Boolean): String? =
        candidates.firstOrNull(exists)

    /**
     * Builds the ordered `KEY=VALUE` guest environment. A single source of truth for both
     * launch paths; values must never contain characters that break `/usr/bin/env -i`.
     */
    fun guestEnv(
        timezoneId: String?,
        cols: Int,
        rows: Int,
        sessionId: String,
        workingDir: String,
        mode: String,
        editor: String? = null,
        pager: String? = null
    ): List<Pair<String, String>> {
        val tz = normalizeTimezoneId(timezoneId)
        return listOf(
            "HOME" to GUEST_HOME,
            "TERM" to "xterm-256color",
            "COLORTERM" to "truecolor",
            "COLUMNS" to cols.coerceAtLeast(1).toString(),
            "LINES" to rows.coerceAtLeast(1).toString(),
            "LANG" to "C.UTF-8",
            "LC_ALL" to "C.UTF-8",
            "TMPDIR" to GUEST_TMPDIR,
            "PATH" to GUEST_PATH,
            "SHELL" to GUEST_SHELL,
            "USER" to "ubuntu",
            "LOGNAME" to "ubuntu",
            "HOSTNAME" to HOSTNAME,
            "XDG_RUNTIME_DIR" to XDG_RUNTIME_DIR,
            "TZ" to tz,
            "ANLIX_TZ" to tz,
            "ANDROID_HOST" to "true",
            "ANLIX_MODE" to mode,
            "ANLIX_SESSION" to sessionId,
            "BROWSER" to GUEST_BROWSER,
            "INITIAL_CWD" to workingDir
        ) + listOfNotNull(editor?.let { "EDITOR" to it }, pager?.let { "PAGER" to it })
    }

    const val GUEST_PATH =
        "/home/ubuntu/.local/bin:/root/.local/bin:/home/ubuntu/go/bin:/root/go/bin:" +
        "/home/ubuntu/.cargo/bin:/root/.cargo/bin:/home/ubuntu/miniforge3/bin:" +
        "/home/ubuntu/miniforge3/condabin:/home/ubuntu/miniconda3/bin:/root/miniconda3/bin:" +
        "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    /** `/usr/bin/env` form used for the PRoot argv. */
    fun guestEnvArgs(
        timezoneId: String?,
        cols: Int,
        rows: Int,
        sessionId: String,
        workingDir: String,
        mode: String,
        editor: String? = null,
        pager: String? = null
    ): List<String> =
        guestEnv(timezoneId, cols, rows, sessionId, workingDir, mode, editor, pager)
            .map { (key, value) -> "$key=$value" }

    /**
     * Space-separated form used inside the `su -c` chroot command line, where a project
     * directory may legitimately contain spaces.
     */
    fun guestEnvForSh(
        timezoneId: String?,
        cols: Int,
        rows: Int,
        sessionId: String,
        workingDir: String,
        mode: String,
        editor: String? = null,
        pager: String? = null
    ): String = guestEnv(timezoneId, cols, rows, sessionId, workingDir, mode, editor, pager)
        .joinToString(" ") { (key, value) -> "$key=${quoteValue(value)}" }

    fun quoteValue(value: String): String =
        if (value.matches(shellSafeValue)) value else "'" + value.replace("'", "'\\''") + "'"
}
