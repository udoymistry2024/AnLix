package com.anlix.shell.device.usb

/**
 * Pure USB-serial driver knowledge: which chip a VID/PID is, and the exact
 * control-transfer bytes that set baud rate and modem lines on each family.
 *
 * This is the clean-room equivalent of what desktop kernel drivers
 * (cp210x, ch341, ftdi_sio, cdc_acm) and ArduinoDroid-style Android apps do
 * over the Android USB host API. No Android imports: every byte sequence is
 * unit-testable, and [UsbSerialManager] only moves the bytes.
 *
 * Families covered, because they are what ESP32/ESP8266/Arduino boards
 * actually ship with:
 *  - CP210x (Silicon Labs) — most ESP32 DevKit boards
 *  - CH340/CH341/CH9102 (WCH) — NodeMCU, Arduino Nano clones, many ESP32
 *  - FTDI FT232 — older Arduino, some ESP adapters
 *  - CDC-ACM — Arduino Uno R3 (ATmega16U2), Leonardo/Micro, ESP32-S2/S3/C3
 *    native USB, Arduino Due/Zero native port
 */
enum class SerialDriverKind(val label: String) {
    CP210X("CP210x"),
    CH34X("CH340/CH341/CH9102"),
    FTDI("FTDI"),
    CDC_ACM("CDC-ACM"),
    UNKNOWN("unknown")
}

/** One control transfer, as UsbDeviceConnection.controlTransfer wants it. */
data class ControlTransfer(
    val requestType: Int,
    val request: Int,
    val value: Int,
    val index: Int,
    val data: ByteArray? = null
) {
    override fun equals(other: Any?): Boolean =
        other is ControlTransfer && requestType == other.requestType &&
            request == other.request && value == other.value &&
            index == other.index &&
            (data?.contentEquals(other.data ?: ByteArray(0)) ?: (other.data == null))

    override fun hashCode(): Int =
        31 * (31 * (31 * requestType + request) + value) + index +
            (data?.contentHashCode() ?: 0)
}

object UsbSerialDrivers {

    // USB request types: vendor/device, vendor/interface, class/interface.
    const val REQ_VENDOR_DEVICE_OUT = 0x40
    const val REQ_VENDOR_INTERFACE_OUT = 0x41
    const val REQ_VENDOR_DEVICE_IN = 0xC0
    const val REQ_CLASS_INTERFACE_OUT = 0x21

    /** Known VID -> driver, for chips whose PID varies per product. */
    private val VENDOR_KIND: Map<Int, SerialDriverKind> = mapOf(
        0x10C4 to SerialDriverKind.CP210X,   // Silicon Labs
        0x1A86 to SerialDriverKind.CH34X,    // WCH (CH340/341/9102/343/...)
        0x0403 to SerialDriverKind.FTDI,     // FTDI
        0x2341 to SerialDriverKind.CDC_ACM,  // Arduino SA
        0x2A03 to SerialDriverKind.CDC_ACM,  // Arduino.org era
        0x303A to SerialDriverKind.CDC_ACM,  // Espressif native USB (S2/S3/C3/C6)
        0x16C0 to SerialDriverKind.CDC_ACM,  // Teensy / V-USB CDC
        0x239A to SerialDriverKind.CDC_ACM,  // Adafruit
        0x1B4F to SerialDriverKind.CDC_ACM,  // SparkFun
        0x0483 to SerialDriverKind.CDC_ACM   // STMicroelectronics VCP
    )

