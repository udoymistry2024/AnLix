package com.anlix.shell.util

import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app update check against GitHub Releases.
 *
 * On launch (throttled to once a day) the app asks GitHub for the latest
 * release of udoymistry2024/AnLix. If its tag is a newer version than the
 * installed one, the UI shows the shared CustomDialog popup with an Update
 * button that opens the release APK (or the release page). Everything here
 * fails silently: no network, no release yet, or a malformed response all
 * mean "no update to show", never an error in the user's face.
 *
 * The parsing/comparison logic is pure Kotlin (no org.json, whose unit-test
 * stub returns defaults) so it is covered by plain JVM tests.
 */
object UpdateChecker {

    const val REPO = "udoymistry2024/AnLix"
    const val LATEST_RELEASE_API =
        "https://api.github.com/repos/$REPO/releases/latest"
    const val RELEASES_PAGE = "https://github.com/$REPO/releases/latest"

    /** Automatic checks run at most once per this interval. */
    const val CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

    private const val MAX_RESPONSE_BYTES = 512 * 1024

    data class ReleaseInfo(
        /** Normalised version from the tag, e.g. "1.0.1" for tag "v1.0.1". */
        val version: String,
        val tag: String,
        val name: String?,
        /** Short plain-text summary of the release notes, may be empty. */
        val notesSummary: String,
        val pageUrl: String,
        /** Direct .apk asset download URL when the release has one. */
        val apkUrl: String?
    ) {
        /** Where the Update button sends the user. */
        val updateUrl: String get() = apkUrl ?: pageUrl
    }

    // ── Version handling ────────────────────────────────────────────────

    /**
     * "v1.0.1" / "1.0" / "1.2.3-beta" → [1,0,1] / [1,0] / [1,2,3].
     * Null when the string carries no numeric version at all.
     */
    fun parseVersion(raw: String?): List<Int>? {
        val cleaned = raw?.trim()?.removePrefix("v")?.removePrefix("V")
            ?.substringBefore('-')?.substringBefore('+')?.trim()
            ?: return null
        if (cleaned.isEmpty()) return null
        val parts = cleaned.split('.').map { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull() ?: return null
        }
        return parts.takeIf { it.isNotEmpty() }
    }

    /** Normalised "1.0.1" form, or null when unparseable. */
    fun normaliseVersion(raw: String?): String? =
        parseVersion(raw)?.joinToString(".")

