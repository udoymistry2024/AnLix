package com.anlix.shell.device

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.WallpaperManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.anlix.shell.R
import com.anlix.shell.device.DeviceCommands.Action
import com.anlix.shell.device.DeviceCommands.Panel
import com.anlix.shell.runtime.ParityEnv
import com.anlix.shell.runtime.UbuntuRuntime
import com.anlix.shell.storage.AccessMode
import com.anlix.shell.storage.StorageVolumeScanner
import com.anlix.shell.storage.VolumeDescriptor
import com.anlix.shell.storage.VolumeNaming
import com.anlix.shell.util.AnLixLog
import com.anlix.shell.util.RootfsIpcPaths
import com.anlix.shell.util.StorageHelper
import java.io.File

/**
 * Executes the phone side of an `anlix` command.
 *
 * The rule this class lives by: a command either does something real, opens the exact
 * system UI that can do it (with a tap-target notification as backup, because a
 * background activity start can be dropped silently), or says plainly why it cannot.
 * Returning exit 0 for a no-op would be worse than admitting the ceiling.
 */
class DeviceControl(
    private val context: Context,
    private val runtimeProvider: () -> UbuntuRuntime
) {

    companion object {
        private const val TAG = "DeviceControl"
        const val BRIDGE_CHANNEL_ID = "anlix_bridge"
        private const val USER_NOTIFICATION_ID = 2400
        private const val NOTIFICATION_ID_BASE = 2500
        private const val MAX_REASONABLE_MS = 5_000L
        private const val MAX_WALLPAPER_BYTES = 20L * 1024L * 1024L
    }

    sealed class Outcome {
        data class Text(val exit: Int, val body: String) : Outcome()

        /**
         * Something only the user can finish: [intent] is started and mirrored into a
         * notification so the handoff survives Android dropping a background start.
         */
        data class Handoff(
            val intent: Intent,
            val exit: Int,
            val body: String,
            val title: String
        ) : Outcome()
    }

    private val extras by lazy { DeviceExtras(context, runtimeProvider) }
    private val serial by lazy { DeviceSerial(context, runtimeProvider, extras::guestToHost) }

    suspend fun execute(action: Action, args: List<String>): Outcome = when (action) {
        Action.BATTERY -> battery()
        Action.NETWORK -> network()
        Action.DEVICE -> deviceInfo()
        Action.STORAGE_LIST -> storageList(showSizes = false)
        Action.STORAGE_DF -> storageList(showSizes = true)
        Action.STORAGE_IMPORT -> storageImport(args)
        Action.USB_LIST -> usbList()
        Action.NOTIFY -> notify(args)
        Action.VIBRATE -> vibrate(args)
        Action.VOLUME_GET -> volumeGet()
        Action.VOLUME_SET -> volumeSet(args)
        Action.VOLUME_MUTE -> volumeMute(args)
        Action.RINGER -> ringer(args)
        Action.DND -> dnd(args)
        Action.BRIGHTNESS_GET -> brightnessGet()
        Action.BRIGHTNESS_SET -> brightnessSet(args)
        Action.WALLPAPER -> wallpaper(args)
        Action.WIFI -> toggleWireless(Action.WIFI, args)
        Action.MOBILE_DATA -> toggleWireless(Action.MOBILE_DATA, args)
        Action.AIRPLANE -> toggleWireless(Action.AIRPLANE, args)
        Action.BLUETOOTH -> bluetooth(args)
        Action.OPEN_PANEL -> openPanel(args)
        Action.CHECK -> check()
        Action.SHIZUKU -> shizuku(args)
        Action.TORCH -> extras.torch(args)
        Action.CAMERA_INFO -> extras.cameraInfo()
        Action.CAMERA_PHOTO -> extras.cameraPhoto(args)
        Action.CLIPBOARD_GET -> extras.clipboardGet()
        Action.CLIPBOARD_SET -> extras.clipboardSet(args)
        Action.TOAST -> extras.toast(args)
        Action.LOCATION -> extras.location()
        Action.SENSOR_LIST -> extras.sensorList()
        Action.SENSOR_READ -> extras.sensorRead(args)
        Action.WIFI_INFO -> extras.wifiInfo()
        Action.WIFI_SCAN -> extras.wifiScan()
        Action.TELEPHONY -> extras.telephony()
        Action.MEDIA_SCAN -> extras.mediaScan(args)
        Action.SHARE -> extras.share(args)
        Action.TTS -> extras.ttsSpeak(args)
        Action.DOWNLOAD -> extras.download(args)
        Action.IR_INFO -> extras.irInfo()
        Action.RECORD -> extras.record(args)
        Action.MEDIA_PLAY -> extras.mediaPlay(args)
        Action.MEDIA_PAUSE -> extras.mediaPause()
        Action.MEDIA_STOP -> extras.mediaStop()
        Action.NOTIFY_CLEAR -> notifyClear()
        Action.SERIAL -> serial.serial(args)
        Action.FLASH -> serial.flash(args)
    }

    private fun notifyClear(): Outcome {
        notificationManager()?.cancelAll()
        return Outcome.Text(0, "AnLix notifications cleared.")
    }

    // ------------------------------------------------------------------ info

    private fun battery(): Outcome.Text {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return Outcome.Text(1, "anlix battery: Android reported no battery state")
        val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val statusCode = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val statusName = when (statusCode) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            BatteryManager.BATTERY_STATUS_FULL -> "full"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not charging"
            else -> "unknown"
        }
        val pluggedCode = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val plugged = when (pluggedCode) {
            BatteryManager.BATTERY_PLUGGED_AC -> "AC"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            0 -> "unplugged"
            else -> "multiple"
        }
        val tempTenths = sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
        val temperature = if (tempTenths >= 0) "${tempTenths / 10}.${tempTenths % 10} °C" else "unknown"
        val health = when (sticky.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
            else -> "unknown"
        }
        val tech = sticky.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY).orEmpty().ifBlank { "unknown" }

        // Live electricals. EXTRA_VOLTAGE is battery volts (mV); current
        // comes from BatteryManager properties, which are optional and
        // OEM-quirky (sign/unit) — BatteryPower normalises and labels.
        fun property(id: Int): Long = runCatching {
            batteryManager?.getLongProperty(id) ?: BatteryPower.UNSUPPORTED
        }.getOrDefault(BatteryPower.UNSUPPORTED)
        // FULL is not CHARGING: at full the current is ~0 or slightly
        // negative, and treating it as charging would flip its sign and
        // report a phantom charger wattage.
        val charging = statusCode == BatteryManager.BATTERY_STATUS_CHARGING
        val reading = BatteryPower.compute(
            voltageMv = sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1),
            currentNowUa = property(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
            currentAverageUa = property(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE),
            chargeCounterUah = property(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
            energyCounterNwh = property(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER),
            charging = charging,
            discharging = statusCode == BatteryManager.BATTERY_STATUS_DISCHARGING,
            percent = percent
        )
        val voltageLine = reading.voltageV?.let { "${BatteryPower.fmt(it)} V (battery)" }
            ?: "not reported by this phone"
        val currentLine = reading.currentA?.let {
            "${BatteryPower.fmtSigned(it)} A" +
                (if (it >= 0) " (into battery)" else " (out of battery)") +
                (if (reading.signCorrected) " [sign corrected: OEM reports it inverted]" else "") +
                (if (reading.unitCorrected) " [unit corrected: OEM reports mA, not uA]" else "")
        } ?: "not reported by this phone (no live current sensor exposed)"
        val powerLine = reading.powerW?.let {
            "${BatteryPower.fmtSigned(it)} W (battery-side: volts x amps)"
        } ?: "cannot be measured on this phone"
        val extraLines = buildString {
            reading.averageCurrentA?.let {
                append("avg current: ${BatteryPower.fmtSigned(it)} A\n")
            }
            reading.chargeCounterMah?.let {
                append("charge left: ${BatteryPower.fmt(it)} mAh")
                reading.estimatedFullMah?.let { full ->
                    append(" of ~${full.toInt()} mAh full (estimated)")
                }
                append("\n")
            }
            reading.energyCounterWh?.let {
                append("energy left: ${BatteryPower.fmt(it)} Wh\n")
            }
        }
        val verdict = BatteryPower.chargerVerdict(
            reading, plugged = pluggedCode != 0, charging = charging
        )
        return Outcome.Text(
            0,
            "level      : $percent%\n" +
                "status     : $statusName ($plugged)\n" +
                "voltage    : $voltageLine\n" +
                "current    : $currentLine\n" +
                "power      : $powerLine\n" +
                extraLines +
                "health     : $health\n" +
                "temperature: $temperature\n" +
                "technology : $tech\n" +
                "power saver: ${if (powerManager?.isPowerSaveMode == true) "on" else "off"}\n" +
                "\n$verdict"
        )
    }

    private fun network(): Outcome.Text {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return Outcome.Text(1, "anlix net: no connectivity service")
        val network = cm.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        if (caps == null) return Outcome.Text(0, "no active network with internet capability")
        val transports = buildString {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) append("wifi ")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) append("cellular ")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) append("ethernet ")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) append("vpn ")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) append("bluetooth ")
        }.trim().ifBlank { "unknown" }
        val props = network?.let { cm.getLinkProperties(it) }
        val dns = props?.dnsServers?.joinToString(" ") { it.hostAddress ?: "?" } ?: "none"
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val ssid = if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            runCatching {
                @Suppress("DEPRECATION")
                wifiManager?.connectionInfo?.ssid?.trim('"').orEmpty()
            }.getOrDefault("").ifBlank { "hidden" }
        } else "-"
        return Outcome.Text(
            0,
            "transports : $transports\n" +
                "interface  : ${props?.interfaceName ?: "-"}\n" +
                "metered    : ${if (cm.isActiveNetworkMetered) "yes" else "no"}\n" +
                "internet   : ${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)}\n" +
                "validated  : ${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}\n" +
                "dns        : $dns\n" +
                "wifi ssid  : $ssid\n" +
                "airplane   : ${if (isAirplaneOn()) "on" else "off"}"
        )
    }

    private fun deviceInfo(): Outcome.Text {
        val jvm = Runtime.getRuntime()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memoryInfo = activityManager?.let { manager ->
            ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }
        }
        val usedHeap = jvm.totalMemory() - jvm.freeMemory()
        return Outcome.Text(
            0,
            "manufacturer: ${Build.MANUFACTURER}\n" +
                "model       : ${Build.MODEL}\n" +
                "product     : ${Build.PRODUCT}\n" +
                "android     : ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
                "abi         : ${Build.SUPPORTED_ABIS.joinToString(", ")}\n" +
                "cpu cores   : ${jvm.availableProcessors()}\n" +
                "total ram   : ${memoryInfo?.let { VolumeNaming.formatBytes(it.totalMem) } ?: "-"}\n" +
                "avail ram   : ${memoryInfo?.let { VolumeNaming.formatBytes(it.availMem) } ?: "-"}\n" +
                "low memory  : ${if (memoryInfo?.lowMemory == true) "yes" else "no"}\n" +
                "app heap    : ${VolumeNaming.formatBytes(usedHeap)} used of ${VolumeNaming.formatBytes(jvm.maxMemory())} max\n" +
                "linux mode  : ${if (runtimeProvider().isRooted) "chroot (root)" else "PRoot (rootless)"}"
        )
    }

    // ---------------------------------------------------------------- storage

    private fun storageList(showSizes: Boolean): Outcome.Text {
        val volumes = StorageVolumeScanner(context).scan()
        runtimeProvider().writeVolumesJson(volumes)
        if (volumes.isEmpty()) {
            return Outcome.Text(
                0,
                "No storage volume is enumerable right now.\n" +
                    "If a pendrive or SD card is plugged in, grant all-files access:\n" +
                    "  anlix open storage"
            )
        }
        val body = buildString {
            append("DEVICE            STATE     ACCESS         UBUNTU PATH\n")
            volumes.forEach { volume ->
                val name = volume.label.padEnd(17).take(17)
                val state = volume.state.padEnd(9).take(9)
                val access = volume.accessMode.name.lowercase().padEnd(14).take(14)
                val path = (volume.importedPath ?: volume.guestPath ?: "-").take(30)
                append("$name $state $access $path")
                if (showSizes) {
                    append("   ")
                    append(
                        if (volume.totalBytes > 0)
                            "${VolumeNaming.formatBytes(volume.totalBytes - volume.freeBytes)}" +
                                "/${VolumeNaming.formatBytes(volume.totalBytes)}" +
                                " (${volume.usedPercent}%)"
                        else "-"
                    )
                }
                append('\n')
            }
            append("\n")
            volumes.forEach { volume -> append(verdictFor(volume)).append('\n') }
        }
        return Outcome.Text(0, body.trimEnd())
    }

    private fun verdictFor(volume: VolumeDescriptor): String = when {
        volume.importedPath != null ->
            "${volume.label}: imported copy is readable at ${volume.importedPath} (files are copies, not live)."
        volume.accessMode == AccessMode.ALL_FILES_BIND && volume.primary ->
            "Internal storage is live at /sdcard."
        volume.accessMode == AccessMode.ALL_FILES_BIND ->
            "${volume.label}: live at ${volume.guestPath}${if (volume.readOnly) " (read-only)" else ""}."
        volume.accessMode == AccessMode.SAF_TREE ->
            "${volume.label}: this OEM blocks direct app reads of removable media. " +
                "Import it: anlix storage import ${volume.label}"
        volume.accessMode == AccessMode.APP_STAGING ->
            "${volume.label}: only AnLix's own folder is reachable. Grant all-files access: anlix open storage"
        else ->
            "${volume.label}: not readable (state ${volume.state}). Re-seat it, or export it from Android first."
    }

    private fun storageImport(args: List<String>): Outcome {
        val requested = args.firstOrNull().orEmpty()
        val volumes = StorageVolumeScanner(context).scan()
        runtimeProvider().writeVolumesJson(volumes)
        // An unknown label must fail, not silently import some other volume.
        val target = volumes.firstOrNull { it.label.equals(requested, ignoreCase = true) }
            ?: (if (requested.isBlank()) {
                volumes.firstOrNull { !it.primary && it.accessMode == AccessMode.SAF_TREE }
            } else null)
            ?: return if (requested.isBlank()) {
                Outcome.Text(
                    1,
                    "anlix storage import: nothing importable is mounted. Plug in a device, " +
                        "then run 'anlix storage list'."
                )
            } else {
                Outcome.Text(1, "anlix storage import: no volume called '$requested'. Try 'anlix storage list'.")
            }

        if (target.guestPath != null && target.accessMode == AccessMode.ALL_FILES_BIND) {
            return Outcome.Text(
                0,
                "'${target.label}' is already live at ${target.guestPath} — no import needed. " +
                    "Use it directly."
            )
        }

        val intent = Intent("com.anlix.shell.action.IMPORT_VOLUME")
            .setClassName(context.packageName, "com.anlix.shell.ui.SettingsActivity")
            .putExtra("import_label", target.label)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return Outcome.Handoff(
            intent = intent,
            exit = 0,
            title = "Import ${target.label}",
            body = "Choosing the folder for '${target.label}' copies it into /mnt/${target.label}.\n" +
                "Android gives no POSIX path for a SAF folder, so this is a copy (capped at " +
                "${VolumeNaming.formatBytes(StorageHelper.DEFAULT_IMPORT_BUDGET_BYTES)}); cancel in Settings any time.\n" +
                (if (target.guestPath == null) "" else "A panel may not appear if AnLix is backgrounded — tap the notification.")
        )
    }

    private fun usbList(): Outcome.Text {
        val hasHost = context.packageManager.hasSystemFeature("android.hardware.usb.host")
        val manager = context.getSystemService(Context.USB_SERVICE) as? android.hardware.usb.UsbManager
        val devices = manager?.deviceList.orEmpty()
        if (!hasHost) {
            return Outcome.Text(
                0,
                "This phone has no USB host (OTG) capability, so nothing plugged into the " +
                    "port can be seen. Check Settings → USB for an OTG switch on some OEMs."
            )
        }
        if (devices.isEmpty()) {
            return Outcome.Text(
                0,
                "USB host is available, but no device is attached right now.\n" +
                    "If a pendrive is plugged in and shows nothing, enable OTG in the " +
                    "system USB settings (some OEMs keep the port in charge-only mode)."
            )
        }
        val body = buildString {
            append("Attached USB devices (UsbManager):\n")
            devices.values.forEach { device ->
                val massStorage = (0 until device.interfaceCount).any {
                    device.getInterface(it).interfaceClass == 8
                }
                append("  ${device.deviceName}  vendor=0x${device.vendorId.toString(16)} " +
                    "product=0x${device.productId.toString(16)}  ${device.productName ?: "?"} " +
                    "[${device.interfaceCount} interface(s)]\n")
                val serialKind = com.anlix.shell.device.usb.UsbSerialDrivers.kindFor(
                    device.vendorId, device.productId,
                    (0 until device.interfaceCount).map { device.getInterface(it).interfaceClass }
                )
                if (serialKind != com.anlix.shell.device.usb.SerialDriverKind.UNKNOWN) {
                    append("    serial chip (${serialKind.label}). Use 'anlix serial list', " +
                        "'anlix serial monitor', or 'anlix flash esp32 <app.bin>'.\n")
                }
                if (massStorage) {
                    append("    mass-storage class detected. Android exposes this device only as " +
                        "raw USB endpoints, not as a filesystem.\n")
                    append("    Use 'anlix storage list' — the OS mounts it as a volume, and AnLix " +
                        "reaches it there or through 'anlix storage import'.\n")
                }
            }
            append("\nNot possible without root: /dev/bus/usb, /dev/sd*, mounting exFAT/NTFS " +
                "inside Ubuntu, or acting as an MTP initiator.")
        }
        return Outcome.Text(0, body)
    }

    // ---------------------------------------------------------------- actions

    private fun notify(args: List<String>): Outcome {
        // POST_NOTIFICATIONS only exists as a runtime permission on API 33+.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            return Outcome.Text(
                1,
                "anlix notify: Android has not granted notification permission.\n" +
                    "Grant it in the app permission screen: anlix open permissions"
            )
        }
        val title = args.firstOrNull().orEmpty().ifBlank { "AnLix" }
        val body = args.drop(1).joinToString(" ").ifBlank { title }
        ensureBridgeChannel()
        val notification = NotificationCompat.Builder(context, BRIDGE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .build()
        try {
            notificationManager()?.notify(USER_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            return Outcome.Text(1, "anlix notify failed: ${e.message}")
        }
        return Outcome.Text(0, "Notification posted: $title")
    }

    private fun vibrate(args: List<String>): Outcome {
        val requested = args.firstOrNull()?.toLongOrNull()
            ?: return Outcome.Text(2, "anlix vibrate: <ms> required, e.g. anlix vibrate 300")
        if (requested <= 0L) return Outcome.Text(2, "anlix vibrate: duration must be > 0")
        if (!hasPermission(Manifest.permission.VIBRATE)) {
            return Outcome.Text(1, "anlix vibrate: VIBRATE permission is not granted in this build")
        }
        val duration = requested.coerceAtMost(MAX_REASONABLE_MS)
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator?.hasVibrator() != true) return Outcome.Text(1, "anlix vibrate: this device has no vibrator")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(duration)
            }
        } catch (e: Exception) {
            return Outcome.Text(1, "anlix vibrate failed: ${e.message}")
        }
        val note = if (requested > duration) " (capped from ${requested}ms)" else ""
        return Outcome.Text(0, "Vibrated for ${duration}ms$note")
    }

    private fun audioManager(): AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private fun volumeGet(): Outcome.Text {
        val audio = audioManager() ?: return Outcome.Text(1, "anlix volume: no audio service")
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val percent = if (max > 0) current * 100 / max else 0
        val muted = (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) ||
            runCatching { audio.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrDefault(false)
        return Outcome.Text(
            0,
            "media volume : $current/$max ($percent%)\n" +
                "ringer mode  : ${ringerName(audio.ringerMode)}\n" +
                "silent       : ${if (muted) "yes" else "no"}"
        )
    }

    private fun volumeSet(args: List<String>): Outcome {
        val percent = args.firstOrNull()?.toIntOrNull()
            ?: return Outcome.Text(2, "anlix volume set: <0-100> required")
        val audio = audioManager() ?: return Outcome.Text(1, "anlix volume: no audio service")
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return Outcome.Text(1, "anlix volume: this device reports no media stream")
        val index = (percent.toLong() * max / 100L).toInt().coerceIn(0, max)
        return try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0)
            Outcome.Text(0, "Media volume set to $percent% ($index/$max)")
        } catch (e: Exception) {
            Outcome.Text(1, "anlix volume set failed: ${e.message}")
        }
    }

    private fun volumeMute(args: List<String>): Outcome {
        val audio = audioManager() ?: return Outcome.Text(1, "anlix volume: no audio service")
        val wantUnmute = args.firstOrNull()?.equals("off", ignoreCase = true) == true
        return try {
            audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (wantUnmute) AudioManager.ADJUST_UNMUTE else AudioManager.ADJUST_MUTE,
                0
            )
            Outcome.Text(0, if (wantUnmute) "Media stream unmuted." else "Media stream muted.")
        } catch (e: Exception) {
            Outcome.Text(1, "anlix volume mute failed: ${e.message}")
        }
    }

    private fun ringerName(mode: Int): String = when (mode) {
        AudioManager.RINGER_MODE_NORMAL -> "normal"
        AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
        AudioManager.RINGER_MODE_SILENT -> "silent"
        else -> "unknown"
    }

    private fun dndAccessHandoff(actionName: String): Outcome {
        val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return Outcome.Handoff(
            intent = intent,
            exit = 1,
            title = "Do Not Disturb access needed",
            body = "anlix $actionName: Android requires the user to grant Do Not Disturb access " +
                "before any app may change ringer or interruption state.\n" +
                "Opening the access screen — enable AnLix there, then run the command again."
        )
    }

    private fun ringer(args: List<String>): Outcome {
        if (!notificationPolicyGranted()) return dndAccessHandoff("ringer")
        val audio = audioManager() ?: return Outcome.Text(1, "anlix ringer: no audio service")
        val mode = when (args.firstOrNull()?.lowercase()) {
            "normal", "ring", "on" -> AudioManager.RINGER_MODE_NORMAL
            "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
            "silent", "quiet" -> AudioManager.RINGER_MODE_SILENT
            else -> return Outcome.Text(2, "anlix ringer: use 'normal', 'vibrate' or 'silent'")
        }
        return try {
            audio.ringerMode = mode
            Outcome.Text(0, "Ringer mode set to ${ringerName(audio.ringerMode)}")
        } catch (e: Exception) {
            Outcome.Text(1, "anlix ringer failed: ${e.message}")
        }
    }

    private fun dnd(args: List<String>): Outcome {
        if (!notificationPolicyGranted()) return dndAccessHandoff("dnd")
        val manager = notificationManager() ?: return Outcome.Text(1, "anlix dnd: no notification service")
        val wanted = args.firstOrNull()?.lowercase()
        val filter = when (wanted) {
            "on", "priority", "allocations" -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
            "off", "all" -> NotificationManager.INTERRUPTION_FILTER_ALL
            "none" -> NotificationManager.INTERRUPTION_FILTER_NONE
            "alarms" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                NotificationManager.INTERRUPTION_FILTER_ALARMS
            } else {
                return Outcome.Text(1, "anlix dnd alarms: this Android version has no alarms-only filter")
            }
            else -> return Outcome.Text(2, "anlix dnd: use 'on', 'off', 'alarms', 'none' or 'priority'")
        }
        val label = when (wanted) {
            "off", "all" -> "all (DND off)"
            "none" -> "none"
            "alarms" -> "alarms only"
            else -> "priority only (DND on)"
        }
        return try {
            manager.setInterruptionFilter(filter)
            Outcome.Text(0, "Interruption filter set to $label")
        } catch (e: Exception) {
            Outcome.Text(1, "anlix dnd failed: ${e.message}")
        }
    }

    private fun brightnessGet(): Outcome.Text {
        val value = readSystemSetting(Settings.System.SCREEN_BRIGHTNESS, -1)
        val mode = readSystemSetting(Settings.System.SCREEN_BRIGHTNESS_MODE, 1)
        if (value < 0) return Outcome.Text(1, "anlix brightness: the system did not expose a value")
        return Outcome.Text(
            0,
            "brightness : $value/255 (${value * 100 / 255}%)\n" +
                "mode       : ${if (mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) "automatic" else "manual"}" +
                if (mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                    "\nNote: while the phone is in automatic mode Android may override a manual value." else ""
        )
    }

    private fun brightnessSet(args: List<String>): Outcome {
        val value = args.firstOrNull()?.toIntOrNull()
            ?: return Outcome.Text(2, "anlix brightness set: <0-255> required")
        // WRITE_SETTINGS is a special app-op, not a runtime permission:
        // canWrite() is the only meaningful check.
        if (!Settings.System.canWrite(context)) {
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                .setData(Uri.fromParts("package", context.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return Outcome.Handoff(
                intent = intent,
                exit = 1,
                title = "Allow AnLix to adjust brightness",
                body = "anlix brightness set: Android requires a one-time user grant " +
                    "(\"Modify system settings\"). Opening the grant screen — enable AnLix, " +
                    "then run the command again."
            )
        }
        return try {
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                value.coerceIn(0, 255)
            )
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            Outcome.Text(0, "Brightness set to $value/255 (${value * 100 / 255}%)")
        } catch (e: Exception) {
            Outcome.Text(1, "anlix brightness set failed: ${e.message}")
        }
    }

    private fun wallpaper(args: List<String>): Outcome {
        val raw = args.firstOrNull().orEmpty()
        if (raw.isBlank()) return Outcome.Text(2, "anlix wallpaper: <path> required")
        if (!hasPermission(Manifest.permission.SET_WALLPAPER)) {
            return Outcome.Text(1, "anlix wallpaper: SET_WALLPAPER is not granted in this build")
        }
        val hostFile = guestPathToHost(raw)
            ?: return Outcome.Text(
                1,
                "anlix wallpaper: '$raw' is not reachable. Use a path inside /sdcard " +
                    "or /mnt (an imported volume)."
            )
        if (!hostFile.isFile) return Outcome.Text(1, "anlix wallpaper: no such file: $raw")
        if (hostFile.length() > MAX_WALLPAPER_BYTES) {
            return Outcome.Text(1, "anlix wallpaper: refusing a ${VolumeNaming.formatBytes(hostFile.length())} image")
        }
        return try {
            val manager = WallpaperManager.getInstance(context)
            hostFile.inputStream().use { manager.setStream(it) }
            Outcome.Text(0, "Wallpaper set from ${hostFile.absolutePath} (${VolumeNaming.formatBytes(hostFile.length())})")
        } catch (e: Exception) {
            Outcome.Text(1, "anlix wallpaper failed: ${e.message}")
        }
    }

    /** Maps a container path back to the host directory it is bind-mounted from. */
    private fun guestPathToHost(raw: String): File? {
        val sdcardRoot = StorageHelper.getSdcardMountDir(context)
        val volumesRoot = StorageHelper.getVolumesDir(context)
        val (root, relative) = when {
            raw == "/sdcard" -> sdcardRoot to ""
            raw.startsWith("/sdcard/") -> sdcardRoot to raw.removePrefix("/sdcard/")
            raw == ParityEnv.GUEST_MOUNT_ROOT -> volumesRoot to ""
            raw.startsWith("${ParityEnv.GUEST_MOUNT_ROOT}/") ->
                volumesRoot to raw.removePrefix("${ParityEnv.GUEST_MOUNT_ROOT}/")
            else -> return null
        }
        // Canonical containment: rejects ../ escapes and symlinks inside the
        // mount that point outside it, while allowing names like photo..jpg.
        val rootCanonical = root.canonicalFile
        val target = if (relative.isEmpty()) rootCanonical else File(rootCanonical, relative).canonicalFile
        val rootPath = rootCanonical.path
        return if (target.path == rootPath || target.path.startsWith(rootPath + File.separator)) {
            target
        } else {
            null
        }
    }

    // ---------------------------------------------------------------- radios

    private fun toggleWireless(action: Action, args: List<String>): Outcome {
        val wanted = args.firstOrNull()?.lowercase() ?: "status"
        val current: Boolean = when (action) {
            Action.WIFI -> wifiEnabled()
            Action.MOBILE_DATA -> mobileDataEnabled()
            Action.AIRPLANE -> isAirplaneOn()
            else -> false
        }
        val label = when (action) {
            Action.WIFI -> "Wi-Fi"
            Action.MOBILE_DATA -> "mobile data"
            else -> "airplane mode"
        }

        if (wanted == "status" || wanted == "get") {
            return Outcome.Text(0, "$label is ${if (current) "on" else "off"}")
        }
        val turnOn = when (wanted) {
            "on", "enable" -> true
            "off", "disable" -> false
            else -> return Outcome.Text(2, "anlix ${commandToken(action)}: use 'on', 'off' or 'status'")
        }
        if (current == turnOn) return Outcome.Text(0, "$label already ${if (current) "on" else "off"}")

        if (ShizukuBridge.isEnabled(context)) {
            val applied = ShizukuBridge.setWireless(context, action, turnOn)
            if (applied == true) {
                return Outcome.Text(0, "$label is ${if (turnOn) "on" else "off"} — read back from the system, not assumed.")
            }
        }

        val panel = when (action) {
            Action.WIFI -> Panel.WIFI
            Action.MOBILE_DATA -> Panel.NETWORK
            else -> Panel.AIRPLANE
        }
        val elevatedNote = if (ShizukuBridge.isEnabled(context)) {
            "The elevated bridge could not confirm this change, so it was not claimed.\n"
        } else {
            ""
        }
        return panelOutcome(
            panel,
            "$label ${if (turnOn) "on" else "off"}",
            elevatedNote + DeviceCommands.blockedReason(action)
        )
    }

    private fun commandToken(action: Action): String = when (action) {
        Action.WIFI -> "wifi"
        Action.MOBILE_DATA -> "data"
        Action.AIRPLANE -> "airplane"
        else -> action.name.lowercase()
    }

    // Every adapter read below is guarded either by the BLUETOOTH_CONNECT check or by
    // runCatching, which is what turns a rejected permission into a stated answer
    // instead of a crash — lint cannot follow either form.
    @SuppressLint("MissingPermission")
    private fun bluetooth(args: List<String>): Outcome {
        val wanted = args.firstOrNull()?.lowercase() ?: "status"
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter
        if (adapter == null) {
            return Outcome.Text(0, "This phone reports no Bluetooth adapter.")
        }
        // BLUETOOTH_CONNECT is an Android 12+ (API 31) runtime permission;
        // on older versions the normal BLUETOOTH permission covers this.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        ) {
            return Outcome.Text(
                1,
                "anlix bluetooth: Android 12+ needs the BLUETOOTH_CONNECT runtime grant.\n" +
                    "Approve it here: anlix open permissions"
            )
        }
        val enabled = runCatching { adapter.isEnabled }.getOrDefault(false)
        return when (wanted) {
            "status" -> Outcome.Text(0, "Bluetooth is ${if (enabled) "on" else "off"} (${adapter.name ?: "unnamed"})")
            "devices", "list", "paired" -> {
                if (!enabled) {
                    Outcome.Text(1, "Bluetooth is off — turn it on first: anlix bluetooth on")
                } else {
                    val bonded = runCatching { adapter.bondedDevices }.getOrNull()
                    if (bonded.isNullOrEmpty()) {
                        Outcome.Text(0, "No paired devices.")
                    } else {
                        val lines = bonded.joinToString("\n") { "  ${it.name ?: "?"}  ${it.address}" }
                        Outcome.Text(0, "Paired devices:\n$lines")
                    }
                }
            }
            "on", "enable" -> {
                if (enabled) Outcome.Text(0, "Bluetooth already on")
                else if (ShizukuBridge.isEnabled(context) &&
                    ShizukuBridge.setWireless(context, Action.BLUETOOTH, true) == true) {
                    Outcome.Text(0, "Bluetooth is on — read back from the adapter.")
                } else {
                    val intent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    Outcome.Handoff(
                        intent = intent,
                        exit = 0,
                        title = "Turn on Bluetooth?",
                        body = "Android shows a confirmation dialog for Bluetooth — the system will " +
                            "not let an app enable it silently. Approve it there."
                    )
                }
            }
            "off", "disable" -> {
                if (!enabled) Outcome.Text(0, "Bluetooth already off")
                else if (ShizukuBridge.isEnabled(context) &&
                    ShizukuBridge.setWireless(context, Action.BLUETOOTH, false) == true) {
                    Outcome.Text(0, "Bluetooth is off — read back from the adapter.")
                } else panelOutcome(
                    Panel.BLUETOOTH,
                    "Bluetooth off",
                    DeviceCommands.blockedReason(Action.BLUETOOTH) +
                        " 'anlix shizuku status' shows which elevated routes this phone offers."
                )
            }
            else -> Outcome.Text(2, "anlix bluetooth: use 'on', 'off', 'status' or 'devices'")
        }
    }

    private fun openPanel(args: List<String>): Outcome {
        val token = args.firstOrNull().orEmpty()
        val panel = DeviceCommands.panelFor(token)
            ?: return Outcome.Text(
                2,
                "anlix open: unknown panel '$token'. Try: " +
                    DeviceCommands.PANEL_ALIASES.keys.sorted().joinToString(", ")
            )
        return panelOutcome(panel, "anlix open $token", "")
    }

    private fun panelOutcome(panel: Panel, title: String, reason: String): Outcome {
        val intent = panelIntent(panel)
            ?: return Outcome.Text(1, "This Android build does not expose the ${panel.name.lowercase()} panel.")
        val explanation = buildString {
            if (reason.isNotBlank()) {
                append(reason)
                append('\n')
            }
            append("Opening ${panelLabel(panel)} so you can do it yourself — Android keeps this switch for the user.\n")
            append("If nothing appears, AnLix was backgrounded and the system dropped the request: tap the notification instead.")
        }
        return Outcome.Handoff(intent, 0, explanation.trim(), title)
    }

    private fun panelLabel(panel: Panel): String = when (panel) {
        Panel.WIFI -> "the Wi-Fi panel"
        Panel.NETWORK -> "the network settings"
        Panel.AIRPLANE -> "the Airplane mode setting"
        Panel.BLUETOOTH -> "the Bluetooth settings"
        Panel.DISPLAY -> "the display settings"
        Panel.SOUND -> "the sound settings"
        Panel.STORAGE -> "all-files access for AnLix"
        Panel.APP_NOTIFICATION -> "AnLix's notification settings"
        Panel.APP_PERMISSIONS -> "AnLix's permission settings"
        Panel.NOTIFICATION_POLICY -> "the Do Not Disturb access screen"
        Panel.WRITE_SETTINGS -> "the modify-system-settings grant screen"
    }

    private fun panelIntent(panel: Panel): Intent? = when (panel) {
        Panel.WIFI -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        Panel.NETWORK -> Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS)
        Panel.AIRPLANE -> Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)
        Panel.BLUETOOTH -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        Panel.DISPLAY -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
        Panel.SOUND -> Intent(Settings.ACTION_SOUND_SETTINGS)
        Panel.STORAGE -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.fromParts("package", context.packageName, null)
            )
        } else {
            appInfoIntent()
        }
        Panel.APP_NOTIFICATION -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        Panel.APP_PERMISSIONS -> appInfoIntent()
        Panel.NOTIFICATION_POLICY -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
        Panel.WRITE_SETTINGS -> Intent(
            Settings.ACTION_MANAGE_WRITE_SETTINGS,
            Uri.fromParts("package", context.packageName, null)
        )
    }.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }

    private fun appInfoIntent(): Intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null)
    )

    // ---------------------------------------------------------------- checks

    private suspend fun check(): Outcome {
        val results = runtimeProvider().runParityProbe()
        if (results.isEmpty()) {
            return Outcome.Text(1, "anlix check: the environment probe returned nothing — is Ubuntu set up?")
        }
        val failed = results.filterNot { it.passed }
        val body = buildString {
            results.forEach { result ->
                append(if (result.passed) "  ok   " else "  MISS ")
                append(result.label)
                append('\n')
            }
            append("\n${results.size - failed.size}/${results.size} checks passed.")
            if (failed.isNotEmpty()) {
                append(
                    "\nMissing: ${failed.joinToString(", ") { it.label }}\n" +
                        "AnLix retries these on the next launch; a few need a network " +
                        "(the auto-installed Ubuntu tools)."
                )
            }
        }
        return Outcome.Text(if (failed.isEmpty()) 0 else 1, body.trimEnd())
    }

    private fun shizuku(args: List<String>): Outcome {
        val wanted = args.firstOrNull()?.lowercase()
        return when (wanted) {
            null, "status" -> Outcome.Text(
                if (ShizukuBridge.isEnabled(context)) 0 else 1,
                "elevated toggles (the 'shizuku' bridge)\n" + ShizukuBridge.describe(context)
            )
            "enable" -> {
                if (!ShizukuBridge.available(context)) {
                    Outcome.Text(
                        1,
                        "anlix shizuku enable: no elevated route on this phone yet.\n" +
                            "Grant the one-time permission from a computer:\n" +
                            "  adb shell pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS\n" +
                            "then retry."
                    )
                } else if (ShizukuBridge.setEnabled(context, true)) {
                    Outcome.Text(0, "Elevated toggles on: radio changes now act directly and are verified.")
                } else {
                    Outcome.Text(
                        1,
                        "anlix shizuku enable: Shizuku alone is not enough without a granted route.\n" +
                            "  adb shell pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS"
                    )
                }
            }
            "disable" -> {
                ShizukuBridge.setEnabled(context, false)
                Outcome.Text(0, "Elevated toggles off; radio commands fall back to system panels.")
            }
            else -> Outcome.Text(2, "anlix shizuku: use 'status', 'enable' or 'disable'")
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun wifiEnabled(): Boolean {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        return runCatching { wifi?.isWifiEnabled == true }.getOrDefault(false)
    }

    // isDataEnabled is @RequiresPermission(READ_PHONE_STATE) on some API levels and a
    // plain setting read on others; a SecurityException here means "unknown", not "off".
    @SuppressLint("MissingPermission")
    private fun mobileDataEnabled(): Boolean {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        return runCatching { tm?.isDataEnabled == true }.getOrDefault(false)
    }

    private fun isAirplaneOn(): Boolean = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
    } catch (e: Exception) {
        false
    }

    private fun readSystemSetting(key: String, default: Int): Int = try {
        Settings.System.getInt(context.contentResolver, key, default)
    } catch (e: Exception) {
        default
    }

    private fun notificationPolicyGranted(): Boolean {
        if (!hasPermission(Manifest.permission.ACCESS_NOTIFICATION_POLICY)) return false
        return runCatching { notificationManager()?.isNotificationPolicyAccessGranted == true }.getOrDefault(false)
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun notificationManager(): NotificationManager? =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private fun ensureBridgeChannel() {
        val manager = notificationManager() ?: return
        if (manager.getNotificationChannel(BRIDGE_CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                BRIDGE_CHANNEL_ID,
                context.getString(R.string.bridge_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.bridge_channel_description)
            }
        )
    }

    /** Shows the handoff as a tap-target notification; a background start can be dropped. */
    fun presentHandoffNotification(handoff: Outcome.Handoff) {
        try {
            ensureBridgeChannel()
            val requestKey = (RootfsIpcPaths.sanitize(handoff.title).hashCode() and 0xFFFF) + NOTIFICATION_ID_BASE
            val pending = PendingIntent.getActivity(
                context,
                requestKey,
                handoff.intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(context, BRIDGE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_terminal)
                .setContentTitle(handoff.title)
                .setContentText(handoff.body.lineSequence().firstOrNull().orEmpty())
                .setStyle(NotificationCompat.BigTextStyle().bigText(handoff.body))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            notificationManager()?.notify(requestKey, notification)
            AnLixLog.write(context, "bridge", "INFO", "handoff '${handoff.title}' shown as notification + panel start")
        } catch (e: Exception) {
            Log.w(TAG, "Handoff notification failed: ${e.message}")
            AnLixLog.write(context, "bridge", "WARN", "handoff notice failed: ${e.message}")
        }
    }
}
