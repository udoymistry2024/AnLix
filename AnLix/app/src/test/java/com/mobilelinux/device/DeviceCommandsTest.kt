package com.mobilelinux.device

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
        assertEquals(listOf("127"), execute("brightness", "set", "50").args)
        assertEquals(listOf("200"), execute("brightness", "set", "200").args)
        assertEquals(2, immediate("brightness", "set", "300").exit)
        assertEquals(2, immediate("brightness", "set", "abc").exit)
        assertEquals(DeviceCommands.Action.BRIGHTNESS_GET, execute("brightness", "get").action)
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
    fun usageTextListsEveryRoutableCommand() {
        val routable = listOf(
            "battery", "net", "device", "storage", "usb", "notify", "vibrate", "volume",
            "ringer", "dnd", "brightness", "wallpaper", "bluetooth", "open", "check", "shizuku"
        )
        routable.forEach { command ->
            assertTrue("usage omits '$command'", DeviceCommands.USAGE.contains("anlix $command"))
        }
        assertTrue(DeviceCommands.USAGE.contains("anlix wifi|data|airplane"))
    }
}
