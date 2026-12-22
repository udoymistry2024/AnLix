package com.anlix.shell.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AnLixLogTest {

    private val epochDay = 1_730_000_000_000L

    @Test
    fun lineIsStampedLevelledAndTagged() {
        val expectedTime = synchronized(SimpleDateFormat("HH:mm:ss.SSS", Locale.US)) {
            SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(epochDay))
        }
        val line = AnLixLog.line("setup", "WARN", "rootfs slow", now = epochDay)
        assertTrue(line, line.startsWith(expectedTime))
        assertTrue(line, line.endsWith(" [WARN] setup: rootfs slow"))
    }

    @Test
    fun newlinesCannotForgeExtraLogRecords() {
        val line = AnLixLog.line(
            "bridge",
            "INFO",
            "one\ntwo\rthree",
            now = epochDay
        )
        assertFalse(line, line.contains('\n'))
        assertFalse(line, line.contains('\r'))
        assertTrue(line, line.endsWith(" [INFO] bridge: one two three"))
    }

    @Test
    fun runawayMessagesAreTruncatedInsteadOfFillingTheFile() {
        val line = AnLixLog.line("apt", "ERROR", "x".repeat(5_000), now = epochDay)
        val payload = line.substringAfter("apt: ")
        assertEquals(500, payload.length)
    }
}
