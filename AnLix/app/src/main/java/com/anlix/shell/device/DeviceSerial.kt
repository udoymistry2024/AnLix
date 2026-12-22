package com.anlix.shell.device

import android.content.Context
import com.anlix.shell.device.usb.EspChip
import com.anlix.shell.device.usb.EspFlasher
import com.anlix.shell.device.usb.FlashException
import com.anlix.shell.device.usb.FlashImage
import com.anlix.shell.device.usb.IntelHex
import com.anlix.shell.device.usb.SerialDriverKind
import com.anlix.shell.device.usb.Stk500Flasher
import com.anlix.shell.device.usb.UsbSerialDrivers
import com.anlix.shell.device.usb.UsbSerialManager
import com.anlix.shell.runtime.UbuntuRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Bridge-facing half of USB serial + board flashing (`anlix serial`,
 * `anlix flash`). Kept apart from [DeviceExtras] so the hardware-transport
 * logic and its honest limits live in one reviewable file.
 *
 * Why monitor/read take a duration: the device bridge is one
 * request/response round-trip per command, so a never-ending stream cannot
 * be pushed into the terminal. The session stays open on the Android side
 * and buffers board output between commands instead — `serial open`, then
 * `serial read 5` / `serial send ...` / `serial monitor 10` as often as
 * needed, `serial close` when done. Nothing the board prints is lost
 * between commands (256 KB buffer, drop counter reported).
 */
