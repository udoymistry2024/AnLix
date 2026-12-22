package com.anlix.shell.ide.lsp

/**
 * Minimal, dependency-free JSON reader/writer for LSP messages.
 *
 * Values are plain Kotlin types so the whole protocol layer stays unit
 * testable on the JVM (org.json is an Android stub in local tests):
 * object -> Map<String, Any?>, array -> List<Any?>, string -> String,
 * integral number -> Long, fractional number -> Double, true/false ->
 * Boolean, null -> null.
 */
object LspJson {

    class ParseException(message: String) : Exception(message)

    private const val MAX_DEPTH = 200

    fun parse(text: String): Any? {
        val parser = Parser(text)
        parser.skipWhitespace()
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.atEnd()) {
            throw ParseException("trailing characters at ${parser.pos}")
        }
        return value
    }

    fun stringify(value: Any?): String {
        val out = StringBuilder()
        writeValue(out, value)
        return out.toString()
    }

    private fun writeValue(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(if (value) "true" else "false")
            is String -> writeString(out, value)
            is Int -> out.append(value)
            is Long -> out.append(value)
            is Double -> {
                if (value.isNaN() || value.isInfinite()) {
                    out.append("null")
                } else if (value == Math.floor(value) && Math.abs(value) < 1e15) {
                    out.append(value.toLong())
                } else {
                    out.append(value.toString())
                }
            }
            is Float -> writeValue(out, value.toDouble())
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((key, entryValue) in value) {
                    if (!first) out.append(',')
                    first = false
                    writeString(out, key.toString())
                    out.append(':')
                    writeValue(out, entryValue)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    writeValue(out, item)
                }
                out.append(']')
            }
            is Array<*> -> writeValue(out, value.asList())
            else -> writeString(out, value.toString())
        }
    }

    private fun writeString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> {
                    if (ch < ' ') {
                        out.append("\\u")
                        out.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        out.append('"')
    }

    private class Parser(private val text: String) {
        var pos: Int = 0
            private set

        fun atEnd(): Boolean = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length) {
                val ch = text[pos]
                if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') pos++ else break
            }
        }

        fun parseValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) throw ParseException("nesting too deep")
            if (atEnd()) throw ParseException("unexpected end of input")
            return when (val ch = text[pos]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                else -> {
                    if (ch == '-' || ch in '0'..'9') parseNumber()
                    else throw ParseException("unexpected character '$ch' at $pos")
                }
            }
        }

        private fun parseLiteral(word: String, value: Any?): Any? {
            if (!text.startsWith(word, pos)) {
                throw ParseException("invalid literal at $pos")
            }
            pos += word.length
            return value
        }

        private fun parseObject(depth: Int): Map<String, Any?> {
            pos++ // '{'
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == '}') {
                pos++
                return result
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || text[pos] != '"') {
                    throw ParseException("expected object key at $pos")
                }
                val key = parseString()
                skipWhitespace()
                if (atEnd() || text[pos] != ':') {
                    throw ParseException("expected ':' at $pos")
                }
                pos++
                skipWhitespace()
                result[key] = parseValue(depth + 1)
                skipWhitespace()
                if (atEnd()) throw ParseException("unterminated object")
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return result
                    }
                    else -> throw ParseException("expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(depth: Int): List<Any?> {
            pos++ // '['
            val result = mutableListOf<Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == ']') {
                pos++
                return result
            }
            while (true) {
                skipWhitespace()
                result.add(parseValue(depth + 1))
                skipWhitespace()
                if (atEnd()) throw ParseException("unterminated array")
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return result
                    }
                    else -> throw ParseException("expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening quote
            val out = StringBuilder()
            while (true) {
                if (atEnd()) throw ParseException("unterminated string")
                val ch = text[pos++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (atEnd()) throw ParseException("unterminated escape")
                        when (val esc = text[pos++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                val first = parseHex4()
                                if (first in 0xD800..0xDBFF &&
                                    pos + 1 < text.length &&
                                    text[pos] == '\\' && text[pos + 1] == 'u'
                                ) {
                                    pos += 2
                                    val second = parseHex4()
                                    if (second in 0xDC00..0xDFFF) {
                                        val codePoint = 0x10000 +
                                            ((first - 0xD800) shl 10) + (second - 0xDC00)
                                        out.appendCodePoint(codePoint)
                                    } else {
                                        out.append(first.toChar())
                                        out.append(second.toChar())
                                    }
                                } else {
                                    out.append(first.toChar())
                                }
                            }
                            else -> throw ParseException("invalid escape '\\$esc'")
                        }
                    }
                    else -> out.append(ch)
                }
            }
        }

        private fun parseHex4(): Int {
            if (pos + 4 > text.length) throw ParseException("short \\u escape")
            var value = 0
            repeat(4) {
                val digit = Character.digit(text[pos++], 16)
                if (digit < 0) throw ParseException("invalid \\u escape")
                value = value * 16 + digit
            }
            return value
        }

        private fun parseNumber(): Any {
            val start = pos
            if (!atEnd() && text[pos] == '-') pos++
            while (!atEnd() && text[pos].isDigit()) pos++
            var fractional = false
            if (!atEnd() && text[pos] == '.') {
                fractional = true
                pos++
                while (!atEnd() && text[pos].isDigit()) pos++
            }
            if (!atEnd() && (text[pos] == 'e' || text[pos] == 'E')) {
                fractional = true
                pos++
                if (!atEnd() && (text[pos] == '+' || text[pos] == '-')) pos++
                while (!atEnd() && text[pos].isDigit()) pos++
            }
            val raw = text.substring(start, pos)
            if (raw.isEmpty() || raw == "-") throw ParseException("invalid number at $start")
            return if (fractional) {
                raw.toDoubleOrNull() ?: throw ParseException("invalid number '$raw'")
            } else {
                raw.toLongOrNull()
                    ?: raw.toDoubleOrNull()
                    ?: throw ParseException("invalid number '$raw'")
            }
        }
    }
}

/** Typed accessors over parsed JSON values; all return null on mismatch. */
fun Any?.asLspObject(): Map<String, Any?>? {
    if (this !is Map<*, *>) return null
    @Suppress("UNCHECKED_CAST")
    return this as Map<String, Any?>
}

fun Any?.asLspArray(): List<Any?>? {
    if (this !is List<*>) return null
    @Suppress("UNCHECKED_CAST")
    return this as List<Any?>
}

fun Any?.asLspString(): String? = this as? String

fun Any?.asLspInt(): Int? = when (this) {
    is Long -> if (this in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) toInt() else null
    is Int -> this
    is Double -> toInt()
    else -> null
}
