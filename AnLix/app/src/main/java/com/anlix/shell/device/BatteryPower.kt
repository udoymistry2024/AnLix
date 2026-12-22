package com.anlix.shell.device

import kotlin.math.abs

/**
 * Live battery power math for `anlix battery`, kept pure so the sign and
 * unit rules are unit-testable.
 *
 * Android exposes three different things that are easy to conflate:
 *  - EXTRA_VOLTAGE: battery terminal voltage, millivolts (not charger volts).
 *  - BATTERY_PROPERTY_CURRENT_NOW: instantaneous current into/out of the
 *    battery, microamps. The documented sign is "positive when charging",
 *    but a number of OEMs ship it inverted, and some report milliamps
 *    instead of microamps. There is no API to ask which.
 *  - BATTERY_PROPERTY_CURRENT_AVERAGE / ENERGY_COUNTER / CHARGE_COUNTER:
 *    optional; many phones return Long.MIN_VALUE (unsupported).
 *
 * So this object normalises what it can, labels what it cannot prove, and
 * never invents a watt figure from missing inputs. The watt number is
 * battery-side power (V_batt x I_batt), which is what the charger actually
 * delivers into the cell after conversion losses — close to, but always a
 * bit below, the charger's nameplate output.
 */
object BatteryPower {

    /** BatteryManager returns this for an unsupported property. */
    const val UNSUPPORTED: Long = Long.MIN_VALUE

    data class Reading(
        /** Battery terminal voltage in volts, null when unreported. */
        val voltageV: Double?,
        /** Signed current in amps; positive = into the battery (charging). */
        val currentA: Double?,
        /** Signed power in watts; positive = into the battery. */
        val powerW: Double?,
        /** True when the raw current sign had to be flipped to match status. */
        val signCorrected: Boolean,
        /** True when the raw current looked like mA, not the documented uA. */
        val unitCorrected: Boolean,
        /** Average current in amps when the phone reports it. */
        val averageCurrentA: Double?,
        /** Remaining charge in mAh when the phone reports it. */
        val chargeCounterMah: Double?,
        /** Remaining energy in Wh when the phone reports it. */
        val energyCounterWh: Double?,
        /** Design/full capacity in mAh from BATTERY_PROPERTY_CAPACITY is %, so
         * this is derived only when both charge counter and percent exist. */
        val estimatedFullMah: Double?
    )

    /**
     * @param voltageMv EXTRA_VOLTAGE, or <=0 when absent.
     * @param currentNowUa BATTERY_PROPERTY_CURRENT_NOW raw value.
     * @param currentAverageUa BATTERY_PROPERTY_CURRENT_AVERAGE raw value.
     * @param chargeCounterUah BATTERY_PROPERTY_CHARGE_COUNTER raw value.
     * @param energyCounterNwh BATTERY_PROPERTY_ENERGY_COUNTER raw value.
     * @param charging true only when status is CHARGING (not FULL).
     * @param discharging true when status is DISCHARGING.
     * @param percent battery percent 0..100, or -1.
     */
    fun compute(
        voltageMv: Int,
        currentNowUa: Long,
        currentAverageUa: Long,
        chargeCounterUah: Long,
        energyCounterNwh: Long,
        charging: Boolean,
        discharging: Boolean,
        percent: Int
    ): Reading {
        val voltageV = if (voltageMv in 1000..20000) voltageMv / 1000.0 else null

        val now = normaliseCurrent(currentNowUa, charging, discharging)
        val avg = normaliseCurrent(currentAverageUa, charging, discharging)
        val currentA = now?.amps
        val powerW = if (voltageV != null && currentA != null) voltageV * currentA else null

        val chargeMah = if (chargeCounterUah != UNSUPPORTED && chargeCounterUah > 0) {
            chargeCounterUah / 1000.0
        } else null
        val energyWh = if (energyCounterNwh != UNSUPPORTED && energyCounterNwh > 0) {
            energyCounterNwh / 1_000_000_000.0
        } else null
        val fullMah = if (chargeMah != null && percent in 1..100) {
            chargeMah * 100.0 / percent
        } else null

        return Reading(
            voltageV = voltageV,
            currentA = currentA,
            powerW = powerW,
            signCorrected = now?.signCorrected == true,
            unitCorrected = now?.unitCorrected == true,
            averageCurrentA = avg?.amps,
            chargeCounterMah = chargeMah,
            energyCounterWh = energyWh,
            estimatedFullMah = fullMah
        )
    }

    private data class Normalised(
        val amps: Double,
        val signCorrected: Boolean,
        val unitCorrected: Boolean
    )

    private fun normaliseCurrent(raw: Long, charging: Boolean, discharging: Boolean): Normalised? {
        if (raw == UNSUPPORTED || raw == 0L) return null
        var microamps = raw.toDouble()
        var unitCorrected = false
        // Documented unit is uA, so a real phone current is 10^5..10^7.
        // A magnitude under 20000 cannot be microamps for a phone that is
        // awake (that would be <20 mA); those OEMs report milliamps.
        if (abs(microamps) < 20_000.0) {
            microamps *= 1000.0
            unitCorrected = true
        }
        // Implausible even after that (e.g. a garbage sentinel): refuse.
        if (abs(microamps) > 20_000_000.0) return null
        var amps = microamps / 1_000_000.0
        var signCorrected = false
        // Trust the charge status over the raw sign: some OEMs invert it.
        // Only flip when the status is unambiguous and the magnitude is
        // clearly not idle noise.
        if (abs(amps) > 0.02) {
            if (charging && amps < 0) { amps = -amps; signCorrected = true }
            if (discharging && amps > 0) { amps = -amps; signCorrected = true }
        }
        return Normalised(amps, signCorrected, unitCorrected)
    }

    /** One-line verdict a user can act on when checking a charger. */
    fun chargerVerdict(reading: Reading, plugged: Boolean, charging: Boolean): String {
        val watts = reading.powerW ?: return if (plugged) {
            "This phone does not report live current, so charger wattage cannot " +
                "be measured here. Watch the percent over 10 minutes instead."
        } else {
            "Unplugged: plug in a charger and run 'anlix battery' again to " +
                "measure what it delivers."
        }
        if (!plugged) {
            return "Discharging at ${fmt(abs(watts))} W right now."
        }
        if (!charging || watts <= 0.05) {
            return "Plugged in but the battery is not gaining power " +
                "(${fmt(watts)} W) — charger/cable is too weak, or the battery " +
                "is full / charge-limited by temperature."
        }
        val tier = when {
            watts < 4.5 -> "about a 5 W (5V/1A) class charge"
            watts < 9.0 -> "about a 10 W (5V/2A) class charge"
            watts < 14.0 -> "about a 15 W class charge"
            watts < 22.0 -> "about an 18-25 W fast charge"
            watts < 40.0 -> "about a 30-45 W fast charge"
            else -> "a high-wattage fast charge"
        }
        return "Charger is delivering ${fmt(watts)} W into the battery — $tier. " +
            "Battery-side watts run a little below the charger's printed " +
            "rating (conversion loss + phone's own use), and taper as the " +
            "battery fills, so measure below ~70% for the charger's best."
    }

    fun fmt(value: Double): String =
        String.format(java.util.Locale.US, "%.2f", value)

    fun fmtSigned(value: Double): String =
        (if (value >= 0) "+" else "-") + fmt(abs(value))
}
