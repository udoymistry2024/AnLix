package com.anlix.shell.data

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserHistorySanitizeTest {

    @Test
    fun jupyterTokenIsStripped() {
        assertEquals(
            "http://127.0.0.1:8888/lab",
            BrowserHistoryDbHelper.sanitizeUrl("http://127.0.0.1:8888/lab?token=abc123")
        )
    }

    @Test
    fun harmlessParamsSurvive() {
        assertEquals(
            "https://example.com/search?q=kotlin&page=2",
            BrowserHistoryDbHelper.sanitizeUrl(
                "https://example.com/search?q=kotlin&api_key=secret&page=2"
            )
        )
    }

    @Test
    fun fragmentCredentialsAreStrippedAnchorsKept() {
        assertEquals(
            "https://example.com/callback",
            BrowserHistoryDbHelper.sanitizeUrl(
                "https://example.com/callback#access_token=xyz&token_type=bearer"
            )
        )
        assertEquals(
            "https://example.com/docs#install",
            BrowserHistoryDbHelper.sanitizeUrl("https://example.com/docs#install")
        )
    }

    @Test
    fun plainUrlUnchanged() {
        assertEquals(
            "https://example.com/",
            BrowserHistoryDbHelper.sanitizeUrl("https://example.com/")
        )
    }
}