class DeviceSerial(
    private val context: Context,
    private val runtimeProvider: () -> UbuntuRuntime,
    private val guestToHost: (String) -> File?
) {
    private val manager = UsbSerialManager(context)

    suspend fun serial(args: List<String>): DeviceControl.Outcome {
        val sub = args.firstOrNull()?.lowercase() ?: "list"
        val rest = args.drop(1)
        return try {
            when (sub) {
                "list", "ls" -> list()
                "open" -> open(rest)
                "close" -> close()
                "status" -> status()
                "read" -> read(rest)
                "monitor" -> monitor(rest)
                "send" -> send(rest)
                "baud" -> baud(rest)
                "dtr", "rts" -> modemLine(sub, rest)
                "reset" -> reset(rest)
                else -> DeviceControl.Outcome.Text(
                    2,
                    "anlix serial: use 'list', 'open [port] [baud]', 'monitor [seconds]', " +
                        "'read [seconds]', 'send <text>', 'baud <rate>', 'dtr|rts <on|off>', " +
                        "'reset [bootloader]', 'status' or 'close'"
                )
            }
        } catch (e: FlashException) {
            DeviceControl.Outcome.Text(1, "anlix serial: ${e.message}")
        }
    }

    private fun list(): DeviceControl.Outcome {
        if (!manager.hasUsbHost()) {
            return DeviceControl.Outcome.Text(
                1,
                "This phone reports no USB host (OTG) capability, so a board on " +
                    "the port cannot be seen. Some OEMs hide an OTG switch in Settings → USB."
            )
        }
        val ports = manager.ports()
        if (ports.isEmpty()) {
            return DeviceControl.Outcome.Text(
                0,
                "No USB device attached. Plug the board in with an OTG cable " +
                    "(data cable, not charge-only), then run 'anlix serial list' again." +
                    eventSuffix()
            )
        }
        val session = manager.currentSession()
        val body = buildString {
            append("PORT  VID:PID    DRIVER              DEVICE\n")
            for (port in ports) {
                val openMark = if (session?.device?.deviceName == port.device.deviceName) {
                    " [open @ ${session.baud}]"
                } else ""
                val perm = if (manager.hasPermission(port.device)) "" else " (permission not granted yet)"
                append(
                    "${port.index.toString().padEnd(5)} ${port.vidPid.padEnd(10)} " +
                        "${port.kind.label.padEnd(19)} " +
                        "${port.device.productName ?: port.device.deviceName}$openMark$perm\n"
                )
                if (port.hint.isNotEmpty()) append("      ${port.hint}\n")
                if (port.kind == SerialDriverKind.UNKNOWN) {
                    append("      not a known serial chip; storage devices: 'anlix storage list'\n")
                }
            }
            append(
                "\nOpen one:  anlix serial open <port> [baud]    (default 115200)\n" +
                    "Then:      anlix serial monitor 10   /   anlix serial send \"hello\"\n" +
                    "Flash:     anlix flash esp32 <firmware.bin>   (see 'anlix flash help')"
            )
            append(eventSuffix())
        }
        return DeviceControl.Outcome.Text(0, body)
    }

    private fun eventSuffix(): String =
        if (manager.lastEvent.isNotEmpty()) "\nLast USB event: ${manager.lastEvent}" else ""

    private suspend fun open(args: List<String>): DeviceControl.Outcome {
        val (selector, baud) = parsePortAndBaud(args)
        val session = openSession(selector, baud)
        val warnings = if (session.warnings.isEmpty()) "" else
            "\nWarnings: ${session.warnings.joinToString("; ")}"
        return DeviceControl.Outcome.Text(
            0,
            "Opened ${session.port.vidPid} (${session.kind.label}) at ${session.baud} baud. " +
                "Session stays open between commands.\n" +
                "  anlix serial monitor 10     watch board output for 10s\n" +
                "  anlix serial send \"text\"    send a line\n" +
                "  anlix serial close          release the port$warnings"
        )
    }

    private fun close(): DeviceControl.Outcome =
        DeviceControl.Outcome.Text(
            0,
            if (manager.closeSession()) "Serial session closed; port released."
            else "No serial session was open."
        )

    private fun status(): DeviceControl.Outcome {
        val session = manager.currentSession()
            ?: return DeviceControl.Outcome.Text(
                0, "No serial session open. 'anlix serial list' shows attached boards." + eventSuffix()
            )
        val (dtr, rts) = session.modemLines()
        return DeviceControl.Outcome.Text(
            0,
            "port    : ${session.port.index} (${session.port.vidPid}, ${session.kind.label})\n" +
                "device  : ${session.device.productName ?: session.device.deviceName}\n" +
                "baud    : ${session.baud}\n" +
                "dtr/rts : ${if (dtr) "on" else "off"}/${if (rts) "on" else "off"}\n" +
                "buffered: ${session.bufferedCount()} bytes" +
                (if (session.droppedBytes > 0) " (${session.droppedBytes} dropped, buffer full)" else "") +
                eventSuffix()
        )
    }

    private suspend fun read(args: List<String>): DeviceControl.Outcome {
        val seconds = parseSeconds(args.firstOrNull(), default = 2, max = 120)
        val session = manager.currentSession() ?: openSession(null, 115200)
        val text = withContext(Dispatchers.IO) { collect(session, seconds) }
        return DeviceControl.Outcome.Text(
            0,
            if (text.isEmpty()) "(no output from the board in ${seconds}s)" else text
        )
    }

    private suspend fun monitor(args: List<String>): DeviceControl.Outcome {
        // Forms: monitor [seconds] | monitor <port> [baud] [seconds]
        var selector: String? = null
        var baud = 115200
        var seconds = 10
        val numbers = args.mapNotNull { it.toIntOrNull() }
        when {
            args.isEmpty() -> Unit
            args.size == 1 && numbers.size == 1 -> seconds = numbers[0]
            else -> {
                selector = args[0]
                // Remaining numbers are [baud] [seconds]; the selector
                // itself may be a numeric port index and must not be
                // mistaken for the baud rate.
                val rest = args.drop(1).mapNotNull { it.toIntOrNull() }
                if (rest.isNotEmpty()) baud = rest[0]
                if (rest.size > 1) seconds = rest[1]
            }
        }
        seconds = seconds.coerceIn(1, 300)
        val wasOpen = manager.currentSession() != null
        val session = if (wasOpen && selector == null) {
            manager.currentSession()!!
        } else {
            openSession(selector, baud)
        }
        val text = withContext(Dispatchers.IO) { collect(session, seconds) }
        val footer = "\n--- monitor ended (${seconds}s); session still open, " +
            "'anlix serial close' releases it ---"
        return DeviceControl.Outcome.Text(
            0,
            (if (text.isEmpty()) "(no output from the board in ${seconds}s)" else text) + footer
        )
    }

    /** Collect buffered + arriving output for [seconds], as text. */
    private fun collect(session: UsbSerialManager.Session, seconds: Int): String {
        val out = StringBuilder()
        val deadline = System.currentTimeMillis() + seconds * 1000L
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val chunk = session.read(minOf(remaining, 500L).toInt())
            if (chunk.isNotEmpty()) {
                out.append(chunk.toString(Charsets.UTF_8))
                if (out.length > 200_000) {
                    out.append("\n... (output truncated at 200 KB)")
                    break
                }
            }
        }
        return out.toString().trimEnd('\r', '\n')
    }

    private suspend fun send(args: List<String>): DeviceControl.Outcome {
        if (args.isEmpty()) {
            return DeviceControl.Outcome.Text(
                2, "anlix serial send: <text> required, or --hex <hex bytes>, --raw <text> (no newline)"
            )
        }
        val session = manager.currentSession() ?: openSession(null, 115200)
        val bytes: ByteArray
        val description: String
        when (args[0].lowercase()) {
            "--hex" -> {
                val hex = args.drop(1).joinToString("").replace(" ", "")
                if (hex.isEmpty() || hex.length % 2 != 0 ||
                    hex.any { it.digitToIntOrNull(16) == null }
                ) {
                    return DeviceControl.Outcome.Text(
                        2, "anlix serial send --hex: even-length hex required, e.g. --hex 41540d0a"
                    )
                }
                bytes = ByteArray(hex.length / 2) {
                    hex.substring(it * 2, it * 2 + 2).toInt(16).toByte()
                }
                description = "${bytes.size} raw bytes"
            }
            "--raw" -> {
                val text = args.drop(1).joinToString(" ")
                bytes = text.toByteArray(Charsets.UTF_8)
                description = "\"$text\" (no newline)"
            }
            else -> {
                val text = args.joinToString(" ")
                bytes = (text + "\r\n").toByteArray(Charsets.UTF_8)
                description = "\"$text\" + CRLF"
            }
        }
        withContext(Dispatchers.IO) { session.write(bytes) }
        return DeviceControl.Outcome.Text(
            0, "Sent $description to ${session.port.vidPid} @ ${session.baud}. " +
                "Read the reply: anlix serial read 3"
        )
    }

    private suspend fun baud(args: List<String>): DeviceControl.Outcome {
        val rate = args.firstOrNull()?.toIntOrNull()
            ?: return DeviceControl.Outcome.Text(2, "anlix serial baud: <rate> required")
        if (!UsbSerialDrivers.isPlausibleBaud(rate)) {
            return DeviceControl.Outcome.Text(2, "anlix serial baud: $rate is not a plausible baud rate")
        }
        val session = manager.currentSession() ?: openSession(null, rate)
        withContext(Dispatchers.IO) { session.setBaud(rate) }
        return DeviceControl.Outcome.Text(0, "Baud rate set to $rate on ${session.port.vidPid}.")
    }

    private suspend fun modemLine(which: String, args: List<String>): DeviceControl.Outcome {
        val on = when (args.firstOrNull()?.lowercase()) {
            "on", "1", "true", "assert" -> true
            "off", "0", "false", "clear" -> false
            else -> return DeviceControl.Outcome.Text(2, "anlix serial $which: use 'on' or 'off'")
        }
        val session = manager.currentSession() ?: openSession(null, 115200)
        val (dtr, rts) = session.modemLines()
        withContext(Dispatchers.IO) {
            if (which == "dtr") session.setModemLines(on, rts)
            else session.setModemLines(dtr, on)
        }
        return DeviceControl.Outcome.Text(0, "${which.uppercase()} ${if (on) "asserted" else "cleared"}.")
    }

    private suspend fun reset(args: List<String>): DeviceControl.Outcome {
        val bootloader = args.firstOrNull()?.lowercase() in listOf("bootloader", "download", "flash")
        val session = manager.currentSession() ?: openSession(null, 115200)
        withContext(Dispatchers.IO) {
            val flasher = EspFlasher(session)
            if (bootloader) flasher.resetIntoBootloader() else flasher.hardReset()
        }
        return DeviceControl.Outcome.Text(
            0,
            if (bootloader) {
                "Reset into download (bootloader) mode via DTR/RTS. Boards without " +
                    "the auto-reset circuit need BOOT held while tapping RESET."
            } else {
                "Board reset via RTS. Watch it boot: anlix serial monitor 5"
            }
        )
    }

    // ------------------------------------------------------------------ flash

    suspend fun flash(args: List<String>): DeviceControl.Outcome {
        val head = args.firstOrNull()?.lowercase()
        if (head == null || head in listOf("help", "-h", "--help")) {
            return DeviceControl.Outcome.Text(if (head == null) 2 else 0, FLASH_USAGE)
        }
        return try {
            when {
                EspChip.parse(head) != null -> flashEsp(EspChip.parse(head)!!, args.drop(1))
                head in listOf("arduino", "uno", "nano", "avr", "atmega328p") ->
                    flashAvr(args.drop(1))
                head in listOf("mega", "leonardo", "micro") -> DeviceControl.Outcome.Text(
                    1,
                    "anlix flash $head: not supported yet — Mega uses STK500v2 and " +
                        "Leonardo/Micro use Caterina (AVR109); only Uno/Nano/Pro Mini " +
                        "(STK500v1) and ESP32/ESP8266 family flashing are implemented. " +
                        "Compile in Ubuntu (arduino-cli) and flash from a PC for this board."
                )
                else -> DeviceControl.Outcome.Text(
                    2, "anlix flash: unknown target '$head'\n\n$FLASH_USAGE"
                )
            }
        } catch (e: FlashException) {
            DeviceControl.Outcome.Text(1, "anlix flash: ${e.message}")
        } catch (e: IllegalArgumentException) {
            DeviceControl.Outcome.Text(2, "anlix flash: ${e.message}")
        }
    }

    /**
     * `flash esp32 [--port N] [--baud 460800] [--flash-size 4MB]
     *              <file> [offset] [<file> <offset> ...]`
     * A single file without offset defaults to 0x10000 for a plain app
     * image only when its name looks like one; merged images belong at 0x0.
     * To avoid guessing wrong and bricking a layout, offset defaults are:
     * name contains "merged"/"flash" -> 0x0, "bootloader" -> 0x1000,
     * "partition" -> 0x8000, otherwise 0x10000, and the chosen offsets are
     * printed before anything is written.
     */
    private suspend fun flashEsp(chip: EspChip, args: List<String>): DeviceControl.Outcome {
        var selector: String? = null
        var baud = 115200
        var flashSize = 4 * 1024 * 1024
        val positional = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            when (args[i].lowercase()) {
                "--port" -> selector = args.getOrNull(++i)
                "--baud" -> baud = args.getOrNull(++i)?.toIntOrNull()
                    ?: return DeviceControl.Outcome.Text(2, "anlix flash: --baud needs a number")
                "--flash-size" -> flashSize = parseFlashSize(args.getOrNull(++i))
                    ?: return DeviceControl.Outcome.Text(
                        2, "anlix flash: --flash-size like 4MB, 8MB, 16MB or bytes"
                    )
                else -> positional.add(args[i])
            }
            i++
        }
        if (positional.isEmpty()) {
            return DeviceControl.Outcome.Text(
                2, "anlix flash ${chip.label}: <firmware.bin> [offset] required\n\n$FLASH_USAGE"
            )
        }
        val images = mutableListOf<FlashImage>()
        var p = 0
        while (p < positional.size) {
            val path = positional[p]
            val file = resolveGuestFile(path)
                ?: return DeviceControl.Outcome.Text(
                    1,
                    "anlix flash: '$path' is not reachable. Use a path under " +
                        "/home/ubuntu, /tmp, /sdcard or /mnt (e.g. ~/build/app.bin)."
                )
            if (!file.isFile) {
                return DeviceControl.Outcome.Text(1, "anlix flash: no such file: $path")
            }
            val explicitOffset = positional.getOrNull(p + 1)?.let { parseOffset(it) }
            val offset: Int
            if (explicitOffset != null) {
                offset = explicitOffset
                p += 2
            } else {
                offset = defaultOffsetFor(file.name, chip)
                p += 1
            }
            val data = withContext(Dispatchers.IO) { file.readBytes() }
            if (offset.toLong() + data.size > flashSize) {
                return DeviceControl.Outcome.Text(
                    1, "anlix flash: ${file.name} at offset 0x${offset.toString(16)} " +
                        "(${data.size} bytes) runs past the declared flash size " +
                        "$flashSize; check the offset and --flash-size"
                )
            }
            images.add(FlashImage(offset, data, file.name))
        }

        val sortedImages = images.sortedBy { it.offset }
        for (i in 1 until sortedImages.size) {
            if (sortedImages[i].offset <
                sortedImages[i - 1].offset + sortedImages[i - 1].data.size
            ) {
                return DeviceControl.Outcome.Text(
                    1, "anlix flash: ${sortedImages[i].name} at " +
                        "0x${sortedImages[i].offset.toString(16)} overlaps " +
                        "${sortedImages[i - 1].name}; refusing to flash overlapping images"
                )
            }
        }
        val session = openSession(selector, 115200)
        val log = StringBuilder()
        log.append(
            "Target: ${chip.label} on ${session.port.vidPid} (${session.kind.label})\n" +
                images.joinToString("\n") {
                    "  ${it.name}: ${it.data.size} bytes -> 0x${it.offset.toString(16)}"
                } + "\n"
        )
        withContext(Dispatchers.IO) {
            val flasher = EspFlasher(session) { line -> log.append(line).append('\n') }
            if (!flasher.sync()) {
                throw FlashException(
                    "could not sync with the ${chip.label} ROM bootloader. Check the " +
                        "OTG data cable and that no other app holds the port. Boards " +
                        "without an auto-reset circuit (and native-USB S3/C3 boards): " +
                        "hold BOOT, tap RESET, release BOOT, then run this again."
                )
            }
            log.append("ROM bootloader synced.\n")
            flasher.verifyChip(chip)?.let { note ->
                if (note.startsWith("chip reports")) throw FlashException(note)
                log.append(note).append('\n')
            }
            if (baud != 115200) {
                if (flasher.changeBaud(baud, chip)) {
                    log.append("Link speed raised to $baud baud.\n")
                } else {
                    log.append(
                        "Could not raise link speed to $baud; continuing at 115200 " +
                            "(re-syncing).\n"
                    )
                    session.setBaud(115200)
                    if (!flasher.sync()) throw FlashException("lost the ROM after baud change")
                }
            }
            try {
                flasher.flash(chip, images, flashSize)
                flasher.finish(reboot = true)
            } finally {
                // Even on failure mid-flash at a raised baud, leave the
                // session at 115200 so the next command can talk to it.
                runCatching { session.setBaud(115200) }
            }
        }
        log.append(
            "Flash complete; board rebooted. Watch it start: anlix serial monitor 10"
        )
        return DeviceControl.Outcome.Text(0, log.toString())
    }

    private suspend fun flashAvr(args: List<String>): DeviceControl.Outcome {
        var selector: String? = null
        var baud = 115200
        val positional = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            when (args[i].lowercase()) {
                "--port" -> selector = args.getOrNull(++i)
                "--baud" -> baud = args.getOrNull(++i)?.toIntOrNull()
                    ?: return DeviceControl.Outcome.Text(2, "anlix flash: --baud needs a number")
                else -> positional.add(args[i])
            }
            i++
        }
        val path = positional.firstOrNull()
            ?: return DeviceControl.Outcome.Text(
                2, "anlix flash arduino: <sketch.hex|.bin> required\n\n$FLASH_USAGE"
            )
        val file = resolveGuestFile(path)
            ?: return DeviceControl.Outcome.Text(
                1, "anlix flash: '$path' is not reachable. Use ~/..., /tmp, /sdcard or /mnt."
            )
        if (!file.isFile) return DeviceControl.Outcome.Text(1, "anlix flash: no such file: $path")
        val raw = withContext(Dispatchers.IO) { file.readBytes() }
        val image = if (IntelHex.looksLikeHex(raw)) {
            try {
                IntelHex.parse(raw.toString(Charsets.US_ASCII))
            } catch (e: IntelHex.HexException) {
                return DeviceControl.Outcome.Text(1, "anlix flash: ${file.name}: ${e.message}")
            }
        } else {
            raw
        }
        if (image.size > Stk500Flasher.MAX_IMAGE) {
            return DeviceControl.Outcome.Text(
                1, "anlix flash: image is ${image.size} bytes; Uno/Nano holds at most " +
                    "${Stk500Flasher.MAX_IMAGE} bytes next to Optiboot"
            )
        }
        val session = openSession(selector, baud)
        val log = StringBuilder(
            "Target: Arduino Uno/Nano (STK500v1) on ${session.port.vidPid} " +
                "(${session.kind.label}) @ $baud\n" +
                "  ${file.name}: ${image.size} bytes -> 0x0\n"
        )
        withContext(Dispatchers.IO) {
            val flasher = Stk500Flasher(session) { line -> log.append(line).append('\n') }
            if (!flasher.sync()) {
                throw FlashException(
                    "no STK500 sync. Uno/Nano Optiboot runs at 115200 (old Nano " +
                        "bootloader: 57600 — retry with --baud 57600). Mega/Leonardo " +
                        "are different protocols and are not supported yet."
                )
            }
            flasher.flash(image, alreadySynced = true)
        }
        log.append("Flash complete. Watch the sketch: anlix serial monitor 10")
        return DeviceControl.Outcome.Text(0, log.toString())
    }

    // ---------------------------------------------------------------- helpers

    private suspend fun openSession(
        selector: String?,
        baud: Int
    ): UsbSerialManager.Session {
        if (!manager.hasUsbHost()) {
            throw FlashException("this phone reports no USB host (OTG) capability")
        }
        if (!UsbSerialDrivers.isPlausibleBaud(baud)) {
            throw FlashException("$baud is not a plausible baud rate")
        }
        val port = manager.resolve(selector)
            ?: throw FlashException(
                if (selector.isNullOrBlank()) {
                    "no USB device attached. Plug the board in via OTG, then " +
                        "'anlix serial list'."
                } else {
                    "no attached device matches '$selector'. 'anlix serial list' shows ports."
                }
            )
        if (!manager.hasPermission(port.device)) {
            val granted = manager.requestPermission(port.device)
            if (!granted) {
                throw FlashException(
                    "USB permission for ${port.vidPid} was not granted. Approve the " +
                        "Android dialog (it appears on the phone screen), then retry. " +
                        "If no dialog appeared, unplug/replug the board with AnLix open."
                )
            }
        }
        return withContext(Dispatchers.IO) { manager.open(port, baud) }
    }

    private fun parsePortAndBaud(args: List<String>): Pair<String?, Int> {
        var selector: String? = null
        var baud = 115200
        for (arg in args) {
            val number = arg.toIntOrNull()
            when {
                // A bare large number is a baud rate; a small one is a port index.
                number != null && number >= 300 -> baud = number
                selector == null -> selector = arg
                number != null -> baud = number
            }
        }
        return selector to baud
    }

    private fun parseSeconds(raw: String?, default: Int, max: Int): Int =
        (raw?.toIntOrNull() ?: default).coerceIn(1, max)

    private fun parseOffset(token: String): Int? {
        val cleaned = token.trim().lowercase()
        return when {
            cleaned.startsWith("0x") -> cleaned.substring(2).toIntOrNull(16)
            cleaned.all { it.isDigit() } && cleaned.length <= 8 -> cleaned.toIntOrNull()
            else -> null
        }
    }

    private fun parseFlashSize(token: String?): Int? {
        val cleaned = token?.trim()?.uppercase() ?: return null
        return when {
            cleaned.endsWith("MB") -> cleaned.dropLast(2).toIntOrNull()?.times(1024 * 1024)
            cleaned.endsWith("KB") -> cleaned.dropLast(2).toIntOrNull()?.times(1024)
            else -> cleaned.toIntOrNull()
        }?.takeIf { it in (256 * 1024)..(64 * 1024 * 1024) }
    }

    private fun defaultOffsetFor(fileName: String, chip: EspChip): Int {
        val name = fileName.lowercase()
        return when {
            chip.is8266 -> 0x0
            "merged" in name || "flash" in name || "factory" in name -> 0x0
            "bootloader" in name -> 0x1000
            "partition" in name -> 0x8000
            "ota" in name -> 0xE000
            else -> 0x10000
        }
    }

    private fun resolveGuestFile(raw: String): File? {
        guestToHost(raw)?.let { return it }
        // Bare relative names resolve against the Ubuntu home, where
        // arduino-cli / PlatformIO builds usually land.
        if (!raw.startsWith("/")) return guestToHost("~/$raw")
        return null
    }

    companion object {
        const val FLASH_USAGE: String =
            "anlix flash - write firmware to a board on the USB (OTG) port\n" +
            "\n" +
            "  anlix flash esp32 <app.bin> [offset]\n" +
            "  anlix flash esp32 <bootloader.bin> 0x1000 <partitions.bin> 0x8000 <app.bin> 0x10000\n" +
            "  anlix flash esp8266 <firmware.bin>            (offset 0x0)\n" +
            "  anlix flash esp32s3|esp32c3|esp32s2|esp32c6|esp32h2 <app.bin> [offset]\n" +
            "  anlix flash arduino <sketch.hex>              (Uno/Nano, STK500v1)\n" +
            "\n" +
            "Options: --port <index|vid:pid>  --baud <rate>  --flash-size <4MB|8MB|16MB>\n" +
            "\n" +
            "Offsets default by file name (merged/flash 0x0, bootloader 0x1000,\n" +
            "partitions 0x8000, otherwise app 0x10000) and are printed before writing.\n" +
            "A single app .bin assumes bootloader+partitions are already on the\n" +
            "board; for a blank board flash all three files, or one merged image.\n" +
            "Compile in Ubuntu first (Libraries: Arduino CLI + ESP32/ESP8266 core,\n" +
            "esptool, PlatformIO), then flash the .bin/.hex from here — the guest\n" +
            "has no /dev/ttyUSB, so this bridge is the upload path.\n" +
            "Not supported yet: Arduino Mega (STK500v2), Leonardo/Micro (Caterina)."
    }
}
