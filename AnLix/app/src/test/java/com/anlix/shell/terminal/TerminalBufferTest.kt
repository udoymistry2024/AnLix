package com.anlix.shell.terminal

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

    @Test
    fun `resize inside alternate buffer then exit does not crash`() {
        val buffer = TerminalBuffer(cols = 20, rows = 5)
        buffer.processOutput("main".toByteArray(Charsets.UTF_8))
        buffer.processOutput("\u001B[?1049h".toByteArray(Charsets.UTF_8))
        buffer.processOutput("alt".toByteArray(Charsets.UTF_8))
        buffer.resize(10, 3)
        buffer.processOutput("\u001B[?1049l".toByteArray(Charsets.UTF_8))
        assertEquals(10, buffer.cols)
        assertEquals(3, buffer.rows)
        assertEquals(10, buffer.screen[0].size)
        assertEquals("main", String(buffer.screen[0], 0, 4))
        // Writing after exit must stay in bounds.
        buffer.processOutput("\r\nmore text here".toByteArray(Charsets.UTF_8))
    }

    @Test
    fun `resize clamps cursor column`() {
        val buffer = TerminalBuffer(cols = 20, rows = 4)
        buffer.processOutput("0123456789abcdef".toByteArray(Charsets.UTF_8))
        buffer.resize(8, 4)
        assertTrue(buffer.cursorCol < 8)
        buffer.processOutput("\u001B[2P\u001B[2@".toByteArray(Charsets.UTF_8))
    }

    @Test
    fun `private CSI prefix does not change attributes`() {
        val buffer = TerminalBuffer(cols = 20, rows = 4)
        buffer.processOutput("\u001B[>4;2mX".toByteArray(Charsets.UTF_8))
        assertEquals(0, buffer.attributes[0][0])
    }

    @Test
    fun `unterminated CSI does not swallow following text forever`() {
        val buffer = TerminalBuffer(cols = 20, rows = 4)
        val junk = "\u001B[" + "1;".repeat(600)
        buffer.processOutput(junk.toByteArray(Charsets.UTF_8))
        buffer.processOutput("hello".toByteArray(Charsets.UTF_8))
        assertTrue(String(buffer.screen[0]).contains("hello"))
    }

    @Test
    fun `DCS payload is consumed not printed`() {
        val buffer = TerminalBuffer(cols = 20, rows = 4)
        buffer.processOutput("\u001BPzpayload\u001B\\ok".toByteArray(Charsets.UTF_8))
        assertEquals("ok", String(buffer.screen[0], 0, 2))
    }

    @Test
    fun `DECSTBM homes cursor`() {
        val buffer = TerminalBuffer(cols = 20, rows = 6)
        buffer.processOutput("\u001B[4;6r".toByteArray(Charsets.UTF_8))
        assertEquals(0, buffer.cursorRow)
        assertEquals(0, buffer.cursorCol)
        assertEquals(3, buffer.scrollTop)
        assertEquals(5, buffer.scrollBottom)
    }

    @Test
    fun `delete chars keeps combining marks of shifted cells`() {
        val buffer = TerminalBuffer(cols = 10, rows = 3)
        // a b e+acute ; cursor home, delete 1 char -> b e+acute
        buffer.processOutput("abe\u0301\r\u001B[P".toByteArray(Charsets.UTF_8))
        assertEquals('b', buffer.screen[0][0])
        assertEquals('e', buffer.screen[0][1])
        assertEquals("\u0301", buffer.combining[0][1])
    }

    @Test
    fun `width one supplementary character occupies one cell`() {
        val buffer = TerminalBuffer(cols = 10, rows = 3)
        // U+1D518 MATHEMATICAL FRAKTUR CAPITAL U (width 1, supplementary)
        buffer.processOutput("\uD835\uDD18x".toByteArray(Charsets.UTF_8))
        assertEquals(2, buffer.cursorCol)
        assertEquals('x', buffer.screen[0][1])
        assertTrue(Character.isHighSurrogate(buffer.screen[0][0]))
        assertEquals("\uDD18", buffer.combining[0][0])
    }

    @Test
    fun `response callback is not invoked under the buffer lock`() {
        val buffer = TerminalBuffer(cols = 20, rows = 4)
        var reentered = false
        buffer.onResponse = {
            // Would deadlock / block onDraw if delivered under the lock in
            // the real PTY-write path; here it must simply be safe to call
            // back into the buffer.
            buffer.processOutput("y".toByteArray(Charsets.UTF_8))
            reentered = true
        }
        buffer.processOutput("\u001B[6n".toByteArray(Charsets.UTF_8))
        assertTrue(reentered)
    }

    @Test
    fun `mouse and focus modes are tracked`() {
        val buffer = TerminalBuffer(cols = 20, rows = 4)
        buffer.processOutput("\u001B[?1002;1006;1004h".toByteArray(Charsets.UTF_8))
        assertEquals(1002, buffer.mouseTrackingMode)
        assertTrue(buffer.sgrMouseMode)
        assertTrue(buffer.focusReportingMode)
        buffer.processOutput("\u001B[?1002;1006;1004l".toByteArray(Charsets.UTF_8))
        assertEquals(0, buffer.mouseTrackingMode)
        assertTrue(!buffer.sgrMouseMode)
        assertTrue(!buffer.focusReportingMode)
    }
}
