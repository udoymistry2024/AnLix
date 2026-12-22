package com.anlix.shell.device.usb

/**
 * Intel HEX parsing + STK500v1 flashing for classic Arduino boards
 * (Uno/Nano/Pro Mini, ATmega328P/168 with the Optiboot bootloader) — the
 * ArduinoDroid-style path, merged as a terminal transport rather than a
 * separate flash app.
 *
 * Scope, honestly: STK500v1 only. Arduino Mega 2560 speaks STK500v2 and
 * Leonardo/Micro use the Caterina (AVR109) bootloader; both are refused
 * with a plain message instead of a half-working attempt. Raw .bin is
 * accepted too (flashed at address 0), which is what arduino-cli produces
 * alongside the .hex.
 */
object IntelHex {

    class HexException(message: String) : Exception(message)

    /**
     * Parse Intel HEX into a contiguous image starting at the lowest
     * address present. Gaps fill with 0xFF (erased flash). Every record
     * checksum is verified; a corrupt file fails here, not on the board.
     */
    fun parse(text: String, maxBytes: Int = 512 * 1024): ByteArray {
        val bytes = sortedMapOf<Int, Byte>()
        var baseAddress = 0
        var sawEof = false
        var lineNo = 0
        for (rawLine in text.lineSequence()) {
            lineNo++
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (!line.startsWith(":")) {
                throw HexException("line $lineNo: not an Intel HEX record")
            }
            val hex = line.substring(1)
            if (hex.length % 2 != 0 || hex.length < 10) {
                throw HexException("line $lineNo: malformed record length")
            }
            val record = ByteArray(hex.length / 2) { i ->
                val v = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16)
                    ?: throw HexException("line $lineNo: non-hex characters")
                v.toByte()
            }
            var sum = 0
            for (b in record) sum += b.toInt() and 0xFF
            if (sum and 0xFF != 0) {
                throw HexException("line $lineNo: checksum mismatch — file is corrupt")
            }
            val count = record[0].toInt() and 0xFF
            if (record.size != count + 5) {
                throw HexException("line $lineNo: byte count does not match record")
            }
            val address = ((record[1].toInt() and 0xFF) shl 8) or (record[2].toInt() and 0xFF)
            when (val type = record[3].toInt() and 0xFF) {
                0x00 -> { // data
                    for (i in 0 until count) {
                        bytes[baseAddress + address + i] = record[4 + i]
                    }
                    if (bytes.size > maxBytes) {
                        throw HexException("image exceeds $maxBytes bytes")
                    }
                }
                0x01 -> sawEof = true
                0x02 -> { // extended segment address
                    if (count != 2) throw HexException("line $lineNo: bad segment record")
                    baseAddress = (((record[4].toInt() and 0xFF) shl 8) or
                        (record[5].toInt() and 0xFF)) shl 4
                }
                0x04 -> { // extended linear address
                    if (count != 2) throw HexException("line $lineNo: bad linear-address record")
                    baseAddress = (((record[4].toInt() and 0xFF) shl 8) or
                        (record[5].toInt() and 0xFF)) shl 16
                }
                0x03, 0x05 -> Unit // start address: irrelevant for flashing
                else -> throw HexException("line $lineNo: unknown record type $type")
            }
            if (sawEof) break
        }
        if (bytes.isEmpty()) throw HexException("no data records in HEX file")
        val start = bytes.keys.first()
        if (start != 0) {
            // Flashing rebases to address 0; a HEX that starts elsewhere
            // (e.g. a bootloader image) would land in the wrong place.
            throw HexException(
                "image starts at 0x${start.toString(16)}, not 0; only sketch " +
                    "images linked at address 0 can be flashed to Uno/Nano"
            )
        }
        val end = bytes.keys.last()
        if (end - start + 1 > maxBytes) throw HexException("image span exceeds $maxBytes bytes")
        val image = ByteArray(end - start + 1) { 0xFF.toByte() }
        for ((addr, value) in bytes) image[addr - start] = value
        return image
    }

    fun looksLikeHex(bytes: ByteArray): Boolean {
        val head = bytes.take(64).toByteArray().toString(Charsets.US_ASCII).trimStart()
        return head.startsWith(":")
    }
}

