package com.anlix.shell.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.anlix.shell.R

/** Polished, reusable explanation sheet before opening Android's all-files screen. */
object StorageAccessPrompt {

    fun show(activity: Activity, onAllow: () -> Unit, onSkip: (() -> Unit)? = null) {
        val dialog = BottomSheetDialog(activity)
        val view = LayoutInflater.from(activity)
            .inflate(R.layout.dialog_storage_access, null, false)
        dialog.setContentView(view)
        dialog.behavior.skipCollapsed = true

        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val baseBottom = (18 * activity.resources.displayMetrics.density).toInt()
            v.updatePadding(bottom = baseBottom + navBottom)
            insets
        }

        // Swipe-down / back dismissal must still run onSkip, or the caller's
        // follow-up prompt chain (e.g. battery exemption) silently breaks.
        var choiceMade = false
        view.findViewById<View>(R.id.btn_storage_open_settings).setOnClickListener {
            choiceMade = true
            dialog.dismiss()
            onAllow()
        }
        view.findViewById<View>(R.id.btn_storage_later).setOnClickListener {
            choiceMade = true
            dialog.dismiss()
            onSkip?.invoke()
        }
        dialog.setOnDismissListener {
            if (!choiceMade) {
                choiceMade = true
                onSkip?.invoke()
            }
        }

        dialog.setOnShowListener {
            dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        dialog.show()
        dialog.window?.setDimAmount(0.62f)
    }
}
