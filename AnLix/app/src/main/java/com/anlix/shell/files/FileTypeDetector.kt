package com.anlix.shell.files

import java.util.Locale

/** Icon-level file classification for the inbuilt file manager. */
enum class FileCategory {
    FOLDER, VIDEO, AUDIO, IMAGE, TEXT, PDF, DOCUMENT, SPREADSHEET,
    PRESENTATION, ARCHIVE, CODE, APK, DATABASE, FONT, EXECUTABLE,
    SYMLINK, UNKNOWN
}

/**
 * Pure-Kotlin file type detection: by name, by MIME type, and by sniffing
 * the first bytes of a file. No Android imports, so every rule here is
 * unit-tested on the JVM.
 *
 * [resolve] is the entry point the UI should use: a recognised header wins
 * over a wrong extension (a PNG named "photo.txt" is still an image),
 * except that a generic "printable text" sniff never demotes a name that
 * already says CODE or TEXT — source files are printable text too, and
 * "main.py" must keep its code icon.
 */
object FileTypeDetector {

    // ── Extension extraction ──────────────────────────────────────────────

    /**
     * Lowercase extension without the dot: "archive.tar.gz" → "gz",
     * "photo.JPG" → "jpg", ".env" → "env" (a dotfile's whole suffix counts,
     * so config dotfiles classify like their dotted twins), while a name
     * with no dot ("Makefile") or a trailing dot ("file.") has none.
     * A path is accepted; only the last segment is looked at.
     */
    fun extensionOf(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val dot = base.lastIndexOf('.')
        if (dot < 0 || dot == base.lastIndex) return ""
        return base.substring(dot + 1).lowercase(Locale.ROOT)
    }

    // ── Classification by name ────────────────────────────────────────────

    private val EXTENSION_CATEGORIES: Map<String, FileCategory> = buildMap {
        fun add(category: FileCategory, vararg extensions: String) {
            for (extension in extensions) put(extension, category)
        }
        // "ts" is TypeScript in this developer app, not MPEG transport stream; m2ts/mts cover video.
        add(
            FileCategory.VIDEO,
            "mp4", "mkv", "webm", "avi", "mov", "3gp", "3gpp", "m4v", "wmv",
            "flv", "mpeg", "mpg", "m2ts", "mts", "ogv", "f4v"
        )
        add(
            FileCategory.AUDIO,
            "mp3", "wav", "flac", "ogg", "oga", "m4a", "m4b", "aac", "opus",
            "wma", "amr", "mid", "midi", "aiff", "aif", "ape"
        )
        add(
            FileCategory.IMAGE,
            "jpg", "jpeg", "png", "gif", "webp", "svg", "bmp", "ico", "cur",
            "heic", "heif", "avif", "tiff", "tif", "jfif", "dng", "psd"
        )
        add(
            FileCategory.TEXT,
            "txt", "text", "md", "markdown", "mdown", "log", "rst", "srt",
            "vtt", "csv", "tsv", "nfo", "tex", "adoc", "org",
            "gitignore", "gitattributes", "gitmodules", "editorconfig"
        )
        add(FileCategory.PDF, "pdf")
        add(
            FileCategory.DOCUMENT,
            "doc", "docx", "odt", "rtf", "epub", "mobi", "azw3", "fb2"
        )
        add(FileCategory.SPREADSHEET, "xls", "xlsx", "xlsm", "ods")
        add(FileCategory.PRESENTATION, "ppt", "pptx", "pptm", "odp")
        add(
            FileCategory.ARCHIVE,
            "zip", "rar", "7z", "tar", "gz", "tgz", "xz", "txz", "bz2",
            "tbz2", "zst", "lz4", "deb", "rpm", "iso", "img", "alx", "cab",
            "jar", "war", "ear"
        )
        add(
            FileCategory.CODE,
            "py", "pyw", "js", "mjs", "cjs", "jsx", "ts", "tsx", "java", "kt",
            "kts", "c", "h", "cpp", "hpp", "cc", "cxx", "cs", "html", "htm",
            "css", "scss", "less", "json", "jsonc", "xml", "yaml", "yml",
            "toml", "ini", "cfg", "conf", "properties", "env", "sh", "bash",
            "zsh", "fish", "rs", "go", "php", "rb", "pl", "lua", "swift",
            "dart", "scala", "hs", "ml", "clj", "ex", "exs", "erl", "r",
            "jl", "nim", "zig", "groovy", "ps1", "bat", "cmd", "vue",
            "svelte", "ipynb", "gradle", "cmake", "mk", "dockerfile",
            "diff", "patch", "service", "socket", "timer", "mount",
            "desktop"
        )
        add(FileCategory.APK, "apk", "aab")
        // ".sql" is a database dump/script, not generic code.
        add(
            FileCategory.DATABASE,
            "db", "sqlite", "sqlite3", "db3", "sql", "mdb", "accdb"
        )
        add(FileCategory.FONT, "ttf", "otf", "woff", "woff2", "eot")
        add(
            FileCategory.EXECUTABLE,
            "exe", "msi", "dmg", "appimage", "run", "bin", "so", "dll",
            "dylib", "com", "elf"
        )
    }