    /** Specific VID:PID pairs that are serial even if the vendor is generic. */
    private val KNOWN_PAIRS: Map<Pair<Int, Int>, SerialDriverKind> = mapOf(
        (0x10C4 to 0xEA60) to SerialDriverKind.CP210X, // CP2102
        (0x10C4 to 0xEA70) to SerialDriverKind.CP210X, // CP2105
        (0x10C4 to 0xEA71) to SerialDriverKind.CP210X, // CP2108
        (0x10C4 to 0xEA90) to SerialDriverKind.CP210X, // CP2102N
        (0x1A86 to 0x7523) to SerialDriverKind.CH34X,  // CH340
        (0x1A86 to 0x5523) to SerialDriverKind.CH34X,  // CH341
        (0x1A86 to 0x55D4) to SerialDriverKind.CH34X,  // CH9102
        (0x1A86 to 0x55D3) to SerialDriverKind.CH34X,  // CH9102F variant
        (0x1A86 to 0x55D2) to SerialDriverKind.CH34X,  // CH343
        (0x0403 to 0x6001) to SerialDriverKind.FTDI,   // FT232R
        (0x0403 to 0x6010) to SerialDriverKind.FTDI,   // FT2232
        (0x0403 to 0x6011) to SerialDriverKind.FTDI,   // FT4232
        (0x0403 to 0x6014) to SerialDriverKind.FTDI,   // FT232H
        (0x0403 to 0x6015) to SerialDriverKind.FTDI    // FT-X
    )

    /**
     * @param interfaceClasses USB interface class codes of the device.
     * CDC-ACM is recognised by class (2 = communications, 10 = CDC data)
     * even for vendors we have never heard of, which is how native-USB
     * boards keep working.
     */
    fun kindFor(vendorId: Int, productId: Int, interfaceClasses: List<Int>): SerialDriverKind {
        KNOWN_PAIRS[vendorId to productId]?.let { return it }
        VENDOR_KIND[vendorId]?.let { return it }
        if (interfaceClasses.any { it == 2 || it == 10 }) return SerialDriverKind.CDC_ACM
        // Vendor-specific class 0xFF with bulk endpoints is how CH340 clones
        // and some CP210x report; without a known VID we cannot drive it.
        return SerialDriverKind.UNKNOWN
    }

    fun isKnownSerial(vendorId: Int, productId: Int, interfaceClasses: List<Int>): Boolean =
        kindFor(vendorId, productId, interfaceClasses) != SerialDriverKind.UNKNOWN

    /** Human board hint for `anlix serial list`; empty when we cannot tell. */
    fun boardHint(vendorId: Int, productId: Int): String = when (vendorId to productId) {
        0x10C4 to 0xEA60 -> "ESP32 DevKit / CP2102 board (likely)"
        0x1A86 to 0x7523 -> "NodeMCU / Arduino Nano clone / CH340 board (likely)"
        0x1A86 to 0x55D4, 0x1A86 to 0x55D3 -> "ESP32 board with CH9102 (likely)"
        0x2341 to 0x0043 -> "Arduino Uno R3"
        0x2341 to 0x0001 -> "Arduino Uno (older)"
        0x2341 to 0x0036 -> "Arduino Leonardo"
        0x2341 to 0x8036 -> "Arduino Leonardo (bootloader)"
        0x303A to 0x1001 -> "ESP32-S2/S3 native USB"
        0x303A to 0x0002 -> "ESP32-S2 native USB (bootloader)"
        else -> when (vendorId) {
            0x303A -> "Espressif native-USB chip (S2/S3/C3/C6 family)"
            0x2341 -> "Arduino board"
            else -> ""
        }
    }

    val SUPPORTED_BAUDS = listOf(
        300, 1200, 2400, 4800, 9600, 14400, 19200, 28800, 38400, 57600,
        74880, 115200, 230400, 460800, 500000, 576000, 921600, 1000000,
        1500000, 2000000
    )

    fun isPlausibleBaud(baud: Int): Boolean = baud in 110..3_000_000

    // ------------------------------------------------------------------ CP210x

    private const val CP210X_IFC_ENABLE = 0x00
    private const val CP210X_SET_BAUDRATE = 0x1E
    private const val CP210X_SET_LINE_CTL = 0x03
    private const val CP210X_SET_MHS = 0x07
    private const val CP210X_PURGE = 0x12

    fun cp210xOpen(interfaceIndex: Int, baud: Int): List<ControlTransfer> = listOf(
        // IFC_ENABLE = UART enabled
        ControlTransfer(REQ_VENDOR_INTERFACE_OUT, CP210X_IFC_ENABLE, 0x0001, interfaceIndex),
        // SET_LINE_CTL: 8 data bits, no parity, 1 stop bit = 0x0800
        ControlTransfer(REQ_VENDOR_INTERFACE_OUT, CP210X_SET_LINE_CTL, 0x0800, interfaceIndex),
        cp210xBaud(interfaceIndex, baud),
        // PURGE both FIFOs
        ControlTransfer(REQ_VENDOR_INTERFACE_OUT, CP210X_PURGE, 0x000F, interfaceIndex)
    )

