package com.anlix.shell.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DevBrowserGuardsTest {

    @Test
    fun tabCountBadgeCapsAtNinetyNinePlus() {
        assertEquals("0", DevBrowserGuards.formatTabCount(0))
        assertEquals("1", DevBrowserGuards.formatTabCount(1))
        assertEquals("9", DevBrowserGuards.formatTabCount(9))
        assertEquals("99", DevBrowserGuards.formatTabCount(99))
        assertEquals("99+", DevBrowserGuards.formatTabCount(100))
        assertEquals("99+", DevBrowserGuards.formatTabCount(1000))
    }

    @Test
    fun onlyJupyterOriginIsTrustedWithClipboard() {
        assertTrue(DevBrowserGuards.isJupyterOrigin("http", "127.0.0.1", 8888))
        assertTrue(DevBrowserGuards.isJupyterOrigin("http", "localhost", 8888))
        // Other loopback dev servers get no clipboard access.
        assertFalse(DevBrowserGuards.isJupyterOrigin("http", "127.0.0.1", 5173))
        assertFalse(DevBrowserGuards.isJupyterOrigin("http", "localhost", -1))
        // Remote sites never, even on port 8888.
        assertFalse(DevBrowserGuards.isJupyterOrigin("https", "example.com", 8888))
        assertFalse(DevBrowserGuards.isJupyterOrigin("file", null, -1))
        assertFalse(DevBrowserGuards.isJupyterOrigin(null, "127.0.0.1", 8888))
    }

    @Test
    fun onlyHttpDownloadsAreAllowed() {
        assertTrue(DevBrowserGuards.isDownloadableScheme("https://example.com/a.zip"))
        assertTrue(DevBrowserGuards.isDownloadableScheme("http://127.0.0.1:8000/a.zip"))
        assertFalse(DevBrowserGuards.isDownloadableScheme("file:///sdcard/secret"))
        assertFalse(DevBrowserGuards.isDownloadableScheme("content://com.android/file"))
        assertFalse(DevBrowserGuards.isDownloadableScheme("data:text/plain;base64,AAAA"))
        assertFalse(DevBrowserGuards.isDownloadableScheme("blob:https://example.com/id"))
        assertFalse(DevBrowserGuards.isDownloadableScheme(null))
        assertFalse(DevBrowserGuards.isDownloadableScheme(""))
    }

    @Test
    fun downloadFileNameCannotTraverse() {
        assertEquals("passwd", DevBrowserGuards.sanitizeDownloadFileName("../../etc/passwd"))
        assertEquals("evil.sh", DevBrowserGuards.sanitizeDownloadFileName("..\\..\\evil.sh"))
        assertEquals("hidden", DevBrowserGuards.sanitizeDownloadFileName(".hidden"))
        assertEquals("download", DevBrowserGuards.sanitizeDownloadFileName(".."))
        assertEquals("download", DevBrowserGuards.sanitizeDownloadFileName(null))
        assertEquals("download", DevBrowserGuards.sanitizeDownloadFileName("  "))
        assertEquals("my file (1).pdf", DevBrowserGuards.sanitizeDownloadFileName("my file (1).pdf"))
        assertEquals("a_b_c.txt", DevBrowserGuards.sanitizeDownloadFileName("a:b*c.txt"))
    }

    @Test
    fun downloadFileNameLengthCappedKeepingExtension() {
        val long = "a".repeat(300) + ".zip"
        val sanitized = DevBrowserGuards.sanitizeDownloadFileName(long)
        assertEquals(180, sanitized.length)
        assertTrue(sanitized.endsWith(".zip"))
    }

    @Test
    fun searchSuggestionsNeverLeakLocalInput() {
        assertTrue(DevBrowserGuards.shouldFetchSearchSuggestions("kotlin coroutines"))
        assertFalse(DevBrowserGuards.shouldFetchSearchSuggestions("localhost:8888/lab"))
        assertFalse(DevBrowserGuards.shouldFetchSearchSuggestions("http://127.0.0.1:3000"))
        assertFalse(DevBrowserGuards.shouldFetchSearchSuggestions("file:///sdcard/x.html"))
        assertFalse(DevBrowserGuards.shouldFetchSearchSuggestions("127.0.0.1:8888/lab?token=abc"))
        assertFalse(DevBrowserGuards.shouldFetchSearchSuggestions(""))
    }

    @Test
    fun parsesGoogleSuggestionPayload() {
        val body = "[\"kot\",[\"kotlin\",\"kotak bank\",\"kotor\u0027s\"],[],{}]"
        assertEquals(
            listOf("kotlin", "kotak bank", "kotor's"),
            DevBrowserGuards.parseSearchSuggestions(body)
        )
        assertEquals(emptyList<String>(), DevBrowserGuards.parseSearchSuggestions("garbage"))
        assertEquals(emptyList<String>(), DevBrowserGuards.parseSearchSuggestions("[\"x\",[]]"))
    }

    @Test
    fun mergeSuggestionsDropsHistoryAndQueryDuplicates() {
        assertEquals(
            listOf("Kotlin Tutorial"),
            DevBrowserGuards.mergeSuggestions(
                listOf("Kotlin"),
                listOf("kotlin", "Kotlin Tutorial", "kot"),
                "kot"
            )
        )
    }
}
