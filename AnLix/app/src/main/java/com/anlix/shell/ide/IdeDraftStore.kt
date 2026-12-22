package com.anlix.shell.ide

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * Crash-safe working copies for dirty editor tabs.
 *
 * Drafts live in app-internal storage and are keyed by the absolute path of the
 * target file, so unsaved edits survive tab switches, activity death and app
 * process death. They are removed as soon as the file is saved or discarded.
 * Writes go to a temp file and are renamed into place, so a crash mid-write
 * can never leave a truncated draft behind.
 */
object IdeDraftStore {

    const val MAX_DRAFT_CHARS = 10 * 1024 * 1024

    private fun dir(context: Context): File =
        File(context.filesDir, "ide_drafts").apply { if (!exists()) mkdirs() }

    private fun key(path: String): String = try {
        MessageDigest.getInstance("SHA-256")
            .digest(path.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    } catch (e: Exception) {
        Integer.toHexString(path.hashCode())
    }

    private fun draftFile(context: Context, path: String) = File(dir(context), key(path) + ".draft")
    private fun metaFile(context: Context, path: String) = File(dir(context), key(path) + ".path")

    private fun writeAtomically(target: File, content: String) {
        val tmp = File.createTempFile(target.name + ".", ".tmp", target.parentFile)
        java.io.FileOutputStream(tmp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8)); out.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            // Same-directory rename should succeed; fall back rather than lose the draft.
            target.writeText(content)
            tmp.delete()
        }
    }

    @Synchronized
    /** Returns false when the draft could not be kept (C5). */
    fun save(context: Context, target: File, content: String): Boolean {
        if (content.length > MAX_DRAFT_CHARS) {
            // Keep the previous recoverable draft; an oversize edit must
            // not destroy the last good recovery copy.
            return false
        }
        return try {
            val path = target.absolutePath
            writeAtomically(draftFile(context, path), content)
            writeAtomically(metaFile(context, path), path)
            true
        } catch (ignored: Exception) {
            false
        }
    }

    @Synchronized
    fun load(context: Context, target: File): String? {
        return try {
            val path = target.absolutePath
            val meta = metaFile(context, path)
            val draft = draftFile(context, path)
            if (!meta.exists() || !draft.exists()) return null
            if (meta.readText().trim() != path) return null
            draft.readText()
        } catch (e: Exception) {
            null
        }
    }

    @Synchronized
    fun clear(context: Context, target: File) {
        try {
            val path = target.absolutePath
            draftFile(context, path).delete()
            metaFile(context, path).delete()
            File(dir(context), key(path) + ".draft.tmp").delete()
            File(dir(context), key(path) + ".path.tmp").delete()
        } catch (ignored: Exception) {
        }
    }
}