    fun cp210xBaud(interfaceIndex: Int, baud: Int): ControlTransfer =
        ControlTransfer(
            REQ_VENDOR_INTERFACE_OUT, CP210X_SET_BAUDRATE, 0, interfaceIndex,
            byteArrayOf(
                (baud and 0xFF).toByte(), ((baud shr 8) and 0xFF).toByte(),
                ((baud shr 16) and 0xFF).toByte(), ((baud shr 24) and 0xFF).toByte()
            )
        )

    /** SET_MHS: low byte = DTR(bit0)/RTS(bit1) state, high byte = which to apply. */
    fun cp210xModemLines(interfaceIndex: Int, dtr: Boolean, rts: Boolean): ControlTransfer {
        val state = (if (dtr) 0x01 else 0) or (if (rts) 0x02 else 0)
        return ControlTransfer(
            REQ_VENDOR_INTERFACE_OUT, CP210X_SET_MHS,
            state or 0x0300, interfaceIndex
        )
    }

    fun cp210xClose(interfaceIndex: Int): ControlTransfer =
        ControlTransfer(REQ_VENDOR_INTERFACE_OUT, CP210X_IFC_ENABLE, 0x0000, interfaceIndex)

    // ------------------------------------------------------------------ CH34x

    private const val CH34X_WRITE_REG = 0x9A
    private const val CH34X_READ_REG = 0x95
    private const val CH34X_SERIAL_INIT = 0xA1
    private const val CH34X_MODEM_OUT = 0xA4

    /**
     * CH340 baud registers, the Linux ch341 formula: the chip divides a
     * fixed base clock, factor = 1532620800 / baud, shifted down by 8x
     * steps (divisor 3..0) until it fits 16 bits. Returns the two register
     * values for 0x1312 and 0x0F2C, or null below the chip's floor.
     * Exact for standard rates (115200 -> factor 13304, registers
     * 0xCC03 / 0x0008). CH9102 shares this path in the kernel driver;
     * its 921600 rate is reported to want a special case on some boards,
     * which is untested here and noted as such in the CLI help.
     */
    fun ch34xBaudRegisters(baud: Int): Pair<Int, Int>? {
        if (baud <= 0) return null
        var factor = 1532620800L / baud
        var divisor = 3
        while (factor > 0xFFF0 && divisor > 0) {
            factor = factor shr 3
            divisor--
        }
        if (factor > 0xFFF0 || factor == 0L) return null
        val encoded = (0x10000 - factor).toInt()
        val a = (encoded and 0xFF00) or divisor
        val b = encoded and 0xFF
        return a to b
    }

    fun ch34xOpen(baud: Int): List<ControlTransfer> {
        val regs = ch34xBaudRegisters(baud)
        val out = mutableListOf(
            // SERIAL_INIT. Request type 0x41 (vendor|interface) is what the
            // known-working Android CH34x drivers use; the chip ignores the
            // recipient bits, but matching them costs nothing.
            ControlTransfer(REQ_VENDOR_INTERFACE_OUT, CH34X_SERIAL_INIT, 0, 0)
        )
        if (regs != null) {
            out += ControlTransfer(REQ_VENDOR_INTERFACE_OUT, CH34X_WRITE_REG, 0x1312, regs.first)
            out += ControlTransfer(REQ_VENDOR_INTERFACE_OUT, CH34X_WRITE_REG, 0x0F2C, regs.second)
        }
        // LCR register 0x2518: enable RX (0x80) + TX (0x40) + 8 data bits (0x03)
        out += ControlTransfer(REQ_VENDOR_INTERFACE_OUT, CH34X_WRITE_REG, 0x2518, 0x00C3)
        out += ch34xModemLines(dtr = false, rts = false)
        return out
    }

