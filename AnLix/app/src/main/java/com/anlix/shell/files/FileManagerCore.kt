package com.anlix.shell.files

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermission
import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow

/** How a folder listing is ordered. Folders always come before files. */
enum class SortMode { NAME, SIZE, DATE }

/** What copy/move does when the destination already holds the same name. */
enum class ConflictPolicy { FAIL, REPLACE, KEEP_BOTH }

/**
 * One row of a folder listing. [sizeBytes] is 0 for folders (measuring a
 * whole tree on every bind would jank scrolling on /usr); the info dialog
 * measures a folder on demand instead.
 */
data class FileEntry(
    val file: File,
    val name: String = file.name,
    val isDirectory: Boolean,
    val isSymlink: Boolean,
    val sizeBytes: Long,
    val modifiedMs: Long
) {
    val isHidden: Boolean get() = name.startsWith(".") && name != "." && name != ".."

    /** Lowercase, dotless; "" for dotless names, "env" for ".env". */
    val extension: String get() = FileTypeDetector.extensionOf(name)
}

data class SearchOutcome(
    val entries: List<FileEntry>,
    /** True when a cap stopped the walk, so results may be incomplete. */
    val truncated: Boolean,
    val visitedCount: Int
)

data class DirSize(
    val bytes: Long,
    val fileCount: Int,
    val dirCount: Int,
    /** True when the visit cap stopped the walk; [bytes] is a lower bound. */
    val truncated: Boolean
)

/**
 * Pure path / listing / classification logic for the inbuilt file manager.
 * No Android imports, so every rule here is unit-tested on the JVM.
 */
object FileManagerCore {

    const val SEARCH_MAX_RESULTS = 500
    const val SEARCH_MAX_DEPTH = 10
    const val SEARCH_MAX_VISITED = 30_000
    const val SIZE_MAX_VISITED = 50_000

    /**
     * Guest top-level folders whose contents Ubuntu needs to boot and run.
     * Deleting or moving anything under these gets an extra warning; user
     * areas (/home, /root, /tmp, /opt, /mnt, /sdcard, /storage) never do.
     */
    val SENSITIVE_TOP_LEVEL: Set<String> = setOf(
        "usr", "etc", "bin", "sbin", "lib", "lib32", "lib64", "libx32",
        "boot", "proc", "sys", "dev", "run", "var"
    )

    // ── Entries and listing ───────────────────────────────────────────────

    fun entryFor(file: File): FileEntry {
        val symlink = Files.isSymbolicLink(file.toPath())
        // isDirectory follows the link, so a link to a folder navigates like
        // one; the row still badges it as a link.
        val directory = file.isDirectory
        val size = when {
            directory -> 0L
            symlink -> runCatching { Files.size(file.toPath()) }.getOrDefault(0L)
            else -> runCatching { file.length() }.getOrDefault(0L)
        }
        return FileEntry(
            file = file,
            isDirectory = directory,
            isSymlink = symlink,
            sizeBytes = size,
            modifiedMs = runCatching { file.lastModified() }.getOrDefault(0L)
        )
    }

    /**
     * Lists [dir], or returns null when the folder cannot be read at all
     * (permission, removed volume) so the UI can tell "empty" from "denied".
     */
    fun listEntries(
        dir: File,
        showHidden: Boolean,
        sortMode: SortMode = SortMode.NAME,
        descending: Boolean = false
    ): List<FileEntry>? {
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return null
        val entries = children
            .map { entryFor(it) }
            .filter { showHidden || !it.isHidden }
        return sortEntries(entries, sortMode, descending)
    }

    fun sortEntries(
        entries: List<FileEntry>,
        sortMode: SortMode,
        descending: Boolean = false
    ): List<FileEntry> {
        val byName = compareBy<FileEntry> { it.name.lowercase(Locale.ROOT) }
            .thenBy { it.name }
        val valueComparator = when (sortMode) {
            SortMode.NAME -> byName
            SortMode.SIZE -> compareBy<FileEntry> { it.sizeBytes }.then(byName)
            SortMode.DATE -> compareBy<FileEntry> { it.modifiedMs }.then(byName)
        }
        val ordered = if (descending) valueComparator.reversed() else valueComparator
        // Folders first in both directions; only the value order flips.
        return entries.sortedWith(compareBy<FileEntry> { !it.isDirectory }.then(ordered))
    }

