package com.anlix.shell.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Owns the Linux storage mapping. When the user grants full storage access,
 * the primary shared storage is bind-mounted as /sdcard so the terminal sees
 * real phone folders. Otherwise the app-specific external files directory is
 * mounted, keeping AnLix usable without any storage permission.
 *
 * The AnLix workspace lives at /sdcard/AnLix in both modes. Files can also be
 * moved with the system folder picker (SAF import/export) from Settings.
 */
object StorageHelper {

    private const val TAG = "StorageHelper"
    const val FOLDER_NAME = "AnLix"
    private const val MIGRATION_MARKER = ".workspace_migrated_to_shared"

    /** Must match ParityEnv.VOLUME_BIND_NAME — it is what /mnt is bound from. */
    const val VOLUMES_FOLDER = "anlix-volumes"
    const val DEFAULT_IMPORT_BUDGET_BYTES = 2L * 1024L * 1024L * 1024L

    /** True when the app can read/write the real shared storage. */
    fun hasFullStorageAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * True when the granted all-files access is actually usable in this process.
     * Some OEM builds expose the grant before the storage view is ready.
     */
    fun isSharedStorageReadable(context: Context): Boolean {
        if (!hasFullStorageAccess(context)) return false
        val shared = Environment.getExternalStorageDirectory() ?: return false
        return runCatching { shared.listFiles() != null }.getOrDefault(false)
    }

    /**
     * Root mounted as /sdcard inside the container: real phone storage when
     * access is granted and readable, otherwise the app-specific external
     * files directory. An unreadable shared root must never be mounted, or the
     * terminal would show an empty /sdcard.
     */
    fun getSdcardMountDir(context: Context): File {
        if (hasFullStorageAccess(context)) {
            val shared = Environment.getExternalStorageDirectory()
            if (shared != null && runCatching { shared.listFiles() != null }.getOrDefault(false)) {
                return shared
            }
        }
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        if (!base.exists()) base.mkdirs()
        return base
    }

    /** User-visible workspace directory — bind-mounted as /sdcard/AnLix. */
    fun getWorkspaceDir(context: Context): File {
        val base = getSdcardMountDir(context)
        val dir = File(base, FOLDER_NAME)
        if (!dir.exists()) dir.mkdirs()
        writeReadmeFile(dir)
        return dir
    }

    /**
     * Ensures the mount map exists:
     *   shared storage or <external-files> -> /sdcard
     *   .../AnLix                          -> /sdcard/AnLix
     *   .../Download                       -> /sdcard/Download
     *
     * Call from a background thread: the first run after granting access may
     * copy the previous app-private workspace into shared storage.
     */
    fun setupSharedStorage(context: Context): List<File> {
        val base = getSdcardMountDir(context)
        if (hasFullStorageAccess(context)) migratePrivateWorkspace(context)
        val workspace = getWorkspaceDir(context)
        val downloads = File(base, "Download")
        if (!downloads.exists()) downloads.mkdirs()
        return listOf(workspace, downloads)
    }

    /**
     * Moves the pre-permission app-private AnLix folder into shared storage
     * once. If a rename is not possible, contents are copied and the private
     * copy is left untouched rather than deleting user data.
     */
    private fun migratePrivateWorkspace(context: Context) {
        val privateBase = context.getExternalFilesDir(null) ?: return
        val oldDir = File(privateBase, FOLDER_NAME)
        if (!oldDir.isDirectory) return

        val marker = File(privateBase, MIGRATION_MARKER)
        if (marker.exists()) return

        val targetDir = File(Environment.getExternalStorageDirectory(), FOLDER_NAME)
        if (runCatching { oldDir.canonicalPath == targetDir.canonicalPath }.getOrDefault(true)) {
            return
        }

        val success = when {
            !targetDir.exists() -> oldDir.renameTo(targetDir) || copyDirectory(oldDir, targetDir)
            targetDir.list()?.none { it != "README.txt" } == true -> copyDirectory(oldDir, targetDir)
            else -> return
        }
        if (success) {
            runCatching { marker.writeText("Migrated ${oldDir.absolutePath} to ${targetDir.absolutePath}\n") }
            Log.i(TAG, "Migrated app-private workspace to shared storage")
        }
    }