    /** Negative / zero / positive like [Comparable.compareTo]. */
    fun compareVersions(a: String?, b: String?): Int {
        val pa = parseVersion(a) ?: return if (parseVersion(b) == null) 0 else -1
        val pb = parseVersion(b) ?: return 1
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val diff = pa.getOrElse(i) { 0 } - pb.getOrElse(i) { 0 }
            if (diff != 0) return diff
        }
        return 0
    }

    fun isNewer(remoteVersion: String?, currentVersion: String?): Boolean =
        parseVersion(remoteVersion) != null &&
            compareVersions(remoteVersion, currentVersion) > 0

    /**
     * Should the popup show? Only for a genuinely newer release the user
     * has not already skipped. Skipping 1.0.1 silences 1.0.1 forever, but
     * 1.0.2 prompts again.
     */
    fun shouldPrompt(
        release: ReleaseInfo?,
        currentVersion: String?,
        dismissedVersion: String?
    ): Boolean {
        if (release == null) return false
        if (!isNewer(release.version, currentVersion)) return false
        val dismissed = normaliseVersion(dismissedVersion)
        return dismissed == null || compareVersions(release.version, dismissed) > 0
    }

    /** Daily throttle for the automatic launch check. */
    fun shouldCheckNow(lastCheckMs: Long, nowMs: Long): Boolean =
        lastCheckMs <= 0L || nowMs < lastCheckMs ||
            nowMs - lastCheckMs >= CHECK_INTERVAL_MS

    // ── GitHub response parsing ─────────────────────────────────────────

    /**
     * Extracts what the popup needs from a GitHub "latest release" JSON
     * body. Field order in that API response puts the release's own
     * tag_name/name/html_url/body before the nested author/assets objects,
     * so first occurrences are the release's. Returns null on anything
     * unexpected — the caller treats that as "no update".
     */
    fun parseReleaseJson(json: String?): ReleaseInfo? {
        if (json.isNullOrBlank()) return null
        val tag = jsonStringField(json, "tag_name") ?: return null
        val version = normaliseVersion(tag) ?: return null
        val pageUrl = jsonStringField(json, "html_url")
            ?.takeIf { it.startsWith("https://") } ?: RELEASES_PAGE
        val apkUrl = Regex(""""browser_download_url"\s*:\s*"([^"]+)"""")
            .findAll(json)
            .map { unescapeJson(it.groupValues[1]) }
            .firstOrNull { it.startsWith("https://") && it.endsWith(".apk", ignoreCase = true) }
        return ReleaseInfo(
            version = version,
            tag = tag,
            name = jsonStringField(json, "name")?.takeIf { it.isNotBlank() },
            notesSummary = summariseNotes(jsonStringField(json, "body")),
            pageUrl = pageUrl,
            apkUrl = apkUrl
        )
    }

    /** First `"field": "value"` string value, JSON-unescaped; null if absent/null. */
    internal fun jsonStringField(json: String, field: String): String? {
        val match = Regex(
            """"${Regex.escape(field)}"\s*:\s*"((?:\\.|[^"\\])*)""""
        ).find(json) ?: return null
        return unescapeJson(match.groupValues[1])
    }

    internal fun unescapeJson(raw: String): String {
        if (!raw.contains('\\')) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c != '\\' || i + 1 >= raw.length) {
                out.append(c); i++; continue
            }
            when (val esc = raw[i + 1]) {
                'n' -> { out.append('\n'); i += 2 }
                'r' -> { out.append('\r'); i += 2 }
                't' -> { out.append('\t'); i += 2 }
                'b' -> { out.append('\b'); i += 2 }
                'f' -> { out.append('\u000C'); i += 2 }
                'u' -> {
                    val hex = raw.substring(i + 2, minOf(i + 6, raw.length))
                    val code = hex.toIntOrNull(16)
                    if (code != null && hex.length == 4) {
                        out.append(code.toChar()); i += 6
                    } else {
                        out.append(esc); i += 2
                    }
                }
                else -> { out.append(esc); i += 2 }
            }
        }
        return out.toString()
    }

    /** Release notes → short plain text for the popup. */
    internal fun summariseNotes(body: String?): String {
        if (body.isNullOrBlank()) return ""
        val plain = body.lines()
            .map { it.trim().trimStart('#', '-', '*', ' ').trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .replace(Regex("""\[([^\]]+)]\([^)]*\)"""), "$1")
            .replace("**", "")
            .replace("`", "")
        return if (plain.length <= 400) plain
        else plain.take(400).substringBeforeLast('\n', plain.take(400)).trim() + "…"
    }

    // ── Network ─────────────────────────────────────────────────────────

    /**
     * Fetches the latest release, or null on any failure (offline, no
     * release published yet, rate limit, bad payload). Blocking — call
     * from a background dispatcher. Never throws.
     */
    fun fetchLatestRelease(): ReleaseInfo? = try {
        val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 8_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "AnLix-UpdateChecker")
        }
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                null
            } else {
                val bytes = conn.inputStream.use { input ->
                    val buffer = ByteArray(MAX_RESPONSE_BYTES)
                    var total = 0
                    while (total < buffer.size) {
                        val read = input.read(buffer, total, buffer.size - total)
                        if (read < 0) break
                        total += read
                    }
                    buffer.copyOf(total)
                }
                parseReleaseJson(String(bytes, Charsets.UTF_8))
            }
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        null
    }
}
