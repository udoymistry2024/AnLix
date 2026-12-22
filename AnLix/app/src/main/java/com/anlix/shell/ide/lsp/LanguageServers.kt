package com.anlix.shell.ide.lsp

import java.io.File

/**
 * Registry of language servers the IDE can drive (step 6).
 *
 * Servers are never bundled in the APK: each entry names a Libraries
 * catalog package the user installs separately, plus the guest binary
 * paths that prove the install. Adding a language later means adding one
 * spec here, one catalog entry, and (only if the server needs it) its
 * initialization options — the client/manager/editor plumbing is generic.
 *
 * Only the servers listed here really run; anything else keeps the Ace
 * keyword/local autocomplete fallback.
 */
data class LanguageServerSpec(
    /** Stable id, also used in the guest session name. */
    val id: String,
    val displayName: String,
    /** Libraries catalog id that installs this server. */
    val catalogId: String,
    /** Libraries display name, shown in the install hint. */
    val catalogName: String,
    /** File extension (lowercase, no dot) -> LSP languageId. */
    val languageIds: Map<String, String>,
    /** Guest paths checked host-side (in order) to find the server binary. */
    val binaryCandidates: List<String>,
    /** Arguments after the binary; stdio transport only, never a port. */
    val args: List<String>,
    /** Environment assignments prefixed to the launch command. */
    val env: Map<String, String> = emptyMap(),
    /** Sent as initialize.initializationOptions. */
    val initializationOptions: Map<String, Any?>? = null,
    /**
     * Guest tsserver.js candidates (TypeScript only). The server cannot
     * find a global TypeScript on its own, and TypeScript 7 (the native
     * tsc in Libraries) ships no tsserver.js at all, so the manager
     * passes the first existing path as tsserver.path.
     */
    val tsserverCandidates: List<String> = emptyList(),
    /** Sent again via workspace/didChangeConfiguration after initialize. */
    val configurationSettings: Map<String, Any?>? = null
) {
    fun languageIdFor(fileName: String): String? {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return null
        return languageIds[ext]
    }

    /** Shell command that execs [binary] as the server (stdio). */
    fun launchCommand(binary: String): String {
        val envPrefix = env.entries.joinToString(" ") { (key, value) ->
            "$key=${shellQuote(value)}"
        }
        val command = (listOf(binary) + args).joinToString(" ") { shellQuote(it) }
        return if (envPrefix.isEmpty()) "exec $command" else "exec env $envPrefix $command"
    }

    companion object {
        fun shellQuote(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"
    }
}

object LanguageServers {

    private val pythonSettings: Map<String, Any?> = mapOf(
        "pylsp" to mapOf(
            "plugins" to mapOf(
                // Real completion/definition/signature from jedi, error
                // diagnostics from pyflakes. Style checkers stay off: they
                // cost RAM/CPU and flood a phone editor with warnings.
                "jedi_completion" to mapOf(
                    "enabled" to true,
                    "include_params" to false,
                    "fuzzy" to false
                ),
                "jedi_definition" to mapOf("enabled" to true),
                "jedi_signature_help" to mapOf("enabled" to true),
                "jedi_hover" to mapOf("enabled" to true),
                "pyflakes" to mapOf("enabled" to true),
                "pycodestyle" to mapOf("enabled" to false),
                "mccabe" to mapOf("enabled" to false),
                "rope_completion" to mapOf("enabled" to false),
                "preload" to mapOf("enabled" to false)
            )
        )
    )

    val python = LanguageServerSpec(
        id = "python",
        displayName = "Python",
        catalogId = "python-language-server",
        catalogName = "Python Language Server",
        languageIds = mapOf(
            "py" to "python",
            "pyi" to "python",
            "pyw" to "python"
        ),
        binaryCandidates = listOf(
            "/usr/local/bin/pylsp",
            "/home/ubuntu/.local/bin/pylsp",
            "/usr/bin/pylsp",
            "/home/ubuntu/miniforge3/bin/pylsp",
            "/root/.local/bin/pylsp"
        ),
        args = emptyList(),
        env = mapOf("PYTHONDONTWRITEBYTECODE" to "1"),
        initializationOptions = mapOf("settings" to pythonSettings),
        configurationSettings = pythonSettings
    )

    val typescript = LanguageServerSpec(
        id = "typescript",
        displayName = "TypeScript/JavaScript",
        catalogId = "typescript-language-server",
        catalogName = "TypeScript/JavaScript Language Server",
        languageIds = mapOf(
            "js" to "javascript",
            "mjs" to "javascript",
            "cjs" to "javascript",
            "jsx" to "javascriptreact",
            "ts" to "typescript",
            "mts" to "typescript",
            "cts" to "typescript",
            "tsx" to "typescriptreact"
        ),
        binaryCandidates = listOf(
            // Libraries installs into this dedicated prefix (server +
            // typescript@5 together) so the global TypeScript 7 tsc
            // entry is never disturbed.
            "/home/ubuntu/.local/share/anlix/typescript-language-server" +
                "/node_modules/.bin/typescript-language-server",
            "/usr/local/bin/typescript-language-server",
            "/home/ubuntu/.local/bin/typescript-language-server",
            "/usr/bin/typescript-language-server",
            "/root/.local/bin/typescript-language-server"
        ),
        tsserverCandidates = listOf(
            "/home/ubuntu/.local/share/anlix/typescript-language-server" +
                "/node_modules/typescript/lib/tsserver.js",
            "/usr/local/lib/node_modules/typescript/lib/tsserver.js",
            "/home/ubuntu/.local/lib/node_modules/typescript/lib/tsserver.js",
            "/usr/lib/node_modules/typescript/lib/tsserver.js"
        ),
        args = listOf("--stdio"),
        // Cap the Node heap so tsserver cannot eat a budget phone, and
        // keep it off the network (no automatic @types downloads).
        env = mapOf("NODE_OPTIONS" to "--max-old-space-size=256"),
        initializationOptions = mapOf(
            "hostInfo" to "AnLix IDE",
            "preferences" to mapOf(
                "disableAutomaticTypingAcquisition" to true,
                "includeCompletionsForModuleExports" to true
            )
        )
    )

    val all: List<LanguageServerSpec> = listOf(python, typescript)

    /** The spec that serves [fileName], with its LSP languageId. */
    fun specFor(fileName: String): Pair<LanguageServerSpec, String>? {
        for (spec in all) {
            val languageId = spec.languageIdFor(fileName)
            if (languageId != null) return spec to languageId
        }
        return null
    }
}

/**
 * Whether IntelliSense is on. The user toggle wins; without one, low-RAM
 * phones (Android low-RAM class or <= 3 GB total) default to off so a
 * language server never makes a budget phone heavier unasked.
 */
object LspEnablePolicy {
    const val LOW_RAM_THRESHOLD_MB = 3072L

    fun defaultEnabled(totalRamMb: Long, isLowRamDevice: Boolean): Boolean =
        !isLowRamDevice && totalRamMb > LOW_RAM_THRESHOLD_MB

    fun isEnabled(userChoice: Boolean?, totalRamMb: Long, isLowRamDevice: Boolean): Boolean =
        userChoice ?: defaultEnabled(totalRamMb, isLowRamDevice)
}

/**
 * Guest path <-> file URI conversion. Guest paths are what the server
 * sees inside Ubuntu (/home/ubuntu/..., /sdcard/..., /storage/...);
 * percent-encoding follows RFC 3986 for the characters that need it.
 */
object LspUri {

    fun guestPathToUri(guestPath: String): String {
        val path = if (guestPath.startsWith("/")) guestPath else "/$guestPath"
        val out = StringBuilder("file://")
        for (byte in path.toByteArray(Charsets.UTF_8)) {
            val ch = byte.toInt().toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '/' || ch == '-' || ch == '.' || ch == '_' || ch == '~'
            ) {
                out.append(ch)
            } else {
                out.append('%')
                out.append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
            }
        }
        return out.toString()
    }

    /** Decoded guest path, or null for non-file URIs. */
    fun uriToGuestPath(uri: String): String? {
        if (!uri.startsWith("file://")) return null
        var rest = uri.removePrefix("file://")
        // file://host/path: only an empty host or localhost is local.
        if (!rest.startsWith("/")) {
            val slash = rest.indexOf('/')
            if (slash < 0) return null
            val host = rest.substring(0, slash)
            if (host.isNotEmpty() && host != "localhost") return null
            rest = rest.substring(slash)
        }
        val bytes = mutableListOf<Byte>()
        var i = 0
        while (i < rest.length) {
            val ch = rest[i]
            if (ch == '%' && i + 2 < rest.length) {
                val hex = rest.substring(i + 1, i + 3)
                val value = hex.toIntOrNull(16)
                if (value != null) {
                    bytes.add(value.toByte())
                    i += 3
                    continue
                }
            }
            for (byte in ch.toString().toByteArray(Charsets.UTF_8)) bytes.add(byte)
            i++
        }
        val path = String(bytes.toByteArray(), Charsets.UTF_8)
        return path.ifEmpty { null }
    }
}

