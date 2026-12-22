package com.anlix.shell.device.usb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

class EspFlasherTest {

    /**
     * A fake ESP ROM bootloader speaking SLIP: answers sync, register
     * reads (ESP32 magic), SPI attach/params, flash begin/data/end and
     * MD5 over the bytes it actually received.
     */
    private class FakeRom(
        private val magic: Int = 0x00F01D83,
        private val answerSync: Boolean = true,
        private val corruptMd5: Boolean = false
    ) : SerialTransport {
        private val decoder = Slip.Decoder()
        private val outbox = ArrayDeque<Byte>()
        val modemHistory = mutableListOf<Pair<Boolean, Boolean>>()
        val receivedBlocks = mutableListOf<ByteArray>()
        val checksums = mutableListOf<Int>()
        var flashBeginOffset: Int = -1
        var baudChanges = mutableListOf<Int>()

        override fun write(bytes: ByteArray) {
            for (frame in decoder.feed(bytes)) handle(frame)
        }

        private fun handle(frame: ByteArray) {
            if (frame.size < 8) return
            val opcode = frame[1].toInt() and 0xFF
            val checksum = le32(frame, 4)
            val data = frame.copyOfRange(8, frame.size)
            when (opcode) {
                EspFlasher.OP_SYNC -> if (answerSync) reply(opcode, 0, status())
                EspFlasher.OP_READ_REG -> reply(opcode, magic, status())
                EspFlasher.OP_SPI_ATTACH, EspFlasher.OP_SPI_SET_PARAMS ->
                    reply(opcode, 0, status())
                EspFlasher.OP_FLASH_BEGIN -> {
                    flashBeginOffset = le32(data, 12)
                    receivedBlocks.clear()
                    reply(opcode, 0, status())
                }
                EspFlasher.OP_FLASH_DATA -> {
                    checksums.add(checksum)
                    receivedBlocks.add(data.copyOfRange(16, data.size))
                    reply(opcode, 0, status())
                }
                EspFlasher.OP_FLASH_MD5 -> {
                    val size = le32(data, 4)
                    val image = receivedBlocks.fold(ByteArray(0)) { acc, b -> acc + b }
                        .copyOf(size)
                    val md5 = MessageDigest.getInstance("MD5").digest(image)
                    if (corruptMd5) md5[0] = (md5[0] + 1).toByte()
                    reply(opcode, 0, md5 + status())
                }
                EspFlasher.OP_FLASH_END -> reply(opcode, 0, status())
                EspFlasher.OP_CHANGE_BAUD -> baudChanges.add(le32(data, 0))
                else -> reply(opcode, 0, byteArrayOf(1, 0x05))
            }
        }

        private fun status() = byteArrayOf(0, 0)

        private fun reply(opcode: Int, value: Int, data: ByteArray) {
            val packet = ByteArray(8 + data.size)
            packet[0] = 0x01
            packet[1] = opcode.toByte()
            packet[2] = (data.size and 0xFF).toByte()
            packet[3] = ((data.size shr 8) and 0xFF).toByte()
            le32Bytes(value).copyInto(packet, 4)
            data.copyInto(packet, 8)
            for (b in Slip.encode(packet)) outbox.addLast(b)
        }

        override fun read(timeoutMs: Int): ByteArray {
            if (outbox.isEmpty()) return ByteArray(0)
            return ByteArray(outbox.size) { outbox.removeFirst() }
        }

        override fun setModemLines(dtr: Boolean, rts: Boolean) {
            modemHistory.add(dtr to rts)
        }

        override fun setBaud(baud: Int) {}
        override fun flushInput() { outbox.clear() }
        override fun sleep(ms: Long) {}

        private fun le32(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)

        private fun le32Bytes(value: Int): ByteArray = byteArrayOf(
            (value and 0xFF).toByte(), ((value shr 8) and 0xFF).toByte(),
            ((value shr 16) and 0xFF).toByte(), ((value shr 24) and 0xFF).toByte()
        )
    }

    @Test
    fun slipRoundTripsEscapedBytes() {
        val payload = byteArrayOf(0x00, 0xC0.toByte(), 0xDB.toByte(), 0x55, 0xC0.toByte())
        val frames = Slip.Decoder().feed(Slip.encode(payload))
        assertEquals(1, frames.size)
        assertArrayEquals(payload, frames[0])
        // Boot-log noise outside frames is dropped, split frames reassemble.
        val decoder = Slip.Decoder()
        val encoded = Slip.encode(payload)
        assertTrue(decoder.feed("ets Jun  8 2016\r\n".toByteArray()).isEmpty())
        assertTrue(decoder.feed(encoded.copyOfRange(0, 3)).isEmpty())
        assertEquals(1, decoder.feed(encoded.copyOfRange(3, encoded.size)).size)
    }

    @Test
    fun syncUsesAutoResetSequence() {
        val rom = FakeRom()
        val flasher = EspFlasher(rom)
        assertTrue(flasher.sync())
        // Classic reset: RTS asserted (EN low), then DTR asserted (GPIO0 low)
        // with RTS released, then both released.
        assertEquals(
            listOf(false to true, true to false, false to false),
            rom.modemHistory.take(3)
        )
    }

