package com.anlix.shell.ide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class IdeFeatureHelpersTest {

    private fun tempDir(): File = Files.createTempDirectory("anlix-ide-test").toFile()

    @Test
    fun projectSearchFindsAndSkipsHeavyDirsAndBinary() {
        val root = tempDir()
        try {
            File(root, "a.py").writeText("hello world\nsecond hello\n")
            File(root, "node_modules").mkdirs()
            File(root, "node_modules/b.js").writeText("hello\n")
            File(root, "bin.dat").writeBytes(byteArrayOf(0, 1, 2) + "hello".toByteArray())
            val hits = ProjectSearch.search(root, "hello")
            assertEquals(2, hits.size)
            assertEquals(1, hits[0].line)
            assertEquals(2, hits[1].line)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun projectReplaceAllCountsAndWrites() {
        val root = tempDir()
        try {
            val f = File(root, "a.txt")
            f.writeText("foo foo\nfoo\n")
            val result = ProjectSearch.replaceAll(root, "foo", "bar")
            assertEquals(1, result.filesChanged)
            assertEquals(3, result.replacements)
            assertEquals("bar bar\nbar\n", f.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun gitPorcelainParsing() {
        val changes = GitStatusParser.parsePorcelain(
            " M src/main.py\n?? new.txt\nA  added.kt\nR  old.txt -> renamed.txt\n D gone.txt\n"
        )
        assertEquals(5, changes.size)
        assertEquals("Modified", changes[0].label)
        assertTrue(changes[1].isUntracked)
        assertEquals("renamed.txt", changes[3].path)
        assertTrue(changes[4].isDeleted)
        assertEquals(" M", GitStatusParser.statusByPath(changes)["src/main.py"])
    }

    @Test
    fun recentProjectsDedupesAndCaps() {
        var recent = emptyList<String>()
        for (i in 1..10) recent = RecentProjects.updated(recent, "/p$i")
        assertEquals(8, recent.size)
        assertEquals("/p10", recent.first())
        recent = RecentProjects.updated(recent, "/p5")
        assertEquals("/p5", recent.first())
        assertEquals(8, recent.size)
    }

    @Test
    fun jsonFormatterPrettyPrintsAndRejectsInvalid() {
        val out = CodeFormatter.format("a.json", "{\"a\":[1,2],\"b\":{\"c\":true}}")
        assertEquals("{\n  \"a\": [\n    1,\n    2\n  ],\n  \"b\": {\n    \"c\": true\n  }\n}\n", out)
        assertNull(CodeFormatter.format("a.json", "{not json}"))
        assertNull(CodeFormatter.format("a.json", "{\"a\":1} extra"))
    }

    @Test
    fun cssFormatterReflows() {
        val out = CodeFormatter.format("a.css", "body{color:red;margin:0}h1{font-size:2em}")
        assertEquals(
            "body {\n  color:red;\n  margin:0;\n}\nh1 {\n  font-size:2em;\n}\n", out
        )
        assertNull(CodeFormatter.format("a.css", "body{color:red"))
    }

    @Test
    fun braceReindentOnlyIndents() {
        val out = CodeFormatter.format(
            "a.js",
            "function f(){\nif (x) {\nreturn \"}\";\n}\n}\n"
        )
        assertEquals(
            "function f(){\n    if (x) {\n        return \"}\";\n    }\n}\n", out
        )
        // Template literals are refused rather than risked.
        assertNull(CodeFormatter.format("a.js", "const s = `hi`;\n"))
    }

    @Test
    fun htmlFormatterAndRefusals() {
        val out = CodeFormatter.format("a.html", "<html><body><p>Hi</p><br></body></html>")
        assertEquals(
            "<html>\n  <body>\n    <p>\n      Hi\n    </p>\n    <br>\n  </body>\n</html>\n", out
        )
        assertNull(CodeFormatter.format("a.html", "<pre>  keep  </pre>"))
        assertNull(CodeFormatter.format("a.unknownext", "whatever"))
    }

    @Test
    fun pythonOnlyTrimsTrailingWhitespace() {
        assertEquals("x = 1\n    y = 2\n", CodeFormatter.format("a.py", "x = 1   \n    y = 2\t\n"))
    }

    // ── Audit 2026-12-22 (build 18-19): search/replace safety ───────────

    @Test
    fun replaceAllDoesNotFollowSymlinkOutOfProject() {
        val root = tempDir()
        val outside = tempDir()
        try {
            val victim = File(outside, "victim.txt").apply { writeText("hello\n") }
            File(root, "a.txt").writeText("hello\n")
            Files.createSymbolicLink(File(root, "linkdir").toPath(), outside.toPath())
            Files.createSymbolicLink(File(root, "link.txt").toPath(), victim.toPath())
            // Cycle link must not hang the walk either.
            Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())
            val result = ProjectSearch.replaceAll(root, "hello", "bye")
            assertEquals(1, result.filesChanged)
            assertEquals("bye\n", File(root, "a.txt").readText())
            assertEquals("hello\n", victim.readText())
            assertEquals(listOf("a.txt"), result.changedFiles.map { it.name })
            assertFalse(result.truncated)
        } finally {
            root.deleteRecursively(); outside.deleteRecursively()
        }
    }

    @Test
    fun replaceAllSkipsNonUtf8AndKeepsExecutableBit() {
        val root = tempDir()
        try {
            val latin = File(root, "latin.txt")
            latin.writeBytes("caf\u00e9 hello".toByteArray(Charsets.ISO_8859_1))
            val script = File(root, "run.sh").apply {
                writeText("#!/bin/sh\necho hello\n"); setExecutable(true)
            }
            val result = ProjectSearch.replaceAll(root, "hello", "bye")
            assertEquals(1, result.filesChanged)
            assertTrue(latin.readBytes().contentEquals(
                "caf\u00e9 hello".toByteArray(Charsets.ISO_8859_1)))
            assertTrue(script.readText().contains("echo bye"))
            assertTrue(script.canExecute())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun gitPorcelainQuotedAndArrowNames() {
        val changes = GitStatusParser.parsePorcelain(
            "?? \"new file.txt\"\n" +
                " M a -> b.txt\n" +
                "?? \"\\303\\251.txt\"\n" +
                "R  \"old name.txt\" -> \"new name.txt\"\n"
        )
        assertEquals("new file.txt", changes[0].path)
        assertEquals("a -> b.txt", changes[1].path)
        assertEquals("\u00e9.txt", changes[2].path)
        assertEquals("new name.txt", changes[3].path)
    }

    @Test
    fun gitStatusMetaPrefixAndDetachedBranch() {
        val snapshot = GitStatusParser.parseStatusWithMeta(
            " M app/src/main.py\n?? other/x.txt\n\n@@ANLIX@@\t\tapp/\n"
        )
        assertEquals("", snapshot.branch)
        assertEquals("app/", snapshot.prefix)
        assertEquals(listOf("src/main.py"), snapshot.changes.map { it.path })

        val clean = GitStatusParser.parseStatusWithMeta("\n@@ANLIX@@\tmain\t\n")
        assertEquals("main", clean.branch)
        assertTrue(clean.changes.isEmpty())
    }

    @Test
    fun formatterRefusesCorruptingShapes() {
        // Deep JSON nesting: clean refusal, not a stack-overflow crash.
        assertNull(CodeFormatter.format("a.json", "[".repeat(5000) + "]".repeat(5000)))
        // Java text block / Python triple-quoted string values are syntax.
        assertNull(CodeFormatter.format(
            "A.java", "class A { String s = \"\"\"\n  hi  \n\"\"\"; }\n"))
        assertNull(CodeFormatter.format("a.py", "s = " + "'".repeat(3) + "x   \n" + "'".repeat(3) + "\n"))
        // CSS data URI: ';' inside url(...) is not a declaration end.
        val css = CodeFormatter.format(
            "a.css", "a{background:url(data:image/png;base64,iVBOR==);color:red}")
        assertTrue(css!!.contains("url(data:image/png;base64,iVBOR==);"))
        // HTML attribute value containing '>'.
        val html = CodeFormatter.format(
            "a.html", "<div title=\"a>b\"><p>Hi</p></div>")
        assertTrue(html!!.contains("<div title=\"a>b\">"))
        // Braces inside a block comment do not change indent depth.
        val js = CodeFormatter.format(
            "a.js", "function f(){\n/* } } */\nreturn 1;\n}\n")
        assertEquals("function f(){\n    /* } } */\n    return 1;\n}\n", js)
    }
}
