package com.anlix.shell.ide.extension

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Extension reliability: a correctly built extension must activate, and a
 * broken one must fail loudly at install with the exact reason — never
 * silently show "Active & Ready" while doing nothing.
 */
class ExtensionValidatorTest {

    private fun manifest(
        permissions: String = "\"editor:access\"",
        contributes: String = "{}",
        main: String = "main.js"
    ): String = """
        {
          "id": "sample.ext",
          "name": "Sample",
          "version": "1.0.0",
          "main": "$main",
          "permissions": [$permissions],
          "contributes": $contributes
        }
    """.trimIndent()

    // --- One valid sample per contribution type must pass ---

    @Test
    fun `custom editor sample passes`() {
        val errors = ExtensionValidator.validate(
            manifest(
                contributes = """{"customEditors":[{"id":"nb","displayName":"NB",
                    "selector":[{"filenamePattern":"*.ipynb"}]}]}"""
            ),
            setOf("manifest.json", "main.js")
        )
        assertTrue(errors.toString(), errors.isEmpty())
    }

    @Test
    fun `command sample passes`() {
        val errors = ExtensionValidator.validate(
            manifest(
                contributes = """{"commands":[{"id":"run","title":"Run Thing"}]}"""
            ),
            setOf("manifest.json", "main.js")
        )
        assertTrue(errors.toString(), errors.isEmpty())
    }

    @Test
    fun `theme sample passes`() {
        val errors = ExtensionValidator.validate(
            manifest(
                permissions = "",
                contributes = """{"themes":[{"id":"dark","label":"Dark","path":"theme.json"}]}"""
            ),
            setOf("manifest.json", "main.js", "theme.json")
        )
        assertTrue(errors.toString(), errors.isEmpty())
    }

    @Test
    fun `icon theme sample passes`() {
        val errors = ExtensionValidator.validate(
            manifest(
                permissions = "",
                contributes = """{"iconThemes":[{"id":"icons","label":"Icons","path":"icons.json"}]}"""
            ),
            setOf("manifest.json", "main.js", "icons.json")
        )
        assertTrue(errors.toString(), errors.isEmpty())
    }

    @Test
    fun `script-only extension passes`() {
        val errors = ExtensionValidator.validate(
            manifest(permissions = ""),
            setOf("manifest.json", "main.js")
        )
        assertTrue(errors.toString(), errors.isEmpty())
    }

    // --- Silent-failure paths must now be loud ---

    @Test
    fun `unknown permission is an error naming it`() {
        // The original Jupyter package used pre-rename permission names.
        val errors = ExtensionValidator.validate(
            manifest(permissions = "\"terminal.exec\", \"kernel.session\""),
            setOf("manifest.json", "main.js")
        )
        assertTrue(errors.any { it.contains("terminal.exec") })
        assertTrue(errors.any { it.contains("editor:access") })
    }

    @Test
    fun `custom editor without editor access explains consequence`() {
        val errors = ExtensionValidator.validate(
            manifest(
                permissions = "\"exec:linux\"",
                contributes = """{"customEditors":[{"id":"nb",
                    "selector":[{"filenamePattern":"*.ipynb"}]}]}"""
            ),
            setOf("manifest.json", "main.js")
        )
        assertTrue(errors.any {
            it.contains("editor:access") && it.contains("plain")
        })
    }

    @Test
    fun `command without editor access is an error`() {
        val errors = ExtensionValidator.validate(
            manifest(
                permissions = "",
                contributes = """{"commands":[{"id":"run","title":"Run"}]}"""
            ),
            setOf("manifest.json", "main.js")
        )
        assertTrue(errors.any { it.contains("commands cannot register") })
    }

    @Test
    fun `missing main file is an error`() {
        val errors = ExtensionValidator.validate(
            manifest(main = "dist/main.js"),
            setOf("manifest.json", "main.js")
        )
        assertTrue(errors.any { it.contains("dist/main.js") })
    }

    @Test
    fun `missing theme file is an error`() {
        val errors = ExtensionValidator.validate(
            manifest(
                permissions = "",
                contributes = """{"themes":[{"id":"dark","label":"Dark","path":"theme.json"}]}"""
            ),
            setOf("manifest.json", "main.js")
        )
        assertTrue(errors.any { it.contains("theme.json") })
    }

