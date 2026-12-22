package com.anlix.shell.terminal

/**
 * SGR (DECSET 1006) mouse-report encoding for terminal taps.
 *
 * Pure and Android-free so the byte sequences are unit-testable. Only the
 * left button press/release pair is produced: a single tap in a full-screen
 * app (vim, htop, tmux) that asked for mouse tracking. Drag/wheel reporting
 * is deliberately not synthesised — scroll gestures keep their existing
 * alternate-scroll / scrollback behaviour, and long-press still selects text.
 */
object TerminalMouse {

    /** CSI < 0 ; col ; row M  (button 0 = left, M = press). 1-based cells. */
    fun sgrPress(col: Int, row: Int): String = encode(col, row, pressed = true)

    /** CSI < 0 ; col ; row m  (m = release). */
    fun sgrRelease(col: Int, row: Int): String = encode(col, row, pressed = false)

    private fun encode(col: Int, row: Int, pressed: Boolean): String {
        val c = col.coerceAtLeast(1)
        val r = row.coerceAtLeast(1)
        return "\u001B[<0;$c;$r${if (pressed) 'M' else 'm'}"
    }

    /**
     * True when a tap should be reported to the guest instead of treated as
     * a local gesture: alternate buffer (full-screen app), the app enabled
     * mouse tracking (1000/1002/1003) with SGR encoding (1006), and the user
     * has not turned tap reporting off in Settings. Without SGR the legacy
     * X10 encoding cannot address large terminals, so taps stay local.
     */
    fun shouldReportTap(
        isAlternateBuffer: Boolean,
        mouseTrackingMode: Int,
        sgrMouseMode: Boolean,
        userEnabled: Boolean
    ): Boolean = userEnabled && isAlternateBuffer && mouseTrackingMode != 0 && sgrMouseMode

    /** Converts a pixel position to a 1-based cell, clamped to the grid. */
    fun cellFor(x: Float, y: Float, charWidth: Float, charHeight: Float, cols: Int, rows: Int): Pair<Int, Int>? {
        if (charWidth <= 0f || charHeight <= 0f || cols <= 0 || rows <= 0) return null
        val col = (x / charWidth).toInt().coerceIn(0, cols - 1) + 1
        val row = (y / charHeight).toInt().coerceIn(0, rows - 1) + 1
        return col to row
    }
}
