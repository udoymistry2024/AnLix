package com.anlix.shell.ide.lsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LspProtocolTest {

    // ------------------------------------------------------------------
    // JSON
    // ------------------------------------------------------------------

    @Test
    fun jsonRoundTripsNestedLspShapes() {
        val value = mapOf(
            "jsonrpc" to "2.0",
            "id" to 7L,
            "params" to mapOf(
                "text" to "print('বাংলা \"x\" \\ \n')",
                "items" to listOf(1L, 2.5, true, null, "a/b"),
                "empty" to emptyMap<String, Any?>(),
                "list" to emptyList<Any?>()
            )
        )
        val parsed = LspJson.parse(LspJson.stringify(value))
        assertEquals(value, parsed)
    }

    @Test
    fun jsonParsesEscapesAndSurrogates() {
        val parsed = LspJson.parse("""{"a":"é😀\n\t\"","b":-12,"c":1.5e3}""")
            .asLspObject()
        assertNotNull(parsed)
        assertEquals("é😀\n\t\"", parsed?.get("a"))
        assertEquals(-12L, parsed?.get("b"))
        assertEquals(1500.0, parsed?.get("c"))
    }

    @Test
    fun jsonRejectsGarbage() {
        for (bad in listOf("", "{", "[1,]", "{\"a\":}", "tru", "{\"a\":1} extra")) {
            try {
                LspJson.parse(bad)
                fail("expected parse failure for: $bad")
            } catch (expected: LspJson.ParseException) {
                // expected
            }
        }
    }

    // ------------------------------------------------------------------
    // Framing
    // ------------------------------------------------------------------

    @Test
    fun framingRoundTripsBengaliBody() {
        val body = """{"method":"x","params":{"text":"বাংলা"}}"""
        val decoder = LspFraming.Decoder()
        assertEquals(listOf(body), decoder.feed(LspFraming.encode(body)))
    }

    @Test
    fun framingHandlesSplitAndBatchedReads() {
        val first = LspFraming.encode("""{"id":1}""")
        val second = LspFraming.encode("""{"id":2,"result":null}""")
        val decoder = LspFraming.Decoder()
        val received = mutableListOf<String>()
        // One byte at a time through the first message, then both the
        // remainder and the whole second message in one chunk.
        for (i in first.indices) {
            received += decoder.feed(byteArrayOf(first[i]))
        }
        received += decoder.feed(second)
        assertEquals(listOf("""{"id":1}""", """{"id":2,"result":null}"""), received)
    }

    @Test
    fun framingRejectsMissingContentLength() {
        val decoder = LspFraming.Decoder()
        try {
            decoder.feed("Content-Type: application/vscode-jsonrpc; charset=utf-8\r\n\r\n{}".toByteArray())
            fail("expected framing failure")
        } catch (expected: IllegalStateException) {
            // expected
        }
    }

    // ------------------------------------------------------------------
    // Message builders
    // ------------------------------------------------------------------

    @Test
    fun initializeParamsScopeServerToProjectRoot() {
        val params = LspMessages.initializeParams(
            "file:///home/ubuntu/proj", LanguageServers.python, 123
        )
        assertEquals("file:///home/ubuntu/proj", params["rootUri"])
        val folders = params["workspaceFolders"].asLspArray().orEmpty()
        assertEquals(1, folders.size)
        assertEquals(
            "file:///home/ubuntu/proj",
            folders[0].asLspObject()?.get("uri")
        )
        // Plain-text completion only: Ace cannot expand snippets.
        val completion = params["capabilities"].asLspObject()
            ?.get("textDocument").asLspObject()
            ?.get("completion").asLspObject()
            ?.get("completionItem").asLspObject()
        assertEquals(false, completion?.get("snippetSupport"))
        assertNotNull(params["initializationOptions"])
    }

    @Test
    fun documentSyncMessagesCarryUnsavedText() {
        val open = LspMessages.didOpenParams("file:///p/a.py", "python", 1, "x = 1\n")
        assertEquals(
            "x = 1\n",
            open["textDocument"].asLspObject()?.get("text")
        )
        val change = LspMessages.didChangeParams("file:///p/a.py", 2, "x = 2 # unsaved\n")
        val changes = change["contentChanges"].asLspArray().orEmpty()
        assertEquals(1, changes.size)
        assertEquals("x = 2 # unsaved\n", changes[0].asLspObject()?.get("text"))
        assertEquals(
            2,
            change["textDocument"].asLspObject()?.get("version").asLspInt()
        )
        val save = LspMessages.didSaveParams("file:///p/a.py", "x = 2\n")
        assertEquals("x = 2\n", save["text"])
        val close = LspMessages.didCloseParams("file:///p/a.py")
        assertEquals(
            "file:///p/a.py",
            close["textDocument"].asLspObject()?.get("uri")
        )
    }

    // ------------------------------------------------------------------
    // Server selection + RAM policy
    // ------------------------------------------------------------------

    @Test
    fun serverSelectionByExtension() {
        assertEquals("python", LanguageServers.specFor("main.py")?.first?.id)
        assertEquals("python", LanguageServers.specFor("types.pyi")?.second)
        assertEquals("typescript", LanguageServers.specFor("app.ts")?.first?.id)
        assertEquals("javascriptreact", LanguageServers.specFor("App.jsx")?.second)
        assertEquals("typescriptreact", LanguageServers.specFor("App.tsx")?.second)
        assertEquals("javascript", LanguageServers.specFor("index.MJS")?.second)
        // Unsupported languages keep keyword autocomplete only.
        assertNull(LanguageServers.specFor("Main.kt"))
        assertNull(LanguageServers.specFor("notes.md"))
        assertNull(LanguageServers.specFor("Makefile"))
    }

    @Test
    fun lowRamPhonesDefaultOffButUserCanTurnOn() {
        assertFalse(LspEnablePolicy.defaultEnabled(2048, false))
        assertFalse(LspEnablePolicy.defaultEnabled(3072, false))
        assertFalse(LspEnablePolicy.defaultEnabled(8192, true))
        assertTrue(LspEnablePolicy.defaultEnabled(4096, false))
        assertTrue(LspEnablePolicy.defaultEnabled(8192, false))
        // Explicit user choice always wins.
        assertTrue(LspEnablePolicy.isEnabled(true, 2048, true))
        assertFalse(LspEnablePolicy.isEnabled(false, 8192, false))
        assertFalse(LspEnablePolicy.isEnabled(null, 2048, false))
    }

    @Test
    fun launchCommandsUseStdioAndQuotePaths() {
        val python = LanguageServers.python.launchCommand("/usr/local/bin/pylsp")
        assertTrue(python.startsWith("exec env "))
        assertTrue(python.contains("'/usr/local/bin/pylsp'"))
        assertFalse(python.contains("--port"))
        val ts = LanguageServers.typescript.launchCommand(
            "/usr/local/bin/typescript-language-server"
        )
        assertTrue(ts.contains("'--stdio'"))
        assertTrue(ts.contains("NODE_OPTIONS="))
    }

    // ------------------------------------------------------------------
    // URI + guest/host mapping
    // ------------------------------------------------------------------

    @Test
    fun uriRoundTripsSpacesAndBengali() {
        val guest = "/home/ubuntu/my proj/বাংলা file.py"
        val uri = LspUri.guestPathToUri(guest)
        assertTrue(uri.startsWith("file:///home/ubuntu/my%20proj/"))
        assertEquals(guest, LspUri.uriToGuestPath(uri))
        assertEquals("/sdcard/a.py", LspUri.uriToGuestPath("file:///sdcard/a.py"))
        assertNull(LspUri.uriToGuestPath("untitled:Untitled-1"))
        assertNull(LspUri.uriToGuestPath("file://evil.example/a.py"))
    }

    @Test
    fun guestPathMapsBackToHostFile() {
        val rootfs = Files.createTempDirectory("anlix-lsp-rootfs").toFile()
        try {
            val workspace = File(rootfs, "workspace")
            val sdcard = File(rootfs, "sdcard")
            val mappings = listOf(
                "/sdcard/AnLix" to workspace,
                "/sdcard" to sdcard,
                "/storage" to File("/storage")
            )
            assertEquals(
                File(workspace, "proj/a.py"),
                GuestPathMapper.toHostFile("/sdcard/AnLix/proj/a.py", mappings, rootfs)
            )
            assertEquals(
                File(sdcard, "other/a.py"),
                GuestPathMapper.toHostFile("/sdcard/other/a.py", mappings, rootfs)
            )
            assertEquals(
                File(rootfs, "home/ubuntu/proj/a.py"),
                GuestPathMapper.toHostFile("/home/ubuntu/proj/a.py", mappings, rootfs)
            )
            // Sibling prefix must not match.
            assertEquals(
                File(rootfs, "sdcard2/a.py"),
                GuestPathMapper.toHostFile("/sdcard2/a.py", mappings, rootfs)
            )
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun isInsideRejectsSiblingsAndParents() {
        val root = Files.createTempDirectory("anlix-lsp-proj").toFile()
        try {
            assertTrue(GuestPathMapper.isInside(File(root, "a/b.py"), root))
            assertTrue(GuestPathMapper.isInside(root, root))
            assertFalse(
                GuestPathMapper.isInside(
                    File(root.parentFile, root.name + "-evil/a.py"), root
                )
            )
            assertFalse(GuestPathMapper.isInside(root.parentFile!!, root))
        } finally {
            root.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------
    // Result mapping
    // ------------------------------------------------------------------

    @Test
    fun completionItemsMapToAceShapeInServerOrder() {
        val result = LspJson.parse(
            """
            {"isIncomplete":false,"items":[
              {"label":"append","kind":2,"detail":"(method) append(x)",
               "textEdit":{"range":{"start":{"line":0,"character":3},
               "end":{"line":0,"character":6}},"newText":"append"},
               "documentation":{"kind":"plaintext","value":"Add <item> & more"}},
              {"label":"apple","kind":6,"insertText":"apple"},
              {"label":"","kind":6}
            ]}
            """.trimIndent()
        )
        val items = LspResults.completionItems(result)
        assertEquals(2, items.size)
        assertEquals("append", items[0]["caption"])
        assertEquals("append", items[0]["value"])
        assertEquals("(method) append(x)", items[0]["meta"])
        assertTrue(
            (items[0]["score"] as Int) > (items[1]["score"] as Int)
        )
        val doc = items[0]["docHTML"] as String
        assertTrue(doc.contains("&lt;item&gt; &amp; more"))
        assertEquals("variable", items[1]["meta"])
        // typescript-language-server member items carry the dot in
        // newText; Ace would insert a second dot if it stayed.
        val member = LspResults.completionItems(
            LspJson.parse(
                """[{"label":"assert","kind":2,"filterText":".assert",
                   "textEdit":{"range":{"start":{"line":3,"character":7},
                   "end":{"line":3,"character":8}},"newText":".assert"}}]"""
            )
        )
        assertEquals("assert", member[0]["value"])
        // Bare array form (pylsp) works too.
        val bare = LspResults.completionItems(
            LspJson.parse("""[{"label":"print","kind":3}]""")
        )
        assertEquals("function", bare[0]["meta"])
        assertTrue(LspResults.completionItems(null).isEmpty())
    }

    @Test
    fun diagnosticsMapSeverityAndRange() {
        val params = LspJson.parse(
            """
            {"uri":"file:///p/a.py","diagnostics":[
              {"range":{"start":{"line":2,"character":4},
               "end":{"line":2,"character":9}},
               "severity":1,"source":"pyflakes",
               "message":"undefined name 'x'"},
              {"range":{"start":{"line":5,"character":0},
               "end":{"line":5,"character":0}},
               "severity":2,"message":"unused import"}
            ]}
            """.trimIndent()
        )
        val diagnostics = LspResults.diagnostics(params)
        assertNotNull(diagnostics)
        assertEquals("file:///p/a.py", diagnostics?.uri)
        assertEquals(2, diagnostics?.items?.size)
        assertEquals("error", diagnostics?.items?.get(0)?.get("type"))
        assertEquals(2, diagnostics?.items?.get(0)?.get("row"))
        assertEquals(
            "undefined name 'x' (pyflakes)",
            diagnostics?.items?.get(0)?.get("text")
        )
        assertEquals("warning", diagnostics?.items?.get(1)?.get("type"))
        // Zero-width range still gets a visible underline span.
        assertEquals(1, diagnostics?.items?.get(1)?.get("endColumn"))
    }

    @Test
    fun signatureMapsActiveParameterOffsets() {
        val offsetForm = LspResults.signature(
            LspJson.parse(
                """
                {"signatures":[{"label":"print(value, sep)",
                 "parameters":[{"label":[6,11]},{"label":[13,16]}]}],
                 "activeSignature":0,"activeParameter":1}
                """.trimIndent()
            )
        )
        assertEquals("print(value, sep)", offsetForm?.get("label"))
        assertEquals(13, offsetForm?.get("activeStart"))
        assertEquals(16, offsetForm?.get("activeEnd"))

        val stringForm = LspResults.signature(
            LspJson.parse(
                """
                {"signatures":[{"label":"join(sep, items)",
                 "parameters":[{"label":"sep"},{"label":"items"}]}],
                 "activeSignature":0,"activeParameter":1}
                """.trimIndent()
            )
        )
        assertEquals(10, stringForm?.get("activeStart"))
        assertEquals(15, stringForm?.get("activeEnd"))
        assertNull(LspResults.signature(null))
        assertNull(LspResults.signature(LspJson.parse("""{"signatures":[]}""")))
    }

    @Test
    fun definitionTargetHandlesLocationAndLinkForms() {
        val location = LspResults.definitionTarget(
            LspJson.parse(
                """[{"uri":"file:///p/lib.py","range":
                   {"start":{"line":9,"character":4},
                    "end":{"line":9,"character":10}}}]"""
            )
        )
        assertEquals("file:///p/lib.py", location?.uri)
        assertEquals(9, location?.line)
        assertEquals(4, location?.character)

        val link = LspResults.definitionTarget(
            LspJson.parse(
                """[{"targetUri":"file:///p/lib.ts",
                   "targetRange":{"start":{"line":0,"character":0},
                    "end":{"line":3,"character":1}},
                   "targetSelectionRange":{"start":{"line":1,"character":9},
                    "end":{"line":1,"character":13}}}]"""
            )
        )
        assertEquals(1, link?.line)
        assertEquals(9, link?.character)
        assertNull(LspResults.definitionTarget(null))
        assertNull(LspResults.definitionTarget(LspJson.parse("[]")))
    }
}
