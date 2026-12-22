package com.anlix.shell.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.text.method.ScrollingMovementMethod
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.anlix.shell.BuildConfig
import com.anlix.shell.R
import com.anlix.shell.runtime.SetupRepository
import com.anlix.shell.service.SetupForegroundService
import com.anlix.shell.ui.widget.SetupProgressRing
import com.anlix.shell.util.PermissionHelper
import com.anlix.shell.util.StorageHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * First-run setup wizard.
 * Shown when the Ubuntu environment is not yet configured.
 *
 * Steps:
 * 1. Extract proot binary
 * 2. Extract scripts
 * 3. Extract Ubuntu rootfs (~150MB)
 * 4. Apply runtime configuration and command wrappers
 * 5. Install developer packages
 */
class SetupActivity : AppCompatActivity() {

    private lateinit var setupRoot: View
    private lateinit var progressRing: SetupProgressRing
    private lateinit var tvStatus: TextView
    private lateinit var tvStep: TextView
    private lateinit var tvProgressPercent: TextView
    private lateinit var tvSetupVersion: TextView
    private lateinit var tvError: TextView
    private lateinit var errorScroll: View
    private lateinit var btnStart: MaterialButton
    private lateinit var btnRetry: MaterialButton
    private lateinit var btnLaunch: MaterialButton
    private lateinit var layoutInitial: View
    private lateinit var layoutSetup: View
    private lateinit var layoutComplete: View
    private lateinit var layoutError: View
    private lateinit var successBadge: View

    private lateinit var tvNotificationStatus: TextView
    private lateinit var tvBatteryStatus: TextView
    private lateinit var tvStorageStatus: TextView
    private lateinit var btnNotificationPermission: TextView
    private lateinit var btnBatterySettings: TextView
    private lateinit var btnStoragePermission: TextView
    private lateinit var layoutCompleteFollowup: View
    private lateinit var layoutCompleteExplore: View
    private lateinit var layoutCompleteNotification: View
    private lateinit var layoutCompleteBattery: View
    private lateinit var tvCompleteNotificationStatus: TextView
    private lateinit var tvCompleteBatteryStatus: TextView
    private lateinit var tvSetupGateHint: TextView
    private lateinit var tvSetupPreflightHeader: TextView

    private lateinit var stepRows: List<View>
    private lateinit var stepIcons: List<ImageView>
    private lateinit var stepTitles: List<TextView>
    private lateinit var stepSubs: List<TextView>

    private val defaultSubTexts = listOf(
        "Runtime binaries",
        "Extracting archive (~150 MB)",
        "Bash profile, DNS and users",
        "Linking storage, checking apt"
    )

    private var awaitingSetup = false

    private val prefs by lazy {
        getSharedPreferences("anlix_prefs", Context.MODE_PRIVATE)
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            prefs.edit().putBoolean(KEY_NOTIFICATION_PROMPTED, true).apply()
            refreshPermissionUi()
        }

