package com.mobilelinux.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mobilelinux.BuildConfig
import com.mobilelinux.R
import com.mobilelinux.device.ShizukuBridge
import com.mobilelinux.runtime.RootDetector
import com.mobilelinux.runtime.UbuntuParityProbe
import com.mobilelinux.runtime.UbuntuRuntime
import com.mobilelinux.service.BootReceiver
import com.mobilelinux.service.LinuxService
import com.mobilelinux.storage.StorageVolumeScanner
import com.mobilelinux.storage.VolumeDescriptor
import com.mobilelinux.storage.VolumeNaming
import com.mobilelinux.terminal.TerminalManager
import com.mobilelinux.util.AnLixLog
import com.mobilelinux.util.PermissionHelper
import com.mobilelinux.util.StorageHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SettingsActivity : AppCompatActivity() {

    private var lastStorageAccess = false
    private var pendingImportLabel: String? = null
    private var importStartMs: Long = 0L

    private val volumeTreeLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) runVolumeImport(uri) else pendingImportLabel = null
        }

    private val importTreeLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) copyTree(uri, import = true)
        }

    private val exportTreeLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) copyTree(uri, import = false)
        }

    private val storagePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                applyStorageAccess()
            } else {
                Toast.makeText(
                    this,
                    "Storage access was not granted.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    fun launchImportWorkspace() {
        importTreeLauncher.launch(null)
    }

    fun launchExportWorkspace() {
        exportTreeLauncher.launch(null)
    }

    fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            PermissionHelper.openAllFilesAccessSettings(this)
        } else {
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    // ------------------------------------------------------------------ volumes

    /** Reads Android's view of every volume and publishes it to the container. */
    fun scanVolumes(): List<VolumeDescriptor> {
        val volumes = StorageVolumeScanner(this).scan()
        runCatching {
            UbuntuRuntime.getInstance(this).writeVolumesJson(volumes)
        }
        return volumes
    }

    fun showVolumesDialog() {
        val volumes = scanVolumes()
        if (volumes.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Storage & USB")
                .setMessage(
                    "No volume could be read.\n\nIf a pendrive or SD card is plugged in, most " +
                        "phones need two things: an OTG switch in the USB settings, and all-files " +
                        "access granted to AnLix."
                )
                .setNegativeButton("Close", null)
                .setPositiveButton("Grant storage access") { _, _ -> requestStorageAccess() }
                .show()
            return
        }
        val lines = volumes.joinToString("\n\n") { volume -> volumeSummary(volume) }
        val importable = volumes.filter { it.accessMode != com.mobilelinux.storage.AccessMode.ALL_FILES_BIND && !it.primary }
        MaterialAlertDialogBuilder(this)
            .setTitle("Storage & USB")
            .setMessage(lines)
            .setNegativeButton("Close", null)
            .apply {
                if (importable.isNotEmpty()) {
                    setPositiveButton("Import one…") { _, _ -> chooseVolume(importable) }
                } else {
                    setPositiveButton("Rescan") { _, _ -> showVolumesDialog() }
                }
            }
            .show()
    }

    private fun volumeSummary(volume: VolumeDescriptor): String {
        val path = volume.importedPath ?: volume.guestPath ?: "not reachable"
        val size = if (volume.totalBytes > 0) {
            "\n${VolumeNaming.formatBytes(volume.totalBytes - volume.freeBytes)} used of " +
                "${VolumeNaming.formatBytes(volume.totalBytes)} (${volume.usedPercent}%)"
        } else ""
        val how = when (volume.accessMode) {
            com.mobilelinux.storage.AccessMode.ALL_FILES_BIND ->
                if (volume.primary) "live — everything under /sdcard"
                else if (volume.readOnly) "live but read-only; import it to edit files"
                else "live — Ubuntu can read and write it"
            com.mobilelinux.storage.AccessMode.SAF_TREE ->
                "your phone blocks direct reads here, so import it to get it at /mnt/${volume.label}"
            com.mobilelinux.storage.AccessMode.APP_STAGING ->
                "only AnLix's own folder is reachable; grant all-files access for the rest"
            com.mobilelinux.storage.AccessMode.NONE ->
                "not readable in state '${volume.state}' — re-seat the device or export it from Android"
        }
        return "${volume.label}${if (volume.removable) " (removable)" else ""}\n" +
            "$path — $how$size"
    }

    private fun chooseVolume(importable: List<VolumeDescriptor>) {
        val labels = importable.map { it.label }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Which volume?")
            .setItems(labels) { _, index -> startVolumeImport(labels[index]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * A SAF tree has no POSIX path, so importing is a copy — and a 256 GB stick must not
     * be able to fill /data, which also holds the rootfs. Hence the budget and the confirm.
     */
    fun startVolumeImport(label: String) {
        pendingImportLabel = label
        MaterialAlertDialogBuilder(this)
            .setTitle("Import $label")
            .setMessage(
                "Next you pick the folder Android shows for '$label'. AnLix copies it into " +
                    "/mnt/${VolumeNaming.normalize(label, label)}, where Ubuntu can read it normally.\n\n" +
                    "These are copies, not the live files, and the copy stops at " +
                    "${VolumeNaming.formatBytes(StorageHelper.DEFAULT_IMPORT_BUDGET_BYTES)}."
            )
            .setPositiveButton("Choose folder") { _, _ -> volumeTreeLauncher.launch(null) }
            .setNegativeButton("Cancel") { _, _ -> pendingImportLabel = null }
            .show()
    }

    private fun runVolumeImport(treeUri: Uri) {
        val label = pendingImportLabel ?: "imported"
        pendingImportLabel = null
        runCatching {
            contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        val dest = File(
            StorageHelper.getVolumesDir(this),
            VolumeNaming.normalize(label, label)
        )
        Toast.makeText(this, "Copying $label into /mnt…", Toast.LENGTH_LONG).show()
        importStartMs = System.currentTimeMillis()
        lifecycleScope.launch(Dispatchers.IO) {
            val outcome = runCatching {
                StorageHelper.importTreeTo(
                    this@SettingsActivity,
                    treeUri,
                    dest,
                    StorageHelper.DEFAULT_IMPORT_BUDGET_BYTES
                ) { line ->
                    lifecycleScope.launch(Dispatchers.Main) {
                        Toast.makeText(this@SettingsActivity, line, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            scanVolumes()
            val message = outcome.fold(
                onSuccess = { result ->
                    "Imported ${result.files} file(s), ${VolumeNaming.formatBytes(result.bytes)} " +
                        "into /mnt/${dest.name}" +
                        if (result.truncated) " — stopped at the size cap." else "."
                },
                onFailure = { e ->
                    AnLixLog.write(this@SettingsActivity, "storage", "ERROR", "import $label: ${e.message}")
                    "Import failed: ${e.message}"
                }
            )
            withContext(Dispatchers.Main) {
                Toast.makeText(this@SettingsActivity, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun showSystemCheckDialog() {
        Toast.makeText(this, "Checking the Ubuntu environment…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch(Dispatchers.IO) {
            val results = runCatching {
                UbuntuRuntime.getInstance(this@SettingsActivity).runParityProbe()
            }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                if (results.isEmpty()) {
                    Toast.makeText(
                        this@SettingsActivity,
                        "System check needs a set-up Ubuntu environment",
                        Toast.LENGTH_LONG
                    ).show()
                    return@withContext
                }
                val failed = results.filterNot { it.passed }
                val body = results.joinToString("\n") { result ->
                    (if (result.passed) "✓  " else "✗  ") + result.label
                } + "\n\n${UbuntuParityProbe.summarize(results)}" + if (failed.isEmpty()) "" else
                    "\n\nAnLix re-installs what is missing on the next launch, and some of it " +
                        "needs a network connection."
                MaterialAlertDialogBuilder(this@SettingsActivity)
                    .setTitle("System check")
                    .setMessage(body)
                    .setPositiveButton("Close", null)
                    .show()
            }
        }
    }

    fun saveDebugLog() {
        lifecycleScope.launch(Dispatchers.IO) {
            val source = AnLixLog.exportForSharing(this@SettingsActivity)
            val message = if (source == null) {
                "No AnLix log lines have been written yet"
            } else {
                val target = File(StorageHelper.getWorkspaceDir(this@SettingsActivity), "anlix-debug-log.txt")
                runCatching {
                    source.copyTo(target, overwrite = true)
                }.fold(
                    onSuccess = { "Log saved to ${target.absolutePath}" },
                    onFailure = { "Could not save the log: ${it.message}" }
                )
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(this@SettingsActivity, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val storageNow = StorageHelper.hasFullStorageAccess(this)
        if (storageNow && !lastStorageAccess) {
            applyStorageAccess()
        }
        lastStorageAccess = storageNow
    }

    /**
     * Recreates shells so they pick up a newly granted /sdcard bind without
     * forcing the user to leave AnLix and come back.
     */
    private fun applyStorageAccess() {
        lifecycleScope.launch {
            val readable = withContext(Dispatchers.IO) {
                runCatching { StorageHelper.setupSharedStorage(this@SettingsActivity) }
                StorageHelper.isSharedStorageReadable(this@SettingsActivity)
            }
            if (readable) {
                val restarted = withContext(Dispatchers.IO) {
                    TerminalManager.getInstance(this@SettingsActivity)
                        .restartSessionsForStorageChange()
                }
                Toast.makeText(
                    this@SettingsActivity,
                    if (restarted > 0) {
                        "Storage access enabled. Terminal sessions restarted."
                    } else {
                        "Storage access enabled. New sessions can browse /sdcard."
                    },
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    this@SettingsActivity,
                    "Storage access granted. Reopen AnLix if /sdcard stays empty.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun copyTree(uri: Uri, import: Boolean) {
        Toast.makeText(
            this,
            if (import) "Importing files…" else "Exporting workspace…",
            Toast.LENGTH_SHORT
        ).show()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val count = if (import) {
                    StorageHelper.importFromTree(this@SettingsActivity, uri)
                } else {
                    StorageHelper.exportToTree(this@SettingsActivity, uri)
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@SettingsActivity,
                        if (import) "Imported $count file(s) into ~/AnLix"
                        else "Exported $count file(s)",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@SettingsActivity,
                        "Transfer failed: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        lastStorageAccess = StorageHelper.hasFullStorageAccess(this)

        val toolbar = findViewById<Toolbar>(R.id.settings_toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            title = "Settings"
        }

        val container = findViewById<View>(R.id.settings_container)

        ViewCompat.setOnApplyWindowInsetsListener(toolbar) { v, insets ->
            val sysInsets = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePadding(
                top = sysInsets.top,
                left = sysInsets.left,
                right = sysInsets.right
            )
            insets
        }

        ViewCompat.setOnApplyWindowInsetsListener(container) { v, insets ->
            val navInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.updatePadding(bottom = navInsets.bottom)
            insets
        }

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settings_container, SettingsFragment())
                .commit()
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return if (item.itemId == android.R.id.home) {
            onBackPressedDispatcher.onBackPressed(); true
        } else super.onOptionsItemSelected(item)
    }

    class SettingsFragment : PreferenceFragmentCompat() {

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)
            setupTerminalCategory()
            setupSystemCategory()
            setupAboutCategory()
        }

        override fun onResume() {
            super.onResume()
            updateDynamicSummaries()
        }

        private fun setupTerminalCategory() {
            // Font size
            findPreference<SeekBarPreference>("pref_font_size")?.apply {
                summary = "${value} sp"
                setOnPreferenceChangeListener { _, newValue ->
                    summary = "$newValue sp"
                    true
                }
            }

            // Color scheme
            findPreference<ListPreference>("pref_color_scheme")?.apply {
                summary = entry ?: "GitHub Dark (Default)"
                setOnPreferenceChangeListener { _, newValue ->
                    val index = findIndexOfValue(newValue.toString())
                    summary = if (index >= 0) entries[index] else newValue.toString()
                    true
                }
            }
        }

        private fun setupSystemCategory() {
            val ctx = requireContext()

            // 1. Workspace import/export (SAF — no storage permission needed)
            findPreference<Preference>("pref_import_workspace")?.apply {
                setOnPreferenceClickListener {
                    (activity as? SettingsActivity)?.launchImportWorkspace()
                    true
                }
            }
            findPreference<Preference>("pref_export_workspace")?.apply {
                setOnPreferenceClickListener {
                    (activity as? SettingsActivity)?.launchExportWorkspace()
                    true
                }
            }

            findPreference<Preference>("pref_storage_access")?.apply {
                setOnPreferenceClickListener {
                    (activity as? SettingsActivity)?.requestStorageAccess()
                    true
                }
            }

            findPreference<Preference>("pref_volumes")?.apply {
                setOnPreferenceClickListener {
                    (activity as? SettingsActivity)?.showVolumesDialog()
                    true
                }
            }

            findPreference<Preference>("pref_system_check")?.apply {
                setOnPreferenceClickListener {
                    (activity as? SettingsActivity)?.showSystemCheckDialog()
                    true
                }
            }

            findPreference<Preference>("pref_debug_log")?.apply {
                setOnPreferenceClickListener {
                    (activity as? SettingsActivity)?.saveDebugLog()
                    true
                }
            }

            // Elevated radio toggles stay off unless a route that can really act exists.
            findPreference<SwitchPreferenceCompat>("pref_elevated_toggles")?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    if (!ShizukuBridge.setEnabled(ctx, enabled)) {
                        Toast.makeText(
                            ctx,
                            "No elevated route is granted yet — this switch stays off until the " +
                                "adb secure-settings grant is in place.",
                            Toast.LENGTH_LONG
                        ).show()
                        false
                    } else true
                }
            }

            // 2. Root mode
            findPreference<SwitchPreferenceCompat>("pref_root_mode")?.apply {
                val isRooted = RootDetector.isRooted() && RootDetector.canExecuteAsRoot()
                if (!isRooted) {
                    isEnabled = false
                    isChecked = false
                    summary = "Not available (Device unrooted — secure rootless PRoot mode active)"
                } else {
                    summary = "Device rooted — Toggle to run chroot instead of PRoot"
                }
            }

            // 3. Auto start on boot
            findPreference<SwitchPreferenceCompat>("pref_auto_start_on_boot")?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    val enable = newValue as? Boolean ?: false
                    try {
                        val component = ComponentName(ctx, BootReceiver::class.java)
                        ctx.packageManager.setComponentEnabledSetting(
                            component,
                            if (enable) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                            PackageManager.DONT_KILL_APP
                        )
                        Toast.makeText(ctx, if (enable) "Auto-start enabled" else "Auto-start disabled", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        Toast.makeText(ctx, "Failed to update boot receiver: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
            }

            findPreference<Preference>("pref_permissions")?.apply {
                setOnPreferenceClickListener {
                    startActivity(Intent(ctx, PermissionsActivity::class.java))
                    true
                }
            }

            // 4. Battery Optimization — request the exemption directly
            findPreference<Preference>("pref_battery_optimization")?.apply {
                setOnPreferenceClickListener {
                    val activity = activity
                    if (activity != null) {
                        PermissionHelper.requestIgnoreBatteryOptimizations(activity)
                    }
                    true
                }
            }

            // 5. Reinstall Ubuntu
            findPreference<Preference>("pref_reinstall")?.apply {
                setOnPreferenceClickListener {
                    showReinstallConfirmationDialog()
                    true
                }
            }
        }

        private fun setupAboutCategory() {
            findPreference<Preference>("pref_version")?.apply {
                summary = "v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})"
            }

            findPreference<Preference>("pref_ubuntu_version")?.apply {
                summary = "Ubuntu 24.04 LTS (Noble Numbat) ARM64"
            }
        }

        private fun updateDynamicSummaries() {
            val ctx = context ?: return

            // Workspace location summary
            findPreference<Preference>("pref_import_workspace")?.apply {
                summary = "Workspace: ${StorageHelper.getWorkspaceDir(ctx).absolutePath}"
            }

            findPreference<Preference>("pref_permissions")?.apply {
                summary = "See every permission, including hidden Special app access"
            }

            findPreference<Preference>("pref_storage_access")?.apply {
                summary = if (StorageHelper.hasFullStorageAccess(ctx)) {
                    "✓ Allowed — /sdcard shows your real phone storage"
                } else {
                    "Limited — only the app-private AnLix workspace is visible"
                }
            }

            // Update Battery Optimization summary
            findPreference<Preference>("pref_battery_optimization")?.apply {
                summary = if (PermissionHelper.isBatteryOptimizationIgnored(ctx)) {
                    "✓ Disabled (Exempted — Background sessions will not be killed)"
                } else {
                    "Active (Optimized — Tap to exempt for continuous background use)"
                }
            }

            updateVolumesSummary()

            findPreference<SwitchPreferenceCompat>("pref_elevated_toggles")?.apply {
                val granted = ShizukuBridge.hasSecureSettings(ctx)
                isChecked = granted && ShizukuBridge.isEnabled(ctx)
                summary = when {
                    !ShizukuBridge.available(ctx) ->
                        "No elevated route on this phone — 'anlix wifi/data/airplane' stays panel-based"
                    !granted ->
                        "Needs the adb secure-settings grant before it can act"
                    else -> "On — radio toggles change state instead of opening a panel"
                }
            }
        }

        /** Volume enumeration is a binder call, so it runs off the main thread. */
        private fun updateVolumesSummary() {
            val preference = findPreference<Preference>("pref_volumes") ?: return
            val scope = viewLifecycleOwner.lifecycleScope
            scope.launch(Dispatchers.IO) {
                val volumes = (activity as? SettingsActivity)?.scanVolumes().orEmpty()
                val removable = volumes.count { it.removable }
                val text = when {
                    volumes.isEmpty() -> "No readable volume found — tap to scan"
                    removable > 0 -> {
                        val names = volumes.filter { it.removable }.joinToString(", ") { it.label }
                        "$removable removable volume(s): $names"
                    }
                    else -> "Only internal storage is reachable — tap to see how /mnt maps"
                }
                scope.launch(Dispatchers.Main) {
                    if (isAdded) preference.summary = text
                }
            }
        }

        private fun showReinstallConfirmationDialog() {
            val ctx = requireContext()
            MaterialAlertDialogBuilder(ctx)
                .setTitle("Reinstall Ubuntu 24.04?")
                .setMessage("This will reset the Ubuntu environment to its initial state. Your shared files in ~/AnLix will not be deleted.")
                .setPositiveButton("Reinstall") { _, _ ->
                    performReinstall()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        private fun performReinstall() {
            val ctx = requireContext()
            Toast.makeText(ctx, "Resetting Ubuntu environment...", Toast.LENGTH_SHORT).show()

            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    // Stop service & terminate sessions
                    TerminalManager.getInstance(ctx).killAllSessions()
                    LinuxService.stop(ctx)

                    // Clear setup flags and rootfs
                    File(ctx.filesDir, ".setup_complete").delete()
                    File(ctx.filesDir, "ubuntu-rootfs/.rootfs_extracted").delete()
                    ctx.getSharedPreferences("anlix_prefs", Context.MODE_PRIVATE)
                        .edit().putBoolean("setup_complete", false).apply()

                    withContext(Dispatchers.Main) {
                        val intent = Intent(ctx, SetupActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                        }
                        startActivity(intent)
                        activity?.finish()
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(ctx, "Reinstall failed: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
}