    private fun copyDirectory(source: File, target: File): Boolean {
        return try {
            if (target.exists() && !target.isDirectory) return false
            if (!target.exists() && !target.mkdirs()) return false
            val children = source.listFiles() ?: return false
            var complete = true
            for (child in children) {
                // Never follow symlinks out of the workspace being migrated.
                if (java.nio.file.Files.isSymbolicLink(child.toPath())) continue
                val dest = File(target, child.name)
                if (child.isDirectory) {
                    if (!copyDirectory(child, dest)) complete = false
                } else if (!dest.exists()) {
                    try {
                        child.copyTo(dest, overwrite = false)
                    } catch (e: Exception) {
                        Log.w(TAG, "Workspace migration copy failed for ${child.name}: ${e.message}")
                        complete = false
                    }
                }
            }
            // Partial copies must report failure so the migration marker is
            // not written and the next launch retries.
            complete
        } catch (e: Exception) {
            Log.w(TAG, "Workspace migration failed: ${e.message}")
            false
        }
    }

    /**
     * Recursively copies a SAF tree into the workspace.
     * @return number of files copied.
     */
    fun importFromTree(context: Context, treeUri: Uri, onProgress: (String) -> Unit = {}): Int =
        importFromTreeResult(context, treeUri, onProgress).files

    /** Budgeted workspace import with an honest truncated flag (S4). */
    fun importFromTreeResult(
        context: Context,
        treeUri: Uri,
        onProgress: (String) -> Unit = {}
    ): TreeImportResult = importTreeTo(
        context, treeUri, getWorkspaceDir(context),
        DEFAULT_IMPORT_BUDGET_BYTES, onProgress
    )

