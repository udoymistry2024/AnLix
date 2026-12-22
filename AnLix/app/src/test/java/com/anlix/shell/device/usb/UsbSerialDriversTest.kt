package com.anlix.shell.device.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbSerialDriversTest {

    @Test
    fun knownChipsResolveToDrivers() {
        assertEquals(
            SerialDriverKind.CP210X,
            UsbSerialDrivers.kindFor(0x10C4, 0xEA60, listOf(255))
        )
        assertEquals(
            SerialDriverKind.CH34X,
            UsbSerialDrivers.kindFor(0x1A86, 0x7523, listOf(255))
        )
        assertEquals(
            SerialDriverKind.CH34X,
            UsbSerialDrivers.kindFor(0x1A86, 0x55D4, listOf(255))
        )
        assertEquals(
            SerialDriverKind.FTDI,
            UsbSerialDrivers.kindFor(0x0403, 0x6001, listOf(255))
        )
        assertEquals(
            SerialDriverKind.CDC_ACM,
            UsbSerialDrivers.kindFor(0x2341, 0x0043, listOf(2, 10))
        )
        assertEquals(
            SerialDriverKind.CDC_ACM,
            UsbSerialDrivers.kindFor(0x303A, 0x1001, listOf(2, 10))
        )
    }

    @Test
    fun unknownVendorWithCdcClassesIsCdcAndStorageIsUnknown() {
        assertEquals(
            SerialDriverKind.CDC_ACM,
            UsbSerialDrivers.kindFor(0x1234, 0x5678, listOf(2, 10))
        )
        // Mass storage class 8 must never be claimed as serial.
        assertEquals(
            SerialDriverKind.UNKNOWN,
            UsbSerialDrivers.kindFor(0x0781, 0x5567, listOf(8))
        )
    }

    @Test
    fun ch34xBaudRegistersMatchKernelFormula() {
        // 115200: factor 13304 -> encoded 0xCC08 -> a=0xCC03, b=0x08
        assertEquals(0xCC03 to 0x08, UsbSerialDrivers.ch34xBaudRegisters(115200))
        // 9600: factor shifted once -> a=0xB202
        assertEquals(0xB202, UsbSerialDrivers.ch34xBaudRegisters(9600)!!.first)
        assertTrue(UsbSerialDrivers.ch34xBaudRegisters(74880) != null)
        assertNull(UsbSerialDrivers.ch34xBaudRegisters(0))
        assertNull(UsbSerialDrivers.ch34xBaudRegisters(10))
    }

    @Test
    fun cp210xBaudIsLittleEndianAndModemLinesMasked() {
        val baud = UsbSerialDrivers.cp210xBaud(0, 115200)
        assertEquals(0x1E, baud.request)
        assertTrue(
            baud.data!!.contentEquals(byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00))
        )
        val lines = UsbSerialDrivers.cp210xModemLines(0, dtr = true, rts = false)
        assertEquals(0x0301, lines.value)
        val both = UsbSerialDrivers.cp210xModemLines(0, dtr = true, rts = true)
        assertEquals(0x0303, both.value)
    }

    @Test
    fun ch34xModemLinesAreActiveLow() {
        val asserted = UsbSerialDrivers.ch34xModemLines(dtr = true, rts = true)
        assertEquals(0xFF and (1 shl 5).inv() and (1 shl 6).inv(), asserted.value)
        val idle = UsbSerialDrivers.ch34xModemLines(dtr = false, rts = false)
        assertEquals(0xFF, idle.value)
    }

    @Test
    fun ftdiBaudDivisorApproximatesStandardRates() {
        for (baud in listOf(9600, 57600, 115200, 460800, 921600)) {
            val (value, _) = UsbSerialDrivers.ftdiBaudDivisor(baud)!!
            assertTrue("divisor for $baud", value != 0)
        }
        // 115200 -> divisor 26.0625 -> encoded 26 | (fracCode[0.0625? no:
        // 3MHz/115200 = 26.0417, nearest eighth is 26.0) = 26
        assertEquals(26, UsbSerialDrivers.ftdiBaudDivisor(115200)!!.first and 0x3FFF)
        assertNull(UsbSerialDrivers.ftdiBaudDivisor(0))
    }

    @Test
    fun cdcLineCodingIs8n1() {
        val coding = UsbSerialDrivers.cdcLineCoding(115200)
        assertEquals(7, coding.size)
        assertEquals(0x00, coding[0].toInt() and 0xFF)
        assertEquals(0xC2, coding[1].toInt() and 0xFF)
        assertEquals(0x01, coding[2].toInt() and 0xFF)
        assertEquals(0, coding[4].toInt()) // 1 stop bit
        assertEquals(0, coding[5].toInt()) // no parity
        assertEquals(8, coding[6].toInt()) // 8 data bits
    }

    @Test
    fun openTransfersExistForEveryDriver() {
        for (kind in SerialDriverKind.entries) {
            val transfers = UsbSerialDrivers.openTransfers(kind, 0, 115200)
            if (kind == SerialDriverKind.UNKNOWN) {
                assertTrue(transfers.isEmpty())
            } else {
                assertTrue("$kind open sequence", transfers.isNotEmpty())
            }
        }
    }
}
