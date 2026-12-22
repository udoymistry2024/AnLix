package com.anlix.shell.ide.extension

/**
 * Strict manifest validation at inspect/install time.
 *
 * Historically every problem here was silent: an unknown permission name
 * was dropped, a malformed contributes entry was skipped, and a custom
 * editor declared without `editor:access` simply never registered — the
 * extension showed "Active & Ready" while doing nothing (the Jupyter
 * incident). Now each of those is a clear install-time error naming the
 * exact field and what would not have worked.
 */
object ExtensionValidator {

    /**
     * Only .alx (or .zip) packages may install. A downloaded file without
     * the extension once installed and showed enabled while never working;
     * now it is refused up front with the reason.
     */
    fun isSupportedPackageName(fileName: String?): Boolean {
        val name = fileName?.trim()?.lowercase() ?: return false
        return name.endsWith(".alx") || name.endsWith(".zip")
    }

    fun unsupportedPackageMessage(fileName: String?): String =
        "This file is not an AnLix extension package" +
            (if (fileName.isNullOrBlank()) "" else " ('$fileName')") +
            ". Choose a .alx file (or .zip). If the download lost its " +
            "extension, rename it to end with .alx and try again."

    // Minimal JSON parser (object/array/string/number/bool/null) so
    // validation does not depend on Android's org.json, which is a stub
    // in unit tests and would make these checks untestable.
    private class JsonParser(private val text: String) {
        private var pos = 0
        private var depth = 0
        fun parse(): Any? {
            val v = value()
            ws()
            require(pos == text.length) { "trailing characters at $pos" }
            return v
        }
        private fun ws() { while (pos < text.length && text[pos].isWhitespace()) pos++ }
        private fun value(): Any? {
            require(++depth <= 64) { "JSON nested too deeply" }
            try {
                return valueInner()
            } finally {
                depth--
            }
        }
        private fun valueInner(): Any? {
            ws()
            require(pos < text.length) { "unexpected end of JSON" }
            return when (text[pos]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> number()
            }
        }
        private fun literal(word: String, v: Any?): Any? {
            require(text.startsWith(word, pos)) { "invalid literal at $pos" }
            pos += word.length
            return v
        }
        private fun obj(): Map<String, Any?> {
            pos++
            val map = LinkedHashMap<String, Any?>()
            ws()
            if (pos < text.length && text[pos] == '}') { pos++; return map }
            while (true) {
                ws()
                val key = string()
                ws()
                require(pos < text.length && text[pos] == ':') { "expected ':' at $pos" }
                pos++
                map[key] = value()
                ws()
                require(pos < text.length) { "unexpected end of object" }
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return map }
                    else -> throw IllegalArgumentException("expected ',' or '}' at $pos")
                }
            }
        }
        private fun arr(): List<Any?> {
            pos++
            val list = mutableListOf<Any?>()
            ws()
            if (pos < text.length && text[pos] == ']') { pos++; return list }
            while (true) {
                list += value()
                ws()
                require(pos < text.length) { "unexpected end of array" }
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return list }
                    else -> throw IllegalArgumentException("expected ',' or ']' at $pos")
                }
            }
        }
        private fun string(): String {
            require(pos < text.length && text[pos] == '"') { "expected string at $pos" }
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(pos < text.length) { "bad escape" }
                        when (val e = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(pos + 4 <= text.length) { "bad unicode escape" }
                                sb.append(text.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("bad escape: $e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("unterminated string")
        }
        private fun number(): Double {
            val start = pos
            while (pos < text.length && text[pos] in "-+0123456789.eE") pos++
            require(pos > start) { "invalid value at $pos" }
            return text.substring(start, pos).toDouble()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun asObject(v: Any?): Map<String, Any?>? = v as? Map<String, Any?>

    private fun str(obj: Map<String, Any?>?, key: String, default: String = ""): String =
        (obj?.get(key) as? String) ?: default

    private fun str(list: List<Any?>?, index: Int, default: String = ""): String =
        (list?.getOrNull(index) as? String) ?: default

    private val KNOWN_CONTRIBUTES = setOf("customEditors", "iconThemes", "themes", "commands")

    /**
     * @param manifestJson raw manifest.json text
     * @param packageFiles relative paths of files inside the package
     * @return human-readable errors; empty means the package may install
     */
    fun validate(manifestJson: String, packageFiles: Set<String>): List<String> {
        val errors = mutableListOf<String>()
        val obj = try {
            asObject(JsonParser(manifestJson).parse())
                ?: return listOf("manifest.json must contain a JSON object.")
        } catch (e: Exception) {
            return listOf("manifest.json is not valid JSON: ${e.message}")
        }

        val id = str(obj, "id", "").trim()
        if (id.isBlank()) {
            errors += "manifest.json: 'id' is required."
        } else if (!ExtensionId.isValid(id)) {
            errors += "manifest.json: invalid id '$id'. " +
                "Use letters, digits, dot, dash or underscore."
        }
        if (str(obj, "name", "").isBlank()) {
            errors += "manifest.json: 'name' is required."
        }
        if (str(obj, "version", "").isBlank()) {
            errors += "manifest.json: 'version' is required."
        }

        // Permissions: unknown names are an error, never silently dropped.
        val permissions = mutableListOf<String>()
        val permRaw = obj["permissions"]
        if (permRaw != null && permRaw !is List<*>) {
            errors += "manifest.json: 'permissions' must be an array of strings."
        }
        (permRaw as? List<*>)?.let { arr ->
            for (i in arr.indices) {
                val p = str(arr, i, "")
                if (p.isBlank()) {
                    errors += "manifest.json: permissions[$i] is not a string."
                } else {
                    permissions += p
                    if (!ExtensionPermissions.isKnown(p)) {
                        errors += "Unknown permission '$p'. It would be ignored and any " +
                            "feature needing it would silently not work. Known permissions: " +
                            ExtensionPermissions.KNOWN.sorted().joinToString(", ") + "."
                    }
                }
            }
        }

        // Declared files must exist in the package.
        val main = str(obj, "main", "main.js").trim().ifBlank { "main.js" }
        if (main !in packageFiles) {
            errors += "Entry point '$main' (manifest 'main') is not in the package."
        }
        for (field in listOf("styles", "icon")) {
            val path = str(obj, field, "").trim()
            if (path.isNotEmpty() && path !in packageFiles) {
                errors += "manifest.json: '$field' file '$path' is not in the package."
            }
        }
        // Icon is optional (the puzzle fallback shows without one), but a
        // declared icon must be a PNG inside the package; anything else
        // would silently fall back and the developer would never know.
        val iconPath = str(obj, "icon", "").trim()
        if (iconPath.isNotEmpty() && !iconPath.lowercase().endsWith(".png")) {
            errors += "manifest.json: 'icon' must be a .png file in the package " +
                "(got '$iconPath')."
        }

        // Contributions: shape, required fields, declared files, and the
        // permission each contribution type needs to actually activate.
        val contributesRaw = obj["contributes"]
        if (contributesRaw != null && contributesRaw !is Map<*, *>) {
            errors += "manifest.json: 'contributes' must be an object."
            return errors
        }
        val contributes = asObject(contributesRaw) ?: return errors
        for (key in contributes.keys) {
            if (key !in KNOWN_CONTRIBUTES) {
                errors += "Unknown contribution type 'contributes.$key' — it would be " +
                    "ignored. Known types: ${KNOWN_CONTRIBUTES.sorted().joinToString(", ")}."
            }
        }

        fun entries(key: String): List<Map<String, Any?>> {
            val raw = contributes[key] ?: return emptyList()
            if (raw !is List<*>) {
                errors += "manifest.json: 'contributes.$key' must be an array."
                return emptyList()
            }
            val out = mutableListOf<Map<String, Any?>>()
            for (i in raw.indices) {
                val entry = asObject(raw[i])
                if (entry == null) {
                    errors += "manifest.json: contributes.$key[$i] must be an object."
                } else {
                    out += entry
                }
            }
            return out
        }

        val customEditors = entries("customEditors")
        for ((i, ce) in customEditors.withIndex()) {
            if (str(ce, "id", "").isBlank()) {
                errors += "contributes.customEditors[$i]: 'id' is required."
            }
            val patterns = mutableListOf<String>()
            (ce["selector"] as? List<*>)?.let { sel ->
                for (j in sel.indices) {
                    str(asObject(sel[j]), "filenamePattern")
                        .takeIf { it.isNotBlank() }?.let { patterns += it }
                }
            }
            (ce["filenamePatterns"] as? List<*>)?.let { fp ->
                for (j in fp.indices) {
                    str(fp, j, "").takeIf { it.isNotBlank() }?.let { patterns += it }
                }
            }
            if (patterns.isEmpty()) {
                errors += "contributes.customEditors[$i]: no filename pattern — " +
                    "declare selector: [{\"filenamePattern\": \"*.ext\"}] or the " +
                    "editor will never open for any file."
            }
        }
        if (customEditors.isNotEmpty() &&
            ExtensionPermissions.EDITOR_ACCESS !in permissions
        ) {
            errors += "This extension declares a custom editor but does not request " +
                "'${ExtensionPermissions.EDITOR_ACCESS}'. Without it the editor " +
                "provider cannot register and matching files would open as plain " +
                "text. Add \"${ExtensionPermissions.EDITOR_ACCESS}\" to permissions."
        }

        val commands = entries("commands")
        for ((i, cmd) in commands.withIndex()) {
            if (str(cmd, "id", "").isBlank()) {
                errors += "contributes.commands[$i]: 'id' is required."
            }
            val icon = str(cmd, "icon", "").trim()
            if (icon.isNotEmpty() && icon !in packageFiles) {
                errors += "contributes.commands[$i]: icon file '$icon' is not in the package."
            }
        }
        if (commands.isNotEmpty() &&
            ExtensionPermissions.EDITOR_ACCESS !in permissions
        ) {
            errors += "This extension declares commands but does not request " +
                "'${ExtensionPermissions.EDITOR_ACCESS}'. Without it commands " +
                "cannot register and would never run. Add " +
                "\"${ExtensionPermissions.EDITOR_ACCESS}\" to permissions."
        }

        for ((i, theme) in entries("themes").withIndex()) {
            if (str(theme, "id", "").isBlank()) {
                errors += "contributes.themes[$i]: 'id' is required."
            }
            val path = str(theme, "path", "").trim()
            if (path.isBlank()) {
                errors += "contributes.themes[$i]: 'path' is required."
            } else if (path !in packageFiles) {
                errors += "contributes.themes[$i]: theme file '$path' is not in the package."
            }
        }
        for ((i, iconTheme) in entries("iconThemes").withIndex()) {
            if (str(iconTheme, "id", "").isBlank()) {
                errors += "contributes.iconThemes[$i]: 'id' is required."
            }
            val path = str(iconTheme, "path", "").trim()
            if (path.isBlank()) {
                errors += "contributes.iconThemes[$i]: 'path' is required."
            } else if (path !in packageFiles) {
                errors += "contributes.iconThemes[$i]: icon theme file '$path' " +
                    "is not in the package."
            }
        }

        return errors
    }

    /** Short "what this extension provides" summary for the install dialog. */
    fun describeContributions(manifest: ExtensionManifest): String {
        val parts = mutableListOf<String>()
        manifest.contributes.customEditors.forEach { ce ->
            parts += "• Custom editor '${ce.displayName}' for " +
                ce.filenamePatterns.joinToString(", ").ifBlank { "(no pattern)" }
        }
        manifest.contributes.commands.forEach { cmd ->
            parts += "• Command: ${cmd.title}"
        }
        manifest.contributes.themes.forEach { theme ->
            parts += "• Editor theme: ${theme.label}"
        }
        manifest.contributes.iconThemes.forEach { iconTheme ->
            parts += "• Icon theme: ${iconTheme.label}"
        }
        return if (parts.isEmpty()) "• No declared contributions (script only)"
        else parts.joinToString("\n")
    }
}
