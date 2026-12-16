package com.mobilelinux.ide.extension

import android.content.Context
import android.net.Uri
import android.util.Log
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
        val subdirs = extensionsDir.listFiles()?.filter { it.isDirectory } ?: return emptyList()

        for (dir in subdirs) {
            val manifestFile = File(dir, "manifest.json")
            if (manifestFile.exists() && manifestFile.isFile) {
                try {
                    val content = manifestFile.readText(Charsets.UTF_8)
                    val manifest = ExtensionManifest.fromJson(content)
                    val isEnabled = prefs.getBoolean("enabled_${manifest.id}", true)
                    val timestamp = manifestFile.lastModified()
                    list.add(InstalledExtension(manifest, dir, isEnabled, timestamp))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to load extension from ${dir.name}", e)
                }
            }
        }

        return list.sortedBy { it.name.lowercase() }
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
        val deleted = ext.installDir.deleteRecursively()
        prefs.edit().remove("enabled_$extensionId").apply()
        return deleted
    }

    fun getExtensionDir(extensionId: String): File? {
        if (!ExtensionId.isValid(extensionId)) return null
        val ext = getInstalledExtensions().find { it.id == extensionId } ?: return null
        return ext.installDir.takeIf { isInsideExtensionsDir(it) }
    }

    /**
     * True when the extension is installed, enabled, and declares the permission.
     */
    fun hasPermission(extensionId: String, permission: String): Boolean {
        if (!ExtensionId.isValid(extensionId)) return false
        if (!ExtensionPermissions.isKnown(permission)) return false
        val ext = getInstalledExtensions().find { it.id == extensionId } ?: return false
        return ext.isEnabled && ext.manifest.permissions.contains(permission)
    }

    /**
     * Explains why a bridge call was rejected, or null when it is allowed.
     */
    fun permissionError(extensionId: String, permission: String): String? {
        if (!ExtensionId.isValid(extensionId)) return "Unknown extension id"
        val ext = getInstalledExtensions().find { it.id == extensionId } ?: return "Extension is not installed"
        if (!ext.isEnabled) return "Extension is disabled"
        if (!ext.manifest.permissions.contains(permission)) return "Missing permission: $permission"
        return null
    }

    /**
     * Reads and validates an extension package without installing it, so the UI
     * can show the requested permissions first.
     */
    fun inspectExtension(uri: Uri): ExtensionManifest {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Could not open selected file stream")
        val tempDir = File(context.cacheDir, "ext_inspect_${System.currentTimeMillis()}")
        if (!tempDir.exists()) tempDir.mkdirs()
        try {
            unzip(stream, tempDir)
            val (_, manifest) = locateManifest(tempDir)
            return manifest
        } finally {
            try { tempDir.deleteRecursively() } catch (ignored: Exception) {}
        }
    }

    /**
     * Imports an extension from a .mle or .zip file Uri (picked from file picker or storage).
     *
     * @throws IllegalArgumentException on invalid package or missing manifest.json
     */
    fun importExtensionFromUri(uri: Uri): InstalledExtension {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Could not open selected file stream")
        return importExtensionFromStream(stream)
    }

    /**
     * Imports an extension from an input stream.
     */
    fun importExtensionFromStream(inputStream: InputStream): InstalledExtension {
        val tempDir = File(context.cacheDir, "ext_extract_${System.currentTimeMillis()}")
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

            if (targetInstallDir.exists()) {
                targetInstallDir.deleteRecursively()
            }
            targetInstallDir.mkdirs()

            baseDir.copyRecursively(targetInstallDir, overwrite = true)

            // Enable by default
            setExtensionEnabled(manifest.id, true)

            return InstalledExtension(manifest, targetInstallDir, isEnabled = true)
        } finally {
            try {
                tempDir.deleteRecursively()
            } catch (ignored: Exception) {}
        }
    }

    private fun locateManifest(tempDir: File): Pair<File, ExtensionManifest> {
        var manifestFile = File(tempDir, "manifest.json")
        var baseDir = tempDir

        if (!manifestFile.exists()) {
            val subdirs = tempDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
            if (subdirs.size == 1 && File(subdirs[0], "manifest.json").exists()) {
                baseDir = subdirs[0]
                manifestFile = File(baseDir, "manifest.json")
            }
        }

        if (!manifestFile.exists() || !manifestFile.isFile) {
            throw IllegalArgumentException("Invalid extension package: manifest.json not found in archive.")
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
        val zipStream = ZipInputStream(BufferedInputStream(inputStream))
        var entry: ZipEntry? = zipStream.nextEntry

        val destCanonicalPath = destDir.canonicalPath + File.separator
        var entryCount = 0
        var totalBytes = 0L

        while (entry != null) {
            entryCount++
            if (entryCount > MAX_ENTRIES) {
                throw SecurityException("Extension archive has too many entries")
            }

            val rawName = entry.name ?: throw SecurityException("Invalid archive entry")
            if (!ExtensionId.isSafeArchiveEntry(rawName)) {
                throw SecurityException("Zip entry is attempting directory traversal: $rawName")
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
        zipStream.close()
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
