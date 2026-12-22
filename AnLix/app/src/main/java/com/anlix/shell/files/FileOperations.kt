package com.anlix.shell.files

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

data class OpFailure(val path: String, val message: String)

/**
 * Outcome of a copy/move/delete batch. [succeeded] counts top-level items
 * that finished completely; per-item problems land in [failures] instead of
 * aborting the whole batch, so one unreadable file cannot strand the rest.
 */
data class OpResult(
    val succeeded: Int,
    val failures: List<OpFailure>,
    val cancelled: Boolean,
    val bytesCopied: Long
) {
    val isSuccess: Boolean get() = failures.isEmpty() && !cancelled
}

/** (doneBytes, totalBytes, currentItemName). totalBytes <= 0 means indeterminate. */
typealias OpProgress = (Long, Long, String) -> Unit

/**
 * Blocking file mutations for the file manager. Every function here must run
 * on a background thread; progress and cancellation are polled through the
 * callbacks. Symlinks are recreated as links (or deleted as links) and are
 * never followed into their target tree, so copying or deleting a folder
 * that contains a link to /sdcard touches only the link.
 */
object FileOperations {

    private const val BUFFER_BYTES = 128 * 1024

    private class CancelledException : Exception()

    private class ProgressState(
        val totalBytes: Long,
        val onProgress: OpProgress?,
        val isCancelled: () -> Boolean
    ) {
        var doneBytes: Long = 0L

        fun checkCancelled() {
            if (isCancelled()) throw CancelledException()
        }

        fun advance(bytes: Long, currentName: String) {
            doneBytes += bytes
            onProgress?.invoke(doneBytes, totalBytes, currentName)
        }

        fun report(currentName: String) {
            onProgress?.invoke(doneBytes, totalBytes, currentName)
        }
    }

    // ── Create / rename ───────────────────────────────────────────────────

    fun createFile(dir: File, name: String): File {
        FileManagerCore.validateName(name)?.let { throw IOException(it) }
        val target = File(dir, name.trim())
        if (FileManagerCore.existsNoFollow(target)) {
            throw IOException("\"${target.name}\" already exists.")
        }
        if (!target.createNewFile()) {
            throw IOException("Could not create \"${target.name}\".")
        }
        return target
    }

    fun createFolder(dir: File, name: String): File {
        FileManagerCore.validateName(name)?.let { throw IOException(it) }
        val target = File(dir, name.trim())
        if (FileManagerCore.existsNoFollow(target)) {
            throw IOException("\"${target.name}\" already exists.")
        }
        if (!target.mkdir()) {
            throw IOException("Could not create folder \"${target.name}\".")
        }
        return target
    }

    fun rename(file: File, newName: String): File {
        FileManagerCore.validateName(newName)?.let { throw IOException(it) }
        val parent = file.parentFile ?: throw IOException("This item has no parent folder.")
        val target = File(parent, newName.trim())
        if (target.absolutePath == file.absolutePath) return file
        // A case-only rename on a case-insensitive volume looks like a clash
        // with itself; allow it through.
        val sameIgnoringCase = target.name.equals(file.name, ignoreCase = true)
        if (!sameIgnoringCase && FileManagerCore.existsNoFollow(target)) {
            throw IOException("\"${target.name}\" already exists.")
        }
        if (!file.renameTo(target)) {
            throw IOException("Could not rename \"${file.name}\".")
        }
        return target
    }

    // ── Copy / move ───────────────────────────────────────────────────────

    fun copyAll(
        sources: List<File>,
        destDir: File,
        policy: ConflictPolicy = ConflictPolicy.KEEP_BOTH,
        onProgress: OpProgress? = null,
        isCancelled: () -> Boolean = { false }
    ): OpResult = transferAll(sources, destDir, move = false, policy, onProgress, isCancelled)

    fun moveAll(
        sources: List<File>,
        destDir: File,
        policy: ConflictPolicy = ConflictPolicy.KEEP_BOTH,
        onProgress: OpProgress? = null,
        isCancelled: () -> Boolean = { false }
    ): OpResult = transferAll(sources, destDir, move = true, policy, onProgress, isCancelled)

