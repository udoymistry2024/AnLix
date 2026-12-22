package com.anlix.shell.ide.lsp

/**
 * LSP wire framing (Content-Length headers over stdio), message builders
 * and result mapping into the shapes the Ace editor consumes. Pure Kotlin:
 * everything here is unit tested without Android or a real server.
 */
object LspFraming {

    const val MAX_MESSAGE_BYTES = 16 * 1024 * 1024

    fun encode(json: String): ByteArray {
        val body = json.toByteArray(Charsets.UTF_8)
        val header = "Content-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.US_ASCII)
        return header + body
    }

    /**
     * Incremental decoder: feed arbitrary chunks (a header or body may be
     * split across reads, several messages may arrive in one read) and get
     * back every complete message body.
     */
    class Decoder {
        private var buffer = ByteArray(0)

        fun feed(chunk: ByteArray, length: Int = chunk.size): List<String> {
            if (length > 0) {
                buffer += chunk.copyOf(length)
            }
            val messages = mutableListOf<String>()
            while (true) {
                val headerEnd = findHeaderEnd(buffer) ?: break
                val headerText = String(buffer, 0, headerEnd.first, Charsets.US_ASCII)
                val contentLength = parseContentLength(headerText)
                    ?: throw IllegalStateException("LSP message without Content-Length")
                if (contentLength < 0 || contentLength > MAX_MESSAGE_BYTES) {
                    throw IllegalStateException("LSP message too large: $contentLength")
                }
                val bodyStart = headerEnd.second
                if (buffer.size - bodyStart < contentLength) break
                val body = String(buffer, bodyStart, contentLength, Charsets.UTF_8)
                messages.add(body)
                buffer = buffer.copyOfRange(bodyStart + contentLength, buffer.size)
            }
            return messages
        }

        /** (header length, body start) or null while the header is incomplete. */
        private fun findHeaderEnd(bytes: ByteArray): Pair<Int, Int>? {
            var i = 0
            while (i + 3 < bytes.size) {
                if (bytes[i] == '\r'.code.toByte() && bytes[i + 1] == '\n'.code.toByte() &&
                    bytes[i + 2] == '\r'.code.toByte() && bytes[i + 3] == '\n'.code.toByte()
                ) {
                    return i to (i + 4)
                }
                i++
            }
            // Tolerate bare-LF headers from non-conforming servers.
            i = 0
            while (i + 1 < bytes.size) {
                if (bytes[i] == '\n'.code.toByte() && bytes[i + 1] == '\n'.code.toByte()) {
                    return i to (i + 2)
                }
                i++
            }
            if (bytes.size > 8192) {
                throw IllegalStateException("LSP header too large")
            }
            return null
        }

        private fun parseContentLength(header: String): Int? {
            for (line in header.split('\n')) {
                val trimmed = line.trim()
                val colon = trimmed.indexOf(':')
                if (colon <= 0) continue
                if (trimmed.substring(0, colon).trim()
                        .equals("Content-Length", ignoreCase = true)
                ) {
                    return trimmed.substring(colon + 1).trim().toIntOrNull()
                }
            }
            return null
        }
    }
}

/** JSON-RPC envelopes and LSP parameter builders. */
object LspMessages {

    fun request(id: Long, method: String, params: Any?): Map<String, Any?> = mapOf(
        "jsonrpc" to "2.0",
        "id" to id,
        "method" to method,
        "params" to params
    )

    fun notification(method: String, params: Any?): Map<String, Any?> = mapOf(
        "jsonrpc" to "2.0",
        "method" to method,
        "params" to params
    )

    fun resultResponse(id: Any?, result: Any?): Map<String, Any?> = mapOf(
        "jsonrpc" to "2.0",
        "id" to id,
        "result" to result
    )

    fun errorResponse(id: Any?, code: Int, message: String): Map<String, Any?> = mapOf(
        "jsonrpc" to "2.0",
        "id" to id,
        "error" to mapOf("code" to code, "message" to message)
    )

    fun initializeParams(
        rootUri: String,
        spec: LanguageServerSpec,
        processId: Int?,
        initializationOptions: Map<String, Any?>? = spec.initializationOptions
    ): Map<String, Any?> {
        val params = linkedMapOf<String, Any?>(
            "processId" to processId,
            "rootUri" to rootUri,
            "workspaceFolders" to listOf(
                mapOf("uri" to rootUri, "name" to rootUri.substringAfterLast('/'))
            ),
            "capabilities" to mapOf(
                "workspace" to mapOf(
                    "configuration" to true,
                    "workspaceFolders" to true
                ),
                "textDocument" to mapOf(
                    "synchronization" to mapOf(
                        "dynamicRegistration" to false,
                        "willSave" to false,
                        "didSave" to true
                    ),
                    "completion" to mapOf(
                        "dynamicRegistration" to false,
                        "contextSupport" to true,
                        "completionItem" to mapOf(
                            // Ace inserts plain text; snippets would land
                            // in the buffer as literal $1 placeholders.
                            "snippetSupport" to false,
                            "documentationFormat" to listOf("plaintext"),
                            "deprecatedSupport" to true
                        )
                    ),
                    "signatureHelp" to mapOf(
                        "dynamicRegistration" to false,
                        "signatureInformation" to mapOf(
                            "documentationFormat" to listOf("plaintext"),
                            "parameterInformation" to mapOf(
                                "labelOffsetSupport" to true
                            )
                        )
                    ),
                    "definition" to mapOf(
                        "dynamicRegistration" to false,
                        "linkSupport" to true
                    ),
                    "publishDiagnostics" to mapOf(
                        "relatedInformation" to false,
                        "versionSupport" to false
                    )
                )
            )
        )
        initializationOptions?.let { params["initializationOptions"] = it }
        return params
    }

