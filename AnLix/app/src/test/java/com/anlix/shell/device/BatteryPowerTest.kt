package com.anlix.shell.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryPowerTest {

    private fun compute(
        voltageMv: Int = 4200,
        currentNowUa: Long = 2_000_000,
        charging: Boolean = true,
        discharging: Boolean = false,
        percent: Int = 50
    ) = BatteryPower.compute(
        voltageMv = voltageMv,
        currentNowUa = currentNowUa,
        currentAverageUa = BatteryPower.UNSUPPORTED,
        chargeCounterUah = BatteryPower.UNSUPPORTED,
        energyCounterNwh = BatteryPower.UNSUPPORTED,
        charging = charging,
        discharging = discharging,
        percent = percent
    )

    @Test
    fun chargingPowerIsVoltsTimesAmps() {
        val reading = compute()
        assertEquals(4.2, reading.voltageV!!, 0.001)
        assertEquals(2.0, reading.currentA!!, 0.001)
        assertEquals(8.4, reading.powerW!!, 0.001)
        assertFalse(reading.signCorrected)
        assertFalse(reading.unitCorrected)
    }

    @Test
    fun invertedOemSignIsCorrectedAgainstStatus() {
        // Some OEMs report charging current as negative.
        val reading = compute(currentNowUa = -1_500_000)
        assertEquals(1.5, reading.currentA!!, 0.001)
        assertTrue(reading.signCorrected)

        val discharging = compute(
            currentNowUa = 800_000, charging = false, discharging = true
        )
        assertEquals(-0.8, discharging.currentA!!, 0.001)
        assertTrue(discharging.signCorrected)
        assertTrue(discharging.powerW!! < 0)
    }

    @Test
    fun milliampOemUnitIsCorrected() {
        // 2000 cannot be microamps on an awake phone; it is milliamps.
        val reading = compute(currentNowUa = 2000)
        assertEquals(2.0, reading.currentA!!, 0.001)
        assertTrue(reading.unitCorrected)
    }

    @Test
    fun unsupportedCurrentYieldsNoInventedWatts() {
        val reading = compute(currentNowUa = BatteryPower.UNSUPPORTED)
        assertNull(reading.currentA)
        assertNull(reading.powerW)
        val verdict = BatteryPower.chargerVerdict(reading, plugged = true, charging = true)
        assertTrue(verdict, verdict.contains("does not report live current"))
    }

    @Test
    fun garbageCurrentIsRefused() {
        assertNull(compute(currentNowUa = 999_000_000).currentA)
        assertNull(compute(voltageMv = 0).voltageV)
        assertNull(compute(voltageMv = -1).powerW)
    }

    @Test
    fun chargeAndEnergyCountersConvert() {
        val reading = BatteryPower.compute(
            voltageMv = 3900,
            currentNowUa = 1_000_000,
            currentAverageUa = 900_000,
            chargeCounterUah = 2_500_000,
            energyCounterNwh = 9_750_000_000,
            charging = true,
            discharging = false,
            percent = 50
        )
        assertEquals(0.9, reading.averageCurrentA!!, 0.001)
        assertEquals(2500.0, reading.chargeCounterMah!!, 0.001)
        assertEquals(9.75, reading.energyCounterWh!!, 0.001)
        assertEquals(5000.0, reading.estimatedFullMah!!, 0.001)
    }

    @Test
    fun chargerVerdictTiersAndWeakCharger() {
        val fast = compute(currentNowUa = 4_500_000) // 4.2V * 4.5A = 18.9W
        assertTrue(
            BatteryPower.chargerVerdict(fast, plugged = true, charging = true)
                .contains("18-25 W")
        )
        val weak = compute(currentNowUa = -100_000, charging = false)
        val verdict = BatteryPower.chargerVerdict(weak, plugged = true, charging = false)
        assertTrue(verdict, verdict.contains("not gaining power"))
        val unplugged = BatteryPower.chargerVerdict(
            compute(currentNowUa = -500_000, charging = false, discharging = true),
            plugged = false, charging = false
        )
        assertTrue(unplugged, unplugged.contains("Discharging"))
    }
}