    /** Folder whose children appear at /mnt inside the container. */
    fun getVolumesDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, VOLUMES_FOLDER)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    data class TreeImportResult(val files: Int, val bytes: Long, val truncated: Boolean)

    /**
     * Copies a SAF tree into [destDir] with a hard byte budget. A SAF tree is the
     * only public route to a USB stick, and it is FUSE-backed with no POSIX path, so
     * copying is the only way the container can read it — but a 256 GB drive must not
     * be able to fill /data, which is where the rootfs also lives.
     */
    fun importTreeTo(
        context: Context,
        treeUri: Uri,
        destDir: File,
        byteBudget: Long = DEFAULT_IMPORT_BUDGET_BYTES,
        onProgress: (String) -> Unit = {}
    ): TreeImportResult {
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("Cannot open the selected folder")
        if (!destDir.exists()) destDir.mkdirs()
        val counter = ImportCounter()
        copyBounded(context, root, destDir, byteBudget, counter, onProgress)
        return TreeImportResult(counter.files, counter.bytes, counter.truncated)
    }

    private class ImportCounter {
        var files: Int = 0
        var bytes: Long = 0L
        var truncated: Boolean = false
    }

    private fun copyBounded(
        context: Context,
        source: DocumentFile,
        destDir: File,
        budget: Long,
        counter: ImportCounter,
        onProgress: (String) -> Unit
    ) {
        for (child in source.listFiles()) {
            val name = sanitizeName(child.name) ?: continue
            val target = File(destDir, name)
            if (child.isDirectory) {
                if (!target.exists()) target.mkdirs()
                copyBounded(context, child, target, budget, counter, onProgress)
            } else if (child.isFile) {
                val size = runCatching { child.length() }.getOrDefault(0L)
                if (size > 0L && counter.bytes + size > budget) {
                    counter.truncated = true
                    continue
                }
                try {
                    val input = context.contentResolver.openInputStream(child.uri)
                    if (input == null) {
                        Log.w(TAG, "Import failed for ${child.name}: no input stream")
                        continue
                    }
                    // Enforce the budget on bytes actually read: providers
                    // that report size 0/-1 must not bypass the cap.
                    var copiedBytes = 0L
                    var overflow = false
                    input.use { stream ->
                        FileOutputStream(target).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = stream.read(buffer)
                                if (read < 0) break
                                if (counter.bytes + copiedBytes + read > budget) {
                                    overflow = true
                                    break
                                }
                                output.write(buffer, 0, read)
                                copiedBytes += read
                            }
                        }
                    }
                    if (overflow) {
                        target.delete()
                        counter.truncated = true
                        continue
                    }
                    counter.bytes += copiedBytes
                    counter.files++
                    onProgress(name)
                } catch (e: Exception) {
                    Log.w(TAG, "Import failed for ${child.name}: ${e.message}")
                }
            }
        }
    }

    private fun copyFromDocument(
        context: Context,
        source: DocumentFile,
        destDir: File,
        onProgress: (String) -> Unit
    ): Int {
        var copied = 0
        val children = source.listFiles()
        for (child in children) {
            val name = sanitizeName(child.name) ?: continue
            val target = File(destDir, name)
            if (child.isDirectory) {
                if (!target.exists()) target.mkdirs()
                copied += copyFromDocument(context, child, target, onProgress)
            } else if (child.isFile) {
                try {
                    context.contentResolver.openInputStream(child.uri)?.use { input ->
                        FileOutputStream(target).use { output -> input.copyTo(output) }
                    }
                    copied++
                    onProgress(name)
                } catch (e: Exception) {
                    Log.w(TAG, "Import failed for ${child.name}: ${e.message}")
                }
            }
        }
        return copied
    }

    /**
     * Recursively copies the workspace into a SAF tree selected by the user.
     * @return number of files exported.
     */
    data class TreeExportResult(val files: Int, val skipped: Int)

    fun exportToTree(context: Context, treeUri: Uri, onProgress: (String) -> Unit = {}): Int =
        exportToTreeResult(context, treeUri, onProgress).files

    /** Export with honest skipped count (S4). */
    fun exportToTreeResult(
        context: Context,
        treeUri: Uri,
        onProgress: (String) -> Unit = {}
    ): TreeExportResult {
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("Cannot open the selected folder")
        val skipped = intArrayOf(0)
        val files = copyToDocument(
            context, getWorkspaceDir(context), root, onProgress, skipped
        )
        return TreeExportResult(files, skipped[0])
    }

    private fun copyToDocument(
        context: Context,
        sourceDir: File,
        destDir: DocumentFile,
        onProgress: (String) -> Unit,
        skipped: IntArray = intArrayOf(0)
    ): Int {
        var copied = 0
        val children = sourceDir.listFiles() ?: return 0
        for (file in children) {
            if (java.nio.file.Files.isSymbolicLink(file.toPath())) {
                skipped[0]++
                continue
            }
            if (file.isDirectory) {
                val subDir = destDir.findFile(file.name)?.takeIf { it.isDirectory }
                    ?: destDir.createDirectory(file.name)
                if (subDir == null) {
                    skipped[0]++
                    continue
                }
                copied += copyToDocument(context, file, subDir, onProgress, skipped)
            } else if (file.isFile) {
                try {
                    val mime = MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(file.extension.lowercase())
                        ?: "application/octet-stream"
                    // Copy to a temp name first: deleting the destination
                    // before the copy succeeds loses the only copy on failure.
                    val tempName = "${file.name}.anlix-tmp-${System.currentTimeMillis()}"
                    val tempDoc = destDir.createFile(mime, tempName)
                    if (tempDoc == null) {
                        skipped[0]++
                        continue
                    }
                    val written = try {
                        context.contentResolver.openOutputStream(tempDoc.uri)?.use { output ->
                            file.inputStream().use { input -> input.copyTo(output) }
                        } != null
                    } catch (e: Exception) {
                        tempDoc.delete()
                        throw e
                    }
                    if (!written) {
                        tempDoc.delete()
                        skipped[0]++
                        continue
                    }
                    destDir.findFile(file.name)?.delete()
                    if (!tempDoc.renameTo(file.name)) {
                        // Data is safe under the temp name; say so in the log
                        // rather than deleting the only exported copy.
                        Log.w(TAG, "Export kept as $tempName (rename unsupported by provider)")
                    }
                    copied++
                    onProgress(file.name)
                } catch (e: Exception) {
                    skipped[0]++
                    Log.w(TAG, "Export failed for ${file.name}: ${e.message}")
                }
            }
        }
        return copied
    }

    private fun sanitizeName(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val name = raw.trim()
        if (name == "." || name == "..") return null
        if (name.contains('/') || name.contains('\\') || name.contains('\u0000')) return null
        return name
    }

    private fun writeReadmeFile(dir: File) {
        try {
            val readme = File(dir, "README.txt")
            if (!readme.exists()) {
                readme.writeText(
                    """
                    ===================================================================
                      AnLix Workspace
                    ===================================================================
                    This folder is available inside Ubuntu 24.04 at:

                        ~/AnLix
                      or:
                        /sdcard/AnLix

                    When full storage access is allowed, /sdcard is your phone's
                    shared storage. Otherwise /sdcard is AnLix's private folder.

                    You can also use Settings > Import files / Export workspace.
                    ===================================================================
                    """.trimIndent() + "\n"
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to write README: ${e.message}")
        }
    }
}