    private val storagePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshPermissionUi()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)

        setupRoot = findViewById(R.id.setup_root)
        val hPad = (20 * resources.displayMetrics.density).toInt()
        val vPad = (16 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(setupRoot) { v, insets ->
            val sysInsets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePadding(
                top = sysInsets.top + vPad,
                bottom = sysInsets.bottom + vPad,
                left = sysInsets.left + hPad,
                right = sysInsets.right + hPad
            )
            insets
        }

        bindViews()
        configureActions()
        awaitingSetup = savedInstanceState?.getBoolean(KEY_AWAITING_SETUP, false) == true

        tvSetupVersion.text = "v${BuildConfig.VERSION_NAME}"
        refreshPermissionUi()

        if (SetupRepository.isRunning(this) || awaitingSetup) {
            awaitingSetup = true
            layoutInitial.visibility = View.GONE
            layoutSetup.visibility = View.VISIBLE
            layoutComplete.visibility = View.GONE
            layoutError.visibility = View.GONE
            updatePipelineStepper(1)
            // Service may have been killed with the process; starting it again is
            // idempotent because extraction resumes from the staging directory.
            startSetupService()
        } else if (SetupRepository.reconcileComplete(
                this,
                com.anlix.shell.runtime.UbuntuRuntime.getInstance(this).isReady()
            )
        ) {
            showComplete()
        } else if (SetupRepository.getState(this) ==
            com.anlix.shell.runtime.SetupState.FAILED
        ) {
            // A failed setup must not silently reset to the welcome screen
            // after process death; show the error and Retry (A5).
            showError(
                SetupRepository.getMessage(this)
                    .ifBlank { "Setup failed. Tap Retry to try again." }
            )
        }

        observeSetupProgress()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionUi()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_AWAITING_SETUP, awaitingSetup)
    }

    private fun bindViews() {
        progressRing = findViewById(R.id.progress_ring)
        tvStatus = findViewById(R.id.tv_status)
        tvStep = findViewById(R.id.tv_step)
        tvProgressPercent = findViewById(R.id.tv_progress_percent)
        tvSetupVersion = findViewById(R.id.tv_setup_version)
        tvError = findViewById(R.id.tv_error)
        tvError.movementMethod = ScrollingMovementMethod()
        errorScroll = findViewById(R.id.error_scroll)
        btnStart = findViewById(R.id.btn_start_setup)
        btnRetry = findViewById(R.id.btn_retry)
        btnLaunch = findViewById(R.id.btn_launch)
        layoutInitial = findViewById(R.id.layout_initial)
        layoutSetup = findViewById(R.id.layout_setup_progress)
        layoutComplete = findViewById(R.id.layout_complete)
        layoutError = findViewById(R.id.layout_error)
        successBadge = findViewById(R.id.success_badge)

        tvNotificationStatus = findViewById(R.id.tv_notification_status)
        tvBatteryStatus = findViewById(R.id.tv_battery_status)
        tvStorageStatus = findViewById(R.id.tv_storage_status)
        btnNotificationPermission = findViewById(R.id.btn_notification_permission)
        btnBatterySettings = findViewById(R.id.btn_battery_settings)
        btnStoragePermission = findViewById(R.id.btn_storage_permission)
        layoutCompleteFollowup = findViewById(R.id.layout_complete_followup)
        layoutCompleteExplore = findViewById(R.id.layout_complete_explore)
        layoutCompleteNotification = findViewById(R.id.layout_complete_notification)
        layoutCompleteBattery = findViewById(R.id.layout_complete_battery)
        tvCompleteNotificationStatus = findViewById(R.id.tv_complete_notification_status)
        tvCompleteBatteryStatus = findViewById(R.id.tv_complete_battery_status)
        tvSetupGateHint = findViewById(R.id.tv_setup_gate_hint)
        tvSetupPreflightHeader = findViewById(R.id.tv_setup_preflight_header)

        stepRows = listOf(
            findViewById(R.id.layout_step1),
            findViewById(R.id.layout_step2),
            findViewById(R.id.layout_step3),
            findViewById(R.id.layout_step4)
        )
        stepIcons = listOf(
            findViewById(R.id.iv_step1_status),
            findViewById(R.id.iv_step2_status),
            findViewById(R.id.iv_step3_status),
            findViewById(R.id.iv_step4_status)
        )
        stepTitles = listOf(
            findViewById(R.id.tv_step1_title),
            findViewById(R.id.tv_step2_title),
            findViewById(R.id.tv_step3_title),
            findViewById(R.id.tv_step4_title)
        )
        stepSubs = listOf(
            findViewById(R.id.tv_step1_sub),
            findViewById(R.id.tv_step2_sub),
            findViewById(R.id.tv_step3_sub),
            findViewById(R.id.tv_step4_sub)
        )
    }

    private fun configureActions() {
        btnStart.setOnClickListener {
            // All three permissions are optional (see missingOptionalPermissions):
            // setup always starts; missing ones can be granted later.
            beginSetup()
        }

        tvSetupGateHint.setOnClickListener { promptFirstMissingPermission() }

        btnNotificationPermission.setOnClickListener {
            openNotificationPermission()
        }

        btnBatterySettings.setOnClickListener { openBatteryOptimizationSettings() }
        btnStoragePermission.setOnClickListener { requestFullStorageAccess() }

        findViewById<TextView>(R.id.btn_complete_notifications).setOnClickListener {
            openNotificationSettings()
        }
        findViewById<TextView>(R.id.btn_complete_battery).setOnClickListener {
            openBatteryOptimizationSettings()
        }

        btnRetry.setOnClickListener {
            if (awaitingSetup) return@setOnClickListener
            btnRetry.visibility = View.GONE
            errorScroll.visibility = View.GONE
            // Sequential: cleanup must finish before the setup service starts,
            // or it can delete markers the new run just wrote.
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { clearSetupData() }
                if (!isFinishing && !isDestroyed) beginSetup()
            }
        }

        btnLaunch.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }
    }

    private fun beginSetup() {
        awaitingSetup = true
        errorScroll.visibility = View.GONE
        btnRetry.visibility = View.GONE
        progressRing.setProgress(0, animated = false)
        tvProgressPercent.text = "0%"
        tvStep.text = "Preparing runtime"
        tvStatus.text = "Initializing environment…"
        updatePipelineStepper(1)
        showState(layoutSetup, animate = true)
        startSetupService()
    }

    /**
     * Notifications, background running and all-files access are all optional,
     * matching the README: the terminal runs without them. Without all-files
     * access /sdcard falls back to the app-specific external directory
     * (StorageHelper.getSdcardMountDir), notifications only affect alerts,
     * and battery exemption only affects background longevity. Setup is
     * therefore never blocked on them.
     */
    private fun missingOptionalPermissions(): List<String> {
        val missing = mutableListOf<String>()
        if (notificationsSupported() && !hasNotificationPermission()) missing.add("Notifications")
        if (!isBatteryOptimizationAllowed()) missing.add("Background running")
        if (!StorageHelper.hasFullStorageAccess(this)) missing.add("Files & folders")
        return missing
    }

    private fun promptFirstMissingPermission() {
        when {
            notificationsSupported() && !hasNotificationPermission() -> openNotificationPermission()
            !isBatteryOptimizationAllowed() -> openBatteryOptimizationSettings()
            !StorageHelper.hasFullStorageAccess(this) -> requestFullStorageAccess()
        }
    }

    private fun openNotificationPermission() {
        if (!notificationsSupported() || hasNotificationPermission()) return
        if (isNotificationPermanentlyDenied()) {
            openNotificationSettings()
        } else {
            markNotificationPrompted()
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun showState(target: View, animate: Boolean) {
        val shift = 12f * resources.displayMetrics.density
        for (state in listOf(layoutInitial, layoutSetup, layoutComplete, layoutError)) {
            state.animate().cancel()
            if (state === target) {
                state.visibility = View.VISIBLE
                if (animate) {
                    state.alpha = 0f
                    state.translationY = shift
                    state.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(280)
                        .start()
                } else {
                    state.alpha = 1f
                    state.translationY = 0f
                }
            } else if (state.visibility != View.GONE) {
                state.visibility = View.GONE
                state.alpha = 1f
                state.translationY = 0f
            }
        }
        setupRoot.scrollTo(0, 0)
    }

    private fun updatePipelineStepper(currentStep: Int) {
        val green = ContextCompat.getColor(this, R.color.accent_green)
        val greyTitle = ContextCompat.getColor(this, R.color.setup_text_muted)
        val greySub = ContextCompat.getColor(this, R.color.text_hint)
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.setup_text_muted)

        for (i in 0..3) {
            val stepNum = i + 1
            stepRows[i].setBackgroundResource(
                if (stepNum == currentStep) R.drawable.bg_setup_step_active else 0
            )
            stepRows[i].alpha = when {
                stepNum == currentStep -> 1f
                stepNum < currentStep -> 0.9f
                else -> 0.55f
            }
            when {
                stepNum < currentStep -> {
                    stepIcons[i].setImageResource(R.drawable.ic_check_circle)
                    stepIcons[i].imageTintList = ColorStateList.valueOf(green)
                    stepTitles[i].setTextColor(textPrimary)
                    stepSubs[i].text = "Completed"
                    stepSubs[i].setTextColor(green)
                }
                stepNum == currentStep -> {
                    stepIcons[i].setImageResource(R.drawable.ic_active_dot)
                    stepIcons[i].imageTintList = ColorStateList.valueOf(green)
                    stepTitles[i].setTextColor(green)
                    stepSubs[i].text = defaultSubTexts[i]
                    stepSubs[i].setTextColor(textSecondary)
                }
                else -> {
                    stepIcons[i].setImageResource(R.drawable.ic_pending_circle)
                    stepIcons[i].imageTintList = ColorStateList.valueOf(greySub)
                    stepTitles[i].setTextColor(greyTitle)
                    stepSubs[i].text = defaultSubTexts[i]
                    stepSubs[i].setTextColor(greySub)
                }
            }
        }
    }

    private fun startSetupService() {
        SetupForegroundService.start(this)
    }

    private fun observeSetupProgress() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SetupForegroundService.progress.collect { progress ->
                    if (!awaitingSetup) return@collect

                    val error = progress.error
                    if (error != null) {
                        awaitingSetup = false
                        showError(error)
                        return@collect
                    }

                    if (progress.message.isNotEmpty() || progress.running) {
                        renderProgress(progress.percent, progress.message)
                    }

                    if (!progress.running && progress.percent >= 100) {
                        awaitingSetup = false
                        markSetupComplete()
                        showComplete()
                    }
                }
            }
        }
    }

    private fun renderProgress(pct: Int, message: String) {
        progressRing.setProgress(pct, animated = true)
        tvProgressPercent.text = "$pct%"
        tvStatus.text = message

        when {
            pct < 15 -> {
                tvStep.text = "Preparing runtime"
                updatePipelineStepper(1)
            }
            pct < 85 -> {
                tvStep.text = "Unpacking Ubuntu"
                updatePipelineStepper(2)
            }
            pct < 98 -> {
                tvStep.text = "Configuring system"
                updatePipelineStepper(3)
            }
            else -> {
                tvStep.text = "Finishing up"
                updatePipelineStepper(4)
            }
        }
    }

    /**
     * Clears setup markers so the next attempt starts fresh. Blocking;
     * callers run it on IO and await it before retrying.
     */
    private fun clearSetupData() {
        try {
            // Keep the rootfs and its markers: retry re-validates the tree
            // and re-runs configuration on it. Deleting markers made a
            // valid rootfs look absent and could dead-end on free space.
            SetupRepository.reset(this@SetupActivity)
        } catch (e: Exception) {
            // Ignore cleanup failures
        }
    }

    private fun markSetupComplete() {
        prefs.edit()
            .putBoolean("setup_complete", true)
            .apply()
    }

    private fun showComplete() {
        refreshPermissionUi()
        showState(layoutComplete, animate = true)

        successBadge.scaleX = 0.65f
        successBadge.scaleY = 0.65f
        successBadge.alpha = 0f
        successBadge.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(420)
            .setInterpolator(OvershootInterpolator())
            .start()
    }

    private fun showError(error: String) {
        tvError.text = error.ifBlank { "An unexpected error occurred during setup." }
        errorScroll.visibility = View.VISIBLE
        btnRetry.visibility = View.VISIBLE
        showState(layoutError, animate = true)
    }

    // =========================================================================
    // Permissions
    // =========================================================================

    private fun refreshPermissionUi() {
        val green = ContextCompat.getColor(this, R.color.accent_green)
        val muted = ContextCompat.getColor(this, R.color.setup_text_muted)
        val yellow = ContextCompat.getColor(this, R.color.accent_yellow)

        when {
            !notificationsSupported() -> {
                tvNotificationStatus.text = "Automatic on Android 8–12"
                tvNotificationStatus.setTextColor(muted)
                btnNotificationPermission.visibility = View.GONE
            }
            hasNotificationPermission() -> {
                tvNotificationStatus.text = "Allowed"
                tvNotificationStatus.setTextColor(green)
                btnNotificationPermission.visibility = View.GONE
            }
            else -> {
                tvNotificationStatus.text = "Setup and service alerts"
                tvNotificationStatus.setTextColor(muted)
                btnNotificationPermission.visibility = View.VISIBLE
                btnNotificationPermission.text =
                    if (isNotificationPermanentlyDenied()) "Settings" else "Allow"
            }
        }

        val batteryAllowed = isBatteryOptimizationAllowed()
        if (batteryAllowed) {
            tvBatteryStatus.text = "Allowed — runs in background"
            tvBatteryStatus.setTextColor(green)
            btnBatterySettings.visibility = View.GONE
        } else {
            tvBatteryStatus.text = "Background may pause Linux"
            tvBatteryStatus.setTextColor(yellow)
            btnBatterySettings.visibility = View.VISIBLE
            btnBatterySettings.text = "Allow"
        }

        val storageAllowed = StorageHelper.hasFullStorageAccess(this)
        if (storageAllowed) {
            tvStorageStatus.text = "Allowed — all phone folders"
            tvStorageStatus.setTextColor(green)
            btnStoragePermission.visibility = View.GONE
        } else {
            tvStorageStatus.text = "Limited to app workspace"
            tvStorageStatus.setTextColor(yellow)
            btnStoragePermission.visibility = View.VISIBLE
            btnStoragePermission.text = "Allow"
        }

        val missing = missingOptionalPermissions()
        val ready = missing.isEmpty()
        // Never gate setup on optional permissions.
        btnStart.isEnabled = true
        btnStart.alpha = 1f
        btnStart.text = "Set up Ubuntu"
        tvSetupGateHint.visibility = if (ready) View.GONE else View.VISIBLE
        tvSetupGateHint.text =
            "Optional — tap to allow, or set up now"
        tvSetupPreflightHeader.text = if (ready) {
            "Permissions · all allowed"
        } else {
            "Permissions · ${3 - missing.size} of 3 allowed (optional)"
        }
        tvSetupPreflightHeader.setTextColor(if (ready) green else muted)

        val showNotificationFollowUp =
            notificationsSupported() && !hasNotificationPermission()
        layoutCompleteNotification.visibility =
            if (showNotificationFollowUp) View.VISIBLE else View.GONE
        tvCompleteNotificationStatus.text = "Not enabled yet"

        layoutCompleteBattery.visibility = if (batteryAllowed) View.GONE else View.VISIBLE
        tvCompleteBatteryStatus.text = "Battery optimization is on"

        val showFollowUp = showNotificationFollowUp || !batteryAllowed
        layoutCompleteFollowup.visibility = if (showFollowUp) View.VISIBLE else View.GONE
        // No permission missing: show what to explore instead of an empty gap.
        layoutCompleteExplore.visibility = if (showFollowUp) View.GONE else View.VISIBLE
        findViewById<View>(R.id.divider_complete_followup).visibility =
            if (showNotificationFollowUp && !batteryAllowed) View.VISIBLE else View.GONE
    }

    private fun notificationsSupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    private fun hasNotificationPermission(): Boolean =
        !notificationsSupported() ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

    private fun wasNotificationPrompted(): Boolean =
        prefs.getBoolean(KEY_NOTIFICATION_PROMPTED, false)

    private fun markNotificationPrompted() {
        prefs.edit().putBoolean(KEY_NOTIFICATION_PROMPTED, true).apply()
    }

    private fun isNotificationPermanentlyDenied(): Boolean {
        if (!notificationsSupported() || hasNotificationPermission()) return false
        return wasNotificationPrompted() &&
            !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun isBatteryOptimizationAllowed(): Boolean =
        PermissionHelper.isBatteryOptimizationIgnored(this)

    private fun openNotificationSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        } catch (e: ActivityNotFoundException) {
            openAppDetailsSettings()
        }
    }

    private fun openBatteryOptimizationSettings() {
        PermissionHelper.requestIgnoreBatteryOptimizations(this)
    }

    private fun requestFullStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.fromParts("package", packageName, null)
                    )
                )
            } catch (e: ActivityNotFoundException) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (ignored: ActivityNotFoundException) {
                    openAppDetailsSettings()
                }
            }
        } else {
            val prompted = prefs.getBoolean(KEY_STORAGE_PROMPTED, false)
            if (prompted &&
                !shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            ) {
                openAppDetailsSettings()
            } else {
                prefs.edit().putBoolean(KEY_STORAGE_PROMPTED, true).apply()
                storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }

    private fun openAppDetailsSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
        } catch (ignored: ActivityNotFoundException) {
            // No settings screen available on this device.
        }
    }

    private companion object {
        const val KEY_NOTIFICATION_PROMPTED = "notification_permission_prompted"
        const val KEY_STORAGE_PROMPTED = "storage_permission_prompted"
        const val KEY_AWAITING_SETUP = "awaiting_setup"
    }
}
