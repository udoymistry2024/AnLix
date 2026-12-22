package com.anlix.shell.device.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Stk500FlasherTest {

    private class FakeOptiboot : SerialTransport {
        private val outbox = ArrayDeque<Byte>()
        val commands = mutableListOf<ByteArray>()
        val pages = mutableListOf<ByteArray>()
        val loadAddresses = mutableListOf<Int>()

        override fun write(bytes: ByteArray) {
            commands.add(bytes.copyOf())
            when (bytes[0].toInt() and 0xFF) {
                0x55 -> loadAddresses.add(
                    (bytes[1].toInt() and 0xFF) or ((bytes[2].toInt() and 0xFF) shl 8)
                )
                0x64 -> pages.add(bytes.copyOfRange(4, 4 + Stk500Flasher.PAGE_SIZE))
            }
            outbox.addLast(Stk500Flasher.STK_INSYNC.toByte())
            outbox.addLast(Stk500Flasher.STK_OK.toByte())
        }

        override fun read(timeoutMs: Int): ByteArray {
            if (outbox.isEmpty()) return ByteArray(0)
            return ByteArray(outbox.size) { outbox.removeFirst() }
        }

        override fun setModemLines(dtr: Boolean, rts: Boolean) {}
        override fun setBaud(baud: Int) {}
        override fun flushInput() { outbox.clear() }
        override fun sleep(ms: Long) {}
    }

    @Test
    fun flashWritesPagesAtWordAddresses() {
        val board = FakeOptiboot()
        val flasher = Stk500Flasher(board)
        val image = ByteArray(300) { (it % 256).toByte() }
        flasher.flash(image)
        assertEquals(3, board.pages.size) // ceil(300/128)
        assertEquals(listOf(0, 64, 128), board.loadAddresses) // word addresses
        val written = board.pages.fold(ByteArray(0)) { acc, b -> acc + b }
        assertArrayEquals(image, written.copyOf(image.size))
        assertTrue(
            written.copyOfRange(image.size, written.size).all { it == 0xFF.toByte() }
        )
        // Enter + leave programming mode wrap the page writes.
        assertEquals(0x50, board.commands[1][0].toInt() and 0xFF)
        assertEquals(0x51, board.commands.last()[0].toInt() and 0xFF)
    }

    @Test
    fun oversizedImageIsRefused() {
        val flasher = Stk500Flasher(FakeOptiboot())
        try {
            flasher.flash(ByteArray(Stk500Flasher.MAX_IMAGE + 1))
            fail("expected size refusal")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Optiboot"))
        }
    }

    private fun hexRecord(address: Int, type: Int, data: ByteArray): String {
        val record = byteArrayOf(
            data.size.toByte(),
            ((address shr 8) and 0xFF).toByte(),
            (address and 0xFF).toByte(),
            type.toByte()
        ) + data
        var sum = 0
        for (b in record) sum += b.toInt() and 0xFF
        val checksum = (-sum) and 0xFF
        return ":" + (record + checksum.toByte()).joinToString("") {
            "%02X".format(it.toInt() and 0xFF)
        }
    }

    @Test
    fun intelHexParsesDataGapsAndExtendedAddress() {
        val text = listOf(
            hexRecord(0, 4, byteArrayOf(0, 0)),
            hexRecord(0x0000, 0, byteArrayOf(1, 2, 3, 4)),
            hexRecord(0x0008, 0, byteArrayOf(9, 10)),
            hexRecord(0, 1, ByteArray(0))
        ).joinToString("\n")
        val image = IntelHex.parse(text)
        assertEquals(10, image.size)
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 9, 10),
            image
        )
        assertTrue(IntelHex.looksLikeHex(text.toByteArray()))
    }

    @Test
    fun intelHexRejectsCorruptChecksum() {
        val good = hexRecord(0, 0, byteArrayOf(1, 2, 3, 4))
        val corrupt = good.dropLast(2) + "00"
        try {
            IntelHex.parse(corrupt)
            fail("expected checksum failure")
        } catch (e: IntelHex.HexException) {
            assertTrue(e.message!!.contains("checksum"))
        }
    }

    @Test
    fun intelHexRejectsNonZeroStartAddress() {
        val text = listOf(
            hexRecord(0x7E00, 0, byteArrayOf(1, 2)),
            hexRecord(0, 1, ByteArray(0))
        ).joinToString("\n")
        try {
            IntelHex.parse(text)
            org.junit.Assert.fail("expected HexException for non-zero start")
        } catch (expected: IntelHex.HexException) {
            // refused instead of silently rebasing to address 0
        }
    }
}