    fun didOpenParams(uri: String, languageId: String, version: Int, text: String) =
        mapOf(
            "textDocument" to mapOf(
                "uri" to uri,
                "languageId" to languageId,
                "version" to version,
                "text" to text
            )
        )

    /** Full-document sync: one change without a range replaces the text. */
    fun didChangeParams(uri: String, version: Int, text: String) = mapOf(
        "textDocument" to mapOf("uri" to uri, "version" to version),
        "contentChanges" to listOf(mapOf("text" to text))
    )

    fun didSaveParams(uri: String, text: String) = mapOf(
        "textDocument" to mapOf("uri" to uri),
        "text" to text
    )

    fun didCloseParams(uri: String) = mapOf(
        "textDocument" to mapOf("uri" to uri)
    )

    fun positionParams(uri: String, line: Int, character: Int) = mapOf(
        "textDocument" to mapOf("uri" to uri),
        "position" to mapOf("line" to line, "character" to character)
    )

    fun completionParams(uri: String, line: Int, character: Int, triggerCharacter: String?) =
        mapOf(
            "textDocument" to mapOf("uri" to uri),
            "position" to mapOf("line" to line, "character" to character),
            "context" to if (triggerCharacter != null) {
                mapOf("triggerKind" to 2, "triggerCharacter" to triggerCharacter)
            } else {
                mapOf("triggerKind" to 1)
            }
        )
}

/** Maps server results into editor-ready shapes. */
object LspResults {

    const val MAX_COMPLETION_ITEMS = 100
    const val MAX_DIAGNOSTICS = 200

    private val KIND_LABELS = mapOf(
        1 to "text", 2 to "method", 3 to "function", 4 to "constructor",
        5 to "field", 6 to "variable", 7 to "class", 8 to "interface",
        9 to "module", 10 to "property", 11 to "unit", 12 to "value",
        13 to "enum", 14 to "keyword", 15 to "snippet", 16 to "color",
        17 to "file", 18 to "reference", 19 to "folder", 20 to "enum member",
        21 to "constant", 22 to "struct", 23 to "event", 24 to "operator",
        25 to "type"
    )

    /**
     * Completion result (array or CompletionList) -> Ace completer items.
     * Server order is relevance order, so earlier items score higher.
     */
    fun completionItems(result: Any?): List<Map<String, Any?>> {
        val rawItems = when {
            result.asLspArray() != null -> result.asLspArray().orEmpty()
            result.asLspObject() != null ->
                result.asLspObject()?.get("items").asLspArray().orEmpty()
            else -> emptyList()
        }
        val items = mutableListOf<Map<String, Any?>>()
        for (raw in rawItems) {
            if (items.size >= MAX_COMPLETION_ITEMS) break
            val item = raw.asLspObject() ?: continue
            val label = item["label"].asLspString()?.trim().orEmpty()
            if (label.isEmpty()) continue
            val textEdit = item["textEdit"].asLspObject()
            var insertText = textEdit?.get("newText").asLspString()
                ?: item["insertText"].asLspString()
                ?: item["filterText"].asLspString()
                ?: label
            // typescript-language-server member completions carry the dot
            // in newText/filterText (".assert") with a textEdit range that
            // covers the dot already typed. Ace replaces only the word
            // prefix, so keeping the dot would insert "console..assert".
            if (insertText.startsWith(".") && !label.startsWith(".")) {
                insertText = insertText.drop(1)
            }
            val detail = item["detail"].asLspString()?.trim()
            val kind = item["kind"].asLspInt()
            val meta = when {
                !detail.isNullOrEmpty() -> detail.take(60)
                kind != null -> KIND_LABELS[kind] ?: "symbol"
                else -> "symbol"
            }
            val mapped = linkedMapOf<String, Any?>(
                "caption" to label,
                "value" to insertText,
                "meta" to meta,
                "score" to (10000 - items.size)
            )
            val documentation = documentationText(item["documentation"])
            if (!documentation.isNullOrBlank()) {
                mapped["docHTML"] = escapeHtml(documentation.take(2000))
                    .replace("\n", "<br>")
            }
            items.add(mapped)
        }
        return items
    }