    /**
     * Name search under [root]. Non-recursive searches only the folder
     * itself. The recursive walk is breadth-first with hard caps on depth,
     * visited nodes and results, and never descends through a symlinked
     * folder, so a link loop (~/loop -> ~) cannot spin it forever.
     */
    fun search(
        root: File,
        query: String,
        recursive: Boolean,
        showHidden: Boolean,
        sortMode: SortMode = SortMode.NAME,
        descending: Boolean = false,
        maxResults: Int = SEARCH_MAX_RESULTS,
        maxDepth: Int = SEARCH_MAX_DEPTH,
        maxVisited: Int = SEARCH_MAX_VISITED
    ): SearchOutcome {
        val needle = query.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return SearchOutcome(emptyList(), truncated = false, visitedCount = 0)

        val results = mutableListOf<FileEntry>()
        var visited = 0
        var truncated = false
        // Breadth-first: shallow matches surface before deep ones, and the
        // caps cut the deepest part of the tree first.
        val queue = ArrayDeque<Pair<File, Int>>()
        queue.addLast(root to 0)
        while (queue.isNotEmpty()) {
            if (results.size >= maxResults || visited >= maxVisited) {
                truncated = true
                break
            }
            val (dir, depth) = queue.removeFirst()
            val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
            for (child in children) {
                if (visited >= maxVisited || results.size >= maxResults) {
                    truncated = true
                    break
                }
                visited++
                val entry = entryFor(child)
                if (!showHidden && entry.isHidden) continue
                if (entry.name.lowercase(Locale.ROOT).contains(needle)) {
                    results += entry
                }
                if (recursive && depth < maxDepth &&
                    entry.isDirectory && !entry.isSymlink
                ) {
                    queue.addLast(child to depth + 1)
                } else if (recursive && depth >= maxDepth &&
                    entry.isDirectory && !entry.isSymlink
                ) {
                    truncated = true
                }
            }
        }
        return SearchOutcome(
            entries = sortEntries(results, sortMode, descending),
            truncated = truncated,
            visitedCount = visited
        )
    }

    /**
     * Total size of a file or folder tree. Symlinks are counted as links
     * (0 bytes, never followed), so measuring a home folder with a link to
     * /sdcard does not count the whole phone.
     */
    fun measureSize(file: File, maxVisited: Int = SIZE_MAX_VISITED): DirSize {
        if (!Files.isSymbolicLink(file.toPath()) && !file.isDirectory) {
            return DirSize(
                bytes = runCatching { file.length() }.getOrDefault(0L),
                fileCount = 1,
                dirCount = 0,
                truncated = false
            )
        }
        if (Files.isSymbolicLink(file.toPath())) {
            return DirSize(bytes = 0L, fileCount = 1, dirCount = 0, truncated = false)
        }
        var bytes = 0L
        var files = 0
        var dirs = 0
        var visited = 0
        var truncated = false
        val stack = ArrayDeque<File>()
        stack.addLast(file)
        while (stack.isNotEmpty()) {
            if (visited >= maxVisited) {
                truncated = true
                break
            }
            val current = stack.removeLast()
            visited++
            when {
                Files.isSymbolicLink(current.toPath()) -> files++
                current.isDirectory -> {
                    dirs++
                    val children = runCatching { current.listFiles() }.getOrNull()
                    if (children == null) {
                        if (current != file) truncated = true
                    } else {
                        children.forEach { stack.addLast(it) }
                    }
                }
                else -> {
                    files++
                    bytes += runCatching { current.length() }.getOrDefault(0L)
                }
            }
        }
        return DirSize(bytes, files, dirs, truncated)
    }

    // ── Names ─────────────────────────────────────────────────────────────

