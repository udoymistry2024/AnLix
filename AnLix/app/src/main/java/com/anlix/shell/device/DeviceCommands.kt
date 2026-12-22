package com.anlix.shell.device

/**
 * The `anlix` command registry: argv in, decision out. Pure — no Context, no
 * Android imports — so the routing and the help text are unit testable, and so the
 * list of what the terminal may ask of the phone is reviewable in one file.
 *
 * A decision is either an immediate reply (help, usage errors) or an action that
 * [DeviceControl] executes on the Android side.
 */
object DeviceCommands {

    enum class Action {
        BATTERY,
        NETWORK,
        DEVICE,
        STORAGE_LIST,
        STORAGE_DF,
        STORAGE_IMPORT,
        USB_LIST,
        NOTIFY,
        VIBRATE,
        VOLUME_GET,
        VOLUME_SET,
        VOLUME_MUTE,
        RINGER,
        DND,
        BRIGHTNESS_GET,
        BRIGHTNESS_SET,
        WALLPAPER,
        WIFI,
        MOBILE_DATA,
        AIRPLANE,
        BLUETOOTH,
        OPEN_PANEL,
        CHECK,
        SHIZUKU,
        TORCH,
        CAMERA_INFO,
        CAMERA_PHOTO,
        CLIPBOARD_GET,
        CLIPBOARD_SET,
        TOAST,
        LOCATION,
        SENSOR_LIST,
        SENSOR_READ,
        WIFI_INFO,
        WIFI_SCAN,
        TELEPHONY,
        MEDIA_SCAN,
        SHARE,
        TTS,
        DOWNLOAD,
        IR_INFO,
        RECORD,
        MEDIA_PLAY,
        MEDIA_PAUSE,
        MEDIA_STOP,
        NOTIFY_CLEAR,
        SERIAL,
        FLASH
    }

    /** Terminal settings panels an action may need to hand the user over to. */
    enum class Panel {
        WIFI, NETWORK, AIRPLANE, BLUETOOTH, DISPLAY, SOUND, STORAGE,
        APP_NOTIFICATION, APP_PERMISSIONS, NOTIFICATION_POLICY, WRITE_SETTINGS
    }

    sealed class Decision {
        data class Immediate(val exit: Int, val text: String) : Decision()
        data class Execute(val action: Action, val args: List<String>) : Decision()
    }

    const val USAGE: String =
        "anlix - control the phone from inside Ubuntu\n" +
        "\n" +
        "  anlix battery                 level, live voltage/current/watt, charger check\n" +
        "  anlix net                     active network, transport, dns\n" +
        "  anlix device                  model, android version, cpu, memory\n" +
        "  anlix storage list|df         every volume AnLix can see, incl. USB/SD\n" +
        "  anlix storage import [label]  copy a USB/SD volume into /mnt\n" +
        "  anlix usb list                devices on the USB port (mass storage notes)\n" +
        "  anlix serial list             USB serial boards (ESP32/Arduino) on OTG\n" +
        "  anlix serial open [port] [baud]  open a board (CP210x/CH340/FTDI/CDC)\n" +
        "  anlix serial monitor [sec]    watch board output (session stays open)\n" +
        "  anlix serial read [sec]       read buffered board output\n" +
        "  anlix serial send <text>      send a line (--hex/--raw also work)\n" +
        "  anlix serial baud|dtr|rts|reset|status|close\n" +
        "  anlix flash esp32 <app.bin> [offset]   flash ESP32/ESP8266 family\n" +
        "  anlix flash arduino <sketch.hex>       flash Uno/Nano (STK500)\n" +
        "  anlix notify <title> <body>   post an AnLix notification\n" +
        "  anlix vibrate <ms>            vibrate for <ms>\n" +
        "  anlix volume get|set <0-100>|mute   media volume\n" +
        "  anlix ringer <normal|vibrate|silent>\n" +
        "  anlix dnd <on|off>            do-not-disturb\n" +
        "  anlix brightness get|set <0-255|0-100%>\n" +
        "  anlix wallpaper <path>        set wallpaper from a file under /sdcard\n" +
        "  anlix wifi|data|airplane <on|off|status>\n" +
        "  anlix bluetooth <on|off|devices>\n" +
        "  anlix open <panel>            jump to a system settings panel\n" +
        "  anlix torch <on|off|toggle|status>  flashlight (no camera permission needed)\n" +
        "  anlix camera info             cameras, flash, sizes\n" +
        "  anlix camera photo <path> [id]  take a photo (asks camera permission once)\n" +
        "  anlix clipboard get|set <text>  phone clipboard\n" +
        "  anlix toast <text>            short on-screen message\n" +
        "  anlix location                last known / fresh location (permission)\n" +
        "  anlix sensor list|read <name>  hardware sensors\n" +
        "  anlix wifi info|scan          connection detail / nearby networks\n" +
        "  anlix telephony               operator, network type, SIM state\n" +
        "  anlix media scan <path>       make a file visible to gallery apps\n" +
        "  anlix media play|pause|stop [path]  play an audio file\n" +
        "  anlix share <text>            Android share sheet\n" +
        "  anlix tts <text>              speak text aloud\n" +
        "  anlix download <url>          download to the phone Downloads folder\n" +
        "  anlix record <path> [seconds]  microphone recording (permission)\n" +
        "  anlix ir info                 infrared blaster capability\n" +
        "  anlix notify clear            remove AnLix notifications\n" +
        "  anlix check                   verify the Ubuntu environment is complete\n" +
        "  anlix shizuku <status|enable> optional elevated toggles (default off)\n" +
        "\n" +
        "Panels for 'anlix open': wifi, data, airplane, bluetooth, display, sound,\n" +
        "storage, notifications, permissions, dnd, write-settings.\n" +
        "\n" +
        "Anything that Android reserves for the user (wifi/data/airplane toggle\n" +
        "without Shizuku) opens the right panel and says why - it never fails\n" +
        "silently."