    /**
     * Well-known extensionless (or dotfile) names. Makefile and Dockerfile
     * count as CODE; README / LICENSE / .gitignore style names as TEXT.
     */
    private val SPECIAL_NAMES: Map<String, FileCategory> = mapOf(
        "makefile" to FileCategory.CODE,
        "gnumakefile" to FileCategory.CODE,
        "dockerfile" to FileCategory.CODE,
        "containerfile" to FileCategory.CODE,
        "cmakelists.txt" to FileCategory.CODE,
        ".bashrc" to FileCategory.CODE,
        ".bash_profile" to FileCategory.CODE,
        ".zshrc" to FileCategory.CODE,
        ".profile" to FileCategory.CODE,
        "readme" to FileCategory.TEXT,
        "license" to FileCategory.TEXT,
        "licence" to FileCategory.TEXT,
        "copying" to FileCategory.TEXT,
        "authors" to FileCategory.TEXT,
        "changelog" to FileCategory.TEXT,
        "news" to FileCategory.TEXT,
        "todo" to FileCategory.TEXT,
        ".gitignore" to FileCategory.TEXT,
        ".gitattributes" to FileCategory.TEXT,
        ".gitmodules" to FileCategory.TEXT,
        ".editorconfig" to FileCategory.TEXT,
        "passwd" to FileCategory.TEXT,
        "group" to FileCategory.TEXT,
        "hosts" to FileCategory.TEXT,
        "fstab" to FileCategory.TEXT,
        "resolv.conf" to FileCategory.TEXT,
        "sources.list" to FileCategory.TEXT
    )

    private val COMPOUND_ARCHIVE_SUFFIXES = listOf(
        ".tar.gz", ".tar.xz", ".tar.bz2", ".tar.zst", ".tar.lz4"
    )

    /**
     * Category from the name alone. A symlink is SYMLINK even when it
     * points at a folder; a folder is FOLDER whatever its name looks like.
     * An extensionless name that is not a known special name is UNKNOWN —
     * sniffing, not guessing, decides whether it is a binary.
     */
    fun categoryForName(
        name: String,
        isDirectory: Boolean = false,
        isSymlink: Boolean = false
    ): FileCategory {
        if (isSymlink) return FileCategory.SYMLINK
        if (isDirectory) return FileCategory.FOLDER
        val base = name.substringAfterLast('/').substringAfterLast('\\')
            .lowercase(Locale.ROOT)
        SPECIAL_NAMES[base]?.let { return it }
        // "Dockerfile.dev", "Makefile.am" and friends.
        if (base.startsWith("dockerfile.") || base.startsWith("makefile.")) {
            return FileCategory.CODE
        }
        if (COMPOUND_ARCHIVE_SUFFIXES.any { base.endsWith(it) }) {
            return FileCategory.ARCHIVE
        }
        // "LICENSE-MIT", "README-old" style names with no real extension.
        if (extensionOf(base).isEmpty() &&
            (base.startsWith("license") || base.startsWith("licence") ||
                base.startsWith("copying") || base.startsWith("readme") ||
                base.startsWith("changelog") || base.startsWith("authors"))
        ) {
            return FileCategory.TEXT
        }
        return EXTENSION_CATEGORIES[extensionOf(base)] ?: FileCategory.UNKNOWN
    }