    @Test
    fun syncFailsCleanlyWhenBoardNeverAnswers() {
        val flasher = EspFlasher(FakeRom(answerSync = false))
        assertFalse(flasher.sync(attempts = 2))
    }

    @Test
    fun fullFlashWritesBlocksWithChecksumAndVerifiesMd5() {
        val rom = FakeRom()
        val logs = mutableListOf<String>()
        val flasher = EspFlasher(rom) { logs.add(it) }
        assertTrue(flasher.sync())
        assertEquals(null, flasher.verifyChip(EspChip.ESP32))
        val image = ByteArray(2500) { (it * 7 % 251).toByte() }
        flasher.flash(EspChip.ESP32, listOf(FlashImage(0x10000, image, "app.bin")))
        flasher.finish(reboot = true)

        assertEquals(0x10000, rom.flashBeginOffset)
        assertEquals(3, rom.receivedBlocks.size) // ceil(2500/1024)
        val written = rom.receivedBlocks.fold(ByteArray(0)) { acc, b -> acc + b }
        assertArrayEquals(image, written.copyOf(image.size))
        // Padding beyond the image is erased-flash 0xFF.
        assertTrue(written.copyOfRange(image.size, written.size).all { it == 0xFF.toByte() })
        // Each block checksum is XOR of block bytes seeded 0xEF.
        rom.receivedBlocks.forEachIndexed { index, block ->
            var expected = 0xEF
            for (b in block) expected = expected xor (b.toInt() and 0xFF)
            assertEquals(expected, rom.checksums[index])
        }
        assertTrue(logs.any { it.contains("MD5 verified") })
    }

    @Test
    fun md5MismatchIsAFailureNotASuccess() {
        val rom = FakeRom(corruptMd5 = true)
        val flasher = EspFlasher(rom)
        assertTrue(flasher.sync())
        try {
            flasher.flash(
                EspChip.ESP32,
                listOf(FlashImage(0x0, ByteArray(100) { 1 }, "merged.bin"))
            )
            fail("expected MD5 mismatch to throw")
        } catch (e: FlashException) {
            assertTrue(e.message!!.contains("MD5 mismatch"))
        }
    }

    @Test
    fun wrongChipMagicRefuses() {
        val rom = FakeRom(magic = 0x00000009) // ESP32-S3
        val flasher = EspFlasher(rom)
        assertTrue(flasher.sync())
        val note = flasher.verifyChip(EspChip.ESP32)
        assertTrue(note!!, note.contains("esp32s3"))
        assertEquals(null, flasher.verifyChip(EspChip.ESP32_S3))
    }

    @Test
    fun unalignedOffsetIsRejectedBeforeWriting() {
        val flasher = EspFlasher(FakeRom())
        try {
            flasher.flash(
                EspChip.ESP32,
                listOf(FlashImage(0x1234, ByteArray(10), "app.bin"))
            )
            fail("expected alignment rejection")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("4K-aligned"))
        }
    }

    @Test
    fun esp8266SkipsSpiAttachButFlashes() {
        val rom = FakeRom()
        val flasher = EspFlasher(rom)
        assertTrue(flasher.sync())
        flasher.flash(
            EspChip.ESP8266,
            listOf(FlashImage(0x0, ByteArray(2048) { 0x5A }, "firmware.bin"))
        )
        assertEquals(2, rom.receivedBlocks.size)
    }

    @Test
    fun chipNamesParse() {
        assertEquals(EspChip.ESP32, EspChip.parse("esp32"))
        assertEquals(EspChip.ESP32_S3, EspChip.parse("esp32-s3"))
        assertEquals(EspChip.ESP8266, EspChip.parse("esp8266"))
        assertEquals(null, EspChip.parse("stm32"))
    }

    @Test
    fun flashRefusesImageRunningPastFlashSize() {
        val flasher = EspFlasher(FakeRom())
        try {
            flasher.flash(
                EspChip.ESP32,
                listOf(FlashImage(0x3FF000, ByteArray(0x2000), "app.bin")),
                flashSizeBytes = 4 * 1024 * 1024
            )
            org.junit.Assert.fail("expected refusal past flash size")
        } catch (expected: IllegalArgumentException) {
            // refused before touching the ROM
        }
    }

    @Test
    fun flashRefusesOverlappingImages() {
        val flasher = EspFlasher(FakeRom())
        try {
            flasher.flash(
                EspChip.ESP32,
                listOf(
                    FlashImage(0x10000, ByteArray(0x8000), "app.bin"),
                    FlashImage(0x12000, ByteArray(0x1000), "other.bin")
                ),
                flashSizeBytes = 4 * 1024 * 1024
            )
            org.junit.Assert.fail("expected refusal of overlapping images")
        } catch (expected: IllegalArgumentException) {
            // refused before touching the ROM
        }
    }
}