    private fun transferAll(
        sources: List<File>,
        destDir: File,
        move: Boolean,
        policy: ConflictPolicy,
        onProgress: OpProgress?,
        isCancelled: () -> Boolean
    ): OpResult {
        if (!destDir.isDirectory) {
            return OpResult(
                succeeded = 0,
                failures = listOf(OpFailure(destDir.absolutePath, "Destination is not a folder.")),
                cancelled = false,
                bytesCopied = 0L
            )
        }
        val totalBytes = sources.sumOf { FileManagerCore.measureSize(it).bytes }
        val state = ProgressState(totalBytes, onProgress, isCancelled)
        val failures = mutableListOf<OpFailure>()
        var succeeded = 0
        var cancelled = false

        for (source in sources) {
            try {
                state.checkCancelled()
                transferOne(source, destDir, move, policy, state)
                succeeded++
            } catch (e: CancelledException) {
                cancelled = true
                break
            } catch (e: Exception) {
                failures += OpFailure(source.absolutePath, e.message ?: "Operation failed.")
            }
        }
        state.report("")
        return OpResult(succeeded, failures, cancelled, state.doneBytes)
    }

    private fun transferOne(
        source: File,
        destDir: File,
        move: Boolean,
        policy: ConflictPolicy,
        state: ProgressState
    ) {
        if (!FileManagerCore.existsNoFollow(source)) {
            throw IOException("\"${source.name}\" no longer exists.")
        }
        val sourceIsDir = source.isDirectory && !Files.isSymbolicLink(source.toPath())
        if (sourceIsDir && FileManagerCore.isSameOrInside(destDir, source)) {
            throw IOException("Cannot ${if (move) "move" else "copy"} \"${source.name}\" into itself.")
        }

        var dest = File(destDir, source.name)
        val sameFile = FileManagerCore.canonicalOrAbsolute(dest) ==
            FileManagerCore.canonicalOrAbsolute(source)
        if (sameFile) {
            when {
                move -> throw IOException("\"${source.name}\" is already in this folder.")
                policy == ConflictPolicy.KEEP_BOTH ->
                    dest = FileManagerCore.uniqueDestination(destDir, source.name)
                else -> throw IOException("\"${source.name}\" is already in this folder.")
            }
        } else if (FileManagerCore.existsNoFollow(dest)) {
            when (policy) {
                ConflictPolicy.FAIL ->
                    throw IOException("\"${source.name}\" already exists in the destination.")
                ConflictPolicy.KEEP_BOTH ->
                    dest = FileManagerCore.uniqueDestination(destDir, source.name)
                ConflictPolicy.REPLACE -> {
                    // Copy to a temp sibling first and swap only after the
                    // copy succeeds: deleting the destination first meant a
                    // failed/cancelled copy destroyed both copies.
                    val temp = FileManagerCore.uniqueDestination(
                        destDir, ".anlix-replace-" + source.name
                    )
                    try {
                        if (move && source.renameTo(temp)) {
                            state.advance(
                                FileManagerCore.measureSize(temp).bytes, source.name
                            )
                        } else {
                            copyRecursively(source, temp, state)
                            if (move) deleteRecursively(source, state)
                        }
                        deleteRecursively(dest, state)
                        if (!temp.renameTo(dest)) {
                            copyRecursively(temp, dest, state)
                            deleteRecursively(temp, state)
                        }
                    } catch (e: Exception) {
                        runCatching { deleteRecursively(temp, state) }
                        throw e
                    }
                    return
                }
            }
        }

        if (move && source.renameTo(dest)) {
            // Same-filesystem move: instant, but still account its bytes so
            // the progress bar reaches the end.
            state.advance(FileManagerCore.measureSize(dest).bytes, source.name)
            return
        }
        copyRecursively(source, dest, state)
        if (move) {
            // Cross-filesystem move: the copy is complete, now remove the
            // original. If removal fails the user keeps both copies and the
            // failure is reported rather than silently duplicating.
            deleteRecursively(source, state)
        }
    }

