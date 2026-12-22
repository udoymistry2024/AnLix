package com.anlix.shell.terminal

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Stateful UTF-8 decoder that survives chunk boundaries.
 *
 * PTY reads split multibyte characters (Bangla, CJK, emoji) across separate
 * 4 KB chunks routinely. Decoding each chunk independently with
 * `String(bytes, UTF_8)` turns those characters into U+FFFD; a CharsetDecoder
 * keeps the incomplete trailing bytes buffered until the next chunk arrives.
 */
class TerminalUtf8Decoder {

    private val decoder: CharsetDecoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)

    // CharsetDecoder does not retain unconsumed bytes itself; an incomplete
    // sequence at the end of a chunk is left in the input buffer, so we carry
    // those bytes into the next decode call.
    private var pending = ByteArray(0)

    fun decode(data: ByteArray, length: Int = data.size): String {
        if (length <= 0) return ""
        val buffer = if (pending.isEmpty()) {
            ByteBuffer.wrap(data, 0, length)
        } else {
            val combined = ByteArray(pending.size + length)
            System.arraycopy(pending, 0, combined, 0, pending.size)
            System.arraycopy(data, 0, combined, pending.size, length)
            ByteBuffer.wrap(combined)
        }
        val out = CharBuffer.allocate(buffer.remaining() + 2)
        decoder.decode(buffer, out, false)
        out.flip()
        pending = if (buffer.hasRemaining()) {
            val leftover = ByteArray(buffer.remaining())
            buffer.get(leftover)
            leftover
        } else {
            ByteArray(0)
        }
        return out.toString()
    }

    fun reset() {
        pending = ByteArray(0)
        decoder.reset()
    }
}
