package com.anlix.shell.ui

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
import androidx.preference.PreferenceScreen
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import com.anlix.shell.BuildConfig
import com.anlix.shell.R
import com.anlix.shell.device.ShizukuBridge
import com.anlix.shell.runtime.RootDetector
import com.anlix.shell.runtime.RuntimeGuards
import com.anlix.shell.runtime.SetupRepository
import com.anlix.shell.runtime.UbuntuParityProbe
import com.anlix.shell.runtime.UbuntuRuntime
import com.anlix.shell.service.BootReceiver
import com.anlix.shell.service.ClaudeBridgeConfig
import com.anlix.shell.service.ClaudeBridgeManager
import com.anlix.shell.service.LinuxService
import com.anlix.shell.storage.StorageVolumeScanner
import com.anlix.shell.storage.VolumeDescriptor
import com.anlix.shell.storage.VolumeNaming
import com.anlix.shell.terminal.TerminalManager
import com.anlix.shell.util.AnLixLog
import com.anlix.shell.util.DebugReportExport
import com.anlix.shell.util.PermissionHelper
import com.anlix.shell.util.StorageHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SettingsActivity : AppCompatActivity(),
    PreferenceFragmentCompat.OnPreferenceStartScreenCallback {

    private var lastStorageAccess = false
    private var pendingImportLabel: String? = null
    private var importStartMs: Long = 0L
    @Volatile private var lastImportToastMs: Long = 0L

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
        // Scanning volumes is binder + file IO; never on the main thread.
        Toast.makeText(this, "Scanning storage volumes…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch(Dispatchers.IO) {
            val volumes = scanVolumes()
            withContext(Dispatchers.Main) {
                if (!isFinishing && !isDestroyed) showVolumesDialog(volumes)
            }
        }
    }

    private fun showVolumesDialog(volumes: List<VolumeDescriptor>) {
        if (volumes.isEmpty()) {
            CustomDialog.Builder(this)
                .setTitle("Storage & USB")
                .setMessage(
                    "No volume could be read.\n\nIf a pendrive or SD card is plugged in, most " +
                        "phones need two things: an OTG switch in the USB settings, and all-files " +
                        "access granted to AnLix."
                )
                .setNeutralButton("Close")
                .setPositiveButton("Grant storage access") { requestStorageAccess() }
                .show()
            return
        }
        val lines = volumes.joinToString("\n\n") { volume -> volumeSummary(volume) }
        val importable = volumes.filter { it.accessMode != com.anlix.shell.storage.AccessMode.ALL_FILES_BIND && !it.primary }
        CustomDialog.Builder(this)
            .setTitle("Storage & USB")
            .setMessage(lines)
            .setNeutralButton("Close")
            .apply {
                if (importable.isNotEmpty()) {
                    setPositiveButton("Import one…") { chooseVolume(importable) }
                } else {
                    setPositiveButton("Rescan") { showVolumesDialog() }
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
            com.anlix.shell.storage.AccessMode.ALL_FILES_BIND ->
                if (volume.primary) "live — everything under /sdcard"
                else if (volume.readOnly) "live but read-only; import it to edit files"
                else "live — Ubuntu can read and write it"
            com.anlix.shell.storage.AccessMode.SAF_TREE ->
                "your phone blocks direct reads here, so import it to get it at /mnt/${volume.label}"
            com.anlix.shell.storage.AccessMode.APP_STAGING ->
                "only AnLix's own folder is reachable; grant all-files access for the rest"
            com.anlix.shell.storage.AccessMode.NONE ->
                "not readable in state '${volume.state}' — re-seat the device or export it from Android"
        }
        return "${volume.label}${if (volume.removable) " (removable)" else ""}\n" +
            "$path — $how$size"
    }

    private fun chooseVolume(importable: List<VolumeDescriptor>) {
        val labels = importable.map { it.label }
        CustomDialog.Builder(this)
            .setTitle("Which volume?")
            .setItems(labels) { index -> startVolumeImport(labels[index]) }
            .setNeutralButton("Cancel")
            .show()
    }

    /**
     * A SAF tree has no POSIX path, so importing is a copy — and a 256 GB stick must not
     * be able to fill /data, which also holds the rootfs. Hence the budget and the confirm.
     */
    fun startVolumeImport(label: String) {
        pendingImportLabel = label
        CustomDialog.Builder(this)
            .setTitle("Import $label")
            .setMessage(
                "Next you pick the folder Android shows for '$label'. AnLix copies it into " +
                    "/mnt/${VolumeNaming.normalize(label, label)}, where Ubuntu can read it normally.\n\n" +
                    "These are copies, not the live files, and the copy stops at " +
                    "${VolumeNaming.formatBytes(StorageHelper.DEFAULT_IMPORT_BUDGET_BYTES)}."
            )
            .setPositiveButton("Choose folder") { volumeTreeLauncher.launch(null) }
            .setNeutralButton("Cancel") { pendingImportLabel = null }
            .setOnCancelListener { pendingImportLabel = null }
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
                    // Progress lines can arrive per file; toast at most every
                    // few seconds instead of flooding the screen.
                    val now = System.currentTimeMillis()
                    if (now - lastImportToastMs >= 4000L) {
                        lastImportToastMs = now
                        lifecycleScope.launch(Dispatchers.Main) {
                            Toast.makeText(this@SettingsActivity, line, Toast.LENGTH_SHORT).show()
                        }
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
                CustomDialog.Builder(this@SettingsActivity)
                    .setTitle("System check")
                    .setMessage(body)
                    .setPositiveButton("Close")
                    .show()
            }
        }
    }

    /** Primary support path: one bundle with crash/exit/install logs, via share sheet. */
    fun shareDebugLog() {
        lifecycleScope.launch(Dispatchers.IO) {
            val report = DebugReportExport.buildBundle(this@SettingsActivity)
            withContext(Dispatchers.Main) {
                if (report == null || !DebugReportExport.share(this@SettingsActivity, report)) {
                    Toast.makeText(
                        this@SettingsActivity,
                        "Could not build the debug report",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    fun saveDebugLog() {
        lifecycleScope.launch(Dispatchers.IO) {
            val source = DebugReportExport.buildBundle(this@SettingsActivity)
            val message = if (source == null) {
                "Could not build the debug report"
            } else {
                val target = File(StorageHelper.getWorkspaceDir(this@SettingsActivity), "anlix-debug-report.txt")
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
                val message = if (import) {
                    val result = StorageHelper.importFromTreeResult(
                        this@SettingsActivity, uri
                    )
                    "Imported ${result.files} file(s) into ~/AnLix" +
                        if (result.truncated) {
                            " — stopped at the size budget, some files were skipped"
                        } else ""
                } else {
                    val result = StorageHelper.exportToTreeResult(
                        this@SettingsActivity, uri
                    )
                    "Exported ${result.files} file(s)" +
                        if (result.skipped > 0) {
                            " — ${result.skipped} skipped (symlink or copy failure)"
                        } else ""
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@SettingsActivity, message, Toast.LENGTH_LONG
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

        pendingImportLabel = savedInstanceState?.getString(KEY_PENDING_IMPORT_LABEL)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settings_container, SettingsFragment())
                .commit()
        }

        // Toolbar title follows the visible preference screen: the nested
        // guide screen shows its own title, back returns to "Settings".
        supportFragmentManager.addOnBackStackChangedListener {
            val fragment = supportFragmentManager
                .findFragmentById(R.id.settings_container)
                as? PreferenceFragmentCompat
            supportActionBar?.title =
                fragment?.preferenceScreen?.title?.takeIf {
                    supportFragmentManager.backStackEntryCount > 0
                } ?: "Settings"
        }
    }

    /**
     * Nested PreferenceScreens (the Muse Bridge guide) do nothing on tap
     * unless the host handles this callback — that was the dead Guide click.
     * Open the tapped screen as its own page; back returns to Settings.
     */
    override fun onPreferenceStartScreen(
        caller: PreferenceFragmentCompat,
        pref: PreferenceScreen
    ): Boolean {
        val fragment = SettingsFragment().apply {
            arguments = Bundle().apply {
                putString(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT, pref.key)
            }
        }
        supportFragmentManager.beginTransaction()
            .replace(R.id.settings_container, fragment)
            .addToBackStack(pref.key)
            .commit()
        supportActionBar?.title = pref.title
        return true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PENDING_IMPORT_LABEL, pendingImportLabel)
    }

    private companion object {
        const val KEY_PENDING_IMPORT_LABEL = "pending_import_label"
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
            setupClaudeBridgeCategory()
            setupAboutCategory()
        }

        override fun onResume() {
            super.onResume()
            updateDynamicSummaries()
            updateClaudeBridgeSummaries()
        }

        override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            // Bridge status changes asynchronously (install, start, waiting
            // for a key); keep the summaries truthful while this page shows.
            viewLifecycleOwner.lifecycleScope.launch {
                ClaudeBridgeManager.status.collect {
                    if (isAdded) updateClaudeBridgeSummaries()
                }
            }
        }

        private fun setupClaudeBridgeCategory() {
            val ctx = requireContext()
            findPreference<SwitchPreferenceCompat>(ClaudeBridgeConfig.PREF_ENABLED)?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    val enable = newValue as? Boolean ?: false
                    if (enable) {
                        // The foreground service owns sshd; starting it here
                        // covers "toggle on from Settings" without reopening
                        // the app. No key is ever added automatically —
                        // only keys the user pasted are authorized.
                        LinuxService.start(ctx)
                        ClaudeBridgeManager.start(ctx)
                        Toast.makeText(
                            ctx,
                            "Muse Bridge starting — first time installs OpenSSH server",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        ClaudeBridgeManager.stop()
                        Toast.makeText(ctx, "Muse Bridge stopped", Toast.LENGTH_SHORT).show()
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        kotlinx.coroutines.delay(1500)
                        if (isAdded) updateClaudeBridgeSummaries()
                    }
                    true
                }
            }
            findPreference<Preference>("pref_claude_bridge_guide")?.summary =
                ClaudeBridgeConfig.PAIRING_GUIDE
            findPreference<Preference>("pref_claude_bridge_copy")?.apply {
                setOnPreferenceClickListener { copyBridgeCommand(); true }
            }
            findPreference<Preference>("pref_claude_bridge_keys")?.apply {
                setOnPreferenceClickListener { showBridgeKeysDialog(); true }
            }
            findPreference<Preference>("pref_claude_bridge_add_key")?.apply {
                setOnPreferenceClickListener { showAddBridgeKeyDialog(); true }
            }
        }

        private fun updateClaudeBridgeSummaries() {
            val status = ClaudeBridgeManager.status.value
            findPreference<Preference>("pref_claude_bridge_status")?.summary =
                ClaudeBridgeConfig.statusSummary(status)
            findPreference<Preference>("pref_claude_bridge_copy")?.apply {
                val running = status.state ==
                    com.anlix.shell.service.BridgeState.RUNNING
                isEnabled = running
                summary = if (running) {
                    "Copy \"${ClaudeBridgeConfig.connectCommand(status)}\" " +
                        "to give to your Muse"
                } else {
                    "Available once the bridge is running"
                }
            }
            findPreference<SwitchPreferenceCompat>(ClaudeBridgeConfig.PREF_ENABLED)?.summary =
                if (ClaudeBridgeManager.isEnabled(requireContext())) {
                    "On — starts whenever AnLix runs. " +
                        ClaudeBridgeConfig.statusSummary(status)
                } else {
                    "Off — Muse cannot connect"
                }
            val ctx = context ?: return
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val runtime = UbuntuRuntime.getInstance(ctx)
                val file = ClaudeBridgeManager.authorizedKeysFile(runtime)
                val keys = if (file.exists()) {
                    ClaudeBridgeConfig.parseKeys(file.readText())
                } else emptyList()
                withContext(Dispatchers.Main) {
                    if (!isAdded) return@withContext
                    findPreference<Preference>("pref_claude_bridge_keys")?.summary =
                        if (keys.isEmpty()) "No keys yet — ask your Muse for its SSH " +
                            "public key, then tap \"Add a public key\" below"
                        else keys.joinToString("\n") { ClaudeBridgeConfig.keyLabel(it) }
                }
            }
        }

        private fun showBridgeKeysDialog() {
            val ctx = requireContext()
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val runtime = UbuntuRuntime.getInstance(ctx)
                val file = ClaudeBridgeManager.authorizedKeysFile(runtime)
                val keys = if (file.exists()) {
                    ClaudeBridgeConfig.parseKeys(file.readText())
                } else emptyList()
                withContext(Dispatchers.Main) {
                    if (!isAdded) return@withContext
                    if (keys.isEmpty()) {
                        Toast.makeText(ctx, "No authorized keys yet", Toast.LENGTH_SHORT).show()
                        return@withContext
                    }
                    val labels = keys.map { ClaudeBridgeConfig.keyLabel(it) }
                    CustomDialog.Builder(ctx)
                        .setTitle("Authorized keys — tap to remove")
                        .setItems(labels) { which ->
                            val key = keys[which]
                            CustomDialog.Builder(ctx)
                                .setTitle("Remove this key?")
                                .setMessage(
                                    ClaudeBridgeConfig.keyLabel(key) +
                                        "\n\nWhoever owns this key cannot " +
                                        "connect again. A session that is " +
                                        "already connected stays until it " +
                                        "disconnects or you toggle the " +
                                        "Bridge off and on."
                                )
                                .setPositiveButton("Remove", destructive = true) {
                                    removeBridgeKey(key)
                                }
                                .setNeutralButton("Cancel")
                                .show()
                        }
                        .setNeutralButton("Close")
                        .show()
                }
            }
        }

        private fun removeBridgeKey(key: String) {
            val ctx = requireContext()
            val body = key.trim().split(Regex("\\s+")).getOrNull(1) ?: return
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val runtime = UbuntuRuntime.getInstance(ctx)
                val file = ClaudeBridgeManager.authorizedKeysFile(runtime)
                if (file.exists()) {
                    file.writeText(
                        ClaudeBridgeConfig.removeKey(file.readText(), body)
                    )
                }
                withContext(Dispatchers.Main) {
                    if (!isAdded) return@withContext
                    Toast.makeText(ctx, "Key removed", Toast.LENGTH_SHORT).show()
                    updateClaudeBridgeSummaries()
                }
            }
        }

        private fun showAddBridgeKeyDialog() {
            val ctx = requireContext()
            val input = CustomDialog.createInput(
                ctx,
                hint = "ssh-ed25519 AAAA… comment",
                multiline = true,
                monospace = true
            )
            CustomDialog.Builder(ctx)
                .setTitle("Add a public key")
                .setMessage(
                    "Ask your Muse: \"Give me your SSH public key to paste " +
                        "into AnLix.\" Paste the full line here.\n\n" +
                        ClaudeBridgeConfig.SAFETY_WARNING
                )
                .setView(input)
                .setPositiveButton("Add") {
                    val key = input.text.toString().trim()
                    val error = ClaudeBridgeConfig.keyValidationError(key)
                    if (error != null) {
                        CustomDialog.Builder(ctx)
                            .setTitle("Key not added")
                            .setMessage(error)
                            .setPositiveButton("OK")
                            .show()
                        return@setPositiveButton
                    }
                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        val runtime = UbuntuRuntime.getInstance(ctx)
                        val file = ClaudeBridgeManager.authorizedKeysFile(runtime)
                        file.parentFile?.mkdirs()
                        val existing = if (file.exists()) file.readText() else ""
                        val duplicate = ClaudeBridgeConfig.parseKeys(existing)
                            .any {
                                it.split(Regex("\\s+")).getOrNull(1) ==
                                    key.split(Regex("\\s+")).getOrNull(1)
                            }
                        file.writeText(ClaudeBridgeConfig.ensureKey(existing, key))
                        withContext(Dispatchers.Main) {
                            if (!isAdded) return@withContext
                            val fp = ClaudeBridgeConfig.keyFingerprint(key)
                            Toast.makeText(
                                ctx,
                                if (duplicate) "That key was already authorized"
                                else "Key added" + (fp?.let { " — $it" } ?: ""),
                                Toast.LENGTH_LONG
                            ).show()
                            // If the toggle is on and the bridge was waiting
                            // for its first key, start it now.
                            if (ClaudeBridgeManager.isEnabled(ctx)) {
                                LinuxService.start(ctx)
                                ClaudeBridgeManager.start(ctx)
                            }
                            updateClaudeBridgeSummaries()
                        }
                    }
                }
                .setNeutralButton("Cancel")
                .show()
        }

        private fun copyBridgeCommand() {
            val ctx = requireContext()
            val status = ClaudeBridgeManager.status.value
            val command = ClaudeBridgeConfig.connectCommand(status)
            val clipboard = ctx.getSystemService(
                android.content.Context.CLIPBOARD_SERVICE
            ) as android.content.ClipboardManager
            clipboard.setPrimaryClip(
                android.content.ClipData.newPlainText("Muse Bridge", command)
            )
            Toast.makeText(ctx, "Copied: $command", Toast.LENGTH_LONG).show()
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

            // Color scheme. The stock ListPreference dialog is a default
            // Android AlertDialog, so intercept the tap and show the shared
            // AnLix dialog with the current choice checked instead.
            findPreference<ListPreference>("pref_color_scheme")?.apply {
                summary = entry ?: "GitHub Dark (Default)"
                setOnPreferenceChangeListener { _, newValue ->
                    val index = findIndexOfValue(newValue.toString())
                    summary = if (index >= 0) entries[index] else newValue.toString()
                    true
                }
                setOnPreferenceClickListener { preference ->
                    val listPref = preference as ListPreference
                    CustomDialog.Builder(requireContext())
                        .setTitle(listPref.title?.toString() ?: "Color scheme")
                        .setSingleChoiceItems(
                            listPref.entries.map { it.toString() },
                            listPref.findIndexOfValue(listPref.value)
                        ) { index ->
                            val newValue = listPref.entryValues[index].toString()
                            if (listPref.callChangeListener(newValue)) {
                                listPref.value = newValue
                            }
                        }
                        .setNeutralButton("Cancel")
                        .show()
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

            findPreference<Preference>("pref_share_debug_log")?.apply {
                setOnPreferenceClickListener {
                    (activity as? SettingsActivity)?.shareDebugLog()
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

            // 2. Root mode. The check spawns `su`, so it runs on IO and only
            // the resulting summary is applied on Main.
            findPreference<SwitchPreferenceCompat>("pref_root_mode")?.apply {
                isEnabled = false
                summary = "Checking root availability…"
                lifecycleScope.launch(Dispatchers.IO) {
                    val isRooted = RootDetector.isRooted() && RootDetector.canExecuteAsRoot()
                    withContext(Dispatchers.Main) {
                        if (!isAdded) return@withContext
                        if (!isRooted) {
                            isEnabled = false
                            isChecked = false
                            summary = "Not available (Device unrooted — secure rootless PRoot mode active)"
                        } else {
                            isEnabled = true
                            summary = "Device rooted — Toggle to run chroot instead of PRoot"
                        }
                    }
                }
            }

            // 3. Auto start on boot
            findPreference<SwitchPreferenceCompat>("pref_auto_start_on_boot")?.apply {
                // Component state is the truth; the stored pref can desync
                // (app data restore, OEM component reset).
                val componentState = ctx.packageManager.getComponentEnabledSetting(
                    ComponentName(ctx, BootReceiver::class.java)
                )
                isChecked = componentState ==
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                summary = if (isChecked) {
                    "On — Ubuntu sessions restore after reboot"
                } else {
                    "Off — AnLix starts only when you open it"
                }
                setOnPreferenceChangeListener { pref, newValue ->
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
                        pref.summary = if (enable) {
                            "On — Ubuntu sessions restore after reboot"
                        } else {
                            "Off — AnLix starts only when you open it"
                        }
                        true
                    } catch (e: Exception) {
                        Toast.makeText(ctx, "Failed to update boot receiver: ${e.message}", Toast.LENGTH_SHORT).show()
                        false
                    }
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

            // Terminal tap mouse reporting (full-screen apps). Added in code
            // so the toggle ships without a preferences.xml change.
            findPreference<SwitchPreferenceCompat>("pref_bell")?.parent?.let { category ->
                if (findPreference<SwitchPreferenceCompat>("pref_terminal_mouse") == null) {
                    category.addPreference(SwitchPreferenceCompat(requireContext()).apply {
                        key = "pref_terminal_mouse"
                        title = "Terminal tap mouse reporting"
                        summary = "Send single taps as mouse clicks in full-screen " +
                            "apps (vim, htop, tmux). Long-press still selects text."
                        setDefaultValue(true)
                    })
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
            findPreference<Preference>("pref_check_updates")?.apply {
                summary = "Current version v${BuildConfig.VERSION_NAME} — " +
                    "tap to check GitHub for a newer release"
                setOnPreferenceClickListener {
                    (activity as? AppCompatActivity)?.let { UpdateUi.checkManually(it) }
                    true
                }
            }

            findPreference<Preference>("pref_version")?.apply {
                summary = "v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})"
            }

            findPreference<Preference>("pref_ubuntu_version")?.apply {
                summary = "Ubuntu 24.04 LTS (Noble Numbat) ARM64"
            }
        }

        private fun updateDynamicSummaries() {
            val ctx = context ?: return

            // Workspace location summary (getWorkspaceDir touches disk)
            findPreference<Preference>("pref_import_workspace")?.apply {
                val preference = this
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    val path = StorageHelper.getWorkspaceDir(ctx).absolutePath
                    withContext(Dispatchers.Main) {
                        if (isAdded) preference.summary = "Workspace: $path"
                    }
                }
            }

            findPreference<Preference>("pref_permissions")?.apply {
                summary = "See every permission, including hidden Special app access"
            }

            findPreference<SwitchPreferenceCompat>("pref_keep_screen_on")?.apply {
                summary = if (isChecked) {
                    "On — screen stays awake while AnLix is open (uses more battery)"
                } else {
                    "Off — screen may sleep; installs still keep it awake"
                }
                setOnPreferenceChangeListener { pref, newValue ->
                    pref.summary = if (newValue as Boolean) {
                        "On — screen stays awake while AnLix is open (uses more battery)"
                    } else {
                        "Off — screen may sleep; installs still keep it awake"
                    }
                    true
                }
            }

            findPreference<Preference>("pref_share_debug_log")?.apply {
                summary = "Share crash logs, exit reasons and recent failures " +
                    "(secrets are redacted)"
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
                    isChecked ->
                        "On — radio toggles change state instead of opening a panel"
                    else ->
                        "Off — grant is present; turn on to change radio state directly"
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
            CustomDialog.Builder(ctx)
                .setTitle("Reinstall Ubuntu 24.04?")
                .setMessage(
                    "This deletes the whole Ubuntu environment and installs it " +
                        "again from scratch.\n\n" +
                        "You will LOSE everything inside Ubuntu: your Linux home " +
                        "folder (~/, including ~/AnLix files stored inside Ubuntu), " +
                        "all installed packages and tools, and all settings.\n\n" +
                        "Only files in shared phone storage (/sdcard, including " +
                        "the shared AnLix folder there) are kept. Export or copy " +
                        "anything you need from the Linux home first."
                )
                .setPositiveButton("Reinstall", destructive = true) {
                    performReinstall()
                }
                .setNeutralButton("Cancel")
                .show()
        }

        /**
         * Deletes the rootfs tree, refusing to descend into live chroot
         * bind mounts (/proc, /sys, /dev, /sdcard inside the rootfs on
         * rooted devices): deleting through one would erase real phone
         * storage. Mounts are unmounted first when possible; if anything
         * stays mounted, or the tree does not fully delete, this throws and
         * the reinstall stops with setup state untouched.
         */
        private fun deleteTreeNoFollow(root: File) {
            if (!root.exists() &&
                !java.nio.file.Files.isSymbolicLink(root.toPath())
            ) return
            val mounts = RuntimeGuards.mountPointsUnder(
                RuntimeGuards.readProcMounts(), root.absolutePath
            )
            if (mounts.isNotEmpty()) {
                val stillMounted = RuntimeGuards.tryUnmountAll(mounts)
                if (stillMounted.isNotEmpty()) {
                    throw IllegalStateException(
                        "Ubuntu is still in use (mounted: " +
                            stillMounted.joinToString(", ") +
                            "). Close all Linux sessions, restart the phone " +
                            "if needed, then try again. Nothing was deleted."
                    )
                }
            }
            if (!RuntimeGuards.deleteTreeGuarded(root)) {
                throw IllegalStateException(
                    "Could not delete the Ubuntu files completely. " +
                        "Nothing else was changed; close all Linux sessions " +
                        "and try again."
                )
            }
        }

        private fun performReinstall() {
            val ctx = requireContext()
            Toast.makeText(ctx, "Resetting Ubuntu environment...", Toast.LENGTH_SHORT).show()

            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    // Stop service & terminate sessions
                    TerminalManager.getInstance(ctx).killAllSessions()
                    LinuxService.stop(ctx)

                    // Actually delete the rootfs, as the dialog promises.
                    // Symlinks are deleted as links, never followed, so a
                    // guest symlink to /sdcard cannot erase shared storage.
                    deleteTreeNoFollow(File(ctx.filesDir, "ubuntu-rootfs"))
                    // Reinstall scope (S5): staging/backup/shm leftovers are
                    // part of the old environment too.
                    deleteTreeNoFollow(File(ctx.filesDir, "ubuntu-rootfs.old"))
                    deleteTreeNoFollow(File(ctx.filesDir, "ubuntu-rootfs.staging"))
                    deleteTreeNoFollow(File(ctx.filesDir, "shm"))
                    File(ctx.filesDir, ".setup_complete").delete()
                    SetupRepository.reset(ctx)
                    // Installed-package cache is stale after a reinstall.
                    ctx.getSharedPreferences("packages_state_cache", Context.MODE_PRIVATE)
                        .edit().clear().apply()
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
                        Toast.makeText(
                            ctx,
                            "Reinstall stopped: ${e.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }
}
