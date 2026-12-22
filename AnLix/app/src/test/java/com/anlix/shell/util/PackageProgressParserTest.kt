package com.anlix.shell.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageProgressParserTest {

    @Test
    fun `dpkg progress is parsed and capped before completion`() {
        val parser = PackageProgressParser("curl")
        assertEquals(45, parser.parseLine("Progress: [ 45%]").percent)
        assertEquals(95, parser.parseLine("Progress: [100%]").percent)
    }

    @Test
    fun `final success line reaches hundred percent`() {
        val parser = PackageProgressParser("curl")
        parser.parseLine("Progress: [ 50%]")
        parser.parseLine("Setting up curl (8.5.0-2) ...")
        // pip's per-step line must not claim 100% mid multi-step install.
        val step = parser.parseLine("Successfully installed curl-8.5.0")
        assertEquals(92, step.percent)
        val result = parser.parseLine("[AnLix] ✓ Successfully installed curl!")
        assertEquals(100, result.percent)
        assertEquals("Installation complete", result.stage)
    }

    @Test
    fun `stages move forward monotonically`() {
        val parser = PackageProgressParser("python3-pip")
        val download = parser.parseLine("Get:1 http://ports.ubuntu.com python3-pip_24.0_all.deb [1.2 MB]")
        assertTrue(download.percent >= 35)
        val progress = parser.parseLine("Progress: [ 10%]")
        assertTrue(progress.percent >= download.percent)
    }

    @Test
    fun `ansi escapes are stripped before matching`() {
        val parser = PackageProgressParser("git")
        val result = parser.parseLine("\u001B[32mProgress: [ 50%]\u001B[0m")
        assertEquals(50, result.percent)
    }

    @Test
    fun `uninstall line merely mentioning conda is not 85 percent`() {
        val parser = PackageProgressParser("nano")
        val result = parser.parseUninstallLine("Checking conda environment list")
        assertTrue(result.percent < 85)
    }

    @Test
    fun `uninstall stages complete at hundred`() {
        val parser = PackageProgressParser("nano")
        assertEquals(25, parser.parseUninstallLine("Purging configuration files...").percent)
        val done = parser.parseUninstallLine("Successfully uninstalled")
        assertEquals(100, done.percent)
        assertEquals("Uninstallation complete", done.stage)
    }
}