class Stk500Flasher(
    private val transport: SerialTransport,
    private val log: (String) -> Unit = {}
) {
    companion object {
        const val STK_OK = 0x10
        const val STK_INSYNC = 0x14
        const val CRC_EOP = 0x20
        const val PAGE_SIZE = 128 // ATmega328P/168 Optiboot page
        const val MAX_IMAGE = 30 * 1024 // 32K flash minus Optiboot
    }

    /** DTR pulse: the Arduino auto-reset capacitor turns this into a reset. */
    fun resetBoard() {
        transport.setModemLines(dtr = false, rts = false)
        transport.sleep(50)
        transport.setModemLines(dtr = true, rts = true)
        transport.sleep(50)
        transport.flushInput()
    }

    fun sync(attempts: Int = 10): Boolean {
        resetBoard()
        repeat(attempts) {
            try {
                transport.write(byteArrayOf(0x30, CRC_EOP.toByte())) // GET_SYNC
                if (readReply(timeoutMs = 300)) return true
            } catch (e: FlashException) {
                // not in sync yet; Optiboot window is short, keep asking
            }
            transport.sleep(50)
        }
        return false
    }

    /**
     * Flash [image] at address 0. Caller has already synced (or we sync
     * here when [alreadySynced] is false).
     */
    fun flash(image: ByteArray, alreadySynced: Boolean = false) {
        require(image.isNotEmpty()) { "empty image" }
        require(image.size <= MAX_IMAGE) {
            "image is ${image.size} bytes; Uno/Nano (ATmega328P) holds at most " +
                "$MAX_IMAGE bytes of sketch next to Optiboot"
        }
        if (!alreadySynced && !sync()) {
            throw FlashException(
                "no STK500 sync from the board. Check: correct board (Uno/Nano), " +
                    "115200 baud (57600 on old Nano bootloaders), cable carries data."
            )
        }
        command(byteArrayOf(0x50, CRC_EOP.toByte()), "enter programming mode")
        var address = 0
        var page = 0
        val pages = (image.size + PAGE_SIZE - 1) / PAGE_SIZE
        while (address < image.size) {
            val chunkLen = minOf(PAGE_SIZE, image.size - address)
            val chunk = ByteArray(PAGE_SIZE) { 0xFF.toByte() }
            image.copyInto(chunk, 0, address, address + chunkLen)
            // LOAD_ADDRESS takes a word address.
            val wordAddress = address / 2
            command(
                byteArrayOf(
                    0x55,
                    (wordAddress and 0xFF).toByte(),
                    ((wordAddress shr 8) and 0xFF).toByte(),
                    CRC_EOP.toByte()
                ),
                "load address 0x${address.toString(16)}"
            )
            val progPage = ByteArray(4 + PAGE_SIZE + 1)
            progPage[0] = 0x64 // PROG_PAGE
            progPage[1] = ((PAGE_SIZE shr 8) and 0xFF).toByte()
            progPage[2] = (PAGE_SIZE and 0xFF).toByte()
            progPage[3] = 'F'.code.toByte() // flash memory
            chunk.copyInto(progPage, 4)
            progPage[progPage.size - 1] = CRC_EOP.toByte()
            command(progPage, "program page $page")
            address += chunkLen
            page++
            if (page % 16 == 0 || page == pages) {
                log("  avr: ${address * 100 / image.size}% ($address/${image.size})")
            }
        }
        command(byteArrayOf(0x51, CRC_EOP.toByte()), "leave programming mode")
        log("  avr: ${image.size} bytes written; board resets into the sketch")
    }

    private fun command(bytes: ByteArray, what: String) {
        transport.write(bytes)
        if (!readReply(timeoutMs = 3000)) {
            throw FlashException("STK500 '$what' got no OK from the bootloader")
        }
    }

    /** Expect INSYNC then OK, skipping any noise bytes before them. */
    private fun readReply(timeoutMs: Int): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var sawInsync = false
        while (System.currentTimeMillis() < deadline) {
            val slice = minOf(200, (deadline - System.currentTimeMillis()).toInt())
            if (slice <= 0) break
            val chunk = transport.read(slice)
            for (b in chunk) {
                val v = b.toInt() and 0xFF
                if (!sawInsync && v == STK_INSYNC) sawInsync = true
                else if (sawInsync && v == STK_OK) return true
                else if (sawInsync) sawInsync = v == STK_INSYNC
            }
        }
        return false
    }
}