    /** Returns an error message, or null when [name] is a usable file name. */
    fun validateName(name: String): String? {
        val trimmed = name.trim()
        return when {
            trimmed.isEmpty() -> "Name cannot be empty."
            trimmed == "." || trimmed == ".." -> "\"$trimmed\" is not a valid name."
            trimmed.contains('/') -> "Name cannot contain \"/\"."
            trimmed.contains('\u0000') -> "Name contains an invalid character."
            trimmed.toByteArray(Charsets.UTF_8).size > 255 ->
                "Name is too long (255 bytes maximum)."
            else -> null
        }
    }

    /** Splits "archive.tar.gz" into "archive.tar" to ".gz"; dotfiles have no extension. */
    fun splitName(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) to name.substring(dot)
        else name to ""
    }

    /**
     * First free destination for [desiredName] in [dir]: the name itself,
     * then "name (copy)", "name (copy 2)", … keeping the extension last.
     */
    fun uniqueDestination(dir: File, desiredName: String): File {
        val direct = File(dir, desiredName)
        if (!existsNoFollow(direct)) return direct
        val (base, ext) = splitName(desiredName)
        var index = 1
        while (true) {
            val candidateName = if (index == 1) "$base (copy)$ext" else "$base (copy $index)$ext"
            val candidate = File(dir, candidateName)
            if (!existsNoFollow(candidate)) return candidate
            index++
        }
    }

    fun existsNoFollow(file: File): Boolean =
        Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    // ── Path logic ────────────────────────────────────────────────────────

    /** Canonical path when the file exists (resolves links), else the normalised absolute path. */
    fun canonicalOrAbsolute(file: File): String = try {
        file.canonicalPath
    } catch (e: Exception) {
        file.absoluteFile.toPath().normalize().toString()
    }

    private fun absoluteNormalized(file: File): String =
        file.absoluteFile.toPath().normalize().toString()

    /** True when [child] is [ancestor] itself or lives underneath it (links resolved). */
    fun isSameOrInside(child: File, ancestor: File): Boolean {
        val childPath = canonicalOrAbsolute(child)
        val ancestorPath = canonicalOrAbsolute(ancestor)
        if (childPath == ancestorPath) return true
        val prefix = if (ancestorPath.endsWith(File.separator)) ancestorPath
        else ancestorPath + File.separator
        return childPath.startsWith(prefix)
    }

    /**
     * Path segments of [file] relative to [root] using the literal (link
     * preserving) absolute paths, or null when [file] is not under [root].
     * An empty list means [file] is [root] itself.
     */
    fun relativeSegments(file: File, root: File): List<String>? {
        val filePath = absoluteNormalized(file)
        val rootPath = absoluteNormalized(root)
        if (filePath == rootPath) return emptyList()
        val prefix = if (rootPath.endsWith(File.separator)) rootPath
        else rootPath + File.separator
        if (!filePath.startsWith(prefix)) return null
        return filePath.removePrefix(prefix).split(File.separator).filter { it.isNotEmpty() }
    }

    /**
     * Guest-style display path for a host file, from host-root → guest-prefix
     * [mappings] (rootfs → "", sdcard host dir → "/sdcard", …). The longest
     * matching host root wins, so Home shows as /home/ubuntu rather than
     * being claimed by a shorter prefix. Unmapped files show their host path.
     */
    fun displayPath(file: File, mappings: List<Pair<File, String>>): String {
        val match = mappings
            .mapNotNull { (root, guestPrefix) ->
                relativeSegments(file, root)?.let { segments -> Triple(root, guestPrefix, segments) }
            }
            .maxByOrNull { absoluteNormalized(it.first).length }
            ?: return absoluteNormalized(file)
        val (_, guestPrefix, segments) = match
        val suffix = segments.joinToString("/")
        return when {
            guestPrefix.isEmpty() -> if (suffix.isEmpty()) "/" else "/$suffix"
            suffix.isEmpty() -> guestPrefix
            else -> "$guestPrefix/$suffix"
        }
    }

    /**
     * Breadcrumb trail for [dir]: (label, folder) pairs from the mapped root
     * down to [dir] itself. The root label is its guest prefix ("/" for the
     * Ubuntu root, "/sdcard", a volume's guest path, …).
     */
    fun breadcrumbs(
        dir: File,
        mappings: List<Pair<File, String>>
    ): List<Pair<String, File>> {
        val match = mappings
            .mapNotNull { (root, guestPrefix) ->
                relativeSegments(dir, root)?.let { segments -> Triple(root, guestPrefix, segments) }
            }
            .maxByOrNull { absoluteNormalized(it.first).length }
        if (match == null) {
            // Outside every known root (e.g. entered through a symlink):
            // show the literal host trail so the user can still climb out.
            val parts = absoluteNormalized(dir).split(File.separator).filter { it.isNotEmpty() }
            val trail = mutableListOf("/" to File(File.separator))
            var current = File(File.separator)
            for (part in parts) {
                current = File(current, part)
                trail += part to current
            }
            return trail
        }
        val (root, guestPrefix, segments) = match
        val trail = mutableListOf((guestPrefix.ifEmpty { "/" }) to root)
        var current = root
        for (segment in segments) {
            current = File(current, segment)
            trail += segment to current
        }
        return trail
    }

    // ── Sensitive system paths ────────────────────────────────────────────

    /**
     * True when a guest path is the Ubuntu root itself or lives under a
     * system top-level folder. Lexical ".." is resolved first, so
     * /home/../etc/passwd is still recognised as a system file.
     */
    fun isSensitiveGuestPath(guestPath: String): Boolean {
        val segments = mutableListOf<String>()
        for (part in guestPath.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
                else -> segments += part
            }
        }
        if (segments.isEmpty()) return true // the root itself
        return segments.first() in SENSITIVE_TOP_LEVEL
    }

    /**
     * True when a host file is the rootfs itself or a system file inside it.
     * Canonical paths are compared, so a symlink in Home pointing into /usr
     * is still treated as a system path. Files outside the rootfs (phone
     * storage, OTG volumes) are never sensitive.
     */
    fun isSensitiveHostPath(file: File, rootfsDir: File): Boolean {
        val filePath = canonicalOrAbsolute(file)
        val rootPath = canonicalOrAbsolute(rootfsDir)
        if (filePath == rootPath) return true
        val prefix = if (rootPath.endsWith(File.separator)) rootPath
        else rootPath + File.separator
        if (!filePath.startsWith(prefix)) return false
        val firstSegment = filePath.removePrefix(prefix)
            .substringBefore(File.separator)
        return firstSegment in SENSITIVE_TOP_LEVEL
    }

    fun anySensitive(files: Collection<File>, rootfsDir: File): Boolean =
        files.any { isSensitiveHostPath(it, rootfsDir) }

    // ── Classification and formatting ─────────────────────────────────────

    private val IMAGE_EXTENSIONS = setOf(
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "heic", "heif", "avif"
    )

    private val TEXT_EXTENSIONS = setOf(
        "txt", "md", "markdown", "log", "json", "jsonc", "xml", "html", "htm",
        "css", "scss", "less", "js", "mjs", "cjs", "ts", "tsx", "jsx", "py",
        "pyw", "sh", "bash", "zsh", "fish", "c", "h", "cpp", "hpp", "cc",
        "cxx", "java", "kt", "kts", "rs", "go", "php", "rb", "pl", "lua",
        "sql", "yaml", "yml", "toml", "ini", "cfg", "conf", "env", "csv",
        "tsv", "properties", "gradle", "cmake", "dockerfile", "gitignore",
        "gitmodules", "gitattributes", "editorconfig", "service", "socket",
        "timer", "mount", "desktop", "list", "sources", "pub", "pem", "crt",
        "key", "srt", "vtt", "tex", "bib", "rst", "adoc", "org", "diff",
        "patch", "ipynb", "vue", "svelte", "dart", "swift", "scala", "hs",
        "ml", "clj", "ex", "exs", "erl", "r", "jl", "nim", "zig", "v"
    )

    private val TEXT_NAMES = setOf(
        "dockerfile", "makefile", "cmakelists.txt", ".gitignore",
        ".gitmodules", ".gitattributes", ".editorconfig", ".bashrc",
        ".bash_profile", ".profile", ".zshrc", "readme", "license",
        "licence", "authors", "changelog", "passwd", "group", "hosts",
        "fstab", "resolv.conf", "sources.list"
    )

    fun isImageFile(name: String): Boolean =
        FileTypeDetector.extensionOf(name) in IMAGE_EXTENSIONS

    fun isTextFile(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        if (lower in TEXT_NAMES) return true
        return FileTypeDetector.extensionOf(name) in TEXT_EXTENSIONS
    }

    private val MIME_TYPES = mapOf(
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
        "gif" to "image/gif", "webp" to "image/webp", "bmp" to "image/bmp",
        "svg" to "image/svg+xml", "ico" to "image/x-icon",
        "mp3" to "audio/mpeg", "wav" to "audio/wav", "ogg" to "audio/ogg",
        "flac" to "audio/flac", "m4a" to "audio/mp4", "aac" to "audio/aac",
        "mp4" to "video/mp4", "mkv" to "video/x-matroska",
        "webm" to "video/webm", "avi" to "video/x-msvideo",
        "mov" to "video/quicktime", "3gp" to "video/3gpp",
        "pdf" to "application/pdf", "zip" to "application/zip",
        "tar" to "application/x-tar", "gz" to "application/gzip",
        "xz" to "application/x-xz", "bz2" to "application/x-bzip2",
        "7z" to "application/x-7z-compressed", "rar" to "application/vnd.rar",
        "apk" to "application/vnd.android.package-archive",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "html" to "text/html", "htm" to "text/html", "css" to "text/css",
        "csv" to "text/csv", "md" to "text/markdown", "json" to "application/json",
        "xml" to "text/xml", "sh" to "text/x-shellscript"
    )

    fun mimeTypeFor(name: String): String {
        val ext = FileTypeDetector.extensionOf(name)
        MIME_TYPES[ext]?.let { return it }
        return if (isTextFile(name)) "text/plain" else "application/octet-stream"
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 0) return "—"
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        val exponent = (ln(bytes.toDouble()) / ln(1024.0)).toInt().coerceIn(1, units.size)
        val value = bytes / 1024.0.pow(exponent.toDouble())
        val formatted = if (value >= 100) {
            String.format(Locale.US, "%.0f", value)
        } else {
            String.format(Locale.US, "%.1f", value).removeSuffix(".0")
        }
        return "$formatted ${units[exponent - 1]}"
    }

    /**
     * Unix-style permission string such as "drwxr-xr-x" or "lrwxrwxrwx".
     * Falls back to the owner r/w/x bits where POSIX attributes are absent
     * (FAT volumes), which is all Android can honestly report there.
     */
    fun permissionString(file: File): String {
        val type = when {
            Files.isSymbolicLink(file.toPath()) -> 'l'
            file.isDirectory -> 'd'
            else -> '-'
        }
        val perms = runCatching {
            Files.getPosixFilePermissions(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        }.getOrNull()
        if (perms != null) {
            val order = listOf(
                PosixFilePermission.OWNER_READ to 'r',
                PosixFilePermission.OWNER_WRITE to 'w',
                PosixFilePermission.OWNER_EXECUTE to 'x',
                PosixFilePermission.GROUP_READ to 'r',
                PosixFilePermission.GROUP_WRITE to 'w',
                PosixFilePermission.GROUP_EXECUTE to 'x',
                PosixFilePermission.OTHERS_READ to 'r',
                PosixFilePermission.OTHERS_WRITE to 'w',
                PosixFilePermission.OTHERS_EXECUTE to 'x'
            )
            return buildString {
                append(type)
                for ((permission, letter) in order) {
                    append(if (permission in perms) letter else '-')
                }
            }
        }
        return buildString {
            append(type)
            append(if (file.canRead()) 'r' else '-')
            append(if (file.canWrite()) 'w' else '-')
            append(if (file.canExecute()) 'x' else '-')
            append("------")
        }
    }

    fun symlinkTarget(file: File): String? = runCatching {
        Files.readSymbolicLink(file.toPath()).toString()
    }.getOrNull()
}