/**
 * Guest path -> host file, the inverse of CodeRunner.toLinuxPath.
 * [mappings] are (guestPrefix, hostRoot) pairs; the longest matching
 * guest prefix wins, and anything else is inside the rootfs.
 */
object GuestPathMapper {

    fun toHostFile(
        guestPath: String,
        mappings: List<Pair<String, File>>,
        rootfsDir: File
    ): File {
        val normalized = guestPath.trimEnd('/').ifEmpty { "/" }
        val match = mappings
            .map { (guest, host) -> guest.trimEnd('/') to host }
            .filter { (guest, _) ->
                guest.isNotEmpty() &&
                    (normalized == guest || normalized.startsWith("$guest/"))
            }
            .maxByOrNull { it.first.length }
        return if (match != null) {
            val rel = normalized.removePrefix(match.first).removePrefix("/")
            if (rel.isEmpty()) match.second else File(match.second, rel)
        } else {
            File(rootfsDir, normalized.removePrefix("/"))
        }
    }

    /** True when [file] is [root] itself or sits below it (canonical). */
    fun isInside(file: File, root: File): Boolean {
        val target = try {
            file.canonicalPath
        } catch (e: Exception) {
            file.absolutePath
        }
        val base = try {
            root.canonicalPath
        } catch (e: Exception) {
            root.absolutePath
        }
        return target == base || target.startsWith(base.trimEnd('/') + "/")
    }
}
