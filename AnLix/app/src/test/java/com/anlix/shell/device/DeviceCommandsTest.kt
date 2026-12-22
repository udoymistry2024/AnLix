package com.anlix.shell.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCommandsTest {

    private fun execute(vararg argv: String): DeviceCommands.Decision.Execute =
        DeviceCommands.decide(argv.toList()) as DeviceCommands.Decision.Execute

    private fun immediate(vararg argv: String): DeviceCommands.Decision.Immediate =
        DeviceCommands.decide(argv.toList()) as DeviceCommands.Decision.Immediate

    @Test
    fun noArgumentsPrintsUsageWithFailure() {
        val decision = immediate()
        assertEquals(1, decision.exit)
        assertTrue(decision.text, decision.text.contains("anlix - control the phone"))
    }

    @Test
    fun helpExitsSuccessfully() {
        listOf("-h", "--help", "help").forEach {
            assertEquals(0, immediate(it).exit)
        }
    }

    @Test
    fun unknownCommandIs127LikeAMissingBinary() {
        val decision = immediate("frobnicate")
        assertEquals(127, decision.exit)
        assertTrue(decision.text, decision.text.contains("unknown command 'frobnicate'"))
    }

    @Test
    fun subcommandsMapToTheirActions() {
        assertEquals(DeviceCommands.Action.BATTERY, execute("battery").action)
        assertEquals(DeviceCommands.Action.NETWORK, execute("network").action)
        assertEquals(DeviceCommands.Action.DEVICE, execute("device").action)
        assertEquals(DeviceCommands.Action.NOTIFY, execute("notify", "hi", "there").action)
        assertEquals(DeviceCommands.Action.VIBRATE, execute("vibrate", "300").action)
        assertEquals(DeviceCommands.Action.WALLPAPER, execute("wallpaper", "/sdcard/a.png").action)
        assertEquals(DeviceCommands.Action.CHECK, execute("check").action)
    }

    @Test
    fun argumentCountIsEnforcedBeforeExecuting() {
        val decision = immediate("notify")
        assertEquals(2, decision.exit)
        assertTrue(decision.text, decision.text.contains("expected 1 argument(s)"))
    }

    @Test
    fun storageSubcommandsSplitIntoTheirOwnActions() {
        assertEquals(DeviceCommands.Action.STORAGE_LIST, execute("storage", "list").action)
        assertEquals(DeviceCommands.Action.STORAGE_LIST, execute("storage", "ls").action)
        assertEquals(DeviceCommands.Action.STORAGE_DF, execute("storage", "df").action)
        assertEquals(DeviceCommands.Action.STORAGE_IMPORT, execute("storage", "import", "kingston").action)
        assertEquals(2, immediate("storage", "mount").exit)
    }

    @Test
    fun volumeSetRejectsOutOfRangeLevels() {
        assertEquals(DeviceCommands.Action.VOLUME_SET, execute("volume", "set", "60").action)
        assertEquals(listOf("60"), execute("volume", "set", "60").args)
        assertEquals(2, immediate("volume", "set", "120").exit)
        assertEquals(2, immediate("volume", "set").exit)
        assertEquals(DeviceCommands.Action.VOLUME_MUTE, execute("volume", "unmute").action)
        assertEquals(listOf("off"), execute("volume", "unmute").args)
    }

    @Test
    fun brightnessAcceptsBothPercentAndRawScale() {
        // Plain number is raw 0-255 (monotonic); percent needs the % suffix.
        assertEquals(listOf("50"), execute("brightness", "set", "50").args)
        assertEquals(listOf("100"), execute("brightness", "set", "100").args)
        assertEquals(listOf("101"), execute("brightness", "set", "101").args)
        assertEquals(listOf("127"), execute("brightness", "set", "50%").args)
        assertEquals(listOf("255"), execute("brightness", "set", "100%").args)
        assertEquals(listOf("200"), execute("brightness", "set", "200").args)
        assertEquals(2, immediate("brightness", "set", "300").exit)
        assertEquals(2, immediate("brightness", "set", "101%").exit)
        assertEquals(2, immediate("brightness", "set", "abc").exit)
        assertEquals(DeviceCommands.Action.BRIGHTNESS_GET, execute("brightness", "get").action)
    }

    @Test
    fun usbSubcommandIsValidated() {
        assertEquals(DeviceCommands.Action.USB_LIST, execute("usb", "list").action)
        assertEquals(2, immediate("usb", "mount").exit)
        assertEquals(2, immediate("usb", "anything").exit)
    }

    @Test
    fun everyDocumentedPanelIsResolvable() {
        listOf(
            "wifi", "data", "airplane", "bluetooth", "display", "sound",
            "storage", "notifications", "permissions", "dnd", "write-settings"
        ).forEach { token ->
            assertTrue("no panel for $token", DeviceCommands.panelFor(token) != null)
        }
        assertEquals(DeviceCommands.Panel.WIFI, DeviceCommands.panelFor("Wi-Fi"))
        assertNull(DeviceCommands.panelFor("frobnicate"))
    }

    @Test
    fun blockedRadioCommandsAlwaysSayWhy() {
        listOf(
            DeviceCommands.Action.WIFI,
            DeviceCommands.Action.MOBILE_DATA,
            DeviceCommands.Action.AIRPLANE,
            DeviceCommands.Action.BLUETOOTH
        ).forEach { action ->
            val reason = DeviceCommands.blockedReason(action)
            assertTrue("$action has no explanation", reason.isNotBlank())
        }
        assertFalse(DeviceCommands.blockedReason(DeviceCommands.Action.NOTIFY).isNotBlank())
    }

    @Test
    fun newDeviceCommandsRoute() {
        assertEquals(DeviceCommands.Action.TORCH, execute("torch", "on").action)
        assertEquals(DeviceCommands.Action.TORCH, execute("flashlight", "toggle").action)
        assertEquals(DeviceCommands.Action.CAMERA_INFO, execute("camera", "info").action)
        assertEquals(DeviceCommands.Action.CAMERA_PHOTO, execute("camera", "photo", "/sdcard/a.jpg").action)
        assertEquals(2, immediate("camera", "photo").exit)
        assertEquals(DeviceCommands.Action.CLIPBOARD_GET, execute("clipboard", "get").action)
        assertEquals(DeviceCommands.Action.CLIPBOARD_SET, execute("clipboard", "set", "hi").action)
        assertEquals(DeviceCommands.Action.LOCATION, execute("location").action)
        assertEquals(DeviceCommands.Action.SENSOR_LIST, execute("sensor", "list").action)
        assertEquals(DeviceCommands.Action.SENSOR_READ, execute("sensor", "read", "light").action)
        assertEquals(DeviceCommands.Action.WIFI_INFO, execute("wifi", "info").action)
        assertEquals(DeviceCommands.Action.WIFI_SCAN, execute("wifi", "scan").action)
        assertEquals(DeviceCommands.Action.WIFI, execute("wifi", "on").action)
        assertEquals(DeviceCommands.Action.MEDIA_SCAN, execute("media", "scan", "/sdcard/a.jpg").action)
        assertEquals(DeviceCommands.Action.MEDIA_PLAY, execute("media", "play", "/sdcard/a.mp3").action)
        assertEquals(DeviceCommands.Action.NOTIFY_CLEAR, execute("notify", "clear").action)
        assertEquals(DeviceCommands.Action.NOTIFY, execute("notify", "hi", "there").action)
    }

    @Test
    fun serialAndFlashRoute() {
        assertEquals(DeviceCommands.Action.SERIAL, execute("serial").action)
        assertEquals(DeviceCommands.Action.SERIAL, execute("serial", "list").action)
        assertEquals(
            listOf("monitor", "10"),
            execute("serial", "monitor", "10").args
        )
        assertEquals(DeviceCommands.Action.FLASH, execute("flash").action)
        assertEquals(
            listOf("esp32", "/home/ubuntu/app.bin"),
            execute("flash", "esp32", "/home/ubuntu/app.bin").args
        )
        assertTrue(DeviceCommands.USAGE.contains("anlix serial monitor"))
        assertTrue(DeviceCommands.USAGE.contains("anlix flash esp32"))
    }

    @Test
    fun usageTextListsEveryRoutableCommand() {
        val routable = listOf(
            "battery", "net", "device", "storage", "usb", "notify", "vibrate", "volume",
            "ringer", "dnd", "brightness", "wallpaper", "bluetooth", "open", "check", "shizuku",
            "torch", "camera", "clipboard", "toast", "location", "sensor", "telephony",
            "media", "share", "tts", "download", "record", "ir", "serial", "flash"
        )
        routable.forEach { command ->
            assertTrue("usage omits '$command'", DeviceCommands.USAGE.contains("anlix $command"))
        }
        assertTrue(DeviceCommands.USAGE.contains("anlix wifi|data|airplane"))
    }
}
