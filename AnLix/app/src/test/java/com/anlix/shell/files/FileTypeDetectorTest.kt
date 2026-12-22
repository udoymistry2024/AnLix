package com.anlix.shell.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FileTypeDetectorTest {

    private fun bytes(vararg values: Int): ByteArray =
        ByteArray(values.size) { values[it].toByte() }

    private fun ascii(text: String): ByteArray = text.toByteArray(Charsets.US_ASCII)

    private fun header(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var offset = 0
        for (part in parts) {
            part.copyInto(out, offset)
            offset += part.size
        }
        return out
    }

    private fun category(name: String): FileCategory =
        FileTypeDetector.categoryForName(name)

    // ── extensionOf ───────────────────────────────────────────────────────

    @Test
    fun extensionOfEdgeCases() {
        assertEquals("gz", FileTypeDetector.extensionOf("archive.tar.gz"))
        assertEquals("", FileTypeDetector.extensionOf("Makefile"))
        assertEquals("env", FileTypeDetector.extensionOf(".env"))
        assertEquals("", FileTypeDetector.extensionOf("file."))
        assertEquals("gitignore", FileTypeDetector.extensionOf(".gitignore"))
        assertEquals("jpg", FileTypeDetector.extensionOf("photo.JPG"))
        assertEquals("txt", FileTypeDetector.extensionOf("notes.txt"))
        assertEquals("c", FileTypeDetector.extensionOf("a.b.c"))
        assertEquals("local", FileTypeDetector.extensionOf(".env.local"))
        assertEquals("", FileTypeDetector.extensionOf(""))
        assertEquals("", FileTypeDetector.extensionOf("."))
        assertEquals("", FileTypeDetector.extensionOf(".."))
        assertEquals("txt", FileTypeDetector.extensionOf("dir/sub/notes.txt"))
        assertEquals("", FileTypeDetector.extensionOf("dir.with.dots/Makefile"))
    }

    // ── categoryForName ───────────────────────────────────────────────────

    @Test
    fun everyCategoryByExtension() {
        val cases = mapOf(
            "movie.mp4" to FileCategory.VIDEO,
            "movie.mkv" to FileCategory.VIDEO,
            "clip.webm" to FileCategory.VIDEO,
            "clip.avi" to FileCategory.VIDEO,
            "clip.mov" to FileCategory.VIDEO,
            "clip.3gp" to FileCategory.VIDEO,
            "clip.m4v" to FileCategory.VIDEO,
            "clip.wmv" to FileCategory.VIDEO,
            "clip.flv" to FileCategory.VIDEO,
            "clip.mpeg" to FileCategory.VIDEO,
            "clip.mpg" to FileCategory.VIDEO,
            "stream.m2ts" to FileCategory.VIDEO,
            "song.mp3" to FileCategory.AUDIO,
            "song.wav" to FileCategory.AUDIO,
            "song.flac" to FileCategory.AUDIO,
            "song.ogg" to FileCategory.AUDIO,
            "song.m4a" to FileCategory.AUDIO,
            "song.aac" to FileCategory.AUDIO,
            "song.opus" to FileCategory.AUDIO,
            "song.wma" to FileCategory.AUDIO,
            "voice.amr" to FileCategory.AUDIO,
            "tune.mid" to FileCategory.AUDIO,
            "tune.midi" to FileCategory.AUDIO,
            "photo.jpg" to FileCategory.IMAGE,
            "photo.jpeg" to FileCategory.IMAGE,
            "photo.png" to FileCategory.IMAGE,
            "anim.gif" to FileCategory.IMAGE,
            "photo.webp" to FileCategory.IMAGE,
            "icon.svg" to FileCategory.IMAGE,
            "photo.bmp" to FileCategory.IMAGE,
            "favicon.ico" to FileCategory.IMAGE,
            "photo.heic" to FileCategory.IMAGE,
            "photo.heif" to FileCategory.IMAGE,
            "photo.avif" to FileCategory.IMAGE,
            "scan.tiff" to FileCategory.IMAGE,
            "notes.txt" to FileCategory.TEXT,
            "notes.md" to FileCategory.TEXT,
            "app.log" to FileCategory.TEXT,
            "notes.rst" to FileCategory.TEXT,
            "subs.srt" to FileCategory.TEXT,
            "subs.vtt" to FileCategory.TEXT,
            "data.csv" to FileCategory.TEXT,
            "data.tsv" to FileCategory.TEXT,
            "book.pdf" to FileCategory.PDF,
            "letter.doc" to FileCategory.DOCUMENT,
            "letter.docx" to FileCategory.DOCUMENT,
            "letter.odt" to FileCategory.DOCUMENT,
            "letter.rtf" to FileCategory.DOCUMENT,
            "book.epub" to FileCategory.DOCUMENT,
            "sheet.xls" to FileCategory.SPREADSHEET,
            "sheet.xlsx" to FileCategory.SPREADSHEET,
            "sheet.ods" to FileCategory.SPREADSHEET,
            "slides.ppt" to FileCategory.PRESENTATION,
            "slides.pptx" to FileCategory.PRESENTATION,
            "slides.odp" to FileCategory.PRESENTATION,
            "backup.zip" to FileCategory.ARCHIVE,
            "backup.rar" to FileCategory.ARCHIVE,
            "backup.7z" to FileCategory.ARCHIVE,
            "backup.tar" to FileCategory.ARCHIVE,
            "backup.gz" to FileCategory.ARCHIVE,
            "backup.xz" to FileCategory.ARCHIVE,
            "backup.bz2" to FileCategory.ARCHIVE,
            "backup.zst" to FileCategory.ARCHIVE,
            "backup.lz4" to FileCategory.ARCHIVE,
            "package.deb" to FileCategory.ARCHIVE,
            "package.rpm" to FileCategory.ARCHIVE,
            "ubuntu.iso" to FileCategory.ARCHIVE,
            "disk.img" to FileCategory.ARCHIVE,
            "rootfs.alx" to FileCategory.ARCHIVE,
            "backup.tar.gz" to FileCategory.ARCHIVE,
            "backup.tar.xz" to FileCategory.ARCHIVE,
            "backup.tar.bz2" to FileCategory.ARCHIVE,
            "backup.tar.zst" to FileCategory.ARCHIVE,
            "main.py" to FileCategory.CODE,
            "app.js" to FileCategory.CODE,
            "app.ts.txt" to FileCategory.TEXT,
            "Main.java" to FileCategory.CODE,
            "Main.kt" to FileCategory.CODE,
            "build.kts" to FileCategory.CODE,
            "main.c" to FileCategory.CODE,
            "main.h" to FileCategory.CODE,
            "main.cpp" to FileCategory.CODE,
            "main.hpp" to FileCategory.CODE,
            "index.html" to FileCategory.CODE,
            "style.css" to FileCategory.CODE,
            "data.json" to FileCategory.CODE,
            "layout.xml" to FileCategory.CODE,
            "config.yaml" to FileCategory.CODE,
            "config.yml" to FileCategory.CODE,
            "run.sh" to FileCategory.CODE,
            "run.bash" to FileCategory.CODE,
            "main.rs" to FileCategory.CODE,
            "main.go" to FileCategory.CODE,
            "index.php" to FileCategory.CODE,
            "app.rb" to FileCategory.CODE,
            "App.swift" to FileCategory.CODE,
            "main.dart" to FileCategory.CODE,
            "app.apk" to FileCategory.APK,
            "data.db" to FileCategory.DATABASE,
            "data.sqlite" to FileCategory.DATABASE,
            "data.sqlite3" to FileCategory.DATABASE,
            "dump.sql" to FileCategory.DATABASE,
            "data.mdb" to FileCategory.DATABASE,
            "font.ttf" to FileCategory.FONT,
            "font.otf" to FileCategory.FONT,
            "font.woff" to FileCategory.FONT,
            "font.woff2" to FileCategory.FONT,
            "setup.exe" to FileCategory.EXECUTABLE,
            "setup.msi" to FileCategory.EXECUTABLE,
            "setup.dmg" to FileCategory.EXECUTABLE,
            "app.appimage" to FileCategory.EXECUTABLE,
            "installer.run" to FileCategory.EXECUTABLE,
            "blob.bin" to FileCategory.EXECUTABLE,
            "libfoo.so" to FileCategory.EXECUTABLE,
            "foo.dll" to FileCategory.EXECUTABLE,
            "libfoo.dylib" to FileCategory.EXECUTABLE,
            "mystery.xyz" to FileCategory.UNKNOWN,
            "python3" to FileCategory.UNKNOWN,
            "noextension" to FileCategory.UNKNOWN
        )
        for ((name, expected) in cases) {
            assertEquals(name, expected, category(name))
        }
    }

    @Test
    fun specialNamesAndDotfiles() {
        // Makefile / Dockerfile are CODE; README / LICENSE / .gitignore TEXT.
        assertEquals(FileCategory.CODE, category("Makefile"))
        assertEquals(FileCategory.CODE, category("Dockerfile"))
        assertEquals(FileCategory.CODE, category("Dockerfile.dev"))
        assertEquals(FileCategory.TEXT, category("README"))
        assertEquals(FileCategory.TEXT, category("LICENSE"))
        assertEquals(FileCategory.TEXT, category("LICENSE-MIT"))
        assertEquals(FileCategory.TEXT, category(".gitignore"))
        assertEquals(FileCategory.CODE, category(".env"))
        assertEquals(FileCategory.CODE, category(".bashrc"))
        assertEquals(FileCategory.TEXT, category("README.md"))
    }

    @Test
    fun folderAndSymlinkWinOverName() {
        assertEquals(
            FileCategory.FOLDER,
            FileTypeDetector.categoryForName("photos.jpg", isDirectory = true)
        )
        assertEquals(
            FileCategory.SYMLINK,
            FileTypeDetector.categoryForName("link.txt", isSymlink = true)
        )
        // Symlink beats folder: a link to a folder is still a link.
        assertEquals(
            FileCategory.SYMLINK,
            FileTypeDetector.categoryForName(
                "link", isDirectory = true, isSymlink = true
            )
        )
    }

    // ── categoryForMime ───────────────────────────────────────────────────

    @Test
    fun categoryForMimeTypes() {
        val cases = mapOf(
            "video/mp4" to FileCategory.VIDEO,
            "video/x-matroska" to FileCategory.VIDEO,
            "audio/mpeg" to FileCategory.AUDIO,
            "audio/flac" to FileCategory.AUDIO,
            "image/png" to FileCategory.IMAGE,
            "image/svg+xml" to FileCategory.IMAGE,
            "text/plain" to FileCategory.TEXT,
            "text/markdown" to FileCategory.TEXT,
            "text/csv" to FileCategory.TEXT,
            "application/pdf" to FileCategory.PDF,
            "application/msword" to FileCategory.DOCUMENT,
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                to FileCategory.DOCUMENT,
            "application/epub+zip" to FileCategory.DOCUMENT,
            "application/vnd.ms-excel" to FileCategory.SPREADSHEET,
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                to FileCategory.SPREADSHEET,
            "application/vnd.ms-powerpoint" to FileCategory.PRESENTATION,
            "application/vnd.openxmlformats-officedocument.presentationml.presentation"
                to FileCategory.PRESENTATION,
            "application/zip" to FileCategory.ARCHIVE,
            "application/x-7z-compressed" to FileCategory.ARCHIVE,
            "application/gzip" to FileCategory.ARCHIVE,
            "application/vnd.android.package-archive" to FileCategory.APK,
            "application/json" to FileCategory.CODE,
            "text/html" to FileCategory.CODE,
            "text/css" to FileCategory.CODE,
            "text/javascript" to FileCategory.CODE,
            "text/x-shellscript" to FileCategory.CODE,
            "application/x-sqlite3" to FileCategory.DATABASE,
            "font/woff2" to FileCategory.FONT,
            "application/x-executable" to FileCategory.EXECUTABLE,
            "inode/directory" to FileCategory.FOLDER,
            "inode/symlink" to FileCategory.SYMLINK
        )
        for ((mime, expected) in cases) {
            assertEquals(mime, expected, FileTypeDetector.categoryForMime(mime))
        }
        // Parameters and case are ignored.
        assertEquals(
            FileCategory.TEXT,
            FileTypeDetector.categoryForMime("Text/Plain; charset=utf-8")
        )
    }

    @Test
    fun unhelpfulMimeTypesAreNull() {
        assertNull(FileTypeDetector.categoryForMime(null))
        assertNull(FileTypeDetector.categoryForMime(""))
        assertNull(FileTypeDetector.categoryForMime("   "))
        assertNull(FileTypeDetector.categoryForMime("application/octet-stream"))
        assertNull(FileTypeDetector.categoryForMime("*/*"))
        assertNull(FileTypeDetector.categoryForMime("not-a-mime"))
        assertNull(FileTypeDetector.categoryForMime("application/x-made-up"))
    }

    // ── sniffCategory: binary magics ──────────────────────────────────────

    private val pngHeader = bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D)
    private val zipHeader = bytes(0x50, 0x4B, 0x03, 0x04, 0x14, 0, 0, 0, 8, 0)

    @Test
    fun sniffImageMagics() {
        assertEquals(FileCategory.IMAGE, FileTypeDetector.sniffCategory(pngHeader))
        assertEquals(
            FileCategory.IMAGE,
            FileTypeDetector.sniffCategory(bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 0x10))
        )
        assertEquals(
            FileCategory.IMAGE,
            FileTypeDetector.sniffCategory(ascii("GIF89a") + bytes(1, 0, 1, 0))
        )
        assertEquals(
            FileCategory.IMAGE,
            FileTypeDetector.sniffCategory(
                header(ascii("RIFF"), bytes(0x24, 0, 0, 0), ascii("WEBP"))
            )
        )
        assertEquals(
            FileCategory.IMAGE,
            FileTypeDetector.sniffCategory(
                header(ascii("BM"), bytes(0x46, 0, 0, 0, 0, 0, 0, 0))
            )
        )
        assertEquals(
            FileCategory.IMAGE,
            FileTypeDetector.sniffCategory(bytes(0, 0, 1, 0, 1, 0))
        )
        assertEquals(
            FileCategory.IMAGE,
            FileTypeDetector.sniffCategory(bytes(0x49, 0x49, 0x2A, 0, 8, 0))
        )
    }

    @Test
    fun sniffPdfAndArchiveMagics() {
        assertEquals(
            FileCategory.PDF,
            FileTypeDetector.sniffCategory(ascii("%PDF-1.7\n"))
        )
        assertEquals(
            FileCategory.ARCHIVE,
            FileTypeDetector.sniffCategory(zipHeader, "backup.zip")
        )
        assertEquals(
            FileCategory.ARCHIVE,
            FileTypeDetector.sniffCategory(
                bytes(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00), "a.rar"
            )
        )
        assertEquals(
            FileCategory.ARCHIVE,
            FileTypeDetector.sniffCategory(
                bytes(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C, 0, 4), "a.7z"
            )
        )
        assertEquals(
            FileCategory.ARCHIVE,
            FileTypeDetector.sniffCategory(bytes(0x1F, 0x8B, 8, 0), "a.gz")
        )
        assertEquals(
            FileCategory.ARCHIVE,
            FileTypeDetector.sniffCategory(
                bytes(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0, 0), "a.xz"
            )
        )
        assertEquals(
            FileCategory.ARCHIVE,
            FileTypeDetector.sniffCategory(ascii("BZh9") + bytes(0x17, 0x72), "a.bz2")
        )
        assertEquals(
            FileCategory.ARCHIVE,
            FileTypeDetector.sniffCategory(
                bytes(0x28, 0xB5, 0x2F, 0xFD, 0x60), "a.zst"
            )
        )
    }

    @Test
    fun sniffZipContainersKeepTheirCategory() {
        assertEquals(
            FileCategory.DOCUMENT,
            FileTypeDetector.sniffCategory(zipHeader, "letter.docx")
        )
        assertEquals(
            FileCategory.SPREADSHEET,
            FileTypeDetector.sniffCategory(zipHeader, "sheet.xlsx")
        )
        assertEquals(
            FileCategory.PRESENTATION,
            FileTypeDetector.sniffCategory(zipHeader, "slides.pptx")
        )
        assertEquals(
            FileCategory.APK,
            FileTypeDetector.sniffCategory(zipHeader, "app.apk")
        )
        assertEquals(
            FileCategory.ARCHIVE,
            FileTypeDetector.sniffCategory(zipHeader, "lib.jar")
        )
        assertEquals(
            FileCategory.DOCUMENT,
            FileTypeDetector.sniffCategory(zipHeader, "book.epub")
        )
        // No name hint: a plain archive.
        assertEquals(
            FileCategory.ARCHIVE,
            FileTypeDetector.sniffCategory(zipHeader)
        )
    }

    @Test
    fun sniffExecutableDatabaseAndFontMagics() {
        assertEquals(
            FileCategory.EXECUTABLE,
            FileTypeDetector.sniffCategory(bytes(0x7F, 0x45, 0x4C, 0x46, 2, 1, 1))
        )
        assertEquals(
            FileCategory.EXECUTABLE,
            FileTypeDetector.sniffCategory(bytes(0xFE, 0xED, 0xFA, 0xCF))
        )
        assertEquals(
            FileCategory.EXECUTABLE,
            FileTypeDetector.sniffCategory(bytes(0xCF, 0xFA, 0xED, 0xFE))
        )
        assertEquals(
            FileCategory.EXECUTABLE,
            FileTypeDetector.sniffCategory(bytes(0xCA, 0xFE, 0xBA, 0xBE))
        )
        assertEquals(
            FileCategory.EXECUTABLE,
            FileTypeDetector.sniffCategory(
                header(ascii("MZ"), bytes(0x90, 0, 3, 0, 0, 0))
            )
        )
        assertEquals(
            FileCategory.DATABASE,
            FileTypeDetector.sniffCategory(
                ascii("SQLite format 3\u0000") + bytes(0x10, 0)
            )
        )
        assertEquals(
            FileCategory.FONT,
            FileTypeDetector.sniffCategory(bytes(0, 1, 0, 0, 0, 0x10))
        )
        assertEquals(
            FileCategory.FONT,
            FileTypeDetector.sniffCategory(ascii("wOF2") + bytes(0, 1, 0, 0))
        )
        assertEquals(
            FileCategory.FONT,
            FileTypeDetector.sniffCategory(ascii("OTTO") + bytes(0, 0x10))
        )
    }

    @Test
    fun sniffAudioMagics() {
        assertEquals(
            FileCategory.AUDIO,
            FileTypeDetector.sniffCategory(ascii("ID3") + bytes(3, 0, 0))
        )
        // MP3 frame sync without an ID3 tag.
        assertEquals(
            FileCategory.AUDIO,
            FileTypeDetector.sniffCategory(bytes(0xFF, 0xFB, 0x90, 0x44))
        )
        // AAC ADTS.
        assertEquals(
            FileCategory.AUDIO,
            FileTypeDetector.sniffCategory(bytes(0xFF, 0xF1, 0x50, 0x80))
        )
        assertEquals(
            FileCategory.AUDIO,
            FileTypeDetector.sniffCategory(ascii("fLaC") + bytes(0, 0, 0, 0x22))
        )
        assertEquals(
            FileCategory.AUDIO,
            FileTypeDetector.sniffCategory(ascii("OggS") + bytes(0, 2), "song.ogg")
        )
        assertEquals(
            FileCategory.AUDIO,
            FileTypeDetector.sniffCategory(
                header(ascii("RIFF"), bytes(0x24, 0x08, 0, 0), ascii("WAVE"))
            )
        )
    }

    @Test
    fun sniffVideoMagics() {
        fun ftyp(brand: String): ByteArray =
            header(bytes(0, 0, 0, 0x18), ascii("ftyp"), ascii(brand))

        assertEquals(
            FileCategory.VIDEO,
            FileTypeDetector.sniffCategory(ftyp("isom"), "movie.mp4")
        )
        assertEquals(
            FileCategory.VIDEO,
            FileTypeDetector.sniffCategory(ftyp("qt  "), "movie.mov")
        )
        assertEquals(
            FileCategory.AUDIO,
            FileTypeDetector.sniffCategory(ftyp("M4A "), "song.m4a")
        )
        assertEquals(
            FileCategory.AUDIO,
            FileTypeDetector.sniffCategory(ftyp("M4B "), "book.m4b")
        )
        assertEquals(
            FileCategory.IMAGE,
            FileTypeDetector.sniffCategory(ftyp("avif"), "photo.avif")
        )
        assertEquals(
            FileCategory.IMAGE,
            FileTypeDetector.sniffCategory(ftyp("heic"), "photo.heic")
        )
        // EBML: Matroska / WebM video, .mka audio.
        assertEquals(
            FileCategory.VIDEO,
            FileTypeDetector.sniffCategory(
                bytes(0x1A, 0x45, 0xDF, 0xA3, 0x93), "movie.mkv"
            )
        )
        assertEquals(
            FileCategory.AUDIO,
            FileTypeDetector.sniffCategory(
                bytes(0x1A, 0x45, 0xDF, 0xA3, 0x93), "song.mka"
            )
        )
        assertEquals(
            FileCategory.VIDEO,
            FileTypeDetector.sniffCategory(
                header(ascii("RIFF"), bytes(0x24, 0x08, 0, 0), ascii("AVI "))
            )
        )
        // Ogg video by name.
        assertEquals(
            FileCategory.VIDEO,
            FileTypeDetector.sniffCategory(ascii("OggS") + bytes(0, 2), "clip.ogv")
        )
    }

    // ── sniffCategory: text formats ───────────────────────────────────────

    @Test
    fun sniffTextFormats() {
        assertEquals(
            FileCategory.IMAGE,
            FileTypeDetector.sniffCategory(
                ascii("<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>"), "icon.svg"
            )
        )
        assertEquals(
            FileCategory.IMAGE,
            FileTypeDetector.sniffCategory(
                ascii("<?xml version=\"1.0\"?>\n<svg></svg>"), "icon"
            )
        )
        assertEquals(
            FileCategory.CODE,
            FileTypeDetector.sniffCategory(
                ascii("<?xml version=\"1.0\"?><root/>"), "layout.xml"
            )
        )
        assertEquals(
            FileCategory.CODE,
            FileTypeDetector.sniffCategory(
                ascii("<!DOCTYPE html><html></html>"), "index.html"
            )
        )
        assertEquals(
            FileCategory.CODE,
            FileTypeDetector.sniffCategory(ascii("{\"a\": 1}"), "data.json")
        )
        assertEquals(
            FileCategory.CODE,
            FileTypeDetector.sniffCategory(ascii("[1, 2, 3]"), "data.json")
        )
        assertEquals(
            FileCategory.CODE,
            FileTypeDetector.sniffCategory(
                ascii("#!/bin/sh\necho hi\n"), "run"
            )
        )
        assertEquals(
            FileCategory.CODE,
            FileTypeDetector.sniffCategory(
                ascii("#!/usr/bin/env python3\nprint(1)\n"), "script.txt"
            )
        )
        assertEquals(
            FileCategory.TEXT,
            FileTypeDetector.sniffCategory(
                ascii("Dear diary,\ntoday was fine.\n"), "notes"
            )
        )
        // A timestamped log line is text, not a JSON array.
        assertEquals(
            FileCategory.TEXT,
            FileTypeDetector.sniffCategory(
                ascii("[2026-12-22 10:00] started\n"), "app.log"
            )
        )
        // UTF-8 BOM and UTF-16 text.
        assertEquals(
            FileCategory.TEXT,
            FileTypeDetector.sniffCategory(
                header(bytes(0xEF, 0xBB, 0xBF), ascii("hello\n")), "notes.txt"
            )
        )
        assertEquals(
            FileCategory.TEXT,
            FileTypeDetector.sniffCategory(
                header(bytes(0xFF, 0xFE), "hello\n".toByteArray(Charsets.UTF_16LE)),
                "notes.txt"
            )
        )
    }

    @Test
    fun sniffUnrecognisedIsNull() {
        assertNull(FileTypeDetector.sniffCategory(ByteArray(0)))
        assertNull(
            FileTypeDetector.sniffCategory(
                bytes(0x01, 0x02, 0x00, 0x03, 0x00, 0x7F, 0x10, 0x00)
            )
        )
        assertNull(
            FileTypeDetector.sniffCategory(
                bytes(0xDE, 0xAD, 0xBE, 0xEF, 0x00, 0x01, 0x02, 0x03)
            )
        )
    }

    // ── resolve ───────────────────────────────────────────────────────────

    @Test
    fun resolveSniffBeatsWrongExtension() {
        // A PNG named .txt is an image.
        assertEquals(
            FileCategory.IMAGE,
            FileTypeDetector.resolve("photo.txt", pngHeader)
        )
        // A text file named .pdf is text.
        assertEquals(
            FileCategory.TEXT,
            FileTypeDetector.resolve("report.pdf", ascii("just words\n"))
        )
        // An extensionless binary is an executable once sniffed.
        assertEquals(
            FileCategory.EXECUTABLE,
            FileTypeDetector.resolve(
                "python3", bytes(0x7F, 0x45, 0x4C, 0x46, 2, 1, 1)
            )
        )
        // A shebang script named .txt is code.
        assertEquals(
            FileCategory.CODE,
            FileTypeDetector.resolve("run.txt", ascii("#!/bin/bash\nls\n"))
        )
    }

    @Test
    fun resolveKeepsSpecificNameOverWeakSniff() {
        // ZIP header must not demote a .docx to a plain archive.
        assertEquals(
            FileCategory.DOCUMENT,
            FileTypeDetector.resolve("letter.docx", zipHeader)
        )
        assertEquals(
            FileCategory.APK,
            FileTypeDetector.resolve("app.apk", zipHeader)
        )
        // Printable text must not demote source code to plain text.
        assertEquals(
            FileCategory.CODE,
            FileTypeDetector.resolve("main.py", ascii("print('hi')\n"))
        )
        assertEquals(
            FileCategory.CODE,
            FileTypeDetector.resolve("config.yaml", ascii("key: value\n"))
        )
        assertEquals(
            FileCategory.TEXT,
            FileTypeDetector.resolve("notes.md", ascii("# Title\n"))
        )
    }

    @Test
    fun resolveFallsBackToName() {
        assertEquals(
            FileCategory.IMAGE,
            FileTypeDetector.resolve("photo.jpg", null)
        )
        assertEquals(
            FileCategory.IMAGE,
            FileTypeDetector.resolve("photo.jpg", ByteArray(0))
        )
        // Unrecognised header: the name still decides.
        assertEquals(
            FileCategory.VIDEO,
            FileTypeDetector.resolve(
                "movie.mp4", bytes(0x01, 0x00, 0x02, 0x00, 0x03)
            )
        )
        assertEquals(
            FileCategory.UNKNOWN,
            FileTypeDetector.resolve(
                "mystery.xyz", bytes(0x01, 0x00, 0x02, 0x00, 0x03)
            )
        )
        assertEquals(
            FileCategory.UNKNOWN,
            FileTypeDetector.resolve("noextension", null)
        )
        // Extensionless text is text once sniffed.
        assertEquals(
            FileCategory.TEXT,
            FileTypeDetector.resolve("notes", ascii("hello world\n"))
        )
    }

    @Test
    fun resolveFolderAndSymlinkWinOverHeader() {
        assertEquals(
            FileCategory.FOLDER,
            FileTypeDetector.resolve("photos", pngHeader, isDirectory = true)
        )
        assertEquals(
            FileCategory.SYMLINK,
            FileTypeDetector.resolve("link", pngHeader, isSymlink = true)
        )
        assertEquals(
            FileCategory.SYMLINK,
            FileTypeDetector.resolve(
                "link", pngHeader, isDirectory = true, isSymlink = true
            )
        )
    }

    // ── FileManagerCore extension regression ──────────────────────────────

    @Test
    fun fileManagerCoreNoLongerTreatsWholeNameAsExtension() {
        // A dotless name is not its own extension any more.
        assertFalse(FileManagerCore.isImageFile("png"))
        assertFalse(FileManagerCore.isTextFile("txt"))
        assertEquals(
            "application/octet-stream", FileManagerCore.mimeTypeFor("png")
        )
        // Real extensions and dotfiles still work.
        assertTrue(FileManagerCore.isImageFile("photo.PNG"))
        assertTrue(FileManagerCore.isTextFile("notes.txt"))
        assertTrue(FileManagerCore.isTextFile(".env"))
        assertTrue(FileManagerCore.isTextFile("Makefile"))
        assertEquals("image/png", FileManagerCore.mimeTypeFor("photo.png"))
        assertEquals("text/plain", FileManagerCore.mimeTypeFor(".env"))
        assertEquals(
            "application/octet-stream", FileManagerCore.mimeTypeFor("file.")
        )

        fun entry(name: String) = FileEntry(
            file = File(name),
            isDirectory = false,
            isSymlink = false,
            sizeBytes = 0,
            modifiedMs = 0
        )
        assertEquals("", entry("Makefile").extension)
        assertEquals("env", entry(".env").extension)
        assertEquals("gz", entry("archive.tar.gz").extension)
        assertEquals("", entry("file.").extension)
    }
}
