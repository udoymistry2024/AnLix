package com.anlix.shell.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalKeyboardPolicyTest {

    @Test
    fun tapInMouseReportingTuiReportsClickAndOpensKeyboard() {
        // Regression: OpenCode (alternate screen + mouse tracking) moved its
        // prompt cursor on tap but the soft keyboard never opened, because
        // the mouse-click path returned without showing it.
        val decision = TerminalKeyboardPolicy.singleTap(
            isSelecting = false,
            mouseReportingActive = true
        )
        assertFalse(decision.clearSelection)
        assertTrue(decision.reportMouseClick)
        assertEquals(TerminalKeyboardPolicy.ShowMode.EXPLICIT, decision.showMode)
    }

    @Test
    fun tapInPlainShellOpensKeyboardExplicitly() {
        // Explicit, not implicit: after the user dismisses the keyboard
        // with Back, an implicit show is ignored, so a tap must ask harder.
        val decision = TerminalKeyboardPolicy.singleTap(
            isSelecting = false,
            mouseReportingActive = false
        )
        assertFalse(decision.clearSelection)
        assertFalse(decision.reportMouseClick)
        assertEquals(TerminalKeyboardPolicy.ShowMode.EXPLICIT, decision.showMode)
    }

    @Test
    fun tapWhileSelectingOnlyClearsSelection() {
        for (mouseReporting in listOf(true, false)) {
            val decision = TerminalKeyboardPolicy.singleTap(
                isSelecting = true,
                mouseReportingActive = mouseReporting
            )
            assertTrue(decision.clearSelection)
            assertFalse(decision.reportMouseClick)
            assertEquals(TerminalKeyboardPolicy.ShowMode.NONE, decision.showMode)
        }
    }

    @Test
    fun focusGainIsImplicitUnlessSuppressedForResume() {
        assertEquals(
            TerminalKeyboardPolicy.ShowMode.IMPLICIT,
            TerminalKeyboardPolicy.onFocusGained(suppressImplicitShow = false)
        )
        assertEquals(
            TerminalKeyboardPolicy.ShowMode.NONE,
            TerminalKeyboardPolicy.onFocusGained(suppressImplicitShow = true)
        )
    }

    @Test
    fun resumeNeverShowsKeyboardOnItsOwn() {
        assertEquals(
            TerminalKeyboardPolicy.ShowMode.NONE,
            TerminalKeyboardPolicy.onResume()
        )
    }
}