    @Test
    fun `malformed contributes shapes are errors`() {
        val notObject = ExtensionValidator.validate(
            """{"id":"a.b","name":"A","version":"1","main":"main.js",
                "contributes":"customEditors"}""",
            setOf("main.js")
        )
        assertTrue(notObject.any { it.contains("'contributes' must be an object") })

        val notArray = ExtensionValidator.validate(
            manifest(contributes = """{"customEditors":{"id":"nb"}}"""),
            setOf("manifest.json", "main.js")
        )
        assertTrue(notArray.any { it.contains("must be an array") })

        val unknownType = ExtensionValidator.validate(
            manifest(contributes = """{"menus":[{"id":"m"}]}"""),
            setOf("manifest.json", "main.js")
        )
        assertTrue(unknownType.any { it.contains("contributes.menus") })

        val noPattern = ExtensionValidator.validate(
            manifest(contributes = """{"customEditors":[{"id":"nb"}]}"""),
            setOf("manifest.json", "main.js")
        )
        assertTrue(noPattern.any { it.contains("filename pattern") })
    }

    @Test
    fun `describeContributions lists what user gets`() {
        val m = ExtensionManifest(
            id = "sample.ext", name = "Sample", version = "1.0.0",
            permissions = listOf("editor:access"),
            contributes = ExtensionContributions(
                customEditors = listOf(
                    CustomEditorContribution("nb", "Notebook", listOf("*.ipynb"))
                ),
                commands = listOf(CommandContribution("run", "Run"))
            )
        )
        val text = ExtensionValidator.describeContributions(m)
        assertTrue(text.contains("Notebook"))
        assertTrue(text.contains("*.ipynb"))
        assertTrue(text.contains("Run"))
    }

    // --- Garbage packages are refused, never installed/enabled ---

    @Test
    fun `only alx and zip package names are accepted`() {
        assertTrue(ExtensionValidator.isSupportedPackageName("jupyter-notebook.alx"))
        assertTrue(ExtensionValidator.isSupportedPackageName("ext.ZIP"))
        assertTrue(!ExtensionValidator.isSupportedPackageName("jupyter-notebook"))
        assertTrue(!ExtensionValidator.isSupportedPackageName("photo.png"))
        assertTrue(!ExtensionValidator.isSupportedPackageName("notes.txt"))
        assertTrue(!ExtensionValidator.isSupportedPackageName(""))
        assertTrue(!ExtensionValidator.isSupportedPackageName(null))
        assertTrue(
            ExtensionValidator.unsupportedPackageMessage("jupyter-notebook")
                .contains(".alx")
        )
    }

    @Test
    fun `declared png icon in package passes, missing or non-png icon rejected`() {
        fun withIcon(icon: String) = manifest().replace(
            "\"main\": \"main.js\",",
            "\"main\": \"main.js\", \"icon\": \"$icon\","
        )
        assertTrue(
            ExtensionValidator.validate(
                withIcon("icon.png"),
                setOf("manifest.json", "main.js", "icon.png")
            ).isEmpty()
        )
        assertTrue(
            ExtensionValidator.validate(
                withIcon("icon.png"),
                setOf("manifest.json", "main.js")
            ).any { it.contains("icon") }
        )
        assertTrue(
            ExtensionValidator.validate(
                withIcon("logo.jpg"),
                setOf("manifest.json", "main.js", "logo.jpg")
            ).any { it.contains(".png") }
        )
        // No icon at all is fine — puzzle fallback shows.
        assertTrue(
            ExtensionValidator.validate(
                manifest(), setOf("manifest.json", "main.js")
            ).isEmpty()
        )
    }

    @Test
    fun `garbage manifest content is rejected`() {
        // Image/text bytes are not JSON; empty zip has no manifest at all
        // (locateManifest throws) and an empty manifest fails validation.
        assertTrue(
            ExtensionValidator.validate("not json at all", setOf("main.js"))
                .isNotEmpty()
        )
        assertTrue(
            ExtensionValidator.validate("{}", emptySet()).isNotEmpty()
        )
        assertTrue(
            ExtensionValidator.validate(
                manifest(), emptySet()
            ).any { it.contains("main.js") }
        )
    }
}
