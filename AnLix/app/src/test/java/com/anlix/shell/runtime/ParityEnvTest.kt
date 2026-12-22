package com.anlix.shell.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParityEnvTest {

    @Test
    fun phoneTimezoneBecomesAValidGuestZone() {
        assertEquals("Asia/Dhaka", ParityEnv.timezoneId("Asia/Dhaka"))
        assertEquals("Asia/Dhaka", ParityEnv.zoneinfoPath("Asia/Dhaka")
            .removePrefix(ParityEnv.ZONEINFO_ROOT + "/"))
        assertEquals("America/Argentina/Buenos_Aires", ParityEnv.timezoneId(" America/Argentina/Buenos_Aires "))
    }

    @Test
    fun traversalAndJunkFallBackToUtc() {
        for (raw in listOf(
            "../etc/passwd",
            "Asia/../../etc",
            "Asia/Dhaka/; rm -rf /",
            "",
            "   ",
            "UTC",
            null
        )) {
            assertEquals(ParityEnv.FALLBACK_TIMEZONE, ParityEnv.timezoneId(raw))
        }
    }

    @Test
    fun timezoneFileContentEndsWithNewline() {
        assertEquals("Asia/Dhaka\n", ParityEnv.timezoneFileContent("Asia/Dhaka"))
        assertEquals("Etc/UTC\n", ParityEnv.timezoneFileContent("../bogus"))
    }

    @Test
    fun guestEnvCarriesTimezoneAndRuntimeDir() {
        val env = ParityEnv.guestEnv(
            timezoneId = "Asia/Dhaka", cols = 120, rows = 40,
            sessionId = "s1", workingDir = "/home/ubuntu", mode = "proot"
        ).toMap()
        assertEquals("Asia/Dhaka", env["TZ"])
        assertEquals("Asia/Dhaka", env["ANLIX_TZ"])
        assertEquals("anlix", env["HOSTNAME"])
        assertEquals(ParityEnv.XDG_RUNTIME_DIR, env["XDG_RUNTIME_DIR"])
        assertEquals("120", env["COLUMNS"])
        assertEquals("s1", env["ANLIX_SESSION"])
    }

    @Test
    fun editorAndPagerAreOnlyExportedWhenTheyExist() {
        val withoutEditor = ParityEnv.guestEnv(
            "UTC", 80, 24, "s", "/home/ubuntu", "proot"
        ).toMap()
        assertFalse(withoutEditor.containsKey("EDITOR"))
        assertFalse(withoutEditor.containsKey("PAGER"))

        val withEditor = ParityEnv.guestEnv(
            "UTC", 80, 24, "s", "/home/ubuntu", "proot",
            editor = "/usr/bin/nano", pager = "/usr/bin/less"
        ).toMap()
        assertEquals("/usr/bin/nano", withEditor["EDITOR"])
        assertEquals("/usr/bin/less", withEditor["PAGER"])
    }

    @Test
    fun firstExistingKeepsCandidateOrder() {
        assertEquals(
            "/usr/bin/vim.tiny",
            ParityEnv.firstExisting(ParityEnv.EDITOR_CANDIDATES) { it != "/usr/bin/nano" }
        )
        assertNull(ParityEnv.firstExisting(ParityEnv.EDITOR_CANDIDATES) { false })
    }

    @Test
    fun envArgsAreShellQuotedOnlyWhenNeeded() {
        assertEquals("/home/ubuntu", ParityEnv.quoteValue("/home/ubuntu"))
        assertEquals("'/sdcard/My Photos'", ParityEnv.quoteValue("/sdcard/My Photos"))
        assertEquals("''\\'''", ParityEnv.quoteValue("'"))
    }

    @Test
    fun chrootEnvFormIsSpaceSeparated() {
        val sh = ParityEnv.guestEnvForSh(
            "Asia/Dhaka", 80, 24, "s", "/home/ubuntu", "chroot"
        )
        assertTrue(sh.contains("TZ=Asia/Dhaka"))
        assertTrue(sh.contains("ANLIX_MODE=chroot"))
    }

    @Test
    fun guestPathNeverDoubleSlashes() {
        assertEquals(
            "/data/x/ubuntu-rootfs/etc/localtime",
            ParityEnv.guestPath("/data/x/ubuntu-rootfs/", "/etc/localtime")
        )
    }
}
