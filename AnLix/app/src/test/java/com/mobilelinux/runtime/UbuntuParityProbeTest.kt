package com.mobilelinux.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UbuntuParityProbeTest {

    private fun output(vararg passed: String) = UbuntuParityProbe.CHECKS.joinToString("\n") { check ->
        val prefix = if (check.label in passed) UbuntuParityProbe.PASS_PREFIX
        else UbuntuParityProbe.FAIL_PREFIX
        prefix + check.label
    }

    @Test
    fun scriptChecksEveryBindAndTool() {
        val script = UbuntuParityProbe.script()
        listOf("/sys/devices", "/storage", "/mnt", "/run/user/1000", "/usr/bin/nano", "/usr/bin/gpg")
            .forEach { assertTrue("missing probe for $it", script.contains(it)) }
        assertTrue(script, script.startsWith("set -u"))
    }

    @Test
    fun onlyPrefixedLinesAreCounted() {
        val noisy = "bash: cannot set terminal process group\n" +
            UbuntuParityProbe.PASS_PREFIX + "nano available\n" +
            UbuntuParityProbe.FAIL_PREFIX + "git available\n" +
            "ANLIXCHK|WEIRD|ignored\n" +
            "echo ANLIXCHK|PASS|not a real line\n"
        val results = UbuntuParityProbe.parse(noisy)
        assertEquals(2, results.size)
        assertEquals("nano available", results[0].label)
        assertTrue(results[0].passed)
        assertEquals("git available", results[1].label)
        assertFalse(results[1].passed)
    }

    @Test
    fun summarizeCountsAgainstTheFullCheckList() {
        val all = UbuntuParityProbe.CHECKS.map { it.label }.toTypedArray()
        assertEquals("${all.size}/${all.size} checks passed", UbuntuParityProbe.summarize(output(*all)))
        assertTrue(UbuntuParityProbe.isHealthy(output(*all)))

        val partial = output("/sys is visible", "nano available")
        assertEquals("2/${all.size} checks passed", UbuntuParityProbe.summarize(partial))
        assertFalse(UbuntuParityProbe.isHealthy(partial))
    }

    @Test
    fun emptyOutputIsNotHealthy() {
        assertEquals("No result", UbuntuParityProbe.summarize(""))
        assertFalse(UbuntuParityProbe.isHealthy(""))
        assertTrue(UbuntuParityProbe.failedChecks("").isEmpty())
    }

    @Test
    fun failedChecksNameWhatTheBootstrapMustRepair() {
        val failed = UbuntuParityProbe.failedChecks(
            output("hostname is anlix")
        )
        assertTrue(failed.contains("anlix bridge installed"))
        assertFalse(failed.contains("hostname is anlix"))
    }
}
