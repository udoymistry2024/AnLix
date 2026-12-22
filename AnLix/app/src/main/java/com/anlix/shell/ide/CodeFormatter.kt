package com.anlix.shell.ide

/**
 * Conservative built-in formatter. It only handles shapes it can transform
 * without guessing: JSON is fully re-printed after a strict parse, CSS is
 * re-flowed with a string/comment-aware tokenizer, brace languages are only
 * re-indented line by line (nothing is joined, split or reordered), HTML/XML
 * is tag-indented, and Python only gets trailing-whitespace cleanup because
 * indentation is syntax there. Anything else returns null so the UI can say
 * "not supported" instead of risking the user's code.
 */
object CodeFormatter {

    private const val MAX_JSON_DEPTH = 200

    fun format(fileName: String, content: String): String? {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "json", "jsonc" -> formatJson(content)
            "css", "scss", "less" -> formatCss(content)
            "html", "htm", "xml", "svg" -> formatHtml(content)
            "js", "mjs", "cjs", "ts", "tsx", "jsx", "java", "kt", "kts",
            "c", "h", "cpp", "cc", "hpp", "cs", "go", "rs", "php" -> reindentBraces(content)
            // Trailing spaces inside a triple-quoted string are part of
            // the string value; refuse rather than change program output.
            "py" -> if (content.contains("\"\"\"") || content.contains("'".repeat(3))) null
                else content.lines().joinToString("\n") { it.trimEnd() }.trimEnd() + "\n"
            else -> null
        }
    }

    fun isSupported(fileName: String): Boolean =
        fileName.substringAfterLast('.', "").lowercase() in setOf(
            "json", "jsonc", "css", "scss", "less", "html", "htm", "xml", "svg",
            "js", "mjs", "cjs", "ts", "tsx", "jsx", "java", "kt", "kts",
            "c", "h", "cpp", "cc", "hpp", "cs", "go", "rs", "php", "py"
        )

    // ── JSON: strict recursive-descent parse, then pretty print ──────────
    fun formatJson(content: String): String? {
        val parser = JsonParser(content)
        val value = try {
            parser.parseValue()
        } catch (e: Exception) {
            return null
        } catch (e: StackOverflowError) {
            return null
        }
        parser.skipWs()
        if (!parser.atEnd()) return null
        return printJson(value, 0) + "\n"
    }

    private sealed interface JsonValue
    private data class JsonObject(val entries: List<Pair<String, JsonValue>>) : JsonValue
    private data class JsonArray(val items: List<JsonValue>) : JsonValue
    private data class JsonString(val raw: String) : JsonValue // includes quotes, verbatim
    private data class JsonLiteral(val raw: String) : JsonValue

    private class JsonParser(private val s: String) {
        private var i = 0
        private var depth = 0
        fun atEnd() = i >= s.length
        fun skipWs() { while (i < s.length && s[i].isWhitespace()) i++ }
        private fun peek(): Char { skipWs(); require(i < s.length); return s[i] }

        fun parseValue(): JsonValue {
            // Deeply nested input ([[[[...]]]]) must fail cleanly, not
            // overflow the stack and crash the IDE.
            require(++depth <= MAX_JSON_DEPTH) { "too deep" }
            try {
                return when (peek()) {
                    '{' -> parseObject()
                    '[' -> parseArray()
                    '"' -> JsonString(parseStringRaw())
                    else -> parseLiteral()
                }
            } finally {
                depth--
            }
        }

        private fun parseObject(): JsonObject {
            require(peek() == '{'); i++
            val entries = mutableListOf<Pair<String, JsonValue>>()
            if (peek() == '}') { i++; return JsonObject(entries) }
            while (true) {
                val key = parseStringRaw()
                require(peek() == ':'); i++
                entries.add(key to parseValue())
                when (peek()) {
                    ',' -> i++
                    '}' -> { i++; return JsonObject(entries) }
                    else -> throw IllegalArgumentException("bad object")
                }
            }
        }

        private fun parseArray(): JsonArray {
            require(peek() == '['); i++
            val items = mutableListOf<JsonValue>()
            if (peek() == ']') { i++; return JsonArray(items) }
            while (true) {
                items.add(parseValue())
                when (peek()) {
                    ',' -> i++
                    ']' -> { i++; return JsonArray(items) }
                    else -> throw IllegalArgumentException("bad array")
                }
            }
        }

        private fun parseStringRaw(): String {
            require(peek() == '"')
            val start = i; i++
            while (i < s.length) {
                when (s[i]) {
                    '\\' -> i += 2
                    '"' -> { i++; return s.substring(start, i) }
                    '\n' -> throw IllegalArgumentException("newline in string")
                    else -> i++
                }
            }
            throw IllegalArgumentException("unterminated string")
        }

        private fun parseLiteral(): JsonLiteral {
            skipWs()
            val start = i
            while (i < s.length && s[i] !in ",}] \t\r\n") i++
            val raw = s.substring(start, i)
            require(raw == "true" || raw == "false" || raw == "null" ||
                raw.toDoubleOrNull() != null) { "bad literal" }
            return JsonLiteral(raw)
        }
    }

    private fun printJson(value: JsonValue, level: Int): String {
        val pad = "  ".repeat(level)
        val innerPad = "  ".repeat(level + 1)
        return when (value) {
            is JsonString -> value.raw
            is JsonLiteral -> value.raw
            is JsonArray -> if (value.items.isEmpty()) "[]" else
                "[\n" + value.items.joinToString(",\n") { innerPad + printJson(it, level + 1) } +
                    "\n" + pad + "]"
            is JsonObject -> if (value.entries.isEmpty()) "{}" else
                "{\n" + value.entries.joinToString(",\n") {
                    innerPad + it.first + ": " + printJson(it.second, level + 1)
                } + "\n" + pad + "}"
        }
    }

    // ── CSS: string/comment-aware reflow ─────────────────────────────────
    fun formatCss(content: String): String? {
        val out = StringBuilder()
        var depth = 0
        var parenDepth = 0
        var i = 0
        var lineStart = true
        fun indent() { if (lineStart) { out.append("  ".repeat(depth)); lineStart = false } }
        while (i < content.length) {
            val c = content[i]
            when {
                c == '/' && i + 1 < content.length && content[i + 1] == '/' &&
                    parenDepth == 0 -> {
                    // SCSS/Less line comment: copy verbatim to end of line
                    // (braces inside it are not structure). The parenDepth
                    // guard keeps url(http://...) intact.
                    val end = content.indexOf('\n', i)
                    val stop = if (end < 0) content.length else end
                    indent(); out.append(content.substring(i, stop)).append('\n')
                    lineStart = true; i = stop + 1
                }
                c == '/' && i + 1 < content.length && content[i + 1] == '*' -> {
                    val end = content.indexOf("*/", i + 2)
                    if (end < 0) return null
                    indent(); out.append(content.substring(i, end + 2)); i = end + 2
                }
                c == '"' || c == '\'' -> {
                    indent()
                    var j = i + 1
                    while (j < content.length && content[j] != c) {
                        if (content[j] == '\\') j++
                        j++
                    }
                    if (j >= content.length) return null
                    out.append(content.substring(i, j + 1)); i = j + 1
                }
                c == '(' -> { indent(); out.append(c); parenDepth++; i++ }
                c == ')' -> { indent(); out.append(c); parenDepth = maxOf(0, parenDepth - 1); i++ }
                c == '{' && parenDepth == 0 -> { indent(); out.append(" {\n"); depth++; lineStart = true; i++ }
                c == '}' && parenDepth == 0 -> {
                    depth = maxOf(0, depth - 1)
                    // A final declaration may omit its semicolon; add it.
                    if (!lineStart && out.isNotEmpty() &&
                        out.last() != ';' && out.last() != '{' && out.last() != '}'
                    ) out.append(';')
                    if (!lineStart) out.append('\n')
                    out.append("  ".repeat(depth)).append("}\n"); lineStart = true; i++
                }
                c == ';' && parenDepth == 0 -> { indent(); out.append(";\n"); lineStart = true; i++ }
                c == '\n' || c == '\r' -> i++
                c.isWhitespace() && parenDepth > 0 -> { indent(); out.append(c); i++ }
                c.isWhitespace() -> {
                    // Collapse runs of whitespace to one space mid-line.
                    if (!lineStart && out.isNotEmpty() && out.last() != ' ' && out.last() != '\n') {
                        out.append(' ')
                    }
                    i++
                }
                else -> { indent(); out.append(c); i++ }
            }
        }
        if (depth != 0 || parenDepth != 0) return null
        return out.toString().trimEnd() + "\n"
    }

    // ── Brace languages: re-indent only, never join/split lines ──────────
    fun reindentBraces(content: String): String? {
        // Template literals / raw strings / text blocks make line-based
        // indent unsafe: trimming a line inside one changes its value.
        if (content.contains('`') || content.contains("\"\"\"") ||
            content.contains("R\"(") || content.contains("@\"")
        ) return null
        var depth = 0
        val blockComment = booleanArrayOf(false)
        val out = mutableListOf<String>()
        var blankRun = 0
        for (rawLine in content.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) {
                blankRun++
                if (blankRun <= 1 && out.isNotEmpty()) out.add("")
                continue
            }
            blankRun = 0
            val code = stripStringsAndComments(line, blockComment)
            val leadingClosers = code.takeWhile { it == '}' || it == ')' || it == ']' }.length
            val indentLevel = maxOf(0, depth - if (leadingClosers > 0) 1 else 0)
            out.add("    ".repeat(indentLevel) + line)
            depth += code.count { it == '{' } - code.count { it == '}' }
            if (depth < 0) depth = 0
        }
        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.lastIndex)
        return out.joinToString("\n") + "\n"
    }

    private fun stripStringsAndComments(
        line: String,
        inBlockComment: BooleanArray = booleanArrayOf(false)
    ): String {
        val sb = StringBuilder()
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                inBlockComment[0] -> {
                    if (c == '*' && i + 1 < line.length && line[i + 1] == '/') {
                        inBlockComment[0] = false
                        i += 2
                    } else i++
                }
                c == '/' && i + 1 < line.length && line[i + 1] == '*' -> {
                    inBlockComment[0] = true
                    i += 2
                }
                c == '/' && i + 1 < line.length && line[i + 1] == '/' -> return sb.toString()
                c == '"' || c == '\'' -> {
                    i++
                    while (i < line.length && line[i] != c) {
                        if (line[i] == '\\') i++
                        i++
                    }
                    i++
                }
                else -> { sb.append(c); i++ }
            }
        }
        return sb.toString()
    }

    // ── HTML/XML: tag indent; refuse pre/script/style bodies ─────────────
    fun formatHtml(content: String): String? {
        val lower = content.lowercase()
        if ("<pre" in lower || "<script" in lower || "<style" in lower ||
            "<textarea" in lower) return null
        val voidTags = setOf("br", "hr", "img", "input", "meta", "link", "source", "wbr", "col")
        val tokens = htmlTokens(content) ?: return null
        val out = mutableListOf<String>()
        var depth = 0
        for (token in tokens) {
            val t = token.trim()
            if (t.isEmpty()) continue
            if (!t.startsWith("<")) {
                out.add("  ".repeat(depth) + t)
                continue
            }
            val name = Regex("</?([A-Za-z][A-Za-z0-9-]*)").find(t)?.groupValues?.get(1)?.lowercase()
            when {
                t.startsWith("</") -> {
                    depth = maxOf(0, depth - 1)
                    out.add("  ".repeat(depth) + t)
                }
                t.endsWith("/>") || name in voidTags || t.startsWith("<!") || t.startsWith("<?") ->
                    out.add("  ".repeat(depth) + t)
                else -> {
                    out.add("  ".repeat(depth) + t)
                    depth++
                }
            }
        }
        if (depth != 0) return null
        return out.joinToString("\n") + "\n"
    }

    /** Splits HTML into tags/text; a `>` inside a quoted attribute value
     *  (title="a>b") does not end the tag. Null on unterminated tag/quote. */
    private fun htmlTokens(content: String): List<String>? {
        val tokens = mutableListOf<String>()
        var i = 0
        while (i < content.length) {
            if (content[i] == '<') {
                var j = i + 1
                var quote: Char? = null
                while (j < content.length) {
                    val c = content[j]
                    when {
                        quote != null -> if (c == quote) quote = null
                        c == '"' || c == '\'' -> quote = c
                        c == '>' -> break
                    }
                    j++
                }
                if (j >= content.length || quote != null) return null
                tokens.add(content.substring(i, j + 1))
                i = j + 1
            } else {
                val next = content.indexOf('<', i)
                val stop = if (next < 0) content.length else next
                tokens.add(content.substring(i, stop))
                i = stop
            }
        }
        return tokens
    }
}
