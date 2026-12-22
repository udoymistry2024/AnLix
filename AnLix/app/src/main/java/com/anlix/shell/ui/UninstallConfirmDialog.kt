package com.anlix.shell.ui

import android.content.Context
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.anlix.shell.R
import com.anlix.shell.model.LinuxPackage
import com.anlix.shell.model.PackageCompat

/**
 * The one uninstall confirmation, shared by the Libraries cards and the Downloads
 * Installed tab so both screens ask the identical question.
 */
object UninstallConfirmDialog {

    const val BUSY_MESSAGE = "Please wait until active operations finish..."

    /** Returns false when the click was refused instead of showing the dialog. */
    fun confirm(
        context: Context,
        pkg: LinuxPackage,
        isBusy: () -> Boolean,
        onConfirm: () -> Unit
    ): Boolean {
        if (PackageCompat.isProtected(pkg.id)) {
            Toast.makeText(
                context,
                "${pkg.name} is a protected system component and cannot be uninstalled.",
                Toast.LENGTH_LONG
            ).show()
            return false
        }
        if (pkg.isInstalling || pkg.isUninstalling || isBusy()) {
            Toast.makeText(context, BUSY_MESSAGE, Toast.LENGTH_SHORT).show()
            return false
        }

        CustomDialog.Builder(context)
            .setIcon(
                R.drawable.ic_trash,
                ContextCompat.getColor(context, R.color.accent_red)
            )
            .setTitle("Uninstall ${pkg.name}?")
            .setMessage(
                "Are you sure you want to permanently remove and clean '${pkg.name}' " +
                    "from your Linux system?\n\nThis will remove binaries, libraries, " +
                    "configurations, and free up storage space."
            )
            .setPositiveButton("Uninstall & Clean", destructive = true) { onConfirm() }
            .setNeutralButton("Cancel")
            .show()
        return true
    }
}