    // ── Classification by MIME type ───────────────────────────────────────

    private val MIME_CATEGORIES: Map<String, FileCategory> = mapOf(
        "application/pdf" to FileCategory.PDF,
        "application/msword" to FileCategory.DOCUMENT,
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            to FileCategory.DOCUMENT,
        "application/vnd.oasis.opendocument.text" to FileCategory.DOCUMENT,
        "application/epub+zip" to FileCategory.DOCUMENT,
        "application/rtf" to FileCategory.DOCUMENT,
        "text/rtf" to FileCategory.DOCUMENT,
        "application/vnd.ms-excel" to FileCategory.SPREADSHEET,
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            to FileCategory.SPREADSHEET,
        "application/vnd.oasis.opendocument.spreadsheet"
            to FileCategory.SPREADSHEET,
        "application/vnd.ms-powerpoint" to FileCategory.PRESENTATION,
        "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            to FileCategory.PRESENTATION,
        "application/vnd.oasis.opendocument.presentation"
            to FileCategory.PRESENTATION,
        "application/zip" to FileCategory.ARCHIVE,
        "application/x-zip-compressed" to FileCategory.ARCHIVE,
        "application/x-tar" to FileCategory.ARCHIVE,
        "application/gzip" to FileCategory.ARCHIVE,
        "application/x-gzip" to FileCategory.ARCHIVE,
        "application/x-xz" to FileCategory.ARCHIVE,
        "application/x-bzip2" to FileCategory.ARCHIVE,
        "application/x-7z-compressed" to FileCategory.ARCHIVE,
        "application/vnd.rar" to FileCategory.ARCHIVE,
        "application/x-rar-compressed" to FileCategory.ARCHIVE,
        "application/zstd" to FileCategory.ARCHIVE,
        "application/x-iso9660-image" to FileCategory.ARCHIVE,
        "application/java-archive" to FileCategory.ARCHIVE,
        "application/vnd.android.package-archive" to FileCategory.APK,
        "application/json" to FileCategory.CODE,
        "application/ld+json" to FileCategory.CODE,
        "application/xml" to FileCategory.CODE,
        "text/xml" to FileCategory.CODE,
        "application/javascript" to FileCategory.CODE,
        "text/javascript" to FileCategory.CODE,
        "text/html" to FileCategory.CODE,
        "text/css" to FileCategory.CODE,
        "text/x-shellscript" to FileCategory.CODE,
        "application/x-sh" to FileCategory.CODE,
        "application/yaml" to FileCategory.CODE,
        "application/x-yaml" to FileCategory.CODE,
        "text/yaml" to FileCategory.CODE,
        "application/x-sqlite3" to FileCategory.DATABASE,
        "application/vnd.sqlite3" to FileCategory.DATABASE,
        "application/msaccess" to FileCategory.DATABASE,
        "application/x-executable" to FileCategory.EXECUTABLE,
        "application/x-mach-binary" to FileCategory.EXECUTABLE,
        "application/x-msdownload" to FileCategory.EXECUTABLE,
        "application/x-msi" to FileCategory.EXECUTABLE,
        "application/x-apple-diskimage" to FileCategory.EXECUTABLE,
        "application/vnd.ms-fontobject" to FileCategory.FONT,
        "inode/directory" to FileCategory.FOLDER,
        "inode/symlink" to FileCategory.SYMLINK
    )

