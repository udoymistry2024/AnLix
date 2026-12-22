package com.anlix.shell.runtime

import android.content.Context

enum class SetupState {
    NOT_STARTED,
    EXTRACTING,
    CONFIGURING,
    COMPLETE,
    FAILED
}

/**
 * Persisted first-run setup state so a killed or backgrounded app can resume
 * where it left off instead of guessing from files on disk.
 */
object SetupRepository {
    private const val PREFS_NAME = "setup_state_prefs"
    private const val KEY_STATE = "setup_state"
    private const val KEY_MESSAGE = "setup_message"

    fun getState(context: Context): SetupState {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_STATE, null) ?: return SetupState.NOT_STARTED
        return runCatching { SetupState.valueOf(raw) }.getOrDefault(SetupState.NOT_STARTED)
    }

    fun getMessage(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MESSAGE, "") ?: ""
    }

    fun setState(context: Context, state: SetupState, message: String = "") {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STATE, state.name)
            .putString(KEY_MESSAGE, message)
            .apply()
    }

    fun reset(context: Context) {
        setState(context, SetupState.NOT_STARTED, "")
    }

    /**
     * Single setup-complete truth (A5): the on-disk marker + valid rootfs
     * ([markerValid], from AssetExtractor.isSetupComplete) decides; the
     * preference and this state are repaired to match instead of each
     * screen believing a different one. Returns the reconciled verdict.
     * A FAILED state is preserved when setup is not complete.
     */
    fun reconcileComplete(context: Context, markerValid: Boolean): Boolean {
        val prefs = context.getSharedPreferences("anlix_prefs", Context.MODE_PRIVATE)
        if (markerValid) {
            if (!prefs.getBoolean("setup_complete", false)) {
                prefs.edit().putBoolean("setup_complete", true).apply()
            }
            if (getState(context) != SetupState.COMPLETE) {
                setState(context, SetupState.COMPLETE, "Ubuntu 24.04 ready")
            }
            return true
        }
        if (prefs.getBoolean("setup_complete", false)) {
            prefs.edit().putBoolean("setup_complete", false).apply()
        }
        if (getState(context) == SetupState.COMPLETE) {
            setState(
                context, SetupState.FAILED,
                "Ubuntu files are missing or incomplete. Tap Retry to set up again."
            )
        }
        return false
    }

    fun isRunning(context: Context): Boolean {
        return when (getState(context)) {
            SetupState.EXTRACTING, SetupState.CONFIGURING -> true
            else -> false
        }
    }
}
