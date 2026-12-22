package com.anlix.shell.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DialogSizingTest {

    // ---- card width -------------------------------------------------------

    @Test
    fun `phone portrait keeps 24dp margins each side`() {
        assertEquals(360 - 48, DialogSizing.widthDp(360))
        assertEquals(412 - 48, DialogSizing.widthDp(412))
    }

    @Test
    fun `wide landscape and tablet widths are capped`() {
        assertEquals(DialogSizing.MAX_WIDTH_DP, DialogSizing.widthDp(800))
        assertEquals(DialogSizing.MAX_WIDTH_DP, DialogSizing.widthDp(1280))
    }

    @Test
    fun `very small screens use narrower margins and never overflow`() {
        assertEquals(320 - 32, DialogSizing.widthDp(320))
        assertTrue(DialogSizing.widthDp(280) <= 280)
    }

    @Test
    fun `tinier than the floor still never overflows`() {
        assertTrue(DialogSizing.widthDp(200) <= 200)
        assertTrue(DialogSizing.widthDp(180) <= 180)
    }

    // ---- scrollable body height ------------------------------------------

    @Test
    fun `body cap leaves room for title and one button row`() {
        val cap = DialogSizing.bodyMaxHeightDp(
            screenHeightDp = 800, hasIcon = false, hasTitle = true, buttonRows = 1
        )
        // Whole card: cap + reserved chrome must fit the display.
        assertTrue(cap in 400..700)
    }

    @Test
    fun `short landscape display still fits title buttons and some body`() {
        val cap = DialogSizing.bodyMaxHeightDp(
            screenHeightDp = 360, hasIcon = true, hasTitle = true, buttonRows = 1
        )
        assertTrue(cap >= 96)
        // cap + edge margins + padding + icon + title + buttons <= screen
        assertTrue(cap + 32 + 44 + 58 + 30 + 60 <= 360)
    }

    @Test
    fun `stacked buttons reserve more height than one row`() {
        val oneRow = DialogSizing.bodyMaxHeightDp(800, hasIcon = false, hasTitle = true, buttonRows = 1)
        val stacked = DialogSizing.bodyMaxHeightDp(800, hasIcon = false, hasTitle = true, buttonRows = 3)
        assertTrue(stacked < oneRow)
    }

    @Test
    fun `no buttons reserves no button height`() {
        val withButtons = DialogSizing.bodyMaxHeightDp(800, hasIcon = false, hasTitle = true, buttonRows = 1)
        val without = DialogSizing.bodyMaxHeightDp(800, hasIcon = false, hasTitle = true, buttonRows = 0)
        assertTrue(without > withButtons)
    }

    // ---- button stacking ---------------------------------------------------

    @Test
    fun `short cancel and confirm labels share a row`() {
        assertFalse(DialogSizing.shouldStackButtons(listOf("Cancel", "Add"), 360))
        assertFalse(DialogSizing.shouldStackButtons(listOf("Close", "Rescan"), 360))
    }

    @Test
    fun `three long labels stack instead of clipping`() {
        assertTrue(
            DialogSizing.shouldStackButtons(
                listOf("Copy Install Script", "Copy Error Log", "Close"), 364
            )
        )
    }

    @Test
    fun `long labels stack on a narrow phone but fit a wide card`() {
        val labels = listOf("Keep Installing", "Cancel Install")
        assertTrue(DialogSizing.shouldStackButtons(labels, 288))
        assertFalse(DialogSizing.shouldStackButtons(labels, 400))
    }

    @Test
    fun `a single button never stacks`() {
        assertFalse(DialogSizing.shouldStackButtons(listOf("Grant storage access"), 288))
        assertFalse(DialogSizing.shouldStackButtons(emptyList(), 288))
    }
}
