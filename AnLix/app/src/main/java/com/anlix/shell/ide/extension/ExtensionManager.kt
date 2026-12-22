package com.anlix.shell.ide.extension

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * Manages the lifecycle, installation, persistence, and state of Code IDE extensions.
 */
class ExtensionManager(private val context: Context) {

    companion object {
        private const val TAG = "ExtensionManager"
        private const val PREFS_NAME = "ide_extensions_prefs"
        private const val EXTENSIONS_DIR_NAME = "ide_extensions"
        private const val MAX_ENTRIES = 2000
        private const val MAX_UNCOMPRESSED_BYTES = 50L * 1024 * 1024
        private const val MAX_PACKAGE_BYTES = 50L * 1024 * 1024
        private const val MAX_ICON_BYTES = 1024L * 1024
        private val PNG_MAGIC = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )

        @Volatile
        private var instance: ExtensionManager? = null

        fun getInstance(context: Context): ExtensionManager {
            return instance ?: synchronized(this) {
                instance ?: ExtensionManager(context.applicationContext).also { instance = it }
            }
        }
    }

    val extensionsDir: File by lazy {
        val dir = File(context.filesDir, EXTENSIONS_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        dir
    }

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /**
     * Scans and returns all currently installed extensions.
     */
    fun getInstalledExtensions(): List<InstalledExtension> {
        val list = mutableListOf<InstalledExtension>()
        val subdirs = extensionsDir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") } ?: return emptyList()

        for (dir in subdirs) {
            val manifestFile = File(dir, "manifest.json")
            if (manifestFile.exists() && manifestFile.isFile) {
                try {
                    val content = manifestFile.readText(Charsets.UTF_8)
                    val manifest = ExtensionManifest.fromJson(content)
                    val isEnabled = prefs.getBoolean("enabled_${manifest.id}", true)
                    val timestamp = manifestFile.lastModified()
                    val activationError = prefs.getString(activationErrorKey(manifest.id), null)
                    val verified = prefs.getBoolean(activationVerifiedKey(manifest.id), false)
                    list.add(InstalledExtension(manifest, dir, isEnabled, timestamp, activationError, verified))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to load extension from ${dir.name}", e)
                }
            }
        }

        // Duplicate ids on disk (manual copy, interrupted replace): first
        // wins deterministically instead of two cards fighting (E5).
        return list.distinctBy { it.id }.sortedBy { it.name.lowercase() }
    }

    /**
     * Returns only currently enabled extensions.
     */
    fun getEnabledExtensions(): List<InstalledExtension> {
        return getInstalledExtensions().filter { it.isEnabled }
    }

    /**
     * Toggles an extension's active state.
     */
    fun setExtensionEnabled(extensionId: String, enabled: Boolean) {
        prefs.edit().putBoolean("enabled_$extensionId", enabled).apply()
    }

    /**
     * Deletes an installed extension completely from disk and preferences.
     */
    fun deleteExtension(extensionId: String): Boolean {
        if (!ExtensionId.isValid(extensionId)) return false
        val ext = getInstalledExtensions().find { it.id == extensionId } ?: return false
        if (!isInsideExtensionsDir(ext.installDir)) return false
        val deleted = com.anlix.shell.runtime.RuntimeGuards.deleteTreeGuarded(ext.installDir)
        prefs.edit()
            .remove("enabled_$extensionId")
            .remove(approvedPermissionsKey(extensionId))
            .remove(activationErrorKey(extensionId))
            .remove(activationVerifiedKey(extensionId))
            .apply()
        // Settings purge (E4): per-extension settings must not survive
        // uninstall and leak into a later reinstall of the same id.
        val settings = context.getSharedPreferences(
            "ide_extension_settings", Context.MODE_PRIVATE
        )
        val editor = settings.edit()
        settings.all.keys
            .filter { it.startsWith("ext_${extensionId}_") }
            .forEach { editor.remove(it) }
        editor.apply()
        return deleted
    }

    fun getExtensionDir(extensionId: String): File? {
        if (!ExtensionId.isValid(extensionId)) return null
        val ext = getInstalledExtensions().find { it.id == extensionId } ?: return null
        return ext.installDir.takeIf { isInsideExtensionsDir(it) }
    }

    private fun approvedPermissionsKey(extensionId: String) = "approved_permissions_$extensionId"

    private fun activationErrorKey(extensionId: String) = "activation_error_$extensionId"

    private fun activationVerifiedKey(extensionId: String) =
        "activation_verified_$extensionId"

    /** Records (or clears, with null) why activation last failed, so
     *  Extension Manager can show the real state instead of "Active". */
    fun setActivationError(extensionId: String, error: String?) {
        if (!ExtensionId.isValid(extensionId)) return
        val editor = prefs.edit()
        if (error.isNullOrBlank()) {
            editor.remove(activationErrorKey(extensionId))
            editor.putBoolean(activationVerifiedKey(extensionId), true)
        } else {
            editor.putString(activationErrorKey(extensionId), error.take(500))
            editor.putBoolean(activationVerifiedKey(extensionId), false)
        }
        editor.apply()
    }

    /** Fresh install/update: not yet activated, so not yet "Active". */
    fun markActivationPending(extensionId: String) {
        if (!ExtensionId.isValid(extensionId)) return
        prefs.edit()
            .remove(activationErrorKey(extensionId))
            .putBoolean(activationVerifiedKey(extensionId), false)
            .apply()
    }

    /**
     * Permissions the user actually approved at install time, kept in
     * app-private preferences. Enforcement reads this set — never the
     * on-disk manifest alone — so rewriting manifest.json cannot grant an
     * extension new permissions. Extensions installed before this record
     * existed are seeded once from their (known-permission-filtered)
     * manifest so they keep working.
     */
    fun approvedPermissions(ext: InstalledExtension): Set<String> {
        val key = approvedPermissionsKey(ext.id)
        val stored = prefs.getString(key, null)
        if (stored != null) {
            return stored.split(',').map { it.trim() }
                .filter { ExtensionPermissions.isKnown(it) }.toSet()
        }
        val seeded = ext.manifest.permissions.filter { ExtensionPermissions.isKnown(it) }.toSet()
        prefs.edit().putString(key, seeded.joinToString(",")).apply()
        return seeded
    }

    private fun storeApprovedPermissions(extensionId: String, permissions: List<String>) {
        val known = permissions.filter { ExtensionPermissions.isKnown(it) }.distinct()
        prefs.edit().putString(approvedPermissionsKey(extensionId), known.joinToString(",")).apply()
    }

    /**
     * True when the extension is installed, enabled, and was approved for the permission.
     */
    fun hasPermission(extensionId: String, permission: String): Boolean {
        if (!ExtensionId.isValid(extensionId)) return false
        if (!ExtensionPermissions.isKnown(permission)) return false
        val ext = getInstalledExtensions().find { it.id == extensionId } ?: return false
        return ext.isEnabled && approvedPermissions(ext).contains(permission)
    }

    /**
     * Explains why a bridge call was rejected, or null when it is allowed.
     */
    fun permissionError(extensionId: String, permission: String): String? {
        if (!ExtensionId.isValid(extensionId)) return "Unknown extension id"
        val ext = getInstalledExtensions().find { it.id == extensionId } ?: return "Extension is not installed"
        if (!ext.isEnabled) return "Extension is disabled"
        if (!approvedPermissions(ext).contains(permission)) return "Missing permission: $permission"
        return null
    }

    /**
     * Reads and validates an extension package without installing it, so the UI
     * can show the requested permissions first.
     */
    fun inspectExtension(uri: Uri): ExtensionManifest {
        val staged = stageExtensionPackage(uri)
        try {
            return inspectExtensionFile(staged)
        } finally {
            try { staged.delete() } catch (ignored: Exception) {}
        }
    }

    /**
     * Copies the picked package into app-private cache exactly once. Inspect
     * and install must both read this staged copy: opening the Uri twice
     * would let a hostile document provider swap the archive between the
     * permission prompt and the install (TOCTOU). Caller deletes the file.
     */
    fun stageExtensionPackage(uri: Uri): File {
        // Clean up staged copies abandoned by a cancelled permission prompt.
        context.cacheDir.listFiles()
            ?.filter { it.name.startsWith("ext_stage_") }
            ?.forEach { try { it.delete() } catch (ignored: Exception) {} }
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Could not open selected file stream")
        val staged = File.createTempFile("ext_stage_", ".zip", context.cacheDir)
        try {
            stream.use { input ->
                BufferedOutputStream(FileOutputStream(staged)).use { out ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        total += read
                        if (total > MAX_PACKAGE_BYTES) {
                            throw SecurityException("Extension package is too large")
                        }
                        out.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: Exception) {
            try { staged.delete() } catch (ignored: Exception) {}
            throw e
        }
        return staged
    }

    /** Validates a staged package without installing it. */
    fun inspectExtensionFile(packageFile: File): ExtensionManifest {
        val tempDir = File(context.cacheDir, "ext_inspect_${System.nanoTime()}")
        if (!tempDir.exists()) tempDir.mkdirs()
        try {
            packageFile.inputStream().use { unzip(it, tempDir) }
            val (_, manifest) = locateManifest(tempDir)
            return manifest
        } finally {
            try { com.anlix.shell.runtime.RuntimeGuards.deleteTreeGuarded(tempDir) } catch (ignored: Exception) {}
        }
    }

    /** Installs a previously staged (and inspected) package file. */
    fun importExtensionFromFile(packageFile: File): InstalledExtension =
        packageFile.inputStream().use { importExtensionFromStream(it) }

    /**
     * Imports an extension from a .alx or .zip file Uri (picked from file picker or storage).
     *
     * @throws IllegalArgumentException on invalid package or missing manifest.json
     */
    fun importExtensionFromUri(uri: Uri): InstalledExtension {
        val staged = stageExtensionPackage(uri)
        try {
            return importExtensionFromFile(staged)
        } finally {
            try { staged.delete() } catch (ignored: Exception) {}
        }
    }

    /**
     * Imports an extension from an input stream.
     */
    fun importExtensionFromStream(inputStream: InputStream): InstalledExtension {
        val tempDir = File(context.cacheDir, "ext_extract_${System.nanoTime()}")
        if (!tempDir.exists()) tempDir.mkdirs()

        try {
            unzip(inputStream, tempDir)

            val (baseDir, rawManifest) = locateManifest(tempDir)
            val manifest = rawManifest.copy(
                permissions = rawManifest.permissions.filter { ExtensionPermissions.isKnown(it) }
            )

            if (!ExtensionId.isValid(manifest.id)) {
                throw IllegalArgumentException(
                    "Invalid extension id '${manifest.id}'. Use letters, digits, dot, dash or underscore."
                )
            }

            val targetInstallDir = File(extensionsDir, manifest.id)
            if (!isInsideExtensionsDir(targetInstallDir)) {
                throw SecurityException("Invalid extension directory")
            }

            // Atomic swap (E4): build the new tree beside the old one and
            // rename, so a crash/copy failure never leaves a half-deleted
            // extension where a working one was.
            val stagingDir = File(
                extensionsDir, ".staging-${manifest.id}-${System.nanoTime()}"
            )
            val backupDir = File(
                extensionsDir, ".backup-${manifest.id}-${System.nanoTime()}"
            )
            try {
                stagingDir.mkdirs()
                baseDir.copyRecursively(stagingDir, overwrite = true)
                rewriteManifestPermissions(stagingDir, manifest)
                var backedUp = false
                if (targetInstallDir.exists()) {
                    if (!targetInstallDir.renameTo(backupDir)) {
                        throw IllegalStateException("Could not replace existing extension")
                    }
                    backedUp = true
                }
                if (!stagingDir.renameTo(targetInstallDir)) {
                    if (backedUp && !targetInstallDir.exists()) {
                        backupDir.renameTo(targetInstallDir)
                    }
                    throw IllegalStateException("Could not install extension files")
                }
                if (backedUp) {
                    com.anlix.shell.runtime.RuntimeGuards.deleteTreeGuarded(backupDir)
                }
            } finally {
                com.anlix.shell.runtime.RuntimeGuards.deleteTreeGuarded(stagingDir)
            }

            storeApprovedPermissions(manifest.id, manifest.permissions)
            markActivationPending(manifest.id)

            // Enable by default
            setExtensionEnabled(manifest.id, true)

            return InstalledExtension(manifest, targetInstallDir, isEnabled = true)
        } finally {
            try {
                com.anlix.shell.runtime.RuntimeGuards.deleteTreeGuarded(tempDir)
            } catch (ignored: Exception) {}
        }
    }

    private fun rewriteManifestPermissions(dir: File, manifest: ExtensionManifest) {
        try {
            val manifestFile = File(dir, "manifest.json")
            val json = JSONObject(manifestFile.readText(Charsets.UTF_8))
            val permArray = JSONArray()
            manifest.permissions.forEach { permArray.put(it) }
            json.put("permissions", permArray)
            manifestFile.writeText(json.toString(), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "Could not rewrite manifest permissions for ${manifest.id}", e)
        }
    }

    private fun locateManifest(tempDir: File): Pair<File, ExtensionManifest> {
        var manifestFile = File(tempDir, "manifest.json")
        var baseDir = tempDir

        if (!manifestFile.exists()) {
            // Ignore macOS archive metadata (__MACOSX/) and hidden folders so a
            // package zipped on macOS does not look like it has two roots.
            val subdirs = tempDir.listFiles()
                ?.filter { it.isDirectory && it.name != "__MACOSX" && !it.name.startsWith(".") }
                ?: emptyList()
            if (subdirs.size == 1 && File(subdirs[0], "manifest.json").exists()) {
                baseDir = subdirs[0]
                manifestFile = File(baseDir, "manifest.json")
            }
        }

        if (!manifestFile.exists() || !manifestFile.isFile) {
            throw IllegalArgumentException("Invalid extension package: manifest.json not found in archive.")
        }

        if (manifestFile.length() > ExtensionManifest.MAX_MANIFEST_CHARS) {
            throw IllegalArgumentException("Invalid extension: manifest.json is too large.")
        }
        val manifest = ExtensionManifest.fromJson(manifestFile.readText(Charsets.UTF_8))
        if (manifest.id.isBlank()) {
            throw IllegalArgumentException("Invalid extension: 'id' field is required in manifest.json.")
        }

        val mainFile = File(baseDir, manifest.main).canonicalFile
        val baseCanonical = baseDir.canonicalFile
        if (!mainFile.path.startsWith(baseCanonical.path + File.separator) || !mainFile.isFile) {
            throw IllegalArgumentException("Invalid extension: entry point '${manifest.main}' not found in archive.")
        }

        // Every other manifest-declared path must also stay inside the
        // package: styles/icon/theme paths are later read by the host, so a
        // `../../shared_prefs/...` value would leak app-private files.
        val declaredPaths = listOfNotNull(manifest.styles, manifest.icon) +
            manifest.contributes.iconThemes.map { it.path } +
            manifest.contributes.themes.map { it.path } +
            manifest.contributes.commands.mapNotNull { it.icon }
        for (declared in declaredPaths) {
            if (declared.isBlank()) continue
            val resolved = File(baseCanonical, declared).canonicalFile
            if (File(declared).isAbsolute ||
                !resolved.path.startsWith(baseCanonical.path + File.separator)
            ) {
                throw IllegalArgumentException(
                    "Invalid extension: path '$declared' escapes the extension package."
                )
            }
        }

        // Strict validation: unknown permissions, malformed contributions,
        // missing declared files, or a contribution whose required
        // permission was not requested are install-time errors with the
        // exact reason — never silent no-ops after install.
        val packageFiles = baseDir.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(baseDir).path.replace(File.separatorChar, '/') }
            .toSet()
        val validationErrors = ExtensionValidator.validate(
            manifestFile.readText(Charsets.UTF_8), packageFiles
        )
        if (validationErrors.isNotEmpty()) {
            throw IllegalArgumentException(
                "Invalid extension package:\n" +
                    validationErrors.joinToString("\n") { "• $it" }
            )
        }

        // Declared icon must be a real, reasonably sized PNG — a renamed
        // text file or a huge image must fail here, not silently fall
        // back to the puzzle icon after install.
        manifest.icon?.takeIf { it.isNotBlank() }?.let { iconPath ->
            val iconFile = File(baseCanonical, iconPath).canonicalFile
            if (!iconFile.isFile || iconFile.length() > MAX_ICON_BYTES) {
                throw IllegalArgumentException(
                    "Invalid extension: icon '$iconPath' is missing or larger " +
                        "than ${MAX_ICON_BYTES / 1024} KB."
                )
            }
            val magic = ByteArray(PNG_MAGIC.size)
            val read = iconFile.inputStream().use { it.read(magic) }
            if (read < PNG_MAGIC.size || !magic.contentEquals(PNG_MAGIC)) {
                throw IllegalArgumentException(
                    "Invalid extension: icon '$iconPath' is not a PNG image."
                )
            }
        }

        return baseDir to manifest
    }

    private fun isInsideExtensionsDir(file: File): Boolean {
        val root = extensionsDir.canonicalPath + File.separator
        return file.canonicalPath.startsWith(root)
    }

    /**
     * Unzips an archive into a destination directory.
     */
    private fun unzip(inputStream: InputStream, destDir: File) {
        // `use` guarantees the stream closes even when a limit throws.
        ZipInputStream(BufferedInputStream(inputStream)).use { zipStream ->
            var entry: ZipEntry? = zipStream.nextEntry

            val destCanonicalPath = destDir.canonicalPath + File.separator
            var entryCount = 0
            var totalBytes = 0L
            val seenEntries = mutableSetOf<String>()

            while (entry != null) {
                entryCount++
                if (entryCount > MAX_ENTRIES) {
                    throw SecurityException("Extension archive has too many entries")
                }

                val rawEntryName = entry.name ?: throw SecurityException("Invalid archive entry")
                // "./main.js" is a normal zip spelling, not traversal (E5).
                val rawName = rawEntryName.replace('\\', '/')
                    .removePrefix("./").removePrefix("./")
                if (rawName.isEmpty() || rawName == ".") {
                    zipStream.closeEntry()
                    entry = zipStream.nextEntry
                    continue
                }
                if (!ExtensionId.isSafeArchiveEntry(rawName)) {
                    throw SecurityException("Zip entry is attempting directory traversal: $rawEntryName")
                }
                if (!seenEntries.add(rawName.trimEnd('/'))) {
                    throw SecurityException("Duplicate archive entry: $rawName")
                }

                // macOS archive metadata is not part of the extension.
                val normalized = rawName.replace('\\', '/')
                if (normalized == "__MACOSX" || normalized.startsWith("__MACOSX/") ||
                    normalized.substringAfterLast('/') == ".DS_Store"
                ) {
                    zipStream.closeEntry()
                    entry = zipStream.nextEntry
                    continue
                }

                val file = File(destDir, rawName)
                if (!file.canonicalPath.startsWith(destCanonicalPath)) {
                    throw SecurityException("Zip entry is attempting directory traversal: $rawName")
                }

                if (entry.isDirectory) {
                    file.mkdirs()
                } else {
                    file.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(file)).use { out ->
                        val buffer = ByteArray(8192)
                        var read: Int
                        while (zipStream.read(buffer).also { read = it } != -1) {
                            totalBytes += read
                            if (totalBytes > MAX_UNCOMPRESSED_BYTES) {
                                throw SecurityException("Extension archive is too large when unpacked")
                            }
                            out.write(buffer, 0, read)
                        }
                    }
                }
                zipStream.closeEntry()
                entry = zipStream.nextEntry
            }
        }
    }

    fun getActiveIconTheme(): InstalledExtension? {
        val activeThemeId = prefs.getString("active_icon_theme_id", null)
        val enabled = getEnabledExtensions()
        if (activeThemeId != null) {
            enabled.find { it.id == activeThemeId && it.contributes.iconThemes.isNotEmpty() }?.let { return it }
        }
        return enabled.firstOrNull { it.contributes.iconThemes.isNotEmpty() }
    }

    fun setActiveIconTheme(themeId: String?) {
        if (themeId == null) {
            prefs.edit().remove("active_icon_theme_id").apply()
        } else {
            prefs.edit().putString("active_icon_theme_id", themeId).apply()
        }
    }
}
