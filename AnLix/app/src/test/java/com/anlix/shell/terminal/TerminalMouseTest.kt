package com.anlix.shell.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalMouseTest {

    @Test
    fun sgrPressAndReleaseEncoding() {
        assertEquals("\u001B[<0;1;1M", TerminalMouse.sgrPress(1, 1))
        assertEquals("\u001B[<0;1;1m", TerminalMouse.sgrRelease(1, 1))
        assertEquals("\u001B[<0;80;24M", TerminalMouse.sgrPress(80, 24))
        assertEquals("\u001B[<0;80;24m", TerminalMouse.sgrRelease(80, 24))
        // Out-of-range cells clamp to the first cell instead of emitting 0.
        assertEquals("\u001B[<0;1;1M", TerminalMouse.sgrPress(0, -3))
    }

    @Test
    fun reportOnlyInAlternateBufferWithSgrMouseMode() {
        assertTrue(TerminalMouse.shouldReportTap(true, 1000, true, true))
        assertTrue(TerminalMouse.shouldReportTap(true, 1002, true, true))
        assertTrue(TerminalMouse.shouldReportTap(true, 1003, true, true))
        // Normal buffer: tap stays a local gesture (keyboard/selection).
        assertFalse(TerminalMouse.shouldReportTap(false, 1000, true, true))
        // App did not ask for mouse tracking.
        assertFalse(TerminalMouse.shouldReportTap(true, 0, true, true))
        // No SGR encoding: legacy X10 cannot address big terminals.
        assertFalse(TerminalMouse.shouldReportTap(true, 1000, false, true))
        // User turned it off in Settings.
        assertFalse(TerminalMouse.shouldReportTap(true, 1000, true, false))
    }

    @Test
    fun cellForClampsToGrid() {
        assertEquals(1 to 1, TerminalMouse.cellFor(0f, 0f, 10f, 20f, 80, 24))
        assertEquals(6 to 3, TerminalMouse.cellFor(55f, 45f, 10f, 20f, 80, 24))
        assertEquals(80 to 24, TerminalMouse.cellFor(99999f, 99999f, 10f, 20f, 80, 24))
        assertNull(TerminalMouse.cellFor(10f, 10f, 0f, 20f, 80, 24))
    }

    @Test
    fun bufferTracksMouseModesFromDecset() {
        val buffer = TerminalBuffer(cols = 80, rows = 24)
        buffer.processOutput("\u001B[?1049h\u001B[?1000h\u001B[?1006h".toByteArray())
        assertTrue(buffer.isAlternateBuffer)
        assertEquals(1000, buffer.mouseTrackingMode)
        assertTrue(buffer.sgrMouseMode)
        buffer.processOutput("\u001B[?1006l\u001B[?1000l\u001B[?1049l".toByteArray())
        assertFalse(buffer.isAlternateBuffer)
        assertEquals(0, buffer.mouseTrackingMode)
        assertFalse(buffer.sgrMouseMode)
    }
}