    /** CH34x modem-out is active-low: bit5 = DTR, bit6 = RTS, 0 = asserted. */
    fun ch34xModemLines(dtr: Boolean, rts: Boolean): ControlTransfer {
        var value = 0xFF
        if (dtr) value = value and (1 shl 5).inv()
        if (rts) value = value and (1 shl 6).inv()
        return ControlTransfer(REQ_VENDOR_INTERFACE_OUT, CH34X_MODEM_OUT, value and 0xFF, 0)
    }

    // ------------------------------------------------------------------ FTDI

    private const val FTDI_SIO_RESET = 0
    private const val FTDI_SIO_SET_BAUD = 3
    private const val FTDI_SIO_SET_DATA = 4
    private const val FTDI_SIO_SET_FLOW = 2
    private const val FTDI_SIO_SET_MODEM = 1

    /**
     * FT232 baud divisor encoding (the classic ftdi_sio algorithm for the
     * 3 MHz base clock). Returns (value, index) for SIO_SET_BAUD.
     */
    fun ftdiBaudDivisor(baud: Int): Pair<Int, Int>? {
        if (baud <= 0) return null
        // Sub-divisors in eighths: 0, .5, .25, .125, .375, .625, .75, .875
        val fracCode = intArrayOf(0, 3, 2, 4, 1, 5, 6, 7)
        var bestDivisor = 0
        var bestFrac = 0
        var bestError = Double.MAX_VALUE
        for (divisor in 1..0x3FFF) {
            for (frac in 0..7) {
                val effective = divisor + frac / 8.0
                if (effective < 1.0) continue
                val actual = 3_000_000.0 / effective
                val error = kotlin.math.abs(actual - baud) / baud
                if (error < bestError) {
                    bestError = error
                    bestDivisor = divisor
                    bestFrac = frac
                }
            }
            // Divisors far past the target only get worse.
            if (3_000_000.0 / divisor < baud * 0.5 && divisor > 16) break
        }
        if (bestError > 0.03) return null
        // Special cases: divisor 1 = 3 Mbaud (code 0), divisor 2 = 2 Mbaud? The
        // FT232 encodes 1.0 as 0 and 1.5 as 1.
        val encoded = when {
            bestDivisor == 1 && bestFrac == 0 -> 0
            bestDivisor == 1 && bestFrac == 4 -> 1
            else -> bestDivisor or (fracCode[bestFrac] shl 14)
        }
        val value = encoded and 0xFFFF
        val index = (encoded shr 8) and 0xFF00 // high bits ride in index for FT232H-class
        return value to index
    }

    fun ftdiOpen(interfaceIndex: Int, baud: Int): List<ControlTransfer> {
        val out = mutableListOf(
            ControlTransfer(REQ_VENDOR_DEVICE_OUT, FTDI_SIO_RESET, 0, interfaceIndex + 1),
            // No flow control
            ControlTransfer(REQ_VENDOR_DEVICE_OUT, FTDI_SIO_SET_FLOW, 0, interfaceIndex + 1),
            // 8 data bits, no parity, 1 stop: value 0x0008
            ControlTransfer(REQ_VENDOR_DEVICE_OUT, FTDI_SIO_SET_DATA, 0x0008, interfaceIndex + 1)
        )
        ftdiBaudDivisor(baud)?.let { (value, index) ->
            out += ControlTransfer(
                REQ_VENDOR_DEVICE_OUT, FTDI_SIO_SET_BAUD, value,
                (interfaceIndex + 1) or index
            )
        }
        return out
    }

    /** SIO_SET_MODEM: low byte state (DTR bit0, RTS bit1), high byte mask. */
    fun ftdiModemLines(interfaceIndex: Int, dtr: Boolean, rts: Boolean): ControlTransfer {
        val state = (if (dtr) 0x01 else 0) or (if (rts) 0x02 else 0)
        return ControlTransfer(
            REQ_VENDOR_DEVICE_OUT, FTDI_SIO_SET_MODEM,
            state or 0x0300, interfaceIndex + 1
        )
    }

    /** FTDI prepends 2 modem-status bytes to every bulk-IN packet. */
    const val FTDI_STATUS_BYTES = 2