    /**
     * `anlix browser open <url>` never reaches here: the CLI writes the URL trigger
     * file itself, which is the same channel xdg-open uses.
     */
    private val SUBCOMMANDS: Map<String, Pair<Action, Int>> = mapOf(
        "battery" to (Action.BATTERY to 0),
        "net" to (Action.NETWORK to 0),
        "network" to (Action.NETWORK to 0),
        "device" to (Action.DEVICE to 0),
        "storage" to (Action.STORAGE_LIST to 1),
        "usb" to (Action.USB_LIST to 1),
        "notify" to (Action.NOTIFY to 1),
        "vibrate" to (Action.VIBRATE to 1),
        "volume" to (Action.VOLUME_GET to 1),
        "ringer" to (Action.RINGER to 1),
        "dnd" to (Action.DND to 1),
        "brightness" to (Action.BRIGHTNESS_GET to 1),
        "wallpaper" to (Action.WALLPAPER to 1),
        "wifi" to (Action.WIFI to 1),
        "data" to (Action.MOBILE_DATA to 1),
        "airplane" to (Action.AIRPLANE to 1),
        "bluetooth" to (Action.BLUETOOTH to 1),
        "bt" to (Action.BLUETOOTH to 1),
        "open" to (Action.OPEN_PANEL to 1),
        "check" to (Action.CHECK to 0),
        "shizuku" to (Action.SHIZUKU to 1),
        "torch" to (Action.TORCH to 1),
        "flashlight" to (Action.TORCH to 1),
        "camera" to (Action.CAMERA_INFO to 1),
        "clipboard" to (Action.CLIPBOARD_GET to 1),
        "toast" to (Action.TOAST to 1),
        "location" to (Action.LOCATION to 0),
        "sensor" to (Action.SENSOR_LIST to 1),
        "sensors" to (Action.SENSOR_LIST to 0),
        "telephony" to (Action.TELEPHONY to 0),
        "media" to (Action.MEDIA_SCAN to 1),
        "share" to (Action.SHARE to 1),
        "tts" to (Action.TTS to 1),
        "speak" to (Action.TTS to 1),
        "download" to (Action.DOWNLOAD to 1),
        "record" to (Action.RECORD to 1),
        "ir" to (Action.IR_INFO to 1),
        "serial" to (Action.SERIAL to 0),
        "flash" to (Action.FLASH to 0)
    )

