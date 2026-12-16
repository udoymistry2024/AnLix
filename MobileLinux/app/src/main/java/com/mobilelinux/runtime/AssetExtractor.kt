package com.mobilelinux.runtime

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import java.util.Comparator

/**
 * Manages extraction of bundled assets (proot binary + Ubuntu rootfs)
 *
 * Android 14/15/16 Storage Strategy:
 * ============================================================
 * ❌ /data/data/pkg/files/binaries/  → W^X policy blocks exec on Android 10+
 * ✅ applicationInfo.nativeLibraryDir → ALWAYS executable, no restrictions
 * ✅ getExternalFilesDir()            → /sdcard/Android/data/pkg/files/
 *                                       R/W accessible, no permissions needed
 *                                       proot can bind-mount user files from /sdcard/
 *
 * proot binary: packaged as libproot.so in jniLibs/ → nativeLibraryDir
 * Ubuntu rootfs: /data/data/pkg/files/ubuntu-rootfs/ (internal, POSIX-safe)
 * Scripts: /data/data/pkg/files/scripts/ (internal — scripts are not executed directly)
 */
class AssetExtractor(private val context: Context) {

    companion object {
        private const val TAG = "AssetExtractor"
        private const val ROOTFS_ASSET = "ubuntu-rootfs/ubuntu-24.04-arm64-minimal.tar.xz"
        private const val ROOTFS_VERSION = "2.0"
    }

    val filesDir: File = context.filesDir

    /**
     * proot binary location — MUST be in nativeLibraryDir for exec permission
     * on Android 10+ (W^X policy enforcement).
     * Packaged as libproot.so in jniLibs/arm64-v8a/
     */
    val binariesDir: File get() = File(context.applicationInfo.nativeLibraryDir)

    val prootBinary: File get() {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        return File(nativeDir, "libproot.so")
    }

    /**
     * Ubuntu rootfs location — internal storage (filesDir).
     * Internal storage uses ext4/f2fs filesystem:
     * - Full POSIX support: native Linux symlinks (/bin -> usr/bin)
     * - File permissions (chmod 755, 644)
     * - Supports all characters in filenames (no FUSE EINVAL on backslashes)
     * - 10x faster disk I/O
     * - Preserved across app updates (never wiped by updates)
     */
    val rootfsDir: File get() = File(filesDir, "ubuntu-rootfs")

    private val stagingDir: File get() = File(filesDir, "ubuntu-rootfs.staging")
    private val backupDir: File get() = File(filesDir, "ubuntu-rootfs.old")

    /**
     * Scripts dir — internal storage is fine (scripts are not exec'd directly,
     * they are passed to bash which runs from nativeLibraryDir/proot)
     */
    val scriptsDir: File get() = File(filesDir, "scripts")

    /**
     * User home directory inside proot — on external storage for easy access
     */
    val userHomeDir: File get() {
        val extDir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(extDir, "home")
    }

    /**
     * Returns true if setup has already been completed.
     */
    fun isSetupComplete(): Boolean {
        val marker = File(filesDir, ".setup_complete")
        return marker.exists() && File(rootfsDir, "usr").exists()
    }

    /**
     * Marks setup as complete.
     */
    fun markSetupComplete() {
        File(filesDir, ".setup_complete").writeText("1")
    }

