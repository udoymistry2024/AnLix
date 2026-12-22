package com.anlix.shell.ide.extension

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ExtensionModelTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun installed(manifest: ExtensionManifest): InstalledExtension {
        val dir = temp.newFolder("ext")
        File(dir, "main.js").writeText("// main")
        File(dir, "style.css").writeText("body {}")
        File(dir, "icon.png").writeBytes(byteArrayOf(1, 2, 3))
        File(dir, "icons.json").writeText("{}")
        // A "private" file outside the install dir that must never be read.
        File(dir.parentFile, "shared_prefs.xml").writeText("secret")
        return InstalledExtension(manifest, dir, isEnabled = true)
    }

    @Test
    fun `paths inside install dir resolve`() {
        val ext = installed(
            ExtensionManifest(
                id = "ext.a", name = "A", version = "1.0.0",
                icon = "icon.png", main = "main.js", styles = "style.css",
                contributes = ExtensionContributions(
                    iconThemes = listOf(IconThemeContribution("t", "T", "icons.json"))
                )
            )
        )
        assertEquals("main.js", ext.mainScriptFile.name)
        assertEquals("style.css", ext.stylesFile?.name)
        assertEquals("icon.png", ext.iconFile?.name)
        assertEquals("icons.json", ext.getIconThemeConfigFile()?.name)
    }

    @Test
    fun `traversal paths are rejected`() {
        val ext = installed(
            ExtensionManifest(
                id = "ext.evil", name = "Evil", version = "1.0.0",
                icon = "../shared_prefs.xml",
                main = "../shared_prefs.xml",
                styles = "../../shared_prefs/ide_extension_settings.xml",
                contributes = ExtensionContributions(
                    iconThemes = listOf(
                        IconThemeContribution("t", "T", "../shared_prefs.xml")
                    )
                )
            )
        )
        assertNull(ext.stylesFile)
        assertNull(ext.iconFile)
        assertNull(ext.getIconThemeConfigFile())
        assertFalse(ext.mainScriptFile.exists())
        assertNull(ext.resolveInsideInstallDir("/etc/passwd"))
        assertNull(ext.resolveInsideInstallDir(""))
        assertNull(ext.resolveInsideInstallDir(null))
    }

    @Test
    fun `nested legitimate paths resolve`() {
        val ext = installed(
            ExtensionManifest(id = "ext.a", name = "A", version = "1.0.0")
        )
        val nested = File(ext.installDir, "assets/theme.css")
        nested.parentFile?.mkdirs()
        nested.writeText("x")
        val resolved = ext.resolveInsideInstallDir("assets/theme.css")
        assertTrue(resolved != null && resolved.isFile)
        // Dot segments that stay inside are fine after canonicalization.
        assertTrue(ext.resolveInsideInstallDir("assets/../main.js") != null)
    }
}
