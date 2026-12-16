package com.mobilelinux.ui

import android.content.Context
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mobilelinux.R
import com.mobilelinux.model.LinuxPackage
import com.mobilelinux.service.InstallQueueOps

/**
 * Tiered confirmation for aborting an install that is already running: stopping a
 * download is harmless, stopping mid-unpack can leave dpkg half-configured.
 */
object InstallCancelDialog {

    fun confirm(context: Context, pkg: LinuxPackage, onConfirm: () -> Unit) {
        val isMutating = InstallQueueOps.isMutatingDpkg(pkg.statusText, pkg.progressPercent)
        val message = if (isMutating) {
            "Files are being unpacked right now, so stopping can leave ${pkg.name} half-installed.\n\n" +
                "AnLix repairs the package database (dpkg --configure -a) before the next install."
        } else {
            "Nothing has been written to the system yet. The download stops and ${pkg.name} stays uninstalled."
        }

        MaterialAlertDialogBuilder(context)
            .setTitle(if (isMutating) "Stop installing ${pkg.name}?" else "Cancel download of ${pkg.name}?")
            .setMessage(message)
            .setIcon(R.drawable.ic_stop)
            .setPositiveButton(if (isMutating) "Stop Anyway" else "Cancel Install") { _, _ -> onConfirm() }
            .setNegativeButton("Keep Installing", null)
            .show()
    }
}
