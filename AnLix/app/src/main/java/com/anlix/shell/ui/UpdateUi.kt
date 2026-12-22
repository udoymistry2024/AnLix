package com.anlix.shell.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.anlix.shell.BuildConfig
import com.anlix.shell.R
import com.anlix.shell.util.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Update popup glue: the daily launch check and the manual
 * Settings → About → "Check for updates" action. All popups go through
 * the shared [CustomDialog] design, never a stock Android dialog.
 */
object UpdateUi {

    private const val PREFS = "anlix_prefs"
    private const val KEY_LAST_CHECK = "update_last_check_ms"
    private const val KEY_DISMISSED = "update_dismissed_version"

    /**
     * Called once from MainActivity.onCreate. Throttled to once a day,
     * delayed so it never covers the startup splash, and completely
     * silent when offline or when there is nothing new.
     */
    fun checkOnLaunch(activity: AppCompatActivity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!UpdateChecker.shouldCheckNow(prefs.getLong(KEY_LAST_CHECK, 0L), now)) return
        // Stamp first so a rotation/recreate cannot double-check.
        prefs.edit().putLong(KEY_LAST_CHECK, now).apply()

        activity.lifecycleScope.launch {
            delay(3_000)
            val release = withContext(Dispatchers.IO) {
                UpdateChecker.fetchLatestRelease()
            } ?: return@launch
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                return@launch
            }
            val dismissed = prefs.getString(KEY_DISMISSED, null)
            if (UpdateChecker.shouldPrompt(release, BuildConfig.VERSION_NAME, dismissed)) {
                showUpdateDialog(activity, release)
            }
        }
    }

    /**
     * Settings → Check for updates. Always answers: update popup, "up to
     * date", or an honest "couldn't check". Ignores the skipped-version
     * memory — the user asked explicitly.
     */
    fun checkManually(activity: AppCompatActivity) {
        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
        Toast.makeText(activity, "Checking for updates…", Toast.LENGTH_SHORT).show()
        activity.lifecycleScope.launch {
            val release = withContext(Dispatchers.IO) {
                UpdateChecker.fetchLatestRelease()
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            when {
                release == null -> CustomDialog.Builder(activity)
                    .setIcon(R.drawable.ic_info)
                    .setTitle("Couldn't check for updates")
                    .setMessage(
                        "AnLix couldn't reach GitHub. Check your internet " +
                            "connection and try again.\n\n" +
                            "Current version: v${BuildConfig.VERSION_NAME}"
                    )
                    .setPositiveButton("OK")
                    .show()
                UpdateChecker.isNewer(release.version, BuildConfig.VERSION_NAME) ->
                    showUpdateDialog(activity, release)
                else -> CustomDialog.Builder(activity)
                    .setIcon(R.drawable.ic_check_circle)
                    .setTitle("You're up to date")
                    .setMessage(
                        "AnLix v${BuildConfig.VERSION_NAME} is the latest version."
                    )
                    .setPositiveButton("OK")
                    .show()
            }
        }
    }

    private fun showUpdateDialog(
        activity: AppCompatActivity,
        release: UpdateChecker.ReleaseInfo
    ) {
        val message = buildString {
            append("AnLix v${release.version} is available ")
            append("(you have v${BuildConfig.VERSION_NAME}).")
            if (release.notesSummary.isNotBlank()) {
                append("\n\n")
                append(release.notesSummary)
            }
            append("\n\nTap Update to download the new version from GitHub, ")
            append("then install it over this one — your Ubuntu and files stay as they are.")
        }
        CustomDialog.Builder(activity)
            .setIcon(R.drawable.ic_download)
            .setTitle("Update available")
            .setMessage(message)
            .setPositiveButton("Update") { openUpdate(activity, release) }
            .setNeutralButton("Remind me later")
            .setNegativeButton("Skip this version") {
                activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_DISMISSED, release.version).apply()
            }
            .show()
    }

    private fun openUpdate(
        activity: AppCompatActivity,
        release: UpdateChecker.ReleaseInfo
    ) {
        try {
            activity.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(release.updateUrl))
            )
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                activity,
                "No browser found — open ${UpdateChecker.RELEASES_PAGE}",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