    private fun documentationText(value: Any?): String? = when {
        value.asLspString() != null -> value.asLspString()
        value.asLspObject() != null -> value.asLspObject()?.get("value").asLspString()
        else -> null
    }

    fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    data class Diagnostics(val uri: String, val items: List<Map<String, Any?>>)

    /** publishDiagnostics params -> Ace annotations/markers. */
    fun diagnostics(params: Any?): Diagnostics? {
        val obj = params.asLspObject() ?: return null
        val uri = obj["uri"].asLspString() ?: return null
        val raw = obj["diagnostics"].asLspArray().orEmpty()
        val items = mutableListOf<Map<String, Any?>>()
        for (entry in raw) {
            if (items.size >= MAX_DIAGNOSTICS) break
            val diag = entry.asLspObject() ?: continue
            val range = diag["range"].asLspObject() ?: continue
            val start = range["start"].asLspObject() ?: continue
            val end = range["end"].asLspObject()
            val row = start["line"].asLspInt() ?: continue
            val column = start["character"].asLspInt() ?: 0
            val endRow = end?.get("line").asLspInt() ?: row
            val endColumn = end?.get("character").asLspInt() ?: (column + 1)
            val severity = diag["severity"].asLspInt() ?: 1
            val type = when (severity) {
                1 -> "error"
                2 -> "warning"
                else -> "info"
            }
            val source = diag["source"].asLspString()?.trim()
            val message = diag["message"].asLspString()?.trim().orEmpty()
            val text = if (!source.isNullOrEmpty()) "$message ($source)" else message
            items.add(
                mapOf(
                    "row" to row,
                    "column" to column,
                    "endRow" to endRow,
                    "endColumn" to maxOf(endColumn, column + 1),
                    "text" to text,
                    "type" to type
                )
            )
        }
        return Diagnostics(uri, items)
    }

    /**
     * SignatureHelp result -> {label, activeStart, activeEnd} character
     * offsets of the active parameter inside the label (-1 when unknown).
     */
    fun signature(result: Any?): Map<String, Any?>? {
        val obj = result.asLspObject() ?: return null
        val signatures = obj["signatures"].asLspArray().orEmpty()
        if (signatures.isEmpty()) return null
        val activeSignature = (obj["activeSignature"].asLspInt() ?: 0)
            .coerceIn(0, signatures.size - 1)
        val signature = signatures[activeSignature].asLspObject() ?: return null
        val label = signature["label"].asLspString()?.trim().orEmpty()
        if (label.isEmpty()) return null
        val parameters = signature["parameters"].asLspArray().orEmpty()
        var activeStart = -1
        var activeEnd = -1
        if (parameters.isNotEmpty()) {
            val activeParameter = (obj["activeParameter"].asLspInt() ?: 0)
                .coerceIn(0, parameters.size - 1)
            val paramLabel = parameters[activeParameter].asLspObject()?.get("label")
            when {
                paramLabel.asLspArray() != null -> {
                    val offsets = paramLabel.asLspArray().orEmpty()
                    activeStart = offsets.getOrNull(0).asLspInt() ?: -1
                    activeEnd = offsets.getOrNull(1).asLspInt() ?: -1
                }
                paramLabel.asLspString() != null -> {
                    val text = paramLabel.asLspString().orEmpty()
                    val index = if (text.isEmpty()) -1 else label.indexOf(text)
                    if (index >= 0) {
                        activeStart = index
                        activeEnd = index + text.length
                    }
                }
            }
        }
        if (activeStart < 0 || activeEnd <= activeStart || activeEnd > label.length) {
            activeStart = -1
            activeEnd = -1
        }
        return mapOf(
            "label" to label,
            "activeStart" to activeStart,
            "activeEnd" to activeEnd
        )
    }

    data class DefinitionTarget(val uri: String, val line: Int, val character: Int)

    /** Definition result (Location | Location[] | LocationLink[]) -> first target. */
    fun definitionTarget(result: Any?): DefinitionTarget? {
        val candidates = when {
            result.asLspArray() != null -> result.asLspArray().orEmpty()
            result.asLspObject() != null -> listOf(result)
            else -> emptyList()
        }
        for (candidate in candidates) {
            val obj = candidate.asLspObject() ?: continue
            val uri = obj["uri"].asLspString()
                ?: obj["targetUri"].asLspString()
                ?: continue
            val range = obj["range"].asLspObject()
                ?: obj["targetSelectionRange"].asLspObject()
                ?: obj["targetRange"].asLspObject()
            val start = range?.get("start").asLspObject()
            return DefinitionTarget(
                uri = uri,
                line = start?.get("line").asLspInt() ?: 0,
                character = start?.get("character").asLspInt() ?: 0
            )
        }
        return null
    }
}
