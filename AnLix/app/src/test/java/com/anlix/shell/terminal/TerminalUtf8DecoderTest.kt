package com.anlix.shell.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalUtf8DecoderTest {

    @Test
    fun `multibyte characters split at every byte boundary are preserved`() {
        val text = "Привет мир"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val decoder = TerminalUtf8Decoder()
        val out = StringBuilder()
        for (byte in bytes) {
            out.append(decoder.decode(byteArrayOf(byte)))
        }
        assertEquals(text, out.toString())
    }

    @Test
    fun `emoji split in the middle decodes once`() {
        val emoji = "\uD83D\uDE80"
        val bytes = emoji.toByteArray(Charsets.UTF_8)
        assertEquals(4, bytes.size)

        val decoder = TerminalUtf8Decoder()
        assertEquals("", decoder.decode(bytes.copyOfRange(0, 2)))
        assertEquals(emoji, decoder.decode(bytes.copyOfRange(2, 4)))
    }

    @Test
    fun `bengali text split per byte is preserved`() {
        val text = "হ্যালো"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val decoder = TerminalUtf8Decoder()
        val out = StringBuilder()
        for (byte in bytes) {
            out.append(decoder.decode(byteArrayOf(byte)))
        }
        assertEquals(text, out.toString())
    }

    @Test
    fun `malformed sequence is replaced without dropping following text`() {
        val decoder = TerminalUtf8Decoder()
        val out = decoder.decode(byteArrayOf(0x41, 0xC3.toByte(), 0x28, 0x42))
        assertTrue(out.startsWith("A"))
        assertTrue(out.endsWith("(B"))
        assertTrue(out.contains('\uFFFD'))
    }

    @Test
    fun `reset discards buffered partial sequence`() {
        val decoder = TerminalUtf8Decoder()
        val emojiBytes = "\uD83D\uDE80".toByteArray(Charsets.UTF_8)
        assertEquals("", decoder.decode(emojiBytes.copyOfRange(0, 2)))
        decoder.reset()
        assertEquals("A", decoder.decode("A".toByteArray(Charsets.UTF_8)))
    }
}
