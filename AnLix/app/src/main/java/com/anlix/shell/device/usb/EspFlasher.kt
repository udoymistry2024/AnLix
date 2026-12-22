package com.anlix.shell.device.usb

import java.security.MessageDigest

/**
 * Byte transport the flashers run over. [UsbSerialManager] provides the
 * Android implementation; unit tests provide a fake ROM/bootloader, which
 * is how the protocol logic is verified without a board on the desk.
 */
interface SerialTransport {
    /** Write all bytes; throws on failure. */
    fun write(bytes: ByteArray)

    /** Read whatever arrives within [timeoutMs]; empty when nothing did. */
    fun read(timeoutMs: Int): ByteArray

    fun setModemLines(dtr: Boolean, rts: Boolean)
    fun setBaud(baud: Int)

    /** Drop already-buffered input (boot log noise before sync). */
    fun flushInput()

    fun sleep(ms: Long) {
        Thread.sleep(ms)
    }
}

class FlashException(message: String) : Exception(message)

/** SLIP framing (RFC 1055) as the ESP ROM bootloader speaks it. */
object Slip {
    const val END: Byte = 0xC0.toByte()
    const val ESC: Byte = 0xDB.toByte()
    const val ESC_END: Byte = 0xDC.toByte()
    const val ESC_ESC: Byte = 0xDD.toByte()

    fun encode(payload: ByteArray): ByteArray {
        val out = ArrayList<Byte>(payload.size + 2)
        out.add(END)
        for (b in payload) {
            when (b) {
                END -> { out.add(ESC); out.add(ESC_END) }
                ESC -> { out.add(ESC); out.add(ESC_ESC) }
                else -> out.add(b)
            }
        }
        out.add(END)
        return ByteArray(out.size) { out[it] }
    }

    /** Incremental decoder: feed chunks, get whole frames back. */
    class Decoder {
        private val current = ArrayList<Byte>()
        private var inFrame = false
        private var escaped = false

        fun feed(chunk: ByteArray): List<ByteArray> {
            val frames = mutableListOf<ByteArray>()
            for (b in chunk) {
                when {
                    escaped -> {
                        current.add(
                            when (b) {
                                ESC_END -> END
                                ESC_ESC -> ESC
                                else -> b
                            }
                        )
                        escaped = false
                    }
                    b == ESC && inFrame -> escaped = true
                    b == END -> {
                        if (inFrame && current.isNotEmpty()) {
                            frames.add(ByteArray(current.size) { current[it] })
                            current.clear()
                        }
                        inFrame = true
                    }
                    inFrame -> current.add(b)
                    // Bytes outside a frame are boot-log noise: dropped.
                }
            }
            return frames
        }

        fun reset() {
            current.clear()
            inFrame = false
            escaped = false
        }
    }
}

enum class EspChip(val label: String, val magic: Int?, val is8266: Boolean) {
    ESP32("esp32", 0x00F01D83, false),
    ESP32_S2("esp32s2", 0x000007C6, false),
    ESP32_S3("esp32s3", 0x00000009, false),
    ESP32_C3("esp32c3", 0x6921506F, false),
    ESP32_C6("esp32c6", 0x2CE0806F, false),
    ESP32_H2("esp32h2", 0xCA26CC22.toInt(), false),
    ESP8266("esp8266", null, true);

    companion object {
        fun parse(token: String): EspChip? = when (token.lowercase().replace("-", "").replace("_", "")) {
            "esp32" -> ESP32
            "esp32s2" -> ESP32_S2
            "esp32s3" -> ESP32_S3
            "esp32c3" -> ESP32_C3
            "esp32c6" -> ESP32_C6
            "esp32h2" -> ESP32_H2
            "esp8266", "esp8285" -> ESP8266
            else -> null
        }
    }
}

data class FlashImage(val offset: Int, val data: ByteArray, val name: String) {
    override fun equals(other: Any?): Boolean =
        other is FlashImage && offset == other.offset && name == other.name &&
            data.contentEquals(other.data)

    override fun hashCode(): Int = 31 * offset + data.contentHashCode()
}

/**
 * ESP32-family / ESP8266 ROM-bootloader flasher: the same wire protocol
 * esptool speaks to the chip's mask ROM (no stub loader is uploaded, so
 * this works on a blank chip and cannot brick the ROM path).
 *
 * Scope, honestly: classic ESP32 over CP210x/CH340/FTDI is the tested-by-
 * design path. ESP8266 and the S2/S3/C3/C6/H2 family share the protocol
 * and are implemented, but native-USB boards (S3/C3 with no UART chip)
 * reset differently and may need the BOOT button held — the sync error
 * says so instead of pretending. No stub means 115200 baud by default and
 * 0x400-byte blocks: a 1 MB image takes roughly 1.5-2 minutes, or use
 * --baud 460800 to cut that down on a good cable.
 */
