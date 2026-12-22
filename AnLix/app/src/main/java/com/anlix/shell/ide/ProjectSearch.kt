package com.anlix.shell.ide

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files

/** One match from a project-wide search. [line] is 1-based. */
data class ProjectSearchHit(val file: File, val line: Int, val text: String)

data class ProjectReplaceResult(
    val filesChanged: Int,
    val replacements: Int,
    val truncated: Boolean,
    /** Files actually rewritten, so open tabs can be refreshed/warned. */
    val changedFiles: List<File> = emptyList()
)

/**
 * Bounded, binary-safe project text search/replace. Pure file IO so it can be
 * unit tested; callers run it on a background thread. Heavy/generated trees
 * are skipped and every limit is explicit so a huge project cannot hang the
 * IDE on a low-end phone.
 *
 * Safety rules (a project folder may come from a pendrive and contain links
 * planted by someone else):
 *  - Symlinks are never followed: a linked folder could point outside the
 *    project (replace-all would then rewrite files the user never picked)
 *    or form a cycle that walks forever.
 *  - Only strict UTF-8 is read/rewritten; a Latin-1 file decoded with
 *    replacement characters and written back would be silently corrupted.
 *  - Rewrites go through a uniquely named temp file in the same folder
 *    (a predictable temp name could be a pre-planted symlink to somewhere
 *    else) and keep the original executable bit.
 */
object ProjectSearch {
    const val MAX_FILES_SCANNED = 2000
    const val MAX_HITS = 500
    const val MAX_FILE_BYTES = 1024L * 1024L

    val SKIPPED_DIRS = setOf(
        ".git", "node_modules", ".gradle", "build", "dist", "out", "target",
        "__pycache__", ".venv", "venv", ".idea", ".next", ".cache", "vendor",
        // Credential stores must never be bulk-rewritten by a text replace.
        ".ssh", ".gnupg"
    )

    private fun isProbablyBinary(bytes: ByteArray): Boolean {
        val probe = minOf(bytes.size, 8192)
        for (i in 0 until probe) if (bytes[i] == 0.toByte()) return true
        return false
    }

    private fun readTextOrNull(file: File): String? {
        if (!file.isFile || file.length() > MAX_FILE_BYTES) return null
        val bytes = try { file.readBytes() } catch (e: Exception) { return null }
        if (bytes.size > MAX_FILE_BYTES || isProbablyBinary(bytes)) return null
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Exception) {
            null
        }
    }

    private class CollectResult(val files: List<File>, val truncated: Boolean)

    private fun collect(root: File, maxFiles: Int): CollectResult {
        val result = mutableListOf<File>()
        // The root itself may be a link the user deliberately opened as
        // the project; links *inside* it are the ones never followed.
        if (!root.exists()) return CollectResult(result, false)
        if (!root.isDirectory) return CollectResult(listOf(root), false)
        val stack = ArrayDeque<File>()
        stack.add(root)
        var truncated = false
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = try { dir.listFiles() } catch (e: Exception) { null } ?: continue
            for (child in children.sortedBy { it.name.lowercase() }) {
                // Never follow links out of (or around) the project.
                if (Files.isSymbolicLink(child.toPath())) continue
                when {
                    child.isDirectory -> {
                        if (child.name !in SKIPPED_DIRS) stack.add(child)
                    }
                    child.isFile && child.length() <= MAX_FILE_BYTES -> {
                        if (result.size >= maxFiles) {
                            truncated = true
                        } else {
                            result.add(child)
                        }
                    }
                }
            }
            // Once capped and we know more exist, stop walking: a huge
            // tree must not keep the scan (and battery) busy for nothing.
            if (truncated) break
        }
        return CollectResult(result, truncated)
    }

    /** Depth-first walk with explicit caps; symlinks are not followed. */
    fun collectFiles(root: File, maxFiles: Int = MAX_FILES_SCANNED): List<File> =
        collect(root, maxFiles).files

    fun search(
        root: File,
        query: String,
        maxHits: Int = MAX_HITS,
        maxFiles: Int = MAX_FILES_SCANNED
    ): List<ProjectSearchHit> {
        if (query.isEmpty()) return emptyList()
        val hits = mutableListOf<ProjectSearchHit>()
        for (file in collectFiles(root, maxFiles)) {
            val text = readTextOrNull(file) ?: continue
            text.lineSequence().forEachIndexed { index, line ->
                if (hits.size < maxHits && line.contains(query)) {
                    hits.add(ProjectSearchHit(file, index + 1, line.trim().take(200)))
                }
            }
            if (hits.size >= maxHits) break
        }
        return hits
    }

    fun replaceAll(
        root: File,
        query: String,
        replacement: String,
        maxFiles: Int = MAX_FILES_SCANNED
    ): ProjectReplaceResult {
        if (query.isEmpty()) return ProjectReplaceResult(0, 0, false)
        var replacements = 0
        val changedFiles = mutableListOf<File>()
        val collected = collect(root, maxFiles)
        for (file in collected.files) {
            val text = readTextOrNull(file) ?: continue
            val count = countOccurrences(text, query)
            if (count == 0) continue
            val updated = text.replace(query, replacement)
            try {
                writeAtomically(file, updated)
                changedFiles.add(file)
                replacements += count
            } catch (e: Exception) {
                // One unwritable file must not abort the rest.
            }
        }
        return ProjectReplaceResult(
            changedFiles.size, replacements, collected.truncated, changedFiles
        )
    }

    private fun writeAtomically(file: File, content: String) {
        val parent = file.parentFile ?: throw IllegalStateException("no parent folder")
        val wasExecutable = file.canExecute()
        // Unique temp name: a fixed ".<name>.anlix-tmp" could be a symlink
        // planted in an untrusted project pointing at another file.
        val tmp = File.createTempFile(".anlix-replace-", ".tmp", parent)
        try {
            tmp.writeText(content, Charsets.UTF_8)
            if (wasExecutable) runCatching { tmp.setExecutable(true, false) }
            if (!tmp.renameTo(file)) {
                // Rename can refuse across some Android storage layers;
                // fall back to writing in place (still same content).
                file.writeText(content, Charsets.UTF_8)
                if (wasExecutable) runCatching { file.setExecutable(true, false) }
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    fun countOccurrences(text: String, query: String): Int {
        if (query.isEmpty()) return 0
        var count = 0
        var index = 0
        while (true) {
            val found = text.indexOf(query, index)
            if (found < 0) return count
            count++
            index = found + query.length
        }
    }
}
