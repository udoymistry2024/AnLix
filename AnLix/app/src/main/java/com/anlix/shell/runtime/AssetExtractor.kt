package com.anlix.shell.runtime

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
import java.security.MessageDigest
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
        private const val ROOTFS_SHA256_ASSET = "ubuntu-rootfs/rootfs.sha256"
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
                    if (!com.anlix.shell.BuildConfig.DEBUG) {
                        onProgress(1.0f, "proot runtime missing")
                        return@withContext false
                    }
                    onProgress(0.5f, "[DEV MODE] proot binary not found — continuing without it")
                    onProgress(1.0f, "proot check incomplete (dev mode)")
                    return@withContext true
                }

                if (binary.length() < 100_000L) {
                    Log.e(TAG, "proot binary looks truncated: ${binary.length()} bytes")
                    if (!com.anlix.shell.BuildConfig.DEBUG) return@withContext false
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
                    // Only shell scripts and native libraries need +x; marking
                    // .js/.py data files executable is needless attack surface.
                    if (fileName.endsWith(".sh") || fileName.endsWith(".so")) {
                        dest.setExecutable(true, false)
                    }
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
                if (!deleteRecursivelySafe(stagingDir) ||
                    !deleteRecursivelySafe(backupDir)
                ) {
                    // A tree that will not delete may still contain a live
                    // chroot bind mount; never extract over/through it.
                    Log.e(TAG, "Could not clear staging/backup rootfs safely")
                    onProgress(1.0f, "Could not clear the old Ubuntu files safely. " +
                        "Close all Linux sessions and try again.")
                    return@withContext false
                }
                stagingDir.mkdirs()

                val assetList = context.assets.list("ubuntu-rootfs") ?: emptyArray()
                val hasRealRootfs = assetList.contains(File(ROOTFS_ASSET).name)

                if (!hasRealRootfs) {
                    // No tarball in this build. A placeholder tree without
                    // usr/bin/bash can never pass isValidRootfs, so fail
                    // honestly instead of pretending to set up.
                    Log.e(TAG, "Ubuntu rootfs tarball not found in assets!")
                    onProgress(1.0f, "Ubuntu rootfs missing from this build")
                    deleteRecursivelySafe(stagingDir)
                    return@withContext false
                } else {
                    // Verify the bundled tarball against rootfs.sha256 before
                    // extracting anything: a truncated/corrupt asset (or a
                    // Git LFS pointer packaged by mistake) must fail here,
                    // not halfway through extraction.
                    onProgress(0.04f, "Verifying Ubuntu rootfs checksum...")
                    if (!verifyRootfsChecksum()) {
                        Log.e(TAG, "Rootfs checksum verification failed")
                        onProgress(1.0f, "Ubuntu rootfs is corrupted (checksum mismatch)")
                        deleteRecursivelySafe(stagingDir)
                        return@withContext false
                    }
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
        var criticalFailed = false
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
                                        if (RuntimeGuards.isCriticalRootfsPath(entryName)) criticalFailed = true
                                        if (failedEntries <= 20) {
                                            Log.w(TAG, "Rejected unsafe entry: ${entry.name}")
                                        }
                                    } else if (symlinkAncestorEscapes(destDir, entryName, createdSymlinks)) {
                                        failedEntries++
                                        if (RuntimeGuards.isCriticalRootfsPath(entryName)) criticalFailed = true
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
                                            } else if (entry.isLink) {
                                                // Hardlink: materialise as a copy of
                                                // (or link to) the already-extracted
                                                // target instead of a 0-byte file.
                                                if (!createHardlinkEntry(destDir, destFile, entry)) {
                                                    failedEntries++
                                                    if (RuntimeGuards.isCriticalRootfsPath(entryName)) criticalFailed = true
                                                } else if ((entry.mode and 0b001001001) != 0) {
                                                    try { destFile.setExecutable(true, false) } catch (ignored: Exception) {}
                                                }
                                            } else {
                                                writeFileEntry(destFile, tarIn, buffer)
                                                if ((entry.mode and 0b001001001) != 0) {
                                                    try { destFile.setExecutable(true, false) } catch (ignored: Exception) {}
                                                }
                                            }
                                        } catch (entryEx: Exception) {
                                            failedEntries++
                                            if (RuntimeGuards.isCriticalRootfsPath(entryName)) criticalFailed = true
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
        // Failed entries used to still report success and promote a broken
        // tree. Only a tiny, non-critical failure rate is acceptable.
        if (!RuntimeGuards.extractionAcceptable(failedEntries, entryCount, criticalFailed)) {
            Log.e(TAG, "Rootfs extraction rejected: $failedEntries/$entryCount failed, critical=$criticalFailed")
            return false
        }
        if (failedEntries > 0) {
            Log.w(TAG, "Rootfs extracted with $failedEntries non-critical entry failures")
        }
        return true
    }

    /**
     * Streams the bundled tarball through SHA-256 and compares it with
     * assets/ubuntu-rootfs/rootfs.sha256. Returns false on mismatch, a
     * missing checksum entry, or any read error.
     */
    private fun verifyRootfsChecksum(): Boolean {
        return try {
            val expected = context.assets.open(ROOTFS_SHA256_ASSET).bufferedReader().use { reader ->
                RuntimeGuards.parseSha256File(reader.readText(), File(ROOTFS_ASSET).name)
            }
            if (expected == null) {
                Log.e(TAG, "No usable checksum entry in $ROOTFS_SHA256_ASSET")
                return false
            }
            val digest = MessageDigest.getInstance("SHA-256")
            context.assets.open(ROOTFS_ASSET).use { input ->
                val buffer = ByteArray(65536)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    digest.update(buffer, 0, read)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != expected) {
                Log.e(TAG, "Rootfs SHA-256 mismatch: expected $expected, got $actual")
                false
            } else {
                Log.i(TAG, "Rootfs SHA-256 verified")
                true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Rootfs checksum verification error: ${e.message}", e)
            false
        }
    }

    /**
     * Materialises a tar hardlink entry. The link target must resolve inside
     * the rootfs; a real hard link is created when the filesystem allows it,
     * otherwise the target file is copied. Returns false when the target is
     * missing or escapes the rootfs.
     */
    private fun createHardlinkEntry(root: File, destFile: File, entry: TarArchiveEntry): Boolean {
        val targetName = entry.linkName?.removePrefix("./")?.removePrefix("/") ?: return false
        val targetFile = resolveEntry(root, targetName) ?: run {
            Log.w(TAG, "Hardlink target escapes rootfs: ${entry.name} -> $targetName")
            return false
        }
        if (!targetFile.isFile) {
            Log.w(TAG, "Hardlink target not extracted yet: ${entry.name} -> $targetName")
            return false
        }
        destFile.parentFile?.mkdirs()
        try {
            Files.deleteIfExists(destFile.toPath())
        } catch (ignored: Exception) {}
        return try {
            Files.createLink(destFile.toPath(), targetFile.toPath())
            true
        } catch (e: Exception) {
            try {
                targetFile.copyTo(destFile, overwrite = true)
                true
            } catch (copyEx: Exception) {
                Log.w(TAG, "Hardlink copy failed: ${entry.name}: ${copyEx.message}")
                false
            }
        }
    }

    /**
     * Resolves an archive entry name inside [root], rejecting absolute paths,
     * drive letters and any `..` segment.
     */
    private fun resolveEntry(root: File, entryName: String): File? {
        if (entryName.contains('\u0000')) return null
        if (entryName.startsWith("/") || entryName.length >= 2 && entryName[1] == ':' && entryName[0].isLetter()) return null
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
        // Also inspect what is actually on disk: a symlinked ancestor that
        // was not recorded (or was replaced) must not redirect host writes.
        try {
            val rootCanonical = root.canonicalPath
            val rootLexical = root.toPath().toAbsolutePath().normalize()
            var ancestor = File(root, entryName).parentFile
            // Stop at the rootfs itself: ancestors above it (e.g. Android's
            // /data/data -> /data/user/0) are not the archive's doing.
            while (ancestor != null &&
                ancestor.toPath().toAbsolutePath().normalize() != rootLexical &&
                ancestor.toPath().toAbsolutePath().normalize().startsWith(rootLexical)
            ) {
                if (Files.isSymbolicLink(ancestor.toPath())) {
                    val real = ancestor.canonicalPath
                    if (real != rootCanonical &&
                        !real.startsWith(rootCanonical + File.separator)
                    ) {
                        return true
                    }
                    // Absolute guest symlinks (e.g. lib -> /usr/lib) resolve
                    // on the host outside the rootfs and are caught above;
                    // relative in-rootfs links are fine to write through.
                    val linkTarget = Files.readSymbolicLink(ancestor.toPath())
                    if (linkTarget.isAbsolute) return true
                }
                ancestor = ancestor.parentFile
            }
        } catch (e: Exception) {
            return true
        }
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
                    // Host-side, an absolute symlink resolves against the HOST
                    // root, not the guest root: writing "usr/bin/x" through a
                    // "usr -> /etc" symlink would write to host /etc. The
                    // guest view (rootPath + target) is only safe if that
                    // host path is also inside the rootfs, which an absolute
                    // target outside rootPath never is. Reject traversal
                    // through absolute symlinks outright; the symlink itself
                    // is still created for guest use.
                    return true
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
                if (destFile.isDirectory) RuntimeGuards.deleteTreeGuarded(destFile)
                else Files.deleteIfExists(destFile.toPath())
            } else if (destFile.exists()) {
                destFile.delete()
            }
        } catch (e: Exception) {
            try { destFile.delete() } catch (ignored: Exception) {}
        }

        java.io.BufferedOutputStream(FileOutputStream(destFile), 64 * 1024).use { out ->
            var bytesRead: Int
            while (tarIn.read(buffer).also { bytesRead = it } != -1) {
                out.write(buffer, 0, bytesRead)
            }
        }
    }

    private fun promoteStaging() {
        // Mount guard: in rooted chroot mode /proc, /sdcard etc. are
        // bind-mounted inside the rootfs. Renaming/deleting through a live
        // mount could erase real phone storage, so unmount first and abort
        // the whole replace if anything stays mounted.
        val mounts = RuntimeGuards.mountPointsUnder(
            RuntimeGuards.readProcMounts(), rootfsDir.absolutePath
        ) + RuntimeGuards.mountPointsUnder(
            RuntimeGuards.readProcMounts(), backupDir.absolutePath
        )
        if (mounts.isNotEmpty()) {
            val stillMounted = RuntimeGuards.tryUnmountAll(mounts.distinct())
            if (stillMounted.isNotEmpty()) {
                throw IOException(
                    "Ubuntu files are still in use (mounted: " +
                        stillMounted.joinToString(", ") +
                        "). Close all Linux sessions and try again."
                )
            }
        }
        // Swap via rename only (same filesystem): the previous tree stays in
        // the backup slot until the new tree is fully in place, and is
        // restored if the promote rename fails. The old tree is never
        // deleted first — that window left no working rootfs at all.
        if (!deleteRecursivelySafe(backupDir)) {
            throw IOException("Could not delete the previous Ubuntu backup safely")
        }
        var backedUp = false
        if (rootfsDir.exists()) {
            if (!rootfsDir.renameTo(backupDir)) {
                throw IOException("Could not park existing rootfs for replacement")
            }
            backedUp = true
        }
        if (!stagingDir.renameTo(rootfsDir)) {
            if (backedUp && !rootfsDir.exists()) {
                if (!backupDir.renameTo(rootfsDir)) {
                    Log.e(TAG, "CRITICAL: could not restore previous rootfs from backup")
                }
            }
            throw IOException("Could not move extracted rootfs into place")
        }
        if (!deleteRecursivelySafe(backupDir)) {
            // New rootfs is in place; a leftover backup only wastes space,
            // but report it instead of pretending the replace was clean.
            Log.w(TAG, "Previous rootfs backup could not be fully deleted")
        }
    }

    private fun isValidRootfs(dir: File): Boolean {
        if (!dir.isDirectory) return false
        if (!File(dir, "usr").isDirectory) return false
        val bash = File(dir, "usr/bin/bash")
        return bash.isFile && bash.length() > 100_000
    }

    /** True when a previous tree is parked in the backup slot, doubling peak usage. */
    fun hasBackupRootfs(): Boolean = backupDir.exists()

    /** True when the extracted tree is usable as-is (retry needs no space). */
    fun hasValidRootfs(): Boolean = isValidRootfs(rootfsDir)

    /** Size of the bundled tarball, or 0 when the asset is absent (dev builds). */
    fun rootfsAssetLength(): Long = try {
        context.assets.openFd(ROOTFS_ASSET).use { it.length }
    } catch (e: Exception) {
        Log.d(TAG, "Rootfs asset length unavailable: ${e.message}")
        0L
    }

    /**
     * Deletes [dir] only when it is safe: no live mountpoints at/under it
     * (rooted-chroot bind mounts of /proc, /sdcard, ...), no descending
     * into a different-device directory, symlinks never followed. Returns
     * false when anything remains or a mount could not be released, so
     * callers stop instead of deleting through a mount.
     */
    private fun deleteRecursivelySafe(dir: File): Boolean {
        if (!dir.exists() && !Files.isSymbolicLink(dir.toPath())) return true
        val mounts = RuntimeGuards.mountPointsUnder(
            RuntimeGuards.readProcMounts(), dir.absolutePath
        )
        if (mounts.isNotEmpty()) {
            val stillMounted = RuntimeGuards.tryUnmountAll(mounts)
            if (stillMounted.isNotEmpty()) {
                Log.e(TAG, "Refusing to delete ${dir.name}: still mounted $stillMounted")
                return false
            }
        }
        val deleted = RuntimeGuards.deleteTreeGuarded(dir)
        if (!deleted) {
            Log.w(TAG, "Guarded delete incomplete for ${dir.name}")
        }
        return deleted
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
