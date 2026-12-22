package com.anlix.shell.ide.extension

/**
 * Validation rules for extension identifiers and archive entry names.
 * Extracted so installation, deletion and the JS bridge all share the same
 * rules and can be unit tested without an Android runtime.
 */
object ExtensionId {

    private val VALID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    private val WINDOWS_ABSOLUTE = Regex("^[A-Za-z]:.*")

    fun isValid(id: String): Boolean =
        id.isNotEmpty() && VALID.matches(id) && !id.contains("..")

    /**
     * True when a zip entry name stays inside the extraction directory.
     */
    fun isSafeArchiveEntry(rawName: String): Boolean {
        if (rawName.isEmpty()) return false
        val normalized = rawName.replace('\\', '/')
        if (normalized.startsWith("/") || WINDOWS_ABSOLUTE.matches(normalized)) return false
        return normalized.split('/').none { it == ".." } &&
            normalized.removePrefix("./").isNotEmpty()
    }
}