    fun decide(argv: List<String>): Decision {
        if (argv.isEmpty() || argv[0] in listOf("-h", "--help", "help")) {
            return Decision.Immediate(if (argv.isEmpty()) 1 else 0, USAGE)
        }
        val head = argv[0].trim().lowercase()
        if (head == "--version" || head == "version") {
            return Decision.Immediate(0, "anlix bridge 1")
        }
        val entry = SUBCOMMANDS[head]
            ?: return Decision.Immediate(127, "anlix: unknown command '$head'\n\n$USAGE")

        val rest = argv.drop(1)
        if (rest.size < entry.second) {
            return Decision.Immediate(2, "anlix $head: expected ${entry.second} argument(s), got ${rest.size}")
        }

        return when (head) {
            "usb" -> usbDecision(rest)
            "camera" -> cameraDecision(rest)
            "clipboard" -> clipboardDecision(rest)
            "sensor", "sensors" -> sensorDecision(rest)
            "media" -> mediaDecision(rest)
            "wifi" -> wifiDecision(rest)
            "notify" -> if (rest.firstOrNull()?.lowercase() in listOf("clear", "remove", "list"))
                Decision.Execute(Action.NOTIFY_CLEAR, rest.drop(1))
            else Decision.Execute(Action.NOTIFY, rest)
            "storage" -> storageDecision(rest)
            "volume" -> volumeDecision(rest)
            "brightness" -> brightnessDecision(rest)
            else -> Decision.Execute(entry.first, rest)
        }
    }


    private fun cameraDecision(rest: List<String>): Decision = when (rest[0].lowercase()) {
        "info", "list" -> Decision.Execute(Action.CAMERA_INFO, rest.drop(1))
        "photo", "capture" -> {
            if (rest.size < 2) Decision.Immediate(2, "anlix camera photo: <path> required, e.g. /sdcard/DCIM/anlix.jpg")
            else Decision.Execute(Action.CAMERA_PHOTO, rest.drop(1))
        }
        else -> Decision.Immediate(2, "anlix camera: use 'info' or 'photo <path> [camera-id]'")
    }

    private fun clipboardDecision(rest: List<String>): Decision = when (rest[0].lowercase()) {
        "get" -> Decision.Execute(Action.CLIPBOARD_GET, emptyList())
        "set" -> {
            if (rest.size < 2) Decision.Immediate(2, "anlix clipboard set: <text> required")
            else Decision.Execute(Action.CLIPBOARD_SET, rest.drop(1))
        }
        else -> Decision.Immediate(2, "anlix clipboard: use 'get' or 'set <text>'")
    }

    private fun sensorDecision(rest: List<String>): Decision {
        if (rest.isEmpty()) return Decision.Execute(Action.SENSOR_LIST, emptyList())
        return when (rest[0].lowercase()) {
            "list", "ls" -> Decision.Execute(Action.SENSOR_LIST, emptyList())
            "read" -> {
                if (rest.size < 2) Decision.Immediate(2, "anlix sensor read: <name> required (see 'anlix sensor list')")
                else Decision.Execute(Action.SENSOR_READ, rest.drop(1))
            }
            else -> Decision.Execute(Action.SENSOR_READ, rest)
        }
    }

    private fun mediaDecision(rest: List<String>): Decision = when (rest[0].lowercase()) {
        "scan" -> {
            if (rest.size < 2) Decision.Immediate(2, "anlix media scan: <path> required")
            else Decision.Execute(Action.MEDIA_SCAN, rest.drop(1))
        }
        "play" -> {
            if (rest.size < 2) Decision.Immediate(2, "anlix media play: <path> required")
            else Decision.Execute(Action.MEDIA_PLAY, rest.drop(1))
        }
        "pause" -> Decision.Execute(Action.MEDIA_PAUSE, emptyList())
        "stop" -> Decision.Execute(Action.MEDIA_STOP, emptyList())
        else -> Decision.Immediate(2, "anlix media: use 'scan <path>', 'play <path>', 'pause' or 'stop'")
    }

    private fun wifiDecision(rest: List<String>): Decision = when (rest[0].lowercase()) {
        "info", "connection" -> Decision.Execute(Action.WIFI_INFO, emptyList())
        "scan" -> Decision.Execute(Action.WIFI_SCAN, emptyList())
        else -> Decision.Execute(Action.WIFI, rest)
    }

    private fun usbDecision(rest: List<String>): Decision = when (rest[0].lowercase()) {
        "list", "ls" -> Decision.Execute(Action.USB_LIST, rest.drop(1))
        else -> Decision.Immediate(2, "anlix usb: use 'list'")
    }

    private fun storageDecision(rest: List<String>): Decision = when (rest[0].lowercase()) {
        "list" -> Decision.Execute(Action.STORAGE_LIST, rest.drop(1))
        "ls" -> Decision.Execute(Action.STORAGE_LIST, rest.drop(1))
        "df" -> Decision.Execute(Action.STORAGE_DF, rest.drop(1))
        "import" -> Decision.Execute(Action.STORAGE_IMPORT, rest.drop(1))
        else -> Decision.Immediate(2, "anlix storage: use 'list', 'df' or 'import'")
    }

