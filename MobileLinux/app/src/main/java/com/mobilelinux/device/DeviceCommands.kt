package com.mobilelinux.device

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
        SHIZUKU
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
        "  anlix battery                 battery level, status, temperature\n" +
        "  anlix net                     active network, transport, dns\n" +
        "  anlix device                  model, android version, cpu, memory\n" +
        "  anlix storage list|df         every volume AnLix can see, incl. USB/SD\n" +
        "  anlix storage import [label]  copy a USB/SD volume into /mnt\n" +
        "  anlix usb list                devices on the USB port (mass storage notes)\n" +
        "  anlix notify <title> <body>   post an AnLix notification\n" +
        "  anlix vibrate <ms>            vibrate for <ms>\n" +
        "  anlix volume get|set <0-100>|mute   media volume\n" +
        "  anlix ringer <normal|vibrate|silent>\n" +
        "  anlix dnd <on|off>            do-not-disturb\n" +
        "  anlix brightness get|set <0-255>\n" +
        "  anlix wallpaper <path>        set wallpaper from a file under /sdcard\n" +
        "  anlix wifi|data|airplane <on|off|status>\n" +
        "  anlix bluetooth <on|off|devices>\n" +
        "  anlix open <panel>            jump to a system settings panel\n" +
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
        "shizuku" to (Action.SHIZUKU to 1)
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
            "storage" -> storageDecision(rest)
            "volume" -> volumeDecision(rest)
            "brightness" -> brightnessDecision(rest)
            else -> Decision.Execute(entry.first, rest)
        }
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
            val raw = rest.getOrNull(1)?.toIntOrNull()
            when {
                raw == null -> Decision.Immediate(2, "anlix brightness set: <0-255> required")
                else -> {
                    val value = if (raw in 0..100 && rest.size == 2) raw * 255 / 100 else raw
                    if (value !in 0..255) {
                        Decision.Immediate(2, "anlix brightness set: $raw is outside 0-255")
                    } else {
                        Decision.Execute(Action.BRIGHTNESS_SET, listOf(value.toString()))
                    }
                }
            }
        }
        else -> Decision.Immediate(2, "anlix brightness: use 'get' or 'set <0-255>'")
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