    // ------------------------------------------------------------------ CDC-ACM

    private const val CDC_SET_LINE_CODING = 0x20
    private const val CDC_SET_CONTROL_LINE_STATE = 0x22

    /** 7-byte line coding: baud LE, stop bits, parity, data bits. */
    fun cdcLineCoding(baud: Int): ByteArray = byteArrayOf(
        (baud and 0xFF).toByte(), ((baud shr 8) and 0xFF).toByte(),
        ((baud shr 16) and 0xFF).toByte(), ((baud shr 24) and 0xFF).toByte(),
        0, // 1 stop bit
        0, // no parity
        8  // 8 data bits
    )

    fun cdcOpen(controlInterfaceIndex: Int, baud: Int): List<ControlTransfer> = listOf(
        ControlTransfer(
            REQ_CLASS_INTERFACE_OUT, CDC_SET_LINE_CODING, 0, controlInterfaceIndex,
            cdcLineCoding(baud)
        ),
        cdcModemLines(controlInterfaceIndex, dtr = true, rts = true)
    )

    fun cdcModemLines(controlInterfaceIndex: Int, dtr: Boolean, rts: Boolean): ControlTransfer =
        ControlTransfer(
            REQ_CLASS_INTERFACE_OUT, CDC_SET_CONTROL_LINE_STATE,
            (if (dtr) 0x01 else 0) or (if (rts) 0x02 else 0),
            controlInterfaceIndex
        )

    // ------------------------------------------------------------------ shared

    fun openTransfers(kind: SerialDriverKind, interfaceIndex: Int, baud: Int): List<ControlTransfer> =
        when (kind) {
            SerialDriverKind.CP210X -> cp210xOpen(interfaceIndex, baud)
            SerialDriverKind.CH34X -> ch34xOpen(baud)
            SerialDriverKind.FTDI -> ftdiOpen(interfaceIndex, baud)
            SerialDriverKind.CDC_ACM -> cdcOpen(interfaceIndex, baud)
            SerialDriverKind.UNKNOWN -> emptyList()
        }

    fun baudTransfers(kind: SerialDriverKind, interfaceIndex: Int, baud: Int): List<ControlTransfer> =
        when (kind) {
            SerialDriverKind.CP210X -> listOf(cp210xBaud(interfaceIndex, baud))
            SerialDriverKind.CH34X -> ch34xBaudRegisters(baud)?.let { regs ->
                listOf(
                    ControlTransfer(REQ_VENDOR_INTERFACE_OUT, CH34X_WRITE_REG, 0x1312, regs.first),
                    ControlTransfer(REQ_VENDOR_INTERFACE_OUT, CH34X_WRITE_REG, 0x0F2C, regs.second)
                )
            } ?: emptyList()
            SerialDriverKind.FTDI -> ftdiBaudDivisor(baud)?.let { (value, index) ->
                listOf(
                    ControlTransfer(
                        REQ_VENDOR_DEVICE_OUT, FTDI_SIO_SET_BAUD, value,
                        (interfaceIndex + 1) or index
                    )
                )
            } ?: emptyList()
            SerialDriverKind.CDC_ACM -> listOf(
                ControlTransfer(
                    REQ_CLASS_INTERFACE_OUT, CDC_SET_LINE_CODING, 0, interfaceIndex,
                    cdcLineCoding(baud)
                )
            )
            SerialDriverKind.UNKNOWN -> emptyList()
        }

    fun modemLineTransfer(
        kind: SerialDriverKind, interfaceIndex: Int, dtr: Boolean, rts: Boolean
    ): ControlTransfer? = when (kind) {
        SerialDriverKind.CP210X -> cp210xModemLines(interfaceIndex, dtr, rts)
        SerialDriverKind.CH34X -> ch34xModemLines(dtr, rts)
        SerialDriverKind.FTDI -> ftdiModemLines(interfaceIndex, dtr, rts)
        SerialDriverKind.CDC_ACM -> cdcModemLines(interfaceIndex, dtr, rts)
        SerialDriverKind.UNKNOWN -> null
    }
}
