package com.anlix.shell.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    private fun release(version: String) = UpdateChecker.ReleaseInfo(
        version = version,
        tag = "v$version",
        name = null,
        notesSummary = "",
        pageUrl = UpdateChecker.RELEASES_PAGE,
        apkUrl = null
    )

    // ── Version comparison ──────────────────────────────────────────────

    @Test
    fun `newer patch minor and major are detected`() {
        assertTrue(UpdateChecker.isNewer("1.0.1", "1.0.0"))
        assertTrue(UpdateChecker.isNewer("1.1.0", "1.0.9"))
        assertTrue(UpdateChecker.isNewer("2.0.0", "1.9.9"))
        assertTrue(UpdateChecker.isNewer("v1.0.1", "1.0.0"))
    }

    @Test
    fun `same or older version is not an update`() {
        assertFalse(UpdateChecker.isNewer("1.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isNewer("v1.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isNewer("1.0", "1.0.0"))
        assertFalse(UpdateChecker.isNewer("0.9.9", "1.0.0"))
        assertFalse(UpdateChecker.isNewer("1.0.0", "1.0.1"))
    }

    @Test
    fun `unparseable remote version never prompts`() {
        assertFalse(UpdateChecker.isNewer(null, "1.0.0"))
        assertFalse(UpdateChecker.isNewer("", "1.0.0"))
        assertFalse(UpdateChecker.isNewer("latest", "1.0.0"))
        assertNull(UpdateChecker.normaliseVersion("release-one"))
        assertEquals("1.2.3", UpdateChecker.normaliseVersion("v1.2.3-beta"))
    }

    // ── Skip memory ─────────────────────────────────────────────────────

    @Test
    fun `skipped version stays silent but the next one prompts`() {
        assertFalse(UpdateChecker.shouldPrompt(release("1.0.1"), "1.0.0", "1.0.1"))
        assertFalse(UpdateChecker.shouldPrompt(release("1.0.1"), "1.0.0", "v1.0.1"))
        assertTrue(UpdateChecker.shouldPrompt(release("1.0.2"), "1.0.0", "1.0.1"))
        assertTrue(UpdateChecker.shouldPrompt(release("1.0.1"), "1.0.0", null))
        assertFalse(UpdateChecker.shouldPrompt(null, "1.0.0", null))
        assertFalse(UpdateChecker.shouldPrompt(release("1.0.0"), "1.0.0", null))
    }

    // ── Daily throttle ──────────────────────────────────────────────────

    @Test
    fun `automatic check runs at most once a day`() {
        val now = 1_700_000_000_000L
        assertTrue(UpdateChecker.shouldCheckNow(0L, now))
        assertFalse(UpdateChecker.shouldCheckNow(now - 60_000L, now))
        assertFalse(
            UpdateChecker.shouldCheckNow(now - UpdateChecker.CHECK_INTERVAL_MS + 1, now)
        )
        assertTrue(
            UpdateChecker.shouldCheckNow(now - UpdateChecker.CHECK_INTERVAL_MS, now)
        )
        // Clock moved backwards: do not get stuck never checking.
        assertTrue(UpdateChecker.shouldCheckNow(now + 60_000L, now))
    }

    // ── GitHub payload parsing ──────────────────────────────────────────

    private val sampleJson = """
        {
          "url": "https://api.github.com/repos/udoymistry2024/AnLix/releases/1",
          "html_url": "https://github.com/udoymistry2024/AnLix/releases/tag/v1.0.1",
          "id": 1,
          "author": {"login": "udoymistry2024", "html_url": "https://github.com/udoymistry2024"},
          "tag_name": "v1.0.1",
          "target_commitish": "main",
          "name": "AnLix 1.0.1",
          "draft": false,
          "body": "## What's new\n- Faster **terminal** start\n- Bug fixes",
          "assets": [
            {"name": "notes.txt",
             "browser_download_url": "https://github.com/udoymistry2024/AnLix/releases/download/v1.0.1/notes.txt"},
            {"name": "AnLix_v1.0.1.apk",
             "browser_download_url": "https://github.com/udoymistry2024/AnLix/releases/download/v1.0.1/AnLix_v1.0.1.apk"}
          ]
        }
    """.trimIndent()

    @Test
    fun `release json parses version notes page and apk asset`() {
        val info = UpdateChecker.parseReleaseJson(sampleJson)!!
        assertEquals("1.0.1", info.version)
        assertEquals("v1.0.1", info.tag)
        assertEquals("AnLix 1.0.1", info.name)
        assertEquals(
            "https://github.com/udoymistry2024/AnLix/releases/tag/v1.0.1",
            info.pageUrl
        )
        assertEquals(
            "https://github.com/udoymistry2024/AnLix/releases/download/v1.0.1/AnLix_v1.0.1.apk",
            info.apkUrl
        )
        assertEquals(info.apkUrl, info.updateUrl)
        assertTrue(info.notesSummary.contains("What's new"))
        assertTrue(info.notesSummary.contains("Faster terminal start"))
        assertFalse(info.notesSummary.contains("**"))
    }

    @Test
    fun `release without apk asset falls back to the release page`() {
        val json = """{"tag_name":"v2.0.0","html_url":"https://github.com/x/y/releases/tag/v2.0.0","name":null,"body":null,"assets":[]}"""
        val info = UpdateChecker.parseReleaseJson(json)!!
        assertEquals("2.0.0", info.version)
        assertNull(info.apkUrl)
        assertEquals(info.pageUrl, info.updateUrl)
        assertEquals("", info.notesSummary)
    }

    @Test
    fun `garbage or empty payload means no update, never a crash`() {
        assertNull(UpdateChecker.parseReleaseJson(null))
        assertNull(UpdateChecker.parseReleaseJson(""))
        assertNull(UpdateChecker.parseReleaseJson("not json at all"))
        assertNull(UpdateChecker.parseReleaseJson("""{"message":"Not Found"}"""))
        assertNull(UpdateChecker.parseReleaseJson("""{"tag_name":"nightly"}"""))
    }
}
