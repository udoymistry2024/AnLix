package com.mobilelinux.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalBufferTest {

    @Test
    fun `split utf8 output keeps characters intact`() {
        val buffer = TerminalBuffer(cols = 20, rows = 4)
        val text = "Привет"
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            buffer.processOutput(byteArrayOf(byte))
        }
        assertEquals(text, String(buffer.screen[0], 0, text.length))
        assertEquals(text.length, buffer.cursorCol)
    }

    @Test
    fun `cjk character occupies two cells`() {
        val buffer = TerminalBuffer(cols = 10, rows = 3)
        buffer.processOutput("中文".toByteArray(Charsets.UTF_8))
        assertEquals('中', buffer.screen[0][0])
        assertEquals(TerminalBuffer.WIDE_CONTINUATION, buffer.screen[0][1])
        assertEquals('文', buffer.screen[0][2])
        assertEquals(TerminalBuffer.WIDE_CONTINUATION, buffer.screen[0][3])
        assertEquals(4, buffer.cursorCol)
    }

    @Test
    fun `emoji is stored as a surrogate pair across two cells`() {
        val buffer = TerminalBuffer(cols = 10, rows = 3)
        buffer.processOutput("\uD83D\uDE80".toByteArray(Charsets.UTF_8))
        assertTrue(Character.isHighSurrogate(buffer.screen[0][0]))
        assertTrue(Character.isLowSurrogate(buffer.screen[0][1]))
        assertEquals(2, buffer.cursorCol)
    }

    @Test
    fun `combining mark attaches to previous cell`() {
        val buffer = TerminalBuffer(cols = 10, rows = 3)
        buffer.processOutput("e\u0301".toByteArray(Charsets.UTF_8))
        assertEquals('e', buffer.screen[0][0])
        assertEquals("\u0301", buffer.combining[0][0])
        assertEquals(1, buffer.cursorCol)
    }

    @Test
    fun `bengali vowel sign does not consume a cell`() {
        val buffer = TerminalBuffer(cols = 10, rows = 3)
        buffer.processOutput("কি".toByteArray(Charsets.UTF_8))
        assertEquals('ক', buffer.screen[0][0])
        assertTrue(buffer.combining[0][0].orEmpty().contains('\u09BF'))
        assertEquals(1, buffer.cursorCol)
    }

    @Test
    fun `wide character wraps when only one cell remains`() {
        val buffer = TerminalBuffer(cols = 4, rows = 3)
        buffer.processOutput("abc中".toByteArray(Charsets.UTF_8))
        assertEquals('中', buffer.screen[1][0])
        assertEquals(TerminalBuffer.WIDE_CONTINUATION, buffer.screen[1][1])
        assertEquals(1, buffer.cursorRow)
        assertEquals(2, buffer.cursorCol)
    }

    @Test
    fun `clearing a line removes combining marks too`() {
        val buffer = TerminalBuffer(cols = 10, rows = 3)
        buffer.processOutput("e\u0301".toByteArray(Charsets.UTF_8))
        assertNotEquals(0, buffer.combining[0].size)
        buffer.processOutput("\r\u001B[K".toByteArray(Charsets.UTF_8))
        assertTrue(buffer.combining[0].isEmpty())
    }

    @Test
    fun `scrollback stores wide continuation cells`() {
        val buffer = TerminalBuffer(cols = 6, rows = 2)
        buffer.processOutput("一二\r\n三\r\n四".toByteArray(Charsets.UTF_8))
        assertTrue(buffer.history.isNotEmpty())
        val line = buffer.history.first()
        val wideIndex = line.chars.indexOfFirst { it != ' ' && it != TerminalBuffer.WIDE_CONTINUATION }
        assertTrue(wideIndex >= 0)
        if (wideIndex + 1 < line.chars.size) {
            assertEquals(TerminalBuffer.WIDE_CONTINUATION, line.chars[wideIndex + 1])
        }
    }
}