    /**
     * Category for a MIME type, or null when the type says nothing useful
     * (null, blank, "application/octet-stream", an unrecognised type) so
     * the caller can fall back to the name or the header. Parameters such
     * as "; charset=utf-8" are ignored.
     */
    fun categoryForMime(mime: String?): FileCategory? {
        val type = mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (type.isNullOrEmpty() || '/' !in type) return null
        MIME_CATEGORIES[type]?.let { return it }
        return when {
            type.startsWith("video/") -> FileCategory.VIDEO
            type.startsWith("audio/") -> FileCategory.AUDIO
            type.startsWith("image/") -> FileCategory.IMAGE
            type.startsWith("font/") -> FileCategory.FONT
            type.startsWith("application/font") -> FileCategory.FONT
            type.startsWith("application/x-font") -> FileCategory.FONT
            // Specific text/* code types are in the map above; the rest
            // (plain, markdown, csv, …) is plain text.
            type.startsWith("text/") -> FileCategory.TEXT
            else -> null
        }
    }

    // ── Classification by header bytes ────────────────────────────────────

    /**
     * ZIP-based formats whose real category comes from the name: a .docx
     * and an .apk both start with PK, and neither is a plain archive.
     */
    private val ZIP_CONTAINER_CATEGORIES: Map<String, FileCategory> = mapOf(
        "docx" to FileCategory.DOCUMENT,
        "odt" to FileCategory.DOCUMENT,
        "epub" to FileCategory.DOCUMENT,
        "xlsx" to FileCategory.SPREADSHEET,
        "ods" to FileCategory.SPREADSHEET,
        "pptx" to FileCategory.PRESENTATION,
        "odp" to FileCategory.PRESENTATION,
        "apk" to FileCategory.APK,
        "aab" to FileCategory.APK,
        "jar" to FileCategory.ARCHIVE,
        "war" to FileCategory.ARCHIVE,
        "ear" to FileCategory.ARCHIVE
    )

