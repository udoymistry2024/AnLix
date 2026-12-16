package com.mobilelinux.util

import org.junit.Assert.assertEquals
import org.junit.Test

class TimeFormatTest {

    private val now = 1_700_000_000_000L
    private fun ago(minutes: Long) = now - minutes * 60_000L

    @Test
    fun `null timestamp reads as just now`() {
        assertEquals("just now", TimeFormat.relativeTime(null, now))
    }

    @Test
    fun `anything under a minute reads as just now`() {
        assertEquals("just now", TimeFormat.relativeTime(now, now))
        assertEquals("just now", TimeFormat.relativeTime(now - 59_000L, now))
    }

    @Test
    fun `a timestamp in the future does not go negative`() {
        assertEquals("just now", TimeFormat.relativeTime(now + 600_000L, now))
    }

    @Test
    fun `minutes roll over to hours at sixty`() {
        assertEquals("1m ago", TimeFormat.relativeTime(ago(1), now))
        assertEquals("59m ago", TimeFormat.relativeTime(ago(59), now))
        assertEquals("1h ago", TimeFormat.relativeTime(ago(60), now))
        assertEquals("23h ago", TimeFormat.relativeTime(ago(23 * 60), now))
    }

    @Test
    fun `hours roll over to days at one thousand four hundred forty minutes`() {
        assertEquals("1d ago", TimeFormat.relativeTime(ago(1440), now))
        assertEquals("3d ago", TimeFormat.relativeTime(ago(3 * 1440), now))
    }
}