    private fun volumeDecision(rest: List<String>): Decision {
        return when (rest[0].lowercase()) {
            "get" -> Decision.Execute(Action.VOLUME_GET, rest.drop(1))
            "set" -> {
                val level = rest.getOrNull(1)?.toIntOrNull()
                    ?: return Decision.Immediate(2, "anlix volume set: <0-100> required")
                if (level !in 0..100) {
                    Decision.Immediate(2, "anlix volume set: $level is outside 0-100")
                } else {
                    Decision.Execute(Action.VOLUME_SET, listOf(level.toString()))
                }
            }
            "mute" -> Decision.Execute(Action.VOLUME_MUTE, rest.drop(1))
            "unmute" -> Decision.Execute(Action.VOLUME_MUTE, listOf("off"))
            else -> Decision.Immediate(2, "anlix volume: use 'get', 'set <0-100>' or 'mute'")
        }
    }

    private fun brightnessDecision(rest: List<String>): Decision = when (rest[0].lowercase()) {
        "get" -> Decision.Execute(Action.BRIGHTNESS_GET, emptyList())
        "set" -> {
            // Plain number = raw 0-255; "50%" = percent. Guessing from the
            // magnitude made 100 -> 255 but 101 -> 101 (non-monotonic).
            val token = rest.getOrNull(1)
            val percent = token?.takeIf { it.endsWith("%") }?.dropLast(1)?.toIntOrNull()
            val raw = token?.toIntOrNull()
            when {
                token == null -> Decision.Immediate(2, "anlix brightness set: <0-255|0-100%> required")
                percent != null -> {
                    if (percent !in 0..100) {
                        Decision.Immediate(2, "anlix brightness set: $percent% is outside 0-100%")
                    } else {
                        Decision.Execute(Action.BRIGHTNESS_SET, listOf((percent * 255 / 100).toString()))
                    }
                }
                raw == null -> Decision.Immediate(2, "anlix brightness set: <0-255|0-100%> required")
                raw !in 0..255 -> Decision.Immediate(2, "anlix brightness set: $raw is outside 0-255")
                else -> Decision.Execute(Action.BRIGHTNESS_SET, listOf(raw.toString()))
            }
        }
        else -> Decision.Immediate(2, "anlix brightness: use 'get' or 'set <0-255|0-100%>'")
    }

    /** Panels accepted by `anlix open <panel>`, keyed by the token the user types. */
    val PANEL_ALIASES: Map<String, Panel> = mapOf(
        "wifi" to Panel.WIFI,
        "wi-fi" to Panel.WIFI,
        "network" to Panel.NETWORK,
        "data" to Panel.NETWORK,
        "airplane" to Panel.AIRPLANE,
        "bluetooth" to Panel.BLUETOOTH,
        "bt" to Panel.BLUETOOTH,
        "display" to Panel.DISPLAY,
        "brightness" to Panel.DISPLAY,
        "sound" to Panel.SOUND,
        "volume" to Panel.SOUND,
        "storage" to Panel.STORAGE,
        "notification" to Panel.APP_NOTIFICATION,
        "notifications" to Panel.APP_NOTIFICATION,
        "permissions" to Panel.APP_PERMISSIONS,
        "permission" to Panel.APP_PERMISSIONS,
        "dnd" to Panel.NOTIFICATION_POLICY,
        "write-settings" to Panel.WRITE_SETTINGS
    )

    fun panelFor(token: String): Panel? = PANEL_ALIASES[token.trim().lowercase()]

    /**
     * Why a toggle cannot simply happen. Stated plainly, because a silent no-op in a
     * terminal is indistinguishable from success and users would keep re-running it.
     */
    fun blockedReason(action: Action): String = when (action) {
        Action.WIFI ->
            "Android 10+ ignores setWifiEnabled() for apps: only the user can flip Wi-Fi."
        Action.MOBILE_DATA ->
            "setDataEnabled() is a @SystemApi; a normal app cannot change mobile data."
        Action.AIRPLANE ->
            "Airplane mode needs WRITE_SECURE_SETTINGS, which is grantable only by adb or Shizuku."
        Action.BLUETOOTH ->
            "BluetoothAdapter.disable() was removed in Android 13; turning Bluetooth off is the user's."
        else -> ""
    }
}
