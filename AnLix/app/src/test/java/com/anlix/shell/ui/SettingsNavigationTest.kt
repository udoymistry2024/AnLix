package com.anlix.shell.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression tests for the dead "Connect your Muse — guide" click
 * (2026-12-21, build 5 phone test): a nested PreferenceScreen does
 * nothing on tap unless the host activity implements
 * OnPreferenceStartScreenCallback and opens the screen itself.
 */
class SettingsNavigationTest {

    private fun mainFile(relative: String): File {
        val candidates = listOf(
            File("src/main/$relative"),
            File("app/src/main/$relative")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("main source not found: $relative")
    }

    @Test fun settingsHostHandlesNestedPreferenceScreens() {
        val activity = mainFile(
            "java/com/anlix/shell/ui/SettingsActivity.kt"
        ).readText()
        assertTrue(
            "SettingsActivity must implement OnPreferenceStartScreenCallback",
            activity.contains("OnPreferenceStartScreenCallback")
        )
        assertTrue(
            "callback must open the tapped screen via ARG_PREFERENCE_ROOT",
            activity.contains("ARG_PREFERENCE_ROOT")
        )
        assertTrue(
            "guide page must be on the back stack so Back returns to Settings",
            activity.contains("addToBackStack")
        )
    }

    @Test fun bridgeSectionOrderToggleFirstGuideLast() {
        val xml = mainFile("res/xml/preferences.xml").readText()
        val order = listOf(
            "pref_claude_bridge\"",           // toggle, main button on top
            "pref_claude_bridge_status",
            "pref_claude_bridge_copy",
            "pref_claude_bridge_keys",
            "pref_claude_bridge_add_key",
            "pref_claude_bridge_warning",     // safety warning
            "pref_claude_bridge_guide_screen" // guide at the very bottom
        ).map { key ->
            val index = xml.indexOf(key)
            assertTrue("missing preference key: $key", index >= 0)
            index
        }
        assertTrue(
            "Muse Bridge order must be toggle, status/options, safety, guide",
            order == order.sorted()
        )
    }
}
