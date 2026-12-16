package com.mobilelinux.ide

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * Crash-safe working copies for dirty editor tabs.
 *
 * Drafts live in app-internal storage and are keyed by the absolute path of the
 * target file, so unsaved edits survive tab switches, activity death and app
 * process death. They are removed as soon as the file is saved or discarded.
 */
object IdeDraftStore {

    private const val MAX_DRAFT_CHARS = 4 * 1024 * 1024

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

    @Synchronized
    fun save(context: Context, target: File, content: String) {
        if (content.length > MAX_DRAFT_CHARS) return
        try {
            val path = target.absolutePath
            draftFile(context, path).writeText(content)
            metaFile(context, path).writeText(path)
        } catch (ignored: Exception) {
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
        } catch (ignored: Exception) {
        }
    }
}
