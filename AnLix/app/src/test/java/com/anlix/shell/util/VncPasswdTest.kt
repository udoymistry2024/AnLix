package com.anlix.shell.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VncPasswdTest {

    @Test
    fun encodeProducesEightBytes() {
        assertEquals(8, VncPasswd.encode("Ab3dEf7h").size)
        assertEquals(8, VncPasswd.encode("short").size)
        assertEquals(8, VncPasswd.encode("muchlongerthan8chars").size)
    }

    @Test
    fun encodeIsDeterministicAndPasswordSensitive() {
        val a = VncPasswd.encode("Ab3dEf7h")
        val b = VncPasswd.encode("Ab3dEf7h")
        val c = VncPasswd.encode("Ab3dEf7i")
        assertEquals(a.toList(), b.toList())
        assertFalse(a.contentEquals(c))
        // Truncation: characters past 8 do not change the file.
        assertEquals(
            VncPasswd.encode("Ab3dEf7h").toList(),
            VncPasswd.encode("Ab3dEf7hEXTRA").toList()
        )
    }

    @Test
    fun stripAnsiRemovesColourCodes() {
        val raw = "\u001B[1;36m┌─[AnLix]\u001B[0m Starting\r"
        assertEquals("┌─[AnLix] Starting", VncPasswd.stripAnsi(raw))
        assertEquals("[1;36m plain", VncPasswd.stripAnsi("[1;36m plain"))
    }
}
