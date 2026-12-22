package com.anlix.shell.ide

/** One changed path from `git status --porcelain=v1`. */
data class GitChange(val code: String, val path: String) {
    val isUntracked: Boolean get() = code == "??"
    val isDeleted: Boolean get() = code.contains('D')
    val isAdded: Boolean get() = code.contains('A') || isUntracked
    val label: String
        get() = when {
            isUntracked -> "Untracked"
            isDeleted -> "Deleted"
            code.contains('R') -> "Renamed"
            code.contains('A') -> "Added"
            code.contains('M') -> "Modified"
            else -> code.trim().ifBlank { "Changed" }
        }
}

data class GitStatusSnapshot(
    val changes: List<GitChange>,
    val branch: String,
    /** `git rev-parse --show-prefix`: "" at repo root, else "sub/dir/". */
    val prefix: String
)

/** Pure parsers for git output so the panel logic is unit-testable. */
object GitStatusParser {
    fun parsePorcelain(output: String): List<GitChange> =
        output.lineSequence()
            .filter { it.length >= 4 }
            .mapNotNull { line ->
                val code = line.substring(0, 2)
                // Do NOT trim: a file may legitimately start/end with a
                // space, and porcelain v1 does not quote plain spaces.
                var path = line.substring(3)
                // Rename/copy lines look like: R  old -> new ; keep the
                // new path. Only for R/C codes — a modified file can
                // literally be named "a -> b.txt".
                if (code.contains('R') || code.contains('C')) {
                    path = renameTarget(path)
                }
                path = unquotePorcelainPath(path)
                if (path.isBlank()) null else GitChange(code, path)
            }
            .toList()

    /** "old -> new" (either side may be C-quoted) -> the new side. */
    private fun renameTarget(path: String): String {
        if (path.startsWith("\"")) {
            var i = 1
            while (i < path.length) {
                if (path[i] == '\\') i++
                else if (path[i] == '"') break
                i++
            }
            val rest = path.substring(minOf(i + 1, path.length))
            if (rest.startsWith(" -> ")) return rest.removePrefix(" -> ")
            return path
        }
        return if (path.contains(" -> ")) path.substringAfter(" -> ") else path
    }

    /**
     * Git C-quotes paths containing special/non-ASCII bytes, e.g.
     * "\303\251.txt" for é.txt or "a\tb.txt". Without unquoting, the
     * panel would diff/open a path that does not exist and tree colours
     * would never match. Unquoted paths pass through unchanged.
     */
    fun unquotePorcelainPath(path: String): String {
        if (path.length < 2 || !path.startsWith("\"") || !path.endsWith("\"")) {
            return path
        }
        val body = path.substring(1, path.length - 1)
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c != '\\' || i + 1 >= body.length) {
                bytes.write(c.toString().toByteArray(Charsets.UTF_8))
                i++
                continue
            }
            val next = body[i + 1]
            when {
                next in '0'..'7' -> {
                    var value = 0
                    var digits = 0
                    while (digits < 3 && i + 1 + digits < body.length &&
                        body[i + 1 + digits] in '0'..'7'
                    ) {
                        value = value * 8 + (body[i + 1 + digits] - '0')
                        digits++
                    }
                    bytes.write(value)
                    i += 1 + digits
                }
                next == 'n' -> { bytes.write('\n'.code); i += 2 }
                next == 't' -> { bytes.write('\t'.code); i += 2 }
                next == 'r' -> { bytes.write('\r'.code); i += 2 }
                else -> {
                    bytes.write(next.toString().toByteArray(Charsets.UTF_8))
                    i += 2
                }
            }
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    /**
     * When the project folder is a subfolder of the repo, porcelain paths
     * are repo-relative while the panel/tree need project-relative ones.
     * [prefix] is `git rev-parse --show-prefix` output ("" at repo root,
     * else e.g. "app/src/"). Changes outside the project are dropped.
     */
    fun relativeToPrefix(changes: List<GitChange>, prefix: String): List<GitChange> {
        val cleaned = prefix.trim().trim('/')
        if (cleaned.isEmpty()) return changes
        val head = "$cleaned/"
        return changes.mapNotNull { change ->
            if (change.path.startsWith(head)) {
                change.copy(path = change.path.removePrefix(head))
            } else {
                null
            }
        }
    }

    /** Map of repo-relative path -> status code, for tree colouring. */
    fun statusByPath(changes: List<GitChange>): Map<String, String> =
        changes.associate { it.path to it.code }

    /**
     * Parses `git status --porcelain=v1 -uall` followed by the marker line
     * the IDE appends: `@@ANLIX@@<TAB>branch<TAB>prefix`. Tab cannot occur
     * in a branch name, so the split is unambiguous even when the branch
     * is empty (detached HEAD) or the status list is empty (clean tree) —
     * the old "last line is the branch" guess broke in both cases.
     * Changes are returned project-relative (prefix stripped).
     */
    fun parseStatusWithMeta(output: String): GitStatusSnapshot {
        val lines = output.lines()
        val markerIndex = lines.indexOfFirst { it.startsWith("@@ANLIX@@\t") }
        if (markerIndex < 0) {
            return GitStatusSnapshot(parsePorcelain(output), "", "")
        }
        val parts = lines[markerIndex].split("\t")
        val branch = parts.getOrNull(1).orEmpty()
        val prefix = parts.getOrNull(2).orEmpty()
        val changes = relativeToPrefix(
            parsePorcelain(lines.take(markerIndex).joinToString("\n")), prefix
        )
        return GitStatusSnapshot(changes, branch, prefix)
    }

    /** Shell suffix that appends the marker line after a status command. */
    const val STATUS_META_SUFFIX =
        " && printf '\\n@@ANLIX@@\\t%s\\t%s\\n' " +
            "\"\$(git branch --show-current)\" \"\$(git rev-parse --show-prefix)\""

    fun looksLikeGitMissing(output: String, exitCode: Int): Boolean =
        exitCode != 0 && (output.contains("git: not found") ||
            output.contains("command not found") ||
            output.contains("No such file or directory") && output.contains("git"))

    fun looksLikeNotARepo(output: String): Boolean =
        output.contains("not a git repository", ignoreCase = true)
}

/** Recent-projects list handling (pure, so ordering/dedupe is testable). */
object RecentProjects {
    const val MAX_RECENT = 8

    fun updated(current: List<String>, opened: String, max: Int = MAX_RECENT): List<String> {
        val cleaned = opened.trim()
        if (cleaned.isBlank()) return current.take(max)
        return (listOf(cleaned) + current.filter { it != cleaned }).take(max)
    }
}