    private fun copyRecursively(source: File, dest: File, state: ProgressState) {
        state.checkCancelled()
        when {
            Files.isSymbolicLink(source.toPath()) -> copySymlink(source, dest, state)
            source.isDirectory -> {
                if (!dest.exists() && !dest.mkdirs()) {
                    throw IOException("Could not create folder \"${dest.name}\".")
                }
                state.report(source.name)
                val children = source.listFiles()
                    ?: throw IOException("Could not read folder \"${source.name}\".")
                for (child in children) {
                    copyRecursively(child, File(dest, child.name), state)
                }
                runCatching { dest.setLastModified(source.lastModified()) }
            }
            else -> copyFile(source, dest, state)
        }
    }

    private fun copySymlink(source: File, dest: File, state: ProgressState) {
        val target = Files.readSymbolicLink(source.toPath())
        try {
            Files.createSymbolicLink(dest.toPath(), target)
            state.report(source.name)
        } catch (e: Exception) {
            // FAT/exFAT volumes (most pendrives) cannot hold symlinks. Copy
            // the target file's contents instead of failing the whole batch;
            // a link to a folder has no safe fallback and is reported.
            val resolved = source.canonicalFile
            if (resolved.isFile) {
                copyFile(resolved, dest, state)
            } else {
                throw IOException(
                    "Link \"${source.name}\" cannot be recreated on this storage."
                )
            }
        }
    }

    private fun copyFile(source: File, dest: File, state: ProgressState) {
        state.report(source.name)
        try {
            FileInputStream(source).use { input ->
                FileOutputStream(dest).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        state.checkCancelled()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        state.advance(read.toLong(), source.name)
                    }
                    output.flush()
                }
            }
        } catch (e: CancelledException) {
            // Never leave a half-written file that looks complete.
            runCatching { dest.delete() }
            throw e
        } catch (e: Exception) {
            runCatching { dest.delete() }
            throw IOException("Could not copy \"${source.name}\": ${e.message}")
        }
        runCatching { dest.setLastModified(source.lastModified()) }
        if (source.canExecute()) {
            runCatching { dest.setExecutable(true, false) }
        }
    }

    // ── Delete ────────────────────────────────────────────────────────────

    fun deleteAll(
        targets: List<File>,
        onProgress: OpProgress? = null,
        isCancelled: () -> Boolean = { false }
    ): OpResult {
        val state = ProgressState(totalBytes = 0L, onProgress, isCancelled)
        val failures = mutableListOf<OpFailure>()
        var succeeded = 0
        var cancelled = false
        for (target in targets) {
            try {
                state.checkCancelled()
                deleteRecursively(target, state)
                succeeded++
            } catch (e: CancelledException) {
                cancelled = true
                break
            } catch (e: Exception) {
                failures += OpFailure(target.absolutePath, e.message ?: "Delete failed.")
            }
        }
        return OpResult(succeeded, failures, cancelled, bytesCopied = 0L)
    }

    /**
     * Deletes a file, link or folder tree. A symlinked folder is removed as
     * a link only — its target tree is never entered.
     */
    private fun isMountBoundary(parent: File, child: File): Boolean {
        if (Files.isSymbolicLink(child.toPath()) || !child.isDirectory) return false
        return try {
            val parentDev = Files.getAttribute(parent.toPath(), "unix:dev")
            val childDev = Files.getAttribute(child.toPath(), "unix:dev")
            parentDev != null && childDev != null && parentDev != childDev
        } catch (e: Exception) {
            false
        }
    }

    private fun deleteRecursively(target: File, state: ProgressState) {
        state.checkCancelled()
        if (!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        state.report(target.name)
        if (!Files.isSymbolicLink(target.toPath()) && target.isDirectory) {
            val children = target.listFiles()
                ?: throw IOException("Could not read folder \"${target.name}\" to delete it.")
            for (child in children) {
                // Never descend across a mount boundary: in rooted chroot
                // mode rootfs sdcard/storage/mnt are real bind mounts, and
                // deleting "the folder" must not wipe the phone storage
                // behind it. Remove only the mountpoint entry attempt.
                if (isMountBoundary(target, child)) {
                    throw IOException(
                        "\"${child.name}\" is a mounted storage boundary and " +
                            "was not deleted into."
                    )
                }
                deleteRecursively(child, state)
            }
        }
        if (!target.delete()) {
            // Read-only system files refuse deletion until made writable.
            runCatching { target.setWritable(true, false) }
            if (!target.delete()) {
                throw IOException("Could not delete \"${target.name}\".")
            }
        }
    }
}