    /**
     * Verifies proot binary exists in nativeLibraryDir.
     * On Android 10+, ONLY files in nativeLibraryDir are executable (W^X policy).
     * proot is packaged as libproot.so in jniLibs/ — Android auto-installs it there.
     *
     * A missing binary is fatal: every session would spawn nothing and the user would
     * watch an empty terminal forever. Reporting success anyway was how a broken build
     * passed setup, so only a debug build may continue without it.
     */
    suspend fun extractProot(onProgress: (Float, String) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val binary = prootBinary
                onProgress(0.1f, "Checking proot binary...")

                if (!binary.exists()) {
                    Log.e(TAG, "proot binary not found at: ${binary.absolutePath}")
                    Log.e(TAG, "Expected libproot.so in jniLibs/arm64-v8a/")
                    if (!com.mobilelinux.BuildConfig.DEBUG) {
                        onProgress(1.0f, "proot runtime missing")
                        return@withContext false
                    }
                    onProgress(0.5f, "[DEV MODE] proot binary not found — continuing without it")
                    onProgress(1.0f, "proot check incomplete (dev mode)")
                    return@withContext true
                }

                if (binary.length() < 100_000L) {
                    Log.e(TAG, "proot binary looks truncated: ${binary.length()} bytes")
                    if (!com.mobilelinux.BuildConfig.DEBUG) return@withContext false
                }

                if (!binary.canExecute()) {
                    binary.setExecutable(true, false)
                }

                onProgress(1.0f, "proot binary verified ✓")
                Log.d(TAG, "proot binary at: ${binary.absolutePath} (${binary.length()} bytes)")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to verify proot: ${e.message}", e)
                false
            }
        }

    /**
     * Extracts scripts from assets to the scripts directory.
     */
    suspend fun extractScripts(onProgress: (Float, String) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            try {
                scriptsDir.mkdirs()
                val scriptFiles = context.assets.list("scripts") ?: emptyArray()
                scriptFiles.forEachIndexed { index, fileName ->
                    val progress = index.toFloat() / scriptFiles.size
                    onProgress(progress, "Extracting $fileName...")
                    val dest = File(scriptsDir, fileName)
                    extractAsset("scripts/$fileName", dest)
                    dest.setExecutable(true, false)
                }
                onProgress(1.0f, "Scripts ready")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to extract scripts: ${e.message}", e)
                false
            }
        }

    // Symlink entries that should be skipped during extraction because they are
    // dangling in a proot environment and will be written as real files by setup.
    private val SKIP_SYMLINKS = setOf(
        "etc/resolv.conf",
        "etc/mtab"  // -> /proc/self/mounts (always dangling until /proc mounted)
    )

    /**
     * Extracts the Ubuntu rootfs into a staging directory, verifies it, then
     * atomically swaps it into place. A failed or interrupted extraction never
     * damages a previously working installation.
     */
    suspend fun extractRootfs(onProgress: (Float, String) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            try {
                if (isValidRootfs(rootfsDir)) {
                    Log.i(TAG, "Ubuntu rootfs already extracted and valid.")
                    try {
                        File(rootfsDir, ".rootfs_extracted").createNewFile()
                        File(rootfsDir, ".rootfs_version").writeText(ROOTFS_VERSION)
                    } catch (ignored: Exception) {}
                    onProgress(1.0f, "Ubuntu rootfs verified ✓")
                    return@withContext true
                }

                onProgress(0.02f, "Preparing installation area...")
                deleteRecursivelySafe(stagingDir)
                deleteRecursivelySafe(backupDir)
                stagingDir.mkdirs()

                val assetList = context.assets.list("ubuntu-rootfs") ?: emptyArray()
                val hasRealRootfs = assetList.contains(File(ROOTFS_ASSET).name)

                if (!hasRealRootfs) {
                    Log.e(TAG, "Ubuntu rootfs tarball not found in assets!")
                    createMinimalRootfsPlaceholder(stagingDir)
                } else {
                    val extracted = extractTarball(stagingDir, onProgress)
                    if (!extracted) {
                        deleteRecursivelySafe(stagingDir)
                        return@withContext false
                    }
                }

                if (!isValidRootfs(stagingDir)) {
                    throw IOException("Extracted rootfs failed verification")
                }
                File(stagingDir, ".rootfs_extracted").createNewFile()
                File(stagingDir, ".rootfs_version").writeText(ROOTFS_VERSION)

                promoteStaging()
                onProgress(1.0f, "Rootfs extracted!")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to extract rootfs: ${e.message}", e)
                deleteRecursivelySafe(stagingDir)
                false
            }
        }

    private fun extractTarball(destDir: File, onProgress: (Float, String) -> Unit): Boolean {
        onProgress(0.05f, "Decompressing Ubuntu 24.04 rootfs...")
        Log.d(TAG, "Streaming $ROOTFS_ASSET to ${destDir.absolutePath}")

        val createdSymlinks = HashMap<String, String>()
        var entryCount = 0
        var skippedSymlinks = 0
        var failedEntries = 0
        val estimatedTotalEntries = 35000

        try {
            context.assets.open(ROOTFS_ASSET).use { rawIn ->
                BufferedInputStream(rawIn, 65536).use { bufIn ->
                    XZInputStream(bufIn).use { xzIn ->
                        TarArchiveInputStream(xzIn).use { tarIn ->
                            var entry: TarArchiveEntry? = tarIn.nextEntry
                            val buffer = ByteArray(32768)

                            while (entry != null) {
                                val entryName = entry.name.removePrefix("./").removePrefix("/")
                                if (entryName.isNotEmpty()) {
                                    val destFile = resolveEntry(destDir, entryName)
                                    if (destFile == null) {
                                        failedEntries++
                                        if (failedEntries <= 20) {
                                            Log.w(TAG, "Rejected unsafe entry: ${entry.name}")
                                        }
                                    } else if (symlinkAncestorEscapes(destDir, entryName, createdSymlinks)) {
                                        failedEntries++
                                        if (failedEntries <= 20) {
                                            Log.w(TAG, "Entry traverses outside rootfs: $entryName")
                                        }
                                    } else {
                                        try {
                                            if (entry.isDirectory) {
                                                destFile.mkdirs()
                                            } else if (entry.isSymbolicLink) {
                                                if (createSymlinkEntry(destDir, destFile, entry, entryName, createdSymlinks)) {
                                                    skippedSymlinks++
                                                }
                                            } else {
                                                writeFileEntry(destFile, tarIn, buffer)
                                                if ((entry.mode and 0b001001001) != 0) {
                                                    try { destFile.setExecutable(true, false) } catch (ignored: Exception) {}
                                                }
                                            }
                                        } catch (entryEx: Exception) {
                                            failedEntries++
                                            if (failedEntries <= 20) {
                                                Log.w(TAG, "Entry $entryName skipped: ${entryEx.message}")
                                            }
                                        }
                                    }

                                    entryCount++
                                    if (entryCount % 500 == 0) {
                                        val progress = (0.05f + (entryCount.toFloat() / estimatedTotalEntries * 0.90f)).coerceAtMost(0.95f)
                                        onProgress(progress, "Extracting: $entryCount files...")
                                    }
                                }
                                entry = tarIn.nextEntry
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Rootfs extraction failed: ${e.message}", e)
            return false
        }

        Log.d(TAG, "Rootfs extraction complete: $entryCount entries, $skippedSymlinks symlinks skipped, $failedEntries failures")
        return true
    }

    /**
     * Resolves an archive entry name inside [root], rejecting absolute paths,
     * drive letters and any `..` segment.
     */
    private fun resolveEntry(root: File, entryName: String): File? {
        if (entryName.contains('\u0000')) return null
        if (entryName.startsWith("/") || entryName.matches(Regex("^[A-Za-z]:.*"))) return null
        if (entryName.split('/').any { it == ".." }) return null

        val rootPath = root.toPath().toAbsolutePath().normalize()
        val resolved = rootPath.resolve(entryName).normalize()
        if (resolved == rootPath || !resolved.startsWith(rootPath)) return null
        return resolved.toFile()
    }

    /**
     * Rejects entries that would be written through a symlink created earlier
     * in the same archive when that symlink points outside the rootfs.
     */
    private fun symlinkAncestorEscapes(
        root: File,
        entryName: String,
        symlinks: Map<String, String>
    ): Boolean {
        if (symlinks.isEmpty()) return false
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val segments = entryName.split('/')
        var prefix = StringBuilder()

        for (i in 0 until segments.size - 1) {
            if (prefix.isNotEmpty()) prefix.append('/')
            prefix.append(segments[i])

            val target = symlinks[prefix.toString()] ?: continue
            val resolved = try {
                val targetPath = Paths.get(target)
                if (targetPath.isAbsolute) {
                    rootPath.resolve(targetPath.toString().removePrefix("/")).normalize()
                } else {
                    val linkParent = rootPath.resolve(prefix.toString()).parent
                    linkParent.resolve(targetPath).normalize()
                }
            } catch (e: Exception) {
                return true
            }
            if (!resolved.startsWith(rootPath)) return true
        }
        return false
    }

    private fun createSymlinkEntry(
        root: File,
        destFile: File,
        entry: TarArchiveEntry,
        entryName: String,
        createdSymlinks: MutableMap<String, String>
    ): Boolean {
        destFile.parentFile?.mkdirs()
        val target = entry.linkName ?: return false

        val normalizedName = entryName.removePrefix("/")
        if (SKIP_SYMLINKS.contains(normalizedName) ||
            SKIP_SYMLINKS.any { normalizedName.endsWith("/$it") }
        ) {
            Log.d(TAG, "Skipped symlink: $entryName -> $target")
            return true
        }

        if (!target.startsWith("/")) {
            val rootPath = root.toPath().toAbsolutePath().normalize()
            val resolvedTarget = destFile.parentFile!!.toPath().toAbsolutePath()
                .resolve(target).normalize()
            if (!resolvedTarget.startsWith(rootPath)) {
                Log.w(TAG, "Symlink escapes rootfs: $entryName -> $target")
                return true
            }
        }

        try {
            Files.deleteIfExists(destFile.toPath())
            Files.createSymbolicLink(destFile.toPath(), Paths.get(target))
            createdSymlinks[entryName] = target
            return false
        } catch (e: Exception) {
            // Symlink creation can fail on some Android filesystems; the entry is
            // skipped and the environment continues to work without that link.
            Log.w(TAG, "Symlink failed: $entryName -> $target: ${e.message}")
            return true
        }
    }

    private fun writeFileEntry(destFile: File, tarIn: TarArchiveInputStream, buffer: ByteArray) {
        destFile.parentFile?.mkdirs()
        try {
            if (Files.isSymbolicLink(destFile.toPath()) || destFile.isDirectory) {
                if (destFile.isDirectory) destFile.deleteRecursively()
                else Files.deleteIfExists(destFile.toPath())
            } else if (destFile.exists()) {
                destFile.delete()
            }
        } catch (e: Exception) {
            try { destFile.delete() } catch (ignored: Exception) {}
        }

        FileOutputStream(destFile).use { out ->
            var bytesRead: Int
            while (tarIn.read(buffer).also { bytesRead = it } != -1) {
                out.write(buffer, 0, bytesRead)
            }
        }
    }

    private fun promoteStaging() {
        if (rootfsDir.exists()) {
            if (!rootfsDir.renameTo(backupDir)) {
                deleteRecursivelySafe(rootfsDir)
            }
        }
        if (!stagingDir.renameTo(rootfsDir)) {
            if (backupDir.exists() && !rootfsDir.exists()) {
                backupDir.renameTo(rootfsDir)
            }
            throw IOException("Could not move extracted rootfs into place")
        }
        deleteRecursivelySafe(backupDir)
    }

    private fun isValidRootfs(dir: File): Boolean {
        if (!dir.isDirectory) return false
        if (!File(dir, "usr").isDirectory) return false
        val bash = File(dir, "usr/bin/bash")
        return bash.isFile && bash.length() > 100_000
    }

    /** True when a previous tree is parked in the backup slot, doubling peak usage. */
    fun hasBackupRootfs(): Boolean = backupDir.exists()

    /** Size of the bundled tarball, or 0 when the asset is absent (dev builds). */
    fun rootfsAssetLength(): Long = try {
        context.assets.openFd(ROOTFS_ASSET).use { it.length }
    } catch (e: Exception) {
        Log.d(TAG, "Rootfs asset length unavailable: ${e.message}")
        0L
    }

    private fun deleteRecursivelySafe(dir: File) {
        if (!dir.exists()) return
        try {
            dir.deleteRecursively()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to delete ${dir.name}: ${e.message}")
        }
        if (!dir.exists()) return
        try {
            Files.walk(dir.toPath())
                .sorted(Comparator.reverseOrder())
                .forEach { path ->
                    try { Files.deleteIfExists(path) } catch (ignored: Exception) {}
                }
        } catch (ignored: Exception) {}
    }

    /**
     * Creates a minimal placeholder rootfs for development/testing.
     * In production, the real Ubuntu rootfs tarball should be in assets.
     */
    private fun createMinimalRootfsPlaceholder(dir: File) {
        Log.w(TAG, "Creating minimal placeholder rootfs for development")
        val dirs = listOf("usr/bin", "usr/lib", "usr/local/bin", "etc", "root",
            "proc", "sys", "dev", "tmp", "var/log", "bin", "sbin")
        dirs.forEach { File(dir, it).mkdirs() }

        // Symlinks for basic compatibility
        File(dir, "etc/passwd").writeText(
            "root:x:0:0:root:/root:/bin/bash\n"
        )
        File(dir, "etc/group").writeText("root:x:0:\n")
        File(dir, "etc/hostname").writeText("anlix\n")
        File(dir, "etc/os-release").writeText(
            """
            NAME="Ubuntu"
            VERSION="24.04 LTS (Noble Numbat)"
            ID=ubuntu
            ID_LIKE=debian
            VERSION_ID="24.04"
            PRETTY_NAME="Ubuntu 24.04 LTS"
            """.trimIndent()
        )
        Log.d(TAG, "Placeholder rootfs created")
    }

    /**
     * Extracts a single asset file to destination.
     */
    private fun extractAsset(assetPath: String, dest: File) {
        dest.parentFile?.mkdirs()
        context.assets.open(assetPath).use { input ->
            FileOutputStream(dest).use { output ->
                input.copyTo(output)
            }
        }
    }

    /**
     * Returns total size of an asset in bytes (approximate).
     */
    fun getAssetSize(assetPath: String): Long {
        return try {
            context.assets.openFd(assetPath).use { it.length }
        } catch (e: Exception) {
            0L
        }
    }
}
