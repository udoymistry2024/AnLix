package com.anlix.shell.model

import com.anlix.shell.ide.lsp.LanguageServers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Step 6 catalog entries: language servers are separate Libraries
 * installs (never bundled), with real verify checks and dpkg-safe
 * uninstalls, matching the IDE's server registry.
 */
class LanguageServerCatalogTest {

    private val packages = PackageRepository.getCuratedPackages()

    @Test
    fun everyRegisteredServerHasACatalogEntry() {
        for (spec in LanguageServers.all) {
            val entry = packages.firstOrNull { it.id == spec.catalogId }
            assertTrue(
                "catalog entry missing for ${spec.id}: ${spec.catalogId}",
                entry != null
            )
            assertEquals(spec.catalogName, entry?.name)
            assertEquals(PackageCategory.DEV_TOOLS, entry?.category)
        }
    }

    @Test
    fun pythonServerInstallsPylspWithRealImportVerify() {
        val entry = packages.first { it.id == "python-language-server" }
        assertTrue(entry.installCommand.contains("pkg-install-python"))
        assertTrue(entry.installCommand.contains("'python-lsp-server[all]' - pylsp"))
        // Install success needs the real import + binary, not pip's word.
        assertTrue(entry.installCommand.contains("import pylsp, jedi, pyflakes"))
        assertTrue(entry.checkInstalledCommand.contains("import pylsp, jedi, pyflakes"))
        assertTrue(entry.checkInstalledCommand.contains("test -x /usr/local/bin/pylsp"))
        // Module alias keeps wrapper/uninstall derivation honest.
        assertEquals("pylsp", PackageCompat.moduleFor("python-lsp-server"))
        val uninstall = PackageRepository.getUninstallCommand(entry)
        assertTrue(uninstall.contains("pkg-uninstall-python python-lsp-server - pylsp"))
        assertFalse(uninstall.contains("python-python-lsp-server"))
    }

    @Test
    fun typescriptServerInstallsIntoDedicatedPrefixWithTs5() {
        val entry = packages.first { it.id == "typescript-language-server" }
        assertTrue(entry.installCommand.contains("ensure-node"))
        // Dedicated prefix with typescript@5: TypeScript 7 (the native
        // tsc entry) ships no tsserver.js, and the server cannot find a
        // global TypeScript on its own (verified 2026-12-22 against
        // typescript-language-server 6.1.0).
        assertFalse(entry.installCommand.contains("npm install -g"))
        assertTrue(
            entry.installCommand.contains(
                "npm install --prefix " +
                    "\"\$HOME/.local/share/anlix/typescript-language-server\" " +
                    "--ignore-scripts --no-audit --no-fund " +
                    "typescript-language-server typescript@5"
            )
        )
        assertTrue(entry.installCommand.contains("lib/tsserver.js"))
        assertTrue(entry.installCommand.contains("--version"))
        assertTrue(
            entry.checkInstalledCommand.contains(
                "test -x /home/ubuntu/.local/share/anlix/" +
                    "typescript-language-server/node_modules/.bin/" +
                    "typescript-language-server"
            )
        )
        assertTrue(entry.checkInstalledCommand.contains("lib/tsserver.js"))
        // The IDE registry must look in the same place and pass
        // tsserver.path from the same prefix.
        val spec = LanguageServers.typescript
        assertTrue(
            spec.binaryCandidates.first().startsWith(
                "/home/ubuntu/.local/share/anlix/typescript-language-server/"
            )
        )
        assertTrue(
            spec.tsserverCandidates.first().endsWith(
                "node_modules/typescript/lib/tsserver.js"
            )
        )
        // Uninstall removes only the dedicated prefix; the global
        // TypeScript Compiler entry must survive.
        val uninstall = PackageRepository.getUninstallCommand(entry)
        assertTrue(
            uninstall.contains(
                "rm -rf /home/ubuntu/.local/share/anlix/typescript-language-server"
            )
        )
        assertFalse(uninstall.contains("npm uninstall -g"))
    }
}
