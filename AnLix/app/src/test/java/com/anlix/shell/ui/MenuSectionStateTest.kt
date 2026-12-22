package com.anlix.shell.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Build 19: collapsible IDE menu sections + dialog/cursor-handle guards. */
class MenuSectionStateTest {

    @Before fun reset() = MenuSectionState.clear()

    @Test fun defaultsToCollapsed() {
        assertFalse(MenuSectionState.isExpanded("Code IDE/Edit", default = false))
        assertTrue(MenuSectionState.isExpanded("Code IDE/Edit", default = true))
    }

    @Test fun toggleRemembersState() {
        assertTrue(MenuSectionState.toggle("Code IDE/View", default = false))
        assertTrue(MenuSectionState.isExpanded("Code IDE/View", default = false))
        assertFalse(MenuSectionState.toggle("Code IDE/View", default = false))
        assertFalse(MenuSectionState.isExpanded("Code IDE/View", default = true))
    }

    @Test fun sectionsAreIndependent() {
        MenuSectionState.setExpanded("Code IDE/Project", true)
        assertTrue(MenuSectionState.isExpanded("Code IDE/Project", default = false))
        assertFalse(MenuSectionState.isExpanded("Code IDE/Session", default = false))
        // Same section title in a different menu does not leak.
        assertFalse(MenuSectionState.isExpanded("Other/Project", default = false))
    }

    private fun sourceFile(relative: String): File =
        listOf(File("src/main/$relative"), File("app/src/main/$relative"))
            .first { it.isFile }

    @Test fun ideHasNoStockAlertDialog() {
        val ide = sourceFile("java/com/anlix/shell/ui/CodeIdeActivity.kt").readText()
        assertFalse(
            "IDE popups must use the shared CustomDialog, not AlertDialog",
            ide.contains("AlertDialog.Builder")
        )
        assertTrue(ide.contains("MenuHelper.Item.Section"))
        assertTrue(ide.contains("maxHeightFraction"))
    }

    @Test fun editorHasCursorHandleAndFocusSafeActionBar() {
        val html = sourceFile("assets/editor/index.html").readText()
        assertTrue(html.contains("id=\"cursor-handle\""))
        assertTrue(html.contains("isDraggingCursor"))
        assertTrue(html.contains("bindActionButton('btn-select-all'"))
        // The touch path must preventDefault so Ace keeps focus/keyboard.
        assertTrue(html.contains("lastTouchAt"))
        assertEquals(
            "each action button bound exactly once",
            4, Regex("bindActionButton\\('btn-").findAll(html).count()
        )
    }

    @Test fun cursorHandleDragIsRelativeNotAbsolute() {
        val html = sourceFile("assets/editor/index.html").readText()
        // Regression: absolute finger mapping (clientY - lineHeight - 8)
        // put a low grab on the teardrop into the next screen row, and
        // Ace clamped the last line to its end — dragging left flew the
        // cursor right. Drag must apply finger movement to the anchor.
        assertFalse(html.contains("touch.clientY - lineHeight - 8"))
        assertFalse(html.contains("touch.clientY - lineHeight;"))
        assertTrue(html.contains("function dragTargetPoint"))
        assertTrue(html.contains("state.anchorX + (touch.clientX - state.startTouchX)"))
        assertTrue(html.contains("state.anchorY + (touch.clientY - state.startTouchY)"))
        // The dragged touch is tracked by identifier (second finger must
        // not hijack the drag).
        assertTrue(html.contains(".identifier === dragState.touchId"))
    }
}
