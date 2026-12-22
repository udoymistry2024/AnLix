package com.anlix.shell.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopMenuPolicyTest {

    @Test
    fun `desktop menu item hidden before desktop package is installed`() {
        assertFalse(DesktopMenuPolicy.shouldShowDesktopMenuItem(desktopInstalled = false))
    }

    @Test
    fun `desktop menu item shown after desktop package is installed`() {
        assertTrue(DesktopMenuPolicy.shouldShowDesktopMenuItem(desktopInstalled = true))
    }
}
