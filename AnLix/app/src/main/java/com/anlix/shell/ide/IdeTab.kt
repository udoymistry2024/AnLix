package com.anlix.shell.ide

import java.io.File

/**
 * Represents an open tab in the Code IDE.
 */
data class IdeTab(
    val file: File,
    var title: String = file.name,
    var isDirty: Boolean = false,
    var mode: String = detectMode(file.name),
    var scrollLine: Int = 0,
    var cursorRow: Int = 1,
    var cursorCol: Int = 1,
    /** Unsaved content captured when the tab lost focus or a draft autosave ran. */
    var draftContent: String? = null,
    /** True only after this tab's own content reached the editor (C1). */
    var contentLoaded: Boolean = false,
    /** Non-null when saving would corrupt the file (e.g. non-UTF-8, C3). */
    var readOnlyReason: String? = null,
    /** Hash of content last known on disk; clean re-save is skipped (C3). */
    var lastSavedHash: String? = null,
    /** Bumped on every edit; detects edits made while a save runs (C2). */
    var editGeneration: Long = 0L
) {
    companion object {
        fun detectMode(fileName: String): String {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return when (ext) {
                "py", "pyi", "pyw" -> "python"
                "js", "mjs", "cjs", "jsx" -> "javascript"
                "ts", "mts", "cts", "tsx" -> "typescript"
                "c", "h" -> "c_cpp"
                "cpp", "hpp", "cc", "cxx" -> "c_cpp"
                "sh", "bash", "zsh" -> "sh"
                "html", "htm" -> "html"
                "css" -> "css"
                "json" -> "json"
                "md", "markdown" -> "markdown"
                "yaml", "yml" -> "yaml"
                "rs" -> "rust"
                "go" -> "golang"
                "php" -> "php"
                "sql" -> "sql"
                else -> "text"
            }
        }
    }
}