    /**
     * Category from the first bytes of a file ([name] only disambiguates
     * containers such as ZIP, Ogg and Matroska), or null when the header
     * is not recognised. Pass as many leading bytes as are handy — a few
     * hundred is plenty; short headers still match short magics.
     */
    fun sniffCategory(header: ByteArray, name: String = ""): FileCategory? {
        if (header.isEmpty()) return null
        val ext = extensionOf(name)

        // A UTF-16 BOM (FF FE) also parses as an MP3 frame sync, so text
        // with a BOM is settled before any binary magic is consulted.
        if (header.size >= 2 &&
            ((header.byteAt(0) == 0xFF && header.byteAt(1) == 0xFE) ||
                (header.byteAt(0) == 0xFE && header.byteAt(1) == 0xFF)) &&
            decodeTextHead(header) != null
        ) {
            return sniffText(header)
        }

        // Images.
        if (header.matches(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) {
            return FileCategory.IMAGE // PNG
        }
        if (header.matches(0xFF, 0xD8, 0xFF)) return FileCategory.IMAGE // JPEG
        if (header.asciiAt(0, "GIF87a") || header.asciiAt(0, "GIF89a")) {
            return FileCategory.IMAGE
        }
        if (header.matches(0x49, 0x49, 0x2A, 0x00) ||
            header.matches(0x4D, 0x4D, 0x00, 0x2A)
        ) {
            return FileCategory.IMAGE // TIFF
        }
        if (header.matches(0x00, 0x00, 0x01, 0x00) ||
            header.matches(0x00, 0x00, 0x02, 0x00)
        ) {
            return FileCategory.IMAGE // ICO / CUR
        }
        if (header.asciiAt(0, "BM")) return FileCategory.IMAGE // BMP

        // PDF.
        if (header.asciiAt(0, "%PDF-")) return FileCategory.PDF

        // Archives and ZIP containers.
        if (header.matches(0x50, 0x4B, 0x03, 0x04) ||
            header.matches(0x50, 0x4B, 0x05, 0x06) ||
            header.matches(0x50, 0x4B, 0x07, 0x08)
        ) {
            return ZIP_CONTAINER_CATEGORIES[ext] ?: FileCategory.ARCHIVE
        }
        if (header.matches(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)) {
            return FileCategory.ARCHIVE // RAR ("Rar!" + version bytes)
        }
        if (header.matches(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)) {
            return FileCategory.ARCHIVE // 7z
        }
        if (header.matches(0x1F, 0x8B)) return FileCategory.ARCHIVE // gzip
        if (header.matches(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00)) {
            return FileCategory.ARCHIVE // xz
        }
        if (header.asciiAt(0, "BZh") && header.size >= 4 &&
            header[3].toInt().toChar() in '1'..'9'
        ) {
            return FileCategory.ARCHIVE // bzip2
        }
        if (header.matches(0x28, 0xB5, 0x2F, 0xFD) ||
            (header.size >= 4 && (header.byteAt(0) and 0xF0) == 0x50 &&
                header.matchesAt(1, 0x2A, 0x4D, 0x18))
        ) {
            return FileCategory.ARCHIVE // zstd frame / skippable frame
        }
        if (header.matches(0x04, 0x22, 0x4D, 0x18)) {
            return FileCategory.ARCHIVE // lz4 frame
        }
        if (header.asciiAt(0, "!<arch>\n")) return FileCategory.ARCHIVE // .deb
        if (header.matches(0xED, 0xAB, 0xEE, 0xDB)) {
            return FileCategory.ARCHIVE // .rpm
        }
        if (header.size >= 262 && header.asciiAt(257, "ustar")) {
            return FileCategory.ARCHIVE // tar
        }

        // Databases. The Jet/Access check comes before the TTF check:
        // both start 00 01 00 00, Access says so in words right after.
        if (header.asciiAt(0, "SQLite format 3\u0000")) {
            return FileCategory.DATABASE
        }
        if (header.matches(0x00, 0x01, 0x00, 0x00) &&
            header.asciiAt(4, "Standard Jet DB")
        ) {
            return FileCategory.DATABASE
        }

        // Fonts.
        // (Legacy Mac 'true'/'typ1' magics are skipped on purpose: a text
        // file starting with the word "true" must not become a font.)
        if (header.matches(0x00, 0x01, 0x00, 0x00) ||
            header.asciiAt(0, "OTTO") || header.asciiAt(0, "wOFF") ||
            header.asciiAt(0, "wOF2")
        ) {
            return FileCategory.FONT
        }

        // Old OLE compound files: .doc/.xls/.ppt/.msi/.mdb share one magic,
        // so the name picks the category and DOCUMENT is the default.
        if (header.matches(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1)) {
            return when (ext) {
                "xls" -> FileCategory.SPREADSHEET
                "ppt" -> FileCategory.PRESENTATION
                "msi" -> FileCategory.EXECUTABLE
                "mdb", "accdb" -> FileCategory.DATABASE
                else -> FileCategory.DOCUMENT
            }
        }

        // Executables and shared libraries.
        if (header.matches(0x7F, 0x45, 0x4C, 0x46)) {
            return FileCategory.EXECUTABLE // ELF
        }
        if (header.matches(0xFE, 0xED, 0xFA, 0xCE) ||
            header.matches(0xFE, 0xED, 0xFA, 0xCF) ||
            header.matches(0xCE, 0xFA, 0xED, 0xFE) ||
            header.matches(0xCF, 0xFA, 0xED, 0xFE) ||
            header.matches(0xCA, 0xFE, 0xBA, 0xBE) ||
            header.matches(0xCA, 0xFE, 0xBA, 0xBF) ||
            header.matches(0xBE, 0xBA, 0xFE, 0xCA)
        ) {
            return FileCategory.EXECUTABLE // Mach-O (incl. fat / Java class)
        }
        if (header.asciiAt(0, "MZ")) return FileCategory.EXECUTABLE // PE/DOS

        // Audio.
        if (header.asciiAt(0, "ID3")) return FileCategory.AUDIO
        if (header.asciiAt(0, "fLaC")) return FileCategory.AUDIO
        if (header.asciiAt(0, "MThd")) return FileCategory.AUDIO // MIDI
        if (isMpegAudioFrame(header)) return FileCategory.AUDIO // MP3 / AAC

        // RIFF containers: the form type at offset 8 decides.
        if (header.asciiAt(0, "RIFF")) {
            return when {
                header.asciiAt(8, "WEBP") -> FileCategory.IMAGE
                header.asciiAt(8, "WAVE") -> FileCategory.AUDIO
                header.asciiAt(8, "AVI ") -> FileCategory.VIDEO
                else -> null // some other RIFF form; let the name decide
            }
        }
        if (header.asciiAt(0, "FORM") &&
            (header.asciiAt(8, "AIFF") || header.asciiAt(8, "AIFC"))
        ) {
            return FileCategory.AUDIO
        }

        // Ogg and Matroska carry audio or video; the name breaks the tie,
        // defaulting to AUDIO for Ogg and VIDEO for Matroska.
        if (header.asciiAt(0, "OggS")) {
            return if (ext == "ogv" || ext == "ogx") FileCategory.VIDEO
            else FileCategory.AUDIO
        }
        if (header.matches(0x1A, 0x45, 0xDF, 0xA3)) {
            return if (ext == "mka") FileCategory.AUDIO
            else FileCategory.VIDEO // EBML: .mkv / .webm
        }

        // ISO-BMFF (MP4 family): the major brand at offset 8 decides.
        if (header.asciiAt(4, "ftyp") && header.size >= 12) {
            val brand = header.asciiString(8, 4)
            return when (brand) {
                "M4A ", "M4B ", "M4P ", "mp4a" -> FileCategory.AUDIO
                "avif", "avis", "heic", "heix", "hevc", "hevx",
                "heim", "heis", "mif1", "mif2", "msf1" -> FileCategory.IMAGE
                // "qt  " (QuickTime), "isom", "mp42", "M4V ", … are video.
                else -> FileCategory.VIDEO
            }
        }

        // Text-based formats.
        return sniffText(header)
    }

    /** MP3 frame sync (and AAC ADTS, which shares the sync bits). */
    private fun isMpegAudioFrame(header: ByteArray): Boolean {
        if (header.size < 3) return false
        if (header.byteAt(0) != 0xFF) return false
        val second = header.byteAt(1)
        if ((second and 0xF6) == 0xF0) return true // AAC ADTS
        if ((second and 0xE0) != 0xE0) return false // no frame sync
        if (((second shr 3) and 0x03) == 0x01) return false // reserved version
        if (((second shr 1) and 0x03) == 0x00) return false // reserved layer
        val third = header.byteAt(2)
        if (((third shr 4) and 0x0F) == 0x0F) return false // bad bitrate
        if (((third shr 2) and 0x03) == 0x03) return false // bad sample rate
        return true
    }

    /**
     * Shebang, SVG, XML/HTML, JSON and plain printable text. Returns null
     * for anything that does not look like text at all.
     */
    private fun sniffText(header: ByteArray): FileCategory? {
        val text = decodeTextHead(header) ?: return null
        val trimmed = text.trimStart()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("#!")) return FileCategory.CODE
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.startsWith("<")) {
            val svgAt = lower.indexOf("<svg")
            val htmlAt = lower.indexOf("<html")
            val looksLikeSvgDocument = lower.startsWith("<svg") ||
                ((lower.startsWith("<?xml") ||
                    lower.startsWith("<!doctype svg") ||
                    lower.startsWith("<!--")) &&
                    svgAt in 0..2048 && (htmlAt < 0 || svgAt < htmlAt))
            if (looksLikeSvgDocument) return FileCategory.IMAGE
            return FileCategory.CODE // XML / HTML / other markup
        }
        if (looksLikeJson(trimmed)) return FileCategory.CODE
        return FileCategory.TEXT
    }

    private fun looksLikeJson(trimmed: String): Boolean {
        val first = trimmed.first()
        if (first != '{' && first != '[') return false
        val rest = trimmed.drop(1).trimStart()
        if (rest.isEmpty()) return false
        // A log line such as "[2026-12-22 10:00] started" is not JSON.
        if (first == '[' && rest.length >= 5 &&
            rest.take(4).all { it.isDigit() } && rest[4] == '-'
        ) {
            return false
        }
        val next = rest.first()
        return if (first == '{') {
            next == '"' || next == '}'
        } else {
            next == '{' || next == '"' || next == ']' || next == '-' ||
                next.isDigit() || next == 't' || next == 'f' || next == 'n'
        }
    }

    /**
     * Decodes the head as text when it plausibly is text (UTF-8 with or
     * without BOM, UTF-16 with BOM), else null. A NUL byte or more than a
     * trace of control characters means binary.
     */
    private fun decodeTextHead(header: ByteArray): String? {
        if (header.size >= 2 && header.byteAt(0) == 0xFF &&
            header.byteAt(1) == 0xFE
        ) {
            return decodeUtf16(header, Charsets.UTF_16LE)
        }
        if (header.size >= 2 && header.byteAt(0) == 0xFE &&
            header.byteAt(1) == 0xFF
        ) {
            return decodeUtf16(header, Charsets.UTF_16BE)
        }
        val sample = header.copyOf(minOf(header.size, 1024))
        var controls = 0
        for (byte in sample) {
            val value = byte.toInt() and 0xFF
            when {
                value == 0 -> return null
                value == 0x09 || value == 0x0A || value == 0x0D ||
                    value == 0x0C || value == 0x1B -> Unit // tab/LF/CR/FF/ESC
                value < 0x20 || value == 0x7F -> controls++
                else -> Unit // printable ASCII or a UTF-8 lead/continuation
            }
        }
        if (controls > sample.size / 50 + 1) return null
        val offset = if (header.size >= 3 && header.byteAt(0) == 0xEF &&
            header.byteAt(1) == 0xBB && header.byteAt(2) == 0xBF
        ) {
            3
        } else {
            0
        }
        return String(header, offset, header.size - offset, Charsets.UTF_8)
    }

    private fun decodeUtf16(header: ByteArray, charset: java.nio.charset.Charset): String? {
        val length = (header.size - 2) and 1.inv()
        if (length <= 0) return null
        val text = String(header, 2, length, charset)
        val bad = text.count {
            it == '\u0000' ||
                (it < ' ' && it != '\t' && it != '\n' && it != '\r')
        }
        return if (bad > text.length / 50 + 1) null else text
    }

    // ── Combined resolution ───────────────────────────────────────────────

    /**
     * The category to show for a file: symlink and folder first, then a
     * recognised header, then the name. Two sniff results are treated as
     * weak and never override a more specific name: a plain ZIP header
     * keeps a ZIP-container name's category (.docx stays DOCUMENT), and
     * printable text keeps a CODE/TEXT name's category ("main.py" stays
     * CODE). Everything else the header says wins over the extension.
     */
    fun resolve(
        name: String,
        header: ByteArray?,
        isDirectory: Boolean = false,
        isSymlink: Boolean = false
    ): FileCategory {
        if (isSymlink) return FileCategory.SYMLINK
        if (isDirectory) return FileCategory.FOLDER
        val byName = categoryForName(name)
        if (header == null || header.isEmpty()) return byName
        val sniffed = sniffCategory(header, name) ?: return byName
        if (sniffed == FileCategory.ARCHIVE &&
            byName in ZIP_CONTAINER_CATEGORIES.values
        ) {
            return byName
        }
        if (sniffed == FileCategory.TEXT &&
            (byName == FileCategory.CODE || byName == FileCategory.TEXT)
        ) {
            return byName
        }
        return sniffed
    }

    // ── Byte helpers ──────────────────────────────────────────────────────

    private fun ByteArray.byteAt(index: Int): Int = this[index].toInt() and 0xFF

    private fun ByteArray.matches(vararg expected: Int): Boolean =
        matchesAt(0, *expected)

    private fun ByteArray.matchesAt(offset: Int, vararg expected: Int): Boolean {
        if (size < offset + expected.size) return false
        for ((index, value) in expected.withIndex()) {
            if (byteAt(offset + index) != value) return false
        }
        return true
    }

    private fun ByteArray.asciiAt(offset: Int, expected: String): Boolean {
        if (size < offset + expected.length) return false
        for ((index, char) in expected.withIndex()) {
            if (byteAt(offset + index) != char.code) return false
        }
        return true
    }

    private fun ByteArray.asciiString(offset: Int, length: Int): String {
        if (size < offset + length) return ""
        return String(this, offset, length, Charsets.US_ASCII)
    }
}
