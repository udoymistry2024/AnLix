package com.anlix.shell.ui.media

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import com.anlix.shell.files.FileManagerCore
import java.io.File

/** Shared intent plumbing for the full-screen image viewer / media player. */
object MediaIntents {

    const val EXTRA_PATHS = "com.anlix.shell.media.PATHS"
    const val EXTRA_INDEX = "com.anlix.shell.media.INDEX"
    const val EXTRA_KIND = "com.anlix.shell.media.KIND"
    const val KIND_AUDIO = "audio"
    const val KIND_VIDEO = "video"

    fun viewerIntent(context: Context, paths: List<String>, index: Int): Intent =
        Intent(context, ImageViewerActivity::class.java).apply {
            putStringArrayListExtra(EXTRA_PATHS, ArrayList(paths))
            putExtra(EXTRA_INDEX, index)
        }

    fun playerIntent(
        context: Context,
        paths: List<String>,
        index: Int,
        kind: String
    ): Intent = Intent(context, MediaPlayerActivity::class.java).apply {
        putStringArrayListExtra(EXTRA_PATHS, ArrayList(paths))
        putExtra(EXTRA_INDEX, index)
        putExtra(EXTRA_KIND, kind)
    }

    /**
     * FileProvider URI for [file]; files outside the provider roots are
     * copied into the share cache first so the grant stays scoped to
     * exactly the file the user picked. Runs file IO — call off the
     * main thread.
     */
    fun shareableUri(context: Context, file: File): Uri? {
        return try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (e: IllegalArgumentException) {
            runCatching {
                val dir = File(context.cacheDir, "file-manager-share").apply { mkdirs() }
                val copy = FileManagerCore.uniqueDestination(dir, file.name)
                file.inputStream().use { input ->
                    copy.outputStream().use { output -> input.copyTo(output) }
                }
                FileProvider.getUriForFile(
                    context, "${context.packageName}.fileprovider", copy
                )
            }.getOrNull()
        }
    }

    fun share(activity: Activity, file: File, uri: Uri) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = FileManagerCore.mimeTypeFor(file.name)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri(file.name, uri)
        }
        runCatching {
            activity.startActivity(Intent.createChooser(intent, "Share / export"))
        }.onFailure {
            Toast.makeText(activity, "No app can receive this file.", Toast.LENGTH_SHORT)
                .show()
        }
    }

    fun openWith(activity: Activity, file: File, uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, FileManagerCore.mimeTypeFor(file.name))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri(file.name, uri)
        }
        try {
            activity.startActivity(Intent.createChooser(intent, "Open with…"))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                activity, "No other app can open this file.", Toast.LENGTH_SHORT
            ).show()
        }
    }
}
