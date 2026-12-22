package com.anlix.shell.device

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.provider.Settings
import android.telephony.TelephonyManager
import com.anlix.shell.device.DeviceCommands.Action
import java.lang.reflect.Method

/**
 * The optional elevated path for `anlix wifi|data|airplane|bluetooth`.
 *
 * A normal app legally cannot flip these radios, so this object only ever acts when the
 * user handed it a real capability, and it verifies the effect instead of trusting the
 * call's return value:
 *
 *  - `WRITE_SECURE_SETTINGS` granted once by adb makes the global settings writes stick,
 *    and those can be read back.
 *  - Shizuku is *detected* and reported. Driving it needs its generated AIDL stubs, and
 *    hand-writing binder transactions against an unstable protocol would fail silently on
 *    some phones, so the bridge refuses to pretend and falls back to the system panel.
 *
 * Nothing here changes behaviour when no capability exists: [setWireless] returns null and
 * the caller opens the panel with an explanation.
 */
object ShizukuBridge {

    private const val PREFS = "anlix_bridge"
    private const val KEY_ELEVATED = "elevated_toggles"
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val GLOBAL_MOBILE_DATA = "mobile_data"

    /** True when some elevated route exists at all — used to offer the setting. */
    fun available(context: Context): Boolean =
        hasSecureSettings(context) || isShizukuPresent(context)

    /** True when the user turned the bridge on *and* a route that can actually act is granted. */
    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ELEVATED, false) && hasSecureSettings(context)

    /** @return false when there is no acting route, so the switch cannot be meaningfully on. */
    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        if (enabled && !hasSecureSettings(context)) return false
        prefs(context).edit().putBoolean(KEY_ELEVATED, enabled).apply()
        return true
    }

    fun hasSecureSettings(context: Context): Boolean =
        // checkPermission(perm, -1, -1) is always denied: -1 is not a real
        // pid/uid, so the bridge could never act even after the adb grant.
        androidx.core.content.ContextCompat.checkSelfPermission(
            context, Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED

    fun isShizukuPresent(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0) != null
    }.getOrDefault(false) || runCatching {
        context.packageManager.resolveContentProvider(SHIZUKU_PACKAGE, 0) != null
    }.getOrDefault(false)

    /**
     * Attempts a real toggle.
     *
     * @return `true`/`false` only when the change was applied *and* read back; `null`
     *         means "this route cannot do it" and the caller must fall back to the panel.
     */
    fun setWireless(context: Context, action: Action, turnOn: Boolean): Boolean? = when (action) {
        // Writing AIRPLANE_MODE_ON alone does not switch the radios: the
        // ACTION_AIRPLANE_MODE_CHANGED broadcast that drives them is a
        // protected system broadcast an app cannot send. Claiming success
        // from the setting read-back would be a lie, so fall back to the
        // panel (null) instead.
        Action.AIRPLANE -> null
        Action.MOBILE_DATA -> writeGlobalInt(context, GLOBAL_MOBILE_DATA, turnOn) {
            readMobileData(context)
        }
        Action.WIFI -> reflectWifi(context, turnOn)
        Action.BLUETOOTH -> reflectBluetooth(context, turnOn)
        else -> null
    }

    private fun writeGlobalInt(
        context: Context,
        key: String,
        turnOn: Boolean,
        readBack: () -> Boolean?
    ): Boolean? {
        if (!hasSecureSettings(context)) return null
        val written = runCatching {
            Settings.Global.putInt(context.contentResolver, key, if (turnOn) 1 else 0)
        }.getOrDefault(false)
        if (!written) return null
        return if (awaitState(turnOn, readBack)) true else null
    }

    /**
     * Radio state changes are asynchronous: an immediate read-back reports
     * the old state and turns a real success into a false failure. Poll
     * briefly for the expected state. Callers run off the main thread
     * (device bridge observer), so the short sleep is safe.
     */
    private fun awaitState(expected: Boolean, read: () -> Boolean?): Boolean {
        repeat(20) {
            if (read() == expected) return true
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return read() == expected
            }
        }
        return read() == expected
    }

    // isDataEnabled is permission-gated on some API levels; a SecurityException is
    // reported as "unknown" rather than guessed at.
    @SuppressLint("MissingPermission")
    private fun readMobileData(context: Context): Boolean? {
        val manager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            ?: return null
        return runCatching { manager.isDataEnabled }.getOrNull()
    }

    /** Hidden since Android 10 on the public API; only a granted system capability makes it work. */
    private fun reflectWifi(context: Context, turnOn: Boolean): Boolean? {
        if (!hasSecureSettings(context)) return null
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return null
        val method = runCatching { WifiManager::class.java.getMethod("setWifiEnabled", Boolean::class.javaPrimitiveType) }.getOrNull()
            ?: return null
        val accepted = runCatching { (method.invoke(wifi, turnOn) as? Boolean) == true }.getOrDefault(false)
        if (!accepted) return null
        return if (awaitState(turnOn) { runCatching { wifi.isWifiEnabled }.getOrNull() }) true else null
    }

    /** `enable()`/`disable()` were removed from the public API in Android 13. */
    private fun reflectBluetooth(context: Context, turnOn: Boolean): Boolean? {
        if (!hasSecureSettings(context)) return null
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: return null
        val method = runCatching {
            BluetoothAdapter::class.java.getMethod(if (turnOn) "enable" else "disable")
        }.getOrNull() ?: return null
        val accepted = runCatching { (method.invoke(adapter) as? Boolean) == true }.getOrDefault(false)
        if (!accepted) return null
        return if (awaitState(turnOn) { runCatching { adapter.isEnabled }.getOrNull() }) true else null
    }

    /** Exact wording for `anlix shizuku status` — what the bridge can and cannot do here. */
    fun describe(context: Context): String = buildString {
        append("secure settings : ${if (hasSecureSettings(context)) "granted" else "not granted"}\n")
        append("shizuku         : ${if (isShizukuPresent(context)) "installed" else "absent"}\n")
        append("bridge switch   : ${if (prefs(context).getBoolean(KEY_ELEVATED, false)) "on" else "off"}\n")
        append("effect          : ")
        append(
            when {
                isEnabled(context) -> "anlix wifi/data/bluetooth act directly and verify the result; airplane still opens the panel (Android reserves its broadcast).\n"
                hasSecureSettings(context) -> "capability is ready but switched off: run 'anlix shizuku enable'.\n"
                else -> "no acting route, so toggles open the system panel and explain why.\n" +
                    "To unlock real toggles: adb shell pm grant " +
                    "${context.packageName} android.permission.WRITE_SECURE_SETTINGS\n"
            }
        )
        if (isShizukuPresent(context) && !hasSecureSettings(context)) {
            append(
                "\nShizuku is installed but AnLix does not bundle its client library, so those\n" +
                    "toggles stay panel-based; the adb grant above is the supported route.\n"
            )
        }
    }.trimEnd()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