class EspFlasher(
    private val transport: SerialTransport,
    private val log: (String) -> Unit = {}
) {
    companion object {
        const val OP_FLASH_BEGIN = 0x02
        const val OP_FLASH_DATA = 0x03
        const val OP_FLASH_END = 0x04
        const val OP_SYNC = 0x08
        const val OP_READ_REG = 0x0A
        const val OP_SPI_SET_PARAMS = 0x0B
        const val OP_SPI_ATTACH = 0x0D
        const val OP_CHANGE_BAUD = 0x0F
        const val OP_FLASH_MD5 = 0x13

        const val ROM_BLOCK_SIZE = 0x400
        const val SECTOR_SIZE = 0x1000
        const val CHIP_DETECT_REG = 0x40001000
        const val CHECKSUM_SEED = 0xEF
    }

    private val decoder = Slip.Decoder()
    private val pendingFrames = ArrayDeque<ByteArray>()

    /** Classic auto-reset circuit (DTR->GPIO0, RTS->EN through transistors). */
    fun resetIntoBootloader() {
        transport.setModemLines(dtr = false, rts = true)   // EN low: chip held in reset
        transport.sleep(100)
        transport.setModemLines(dtr = true, rts = false)   // GPIO0 low, EN released
        transport.sleep(50)
        transport.setModemLines(dtr = false, rts = false)  // GPIO0 released, ROM samples it
        transport.sleep(50)
        transport.flushInput()
        decoder.reset()
        pendingFrames.clear()
    }

    fun hardReset() {
        transport.setModemLines(dtr = false, rts = true)
        transport.sleep(100)
        transport.setModemLines(dtr = false, rts = false)
    }

    /**
     * Sync with the ROM. Tries the auto-reset sequence first, then plain
     * sync (board already in download mode because BOOT was held).
     */
    fun sync(attempts: Int = 7): Boolean {
        repeat(attempts) { attempt ->
            if (attempt == 0 || attempt == 3) resetIntoBootloader()
            try {
                val resp = command(OP_SYNC, syncPayload(), timeoutMs = 400)
                if (resp != null) {
                    // ROM answers sync several times; drain the extras so
                    // they are not mistaken for the next command's reply.
                    drain(150)
                    return true
                }
            } catch (e: FlashException) {
                // keep trying: a booting chip prints noise first
            }
            transport.sleep(100)
        }
        return false
    }

    private fun syncPayload(): ByteArray =
        byteArrayOf(0x07, 0x07, 0x12, 0x20) + ByteArray(32) { 0x55 }

    fun readRegister(address: Int): Int? {
        val resp = command(OP_READ_REG, le32(address), timeoutMs = 1000) ?: return null
        return resp.value
    }

    /** Returns a note when the detected magic disagrees with [chip]. */
    fun verifyChip(chip: EspChip): String? {
        if (chip.is8266) return null // 8266 magic lives elsewhere; sync is proof enough
        val magic = readRegister(CHIP_DETECT_REG) ?: return null
        val detected = EspChip.entries.firstOrNull { it.magic == magic }
        return when {
            detected == null ->
                "note: unknown chip magic 0x${magic.toString(16)}; continuing as ${chip.label} as requested"
            detected != chip ->
                "chip reports as ${detected.label} (magic 0x${magic.toString(16)}), " +
                    "not ${chip.label} — refusing to flash the wrong chip"
            else -> null
        }
    }

    fun changeBaud(newBaud: Int, chip: EspChip): Boolean {
        val payload = le32(newBaud) + le32(if (chip.is8266) 0 else 115200)
        // The reply may come at the old or new speed depending on ROM;
        // send, switch locally, then prove the link with a register read.
        return try {
            sendCommand(OP_CHANGE_BAUD, payload, checksum = 0)
            transport.sleep(50)
            transport.setBaud(newBaud)
            transport.sleep(50)
            transport.flushInput()
            decoder.reset()
            pendingFrames.clear()
            readRegister(CHIP_DETECT_REG) != null || chip.is8266
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Flash every image, verifying MD5 where the ROM supports it.
     * @param flashSizeBytes total flash for SPI params (default 4 MB).
     */
    fun flash(chip: EspChip, images: List<FlashImage>, flashSizeBytes: Int = 4 * 1024 * 1024) {
        require(images.isNotEmpty()) { "no images" }
        for (image in images) {
            require(image.offset % SECTOR_SIZE == 0) {
                "${image.name}: offset 0x${image.offset.toString(16)} is not 4K-aligned; " +
                    "ROM flashing needs sector-aligned offsets (bootloader 0x1000, " +
                    "partitions 0x8000, app 0x10000, merged image 0x0)"
            }
            require(image.data.isNotEmpty()) { "${image.name}: empty file" }
            require(image.offset >= 0 && image.offset.toLong() + image.data.size <= flashSizeBytes) {
                "${image.name}: offset 0x${image.offset.toString(16)} + ${image.data.size} bytes " +
                    "runs past the declared flash size $flashSizeBytes; check the offset " +
                    "and --flash-size"
            }
        }
        val sorted = images.sortedBy { it.offset }
        for (i in 1 until sorted.size) {
            require(sorted[i].offset >= sorted[i - 1].offset + sorted[i - 1].data.size) {
                "${sorted[i].name} at 0x${sorted[i].offset.toString(16)} overlaps " +
                    "${sorted[i - 1].name}; refusing to flash overlapping images"
            }
        }
        // Attach SPI flash + declare its geometry; without this some ROMs
        // (8266 especially) refuse FLASH_BEGIN.
        if (!chip.is8266) {
            command(OP_SPI_ATTACH, le32(0) + le32(0), timeoutMs = 3000)
                ?: throw FlashException("SPI_ATTACH got no reply from the ROM")
        }
        val spiParams = le32(0) + le32(flashSizeBytes) + le32(64 * 1024) +
            le32(SECTOR_SIZE) + le32(256) + le32(0xFFFF)
        command(OP_SPI_SET_PARAMS, spiParams, timeoutMs = 3000)
            ?: throw FlashException("SPI_SET_PARAMS got no reply from the ROM")

        for (image in images) {
            flashOne(chip, image)
        }
    }

    private fun flashOne(chip: EspChip, image: FlashImage) {
        val size = image.data.size
        val blocks = (size + ROM_BLOCK_SIZE - 1) / ROM_BLOCK_SIZE
        val eraseSize = ((size + SECTOR_SIZE - 1) / SECTOR_SIZE) * SECTOR_SIZE
        log(
            "flashing ${image.name}: $size bytes at 0x${image.offset.toString(16)} " +
                "($blocks blocks, erasing $eraseSize bytes)"
        )
        val begin = le32(eraseSize) + le32(blocks) + le32(ROM_BLOCK_SIZE) + le32(image.offset)
        // Erase of a large region legitimately takes seconds.
        command(OP_FLASH_BEGIN, begin, timeoutMs = 60_000)
            ?: throw FlashException("FLASH_BEGIN for ${image.name} got no reply (erase may have failed)")

        var seq = 0
        var written = 0
        while (written < size) {
            val chunkLen = minOf(ROM_BLOCK_SIZE, size - written)
            val block = ByteArray(ROM_BLOCK_SIZE) { 0xFF.toByte() }
            image.data.copyInto(block, 0, written, written + chunkLen)
            val header = le32(ROM_BLOCK_SIZE) + le32(seq) + le32(0) + le32(0)
            var checksum = CHECKSUM_SEED
            for (b in block) checksum = checksum xor (b.toInt() and 0xFF)
            command(OP_FLASH_DATA, header + block, checksum = checksum, timeoutMs = 10_000)
                ?: throw FlashException(
                    "FLASH_DATA block $seq/${blocks} of ${image.name} got no reply; " +
                        "cable/board dropped mid-flash — re-run, the ROM path is safe to retry"
                )
            written += chunkLen
            seq++
            if (seq % 64 == 0 || seq == blocks) {
                log("  ${image.name}: ${written * 100 / size}% ($written/$size)")
            }
        }

        // MD5 verify where the ROM offers it; absence is reported, not fatal.
        val md5Reply = try {
            command(OP_FLASH_MD5, le32(image.offset) + le32(size) + le32(0) + le32(0), timeoutMs = 30_000)
        } catch (e: FlashException) {
            null
        }
        val expected = MessageDigest.getInstance("MD5").digest(image.data)
        when {
            md5Reply == null ->
                log("  ${image.name}: written (ROM gave no MD5 reply; not verified)")
            md5Reply.data.size >= 16 && md5Reply.data.copyOf(16).contentEquals(expected) ->
                log("  ${image.name}: MD5 verified ✓")
            else ->
                throw FlashException(
                    "${image.name}: MD5 mismatch after writing — the flash content " +
                        "does not match the file. Re-run the flash; if it repeats, " +
                        "the cable/board power is unstable."
                )
        }
    }

    fun finish(reboot: Boolean) {
        try {
            command(OP_FLASH_END, le32(if (reboot) 0 else 1), timeoutMs = 3000)
        } catch (e: FlashException) {
            // Some ROMs reset before replying; that is success-shaped.
        }
        if (reboot) hardReset()
    }

    // ------------------------------------------------------------- protocol

    data class Response(val opcode: Int, val value: Int, val data: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is Response && opcode == other.opcode && value == other.value &&
                data.contentEquals(other.data)

        override fun hashCode(): Int = 31 * opcode + value
    }

    private fun sendCommand(opcode: Int, payload: ByteArray, checksum: Int) {
        val packet = ByteArray(8 + payload.size)
        packet[0] = 0x00 // direction: request
        packet[1] = opcode.toByte()
        packet[2] = (payload.size and 0xFF).toByte()
        packet[3] = ((payload.size shr 8) and 0xFF).toByte()
        le32(checksum).copyInto(packet, 4)
        payload.copyInto(packet, 8)
        transport.write(Slip.encode(packet))
    }

    /**
     * Send one command and wait for its reply. Returns null on timeout;
     * throws [FlashException] when the ROM answers with an error status.
     */
    fun command(
        opcode: Int,
        payload: ByteArray,
        checksum: Int = 0,
        timeoutMs: Int = 3000
    ): Response? {
        sendCommand(opcode, payload, checksum)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val frame = nextFrame((deadline - System.currentTimeMillis()).toInt())
                ?: return null
            val resp = parseResponse(frame) ?: continue
            if (resp.opcode != opcode) continue // stale sync replies etc.
            checkStatus(opcode, resp)
            return resp
        }
    }

    private fun checkStatus(opcode: Int, resp: Response) {
        // ROM appends status+error bytes to the reply data. A 1-byte data
        // reply (some 8266 commands) carries status only.
        if (resp.data.isEmpty()) return
        val status = resp.data[resp.data.size - if (resp.data.size >= 2) 2 else 1].toInt() and 0xFF
        if (status != 0) {
            val error = if (resp.data.size >= 2) resp.data.last().toInt() and 0xFF else -1
            throw FlashException(
                "ROM rejected command 0x${opcode.toString(16)} " +
                    "(status $status, error 0x${error.toString(16)}): ${romErrorText(error)}"
            )
        }
    }

    private fun romErrorText(error: Int): String = when (error) {
        0x05 -> "received message is invalid"
        0x06 -> "failed to act on received message"
        0x07 -> "invalid CRC in message"
        0x08 -> "flash write error"
        0x09 -> "flash read error"
        0x0A -> "flash read length error"
        0x0B -> "deflate error"
        else -> "unknown ROM error"
    }

    private fun parseResponse(frame: ByteArray): Response? {
        if (frame.size < 8) return null
        if (frame[0].toInt() != 0x01) return null // direction: response
        val opcode = frame[1].toInt() and 0xFF
        val size = (frame[2].toInt() and 0xFF) or ((frame[3].toInt() and 0xFF) shl 8)
        val value = le32At(frame, 4)
        val data = if (frame.size > 8) {
            frame.copyOfRange(8, minOf(frame.size, 8 + size))
        } else ByteArray(0)
        return Response(opcode, value, data)
    }

    private fun nextFrame(timeoutMs: Int): ByteArray? {
        if (pendingFrames.isNotEmpty()) return pendingFrames.removeFirst()
        if (timeoutMs <= 0) return null
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val slice = minOf(200, (deadline - System.currentTimeMillis()).toInt())
            if (slice <= 0) break
            val chunk = transport.read(slice)
            if (chunk.isEmpty()) continue
            val frames = decoder.feed(chunk)
            if (frames.isNotEmpty()) {
                pendingFrames.addAll(frames.drop(1))
                return frames.first()
            }
        }
        return null
    }

    private fun drain(ms: Int) {
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline) {
            val chunk = transport.read(50)
            if (chunk.isNotEmpty()) decoder.feed(chunk)
        }
        pendingFrames.clear()
    }

    private fun le32(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 24) and 0xFF).toByte()
    )

    private fun le32At(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
