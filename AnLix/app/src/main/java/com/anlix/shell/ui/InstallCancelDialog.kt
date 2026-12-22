package com.anlix.shell.ui

import android.content.Context
import androidx.core.content.ContextCompat
import com.anlix.shell.R
import com.anlix.shell.model.LinuxPackage
import com.anlix.shell.service.InstallQueueOps

/**
 * Tiered confirmation for aborting an install that is already running: stopping a
 * download is harmless, stopping mid-unpack can leave dpkg half-configured.
 */
object InstallCancelDialog {

    fun confirm(context: Context, pkg: LinuxPackage, onConfirm: () -> Unit) =
        confirm(context, pkg.name, pkg.statusText, pkg.progressPercent, onConfirm)

    /**
     * Live-snapshot variant: callers holding a QueueEntry pass its current
     * stage/percent directly, so the dpkg warning reflects the install that
     * is actually running instead of a possibly stale catalogue object.
     */
    fun confirm(
        context: Context,
        name: String,
        statusText: String,
        progressPercent: Int,
        onConfirm: () -> Unit
    ) {
        val isMutating = InstallQueueOps.isMutatingDpkg(statusText, progressPercent)
        val message = if (isMutating) {
            "Files are being unpacked right now, so stopping can leave $name half-installed.\n\n" +
                "AnLix repairs the package database (dpkg --configure -a) before the next install."
        } else {
            "Nothing has been written to the system yet. The download stops and $name stays uninstalled."
        }

        CustomDialog.Builder(context)
            .setIcon(
                R.drawable.ic_stop,
                ContextCompat.getColor(context, R.color.accent_red)
            )
            .setTitle(if (isMutating) "Stop installing $name?" else "Cancel download of $name?")
            .setMessage(message)
            .setPositiveButton(
                if (isMutating) "Stop Anyway" else "Cancel Install",
                destructive = true
            ) { onConfirm() }
            .setNeutralButton("Keep Installing")
            .show()
    }
}
