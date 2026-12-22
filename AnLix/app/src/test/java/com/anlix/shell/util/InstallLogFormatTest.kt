package com.anlix.shell.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The failure reason has to survive the trip from a painted installer log to the Downloads
 * screen, so the cleaner is tested against the shapes pip actually produces.
 */
class InstallLogFormatTest {

    private val esc = "\u001B"

    @Test
    fun `repainted bar frames are dropped and real lines survive`() {
        val log = "Collecting ai-edge-litert\r\n" +
            "  Downloading ai_edge_litert-2.3.0-cp312-cp312-manylinux_2_27_aarch64.whl (45.5 MB)\r\n" +
            "$esc[2K     $esc[90m━━━━━━━━━━━━━━━━━━━━$esc[0m $esc[32m45.5/45.5 MB$esc[0m $esc[31m2.7 MB/s$esc[0m eta $esc[36m0:00:12$esc[0m\r\n" +
            "$esc[2K     $esc[90m━━━━$esc[0m $esc[32m1.1/45.5 MB$esc[0m $esc[31m1.9 MB/s$esc[0m eta $esc[36m0:00:24$esc[0m\r" +
            "$esc[?25herror: externally-managed-environment\r\n" +
            "× This environment is externally managed\r\n"
        assertEquals(
            listOf(
                "Collecting ai-edge-litert",
                "Downloading ai_edge_litert-2.3.0-cp312-cp312-manylinux_2_27_aarch64.whl (45.5 MB)",
                "error: externally-managed-environment",
                "× This environment is externally managed"
            ),
            InstallLogFormat.lines(log)
        )
    }

    @Test
    fun `carriage returns split the way the terminal painted them`() {
        val log = "Unpacking nmap\r\n\r#####------     | 5%\r##########----    | 50%\rSetting up nmap (7.94)\r\n"
        assertEquals(
            listOf("Unpacking nmap", "Setting up nmap (7.94)"),
            InstallLogFormat.lines(log)
        )
    }

    @Test
    fun `colour codes never reach the copied log`() {
        val log = "$esc[1;31mERROR: npm error code ERR! 404 Not Found$esc[0m\n"
        val text = InstallLogFormat.text(log)
        assertEquals("ERROR: npm error code ERR! 404 Not Found", text)
        assertFalse(text.contains(esc))
    }

    @Test
    fun `a bare counter fragment is noise, not a reason`() {
        assertEquals("", InstallLogFormat.text("14.4/14.4 MB\n2.7\n     ━━━━━ 45%  \n"))
    }

    @Test
    fun `preview keeps the head and the error at the end`() {
        val filler = (1..400).joinToString("\n") {
            "Requirement already satisfied: package-$it in /usr/lib/python3/dist-packages"
        }
        val log = "Collecting torch\nstart marker\n$filler\nERROR: could not build wheel for torch"
        val preview = InstallLogFormat.preview(log, maxChars = 300)
        assertTrue(preview, preview.startsWith("Collecting torch"))
        assertTrue(preview, preview.endsWith("ERROR: could not build wheel for torch"))
        assertTrue(preview, preview.contains("characters omitted"))
        assertTrue(preview, preview.contains("start marker"))
    }

    @Test
    fun `preview tolerates out of range bounds`() {
        val log = "x".repeat(500)
        assertEquals("", InstallLogFormat.preview(log, maxChars = 0))
        assertEquals("", InstallLogFormat.preview(log, maxChars = -5))
        assertTrue(InstallLogFormat.preview(log, maxChars = 100, headChars = 500).isNotEmpty())
        assertTrue(InstallLogFormat.preview(log, maxChars = 100, headChars = -1).isNotEmpty())
    }

    @Test
    fun `a short log is shown whole`() {
        val log = "E: Unable to locate package foo"
        assertEquals(log, InstallLogFormat.preview(log, maxChars = 4000))
    }
}
