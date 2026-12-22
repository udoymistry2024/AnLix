package com.anlix.shell.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.MenuItem
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ImageButton
import android.widget.ImageView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.ActionBarDrawerToggle
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.anlix.shell.R
import com.anlix.shell.model.PackageRepository
import com.anlix.shell.service.LinuxService
import com.anlix.shell.service.PackageInstallationManager
import com.anlix.shell.terminal.SessionSpec
import com.anlix.shell.terminal.TerminalSession
import com.anlix.shell.util.TimeFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.view.animation.DecelerateInterpolator
import java.io.File
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.LinearLayout
import android.widget.Toast

/**
 * Main activity — DrawerLayout with session sidebar + terminal.
 * Android 14/15/16 compatible:
 *  - POST_NOTIFICATIONS permission requested at runtime (Android 13+)
 *  - Battery optimization exemption request
 *  - moveTaskToBack() instead of finish() to keep sessions alive
 */
class MainActivity : AppCompatActivity() {

    private val viewModel: MainViewModel by viewModels { MainViewModel.Factory(this) }

    private lateinit var drawerLayout: DrawerLayout
    private lateinit var toolbar: Toolbar
    private lateinit var drawerToggle: ActionBarDrawerToggle

    private var linuxService: LinuxService? = null
    private var serviceConnected = false
    private var serviceBindRequested = false
    // Set when the user deliberately closes the last session, so the
    // empty-sessions fallback does not respawn "Main" during shutdown.
    @Volatile var closingLastSession = false
        private set
    private var hasCreatedInitialSession = false
    private var restoreOverlayShowing = false
    private var lastStorageAccess = false

    // Startup animated splash & loading overlay
    private var startupLoadingOverlay: View? = null
    private var pbStartupProgress: ProgressBar? = null
    private var tvStartupStatus: TextView? = null
    private var tvStartupPercent: TextView? = null
    private var ivStartupLogo: ImageView? = null
    private var logoPulseAnimator: ObjectAnimator? = null
    private var isStartupDismissed = false
    private var startupStageJob: Job? = null
    private var startupSafetyJob: Job? = null
    private var startupDismissRunnable: Runnable? = null

    // "Welcome back" restore page
    private var restoreOverlay: View? = null
    private var layoutRestoreSessions: LinearLayout? = null
    private var tvRestoreSubtitle: TextView? = null
    private var btnRestoreSessions: MaterialButton? = null
    private var pendingRestoreSpecs: List<SessionSpec>? = null

    private val appPermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            startLinuxService()
        }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            linuxService = (binder as? LinuxService.LinuxBinder)?.getService()
            serviceConnected = true
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            linuxService = null
            serviceConnected = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // Check if first-run setup is needed
        if (!isSetupComplete()) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }

        setContentView(R.layout.activity_main)
        lastStorageAccess = com.anlix.shell.util.StorageHelper.hasFullStorageAccess(this)
        setupToolbar()
        setupDrawer()
        setupSidebar()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (drawerLayout.isDrawerOpen(GravityCompat.START)) {
                    drawerLayout.closeDrawer(GravityCompat.START)
                } else {
                    // Move to background — sessions keep running
                    moveTaskToBack(true)
                }
            }
        })
        observeSessionChanges()

        startupLoadingOverlay = findViewById(R.id.startup_loading_overlay)
        pbStartupProgress = findViewById(R.id.pb_startup_progress)
        tvStartupStatus = findViewById(R.id.tv_startup_status)
        tvStartupPercent = findViewById(R.id.tv_startup_percent)
        ivStartupLogo = findViewById(R.id.iv_startup_logo)
        setupRestoreOverlay()

        // Restore previous sessions (after process death) or create the initial one
        if (viewModel.sessions.value.isEmpty()) {
            maybeRestoreOrCreateInitialSession()
        } else {
            hasCreatedInitialSession = true
            dismissStartupLoadingScreen(immediate = true)
            viewModel.activeSessionId.value?.let { sid ->
                val session = viewModel.sessions.value.find { it.id == sid }
                session?.let {
                    showTerminalFragment(it)
                    toolbar.subtitle = it.name
                }
            }
        }

        // Request notification permission and start the Linux service
        requestInitialPermissionsAndStart()

        // Daily GitHub release check; silent when offline or up to date
        UpdateUi.checkOnLaunch(this)

        // Asynchronously setup storage and command wrappers off the UI thread.
        // The browser/device-bridge observers belong to LinuxService, so the channels
        // keep answering after this Activity is gone.
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                com.anlix.shell.util.StorageHelper.setupSharedStorage(this@MainActivity)
                val runtime = com.anlix.shell.runtime.UbuntuRuntime.getInstance(this@MainActivity)
                runtime.installCommandWrappers()
                runtime.ensureSharedMemoryReady()
            } catch (e: Exception) {
                android.util.Log.w("MainActivity", "Background startup I/O: ${e.message}")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val storageNow = com.anlix.shell.util.StorageHelper.hasFullStorageAccess(this)
        if (storageNow && !lastStorageAccess) {
            applyStorageAccessChange()
            maybePromptBatteryExemption()
        }
        lastStorageAccess = storageNow

        // Refresh shared storage asynchronously
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                com.anlix.shell.util.StorageHelper.setupSharedStorage(this@MainActivity)
            } catch (ignored: Exception) {}
        }

        // Apply keep screen on preference
        try {
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
            val keepOn = prefs.getBoolean("pref_keep_screen_on", false)
            if (keepOn) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        } catch (ignored: Exception) {}
    }

    private fun requestInitialPermissionsAndStart() {
        val permissionsToRequest = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val alreadyPrompted = getSharedPreferences("anlix_prefs", Context.MODE_PRIVATE)
                .getBoolean("notification_permission_prompted", false)
            if (!alreadyPrompted &&
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                permissionsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsToRequest.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        if (permissionsToRequest.isNotEmpty()) {
            if (permissionsToRequest.contains(Manifest.permission.POST_NOTIFICATIONS)) {
                getSharedPreferences("anlix_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean("notification_permission_prompted", true)
                    .apply()
            }
            appPermissionsLauncher.launch(permissionsToRequest.toTypedArray())
        } else {
            startLinuxService()
        }
    }

    private fun startLinuxService() {
        LinuxService.start(this)
        // Track the bind request itself, not just onServiceConnected: if the
        // activity dies before the callback, the connection still must be
        // unbound or it leaks.
        serviceBindRequested = bindService(
            Intent(this, LinuxService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )
        window.decorView.post {
            if (!isFinishing && !isDestroyed) maybePromptStartupPermissions()
        }
    }

    /** Last session closed on purpose: stop the service and finish, no respawn. */
    fun closeLastSessionAndFinish() {
        closingLastSession = true
        LinuxService.stop(this)
        finishAffinity()
    }

    private fun maybePromptStartupPermissions() {
        if (isFinishing || isDestroyed) return
        if (!maybePromptFullStorageAccess()) {
            maybePromptBatteryExemption()
        }
    }

    private fun maybePromptFullStorageAccess(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val prefs = getSharedPreferences("anlix_prefs", Context.MODE_PRIVATE)
        if (com.anlix.shell.util.StorageHelper.hasFullStorageAccess(this) ||
            prefs.getBoolean(KEY_STORAGE_ACCESS_PROMPTED, false)
        ) {
            return false
        }
        prefs.edit().putBoolean(KEY_STORAGE_ACCESS_PROMPTED, true).apply()
        StorageAccessPrompt.show(
            this,
            onAllow = { com.anlix.shell.util.PermissionHelper.openAllFilesAccessSettings(this) },
            onSkip = { maybePromptBatteryExemption() }
        )
        return true
    }

    private fun maybePromptBatteryExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (com.anlix.shell.util.PermissionHelper.isBatteryOptimizationIgnored(this)) return
        val prefs = getSharedPreferences("anlix_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_BATTERY_ACCESS_PROMPTED, false)) return
        prefs.edit().putBoolean(KEY_BATTERY_ACCESS_PROMPTED, true).apply()

        CustomDialog.Builder(this)
            .setIcon(
                R.drawable.ic_battery_heart,
                ContextCompat.getColor(this, R.color.accent_green)
            )
            .setTitle("Keep Linux running in the background")
            .setMessage(
                "Android may pause AnLix to save battery, which stops downloads, servers " +
                    "and long-running commands when the screen is off. Allow AnLix to run " +
                    "without battery restrictions so your Linux workspace stays available."
            )
            .setNegativeButton("Later")
            .setPositiveButton("Allow") {
                com.anlix.shell.util.PermissionHelper.requestIgnoreBatteryOptimizations(this)
            }
            .show()
    }

    /**
     * A brand-new all-files grant is not visible to already-running PRoot
     * processes. Recreate the shells so every /sdcard bind picks it up, and if
     * the OEM only exposes the storage to a fresh app process, relaunch once.
     */
    private fun applyStorageAccessChange() {
        val prefs = getSharedPreferences("anlix_prefs", Context.MODE_PRIVATE)
        lifecycleScope.launch {
            val readable = withContext(Dispatchers.IO) {
                runCatching {
                    com.anlix.shell.util.StorageHelper.setupSharedStorage(this@MainActivity)
                }
                com.anlix.shell.util.StorageHelper.isSharedStorageReadable(this@MainActivity)
            }

            if (readable) {
                prefs.edit().remove(KEY_STORAGE_RESTART_ATTEMPTED).apply()
                val restarted = withContext(Dispatchers.IO) {
                    viewModel.restartSessionsForStorageChange()
                }
                Toast.makeText(
                    this@MainActivity,
                    if (restarted > 0) {
                        "Phone storage is connected. Terminal sessions restarted."
                    } else {
                        "Phone storage is connected. New sessions can browse /sdcard."
                    },
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }

            if (prefs.getBoolean(KEY_STORAGE_RESTART_ATTEMPTED, false)) {
                Toast.makeText(
                    this@MainActivity,
                    "Storage access granted. Open a new terminal session to use it.",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }

            prefs.edit().putBoolean(KEY_STORAGE_RESTART_ATTEMPTED, true).apply()
            Toast.makeText(
                this@MainActivity,
                "Applying storage access — AnLix will reopen in a moment.",
                Toast.LENGTH_SHORT
            ).show()
            kotlinx.coroutines.delay(700)
            com.anlix.shell.util.AppRestarter.restart(this@MainActivity)
        }
    }

    // =========================================================================
    // Session restore
    // =========================================================================

    private fun maybeRestoreOrCreateInitialSession() {
        if (viewModel.isRestoringSessions) {
            // The service survived a START_STICKY restart and is already
            // recreating sessions — wait for it instead of racing it.
            setupStartupLoadingScreen()
            lifecycleScope.launch {
                kotlinx.coroutines.withTimeoutOrNull(20000L) {
                    viewModel.sessions.filter { it.isNotEmpty() }.first()
                }
                if (viewModel.sessions.value.isNotEmpty()) {
                    hasCreatedInitialSession = true
                    dismissStartupLoadingScreen()
                } else {
                    val saved = com.anlix.shell.terminal.SessionRepository.load(this@MainActivity)
                    if (saved.isNotEmpty()) showRestoreSessionsPrompt(saved) else createInitialSession()
                }
            }
            return
        }

        val saved = com.anlix.shell.terminal.SessionRepository.load(this)
        if (saved.isNotEmpty()) {
            showRestoreSessionsPrompt(saved)
        } else {
            createInitialSession()
        }
    }

    private fun setupRestoreOverlay() {
        restoreOverlay = findViewById(R.id.restore_sessions_overlay)
        layoutRestoreSessions = findViewById(R.id.layout_restore_sessions)
        tvRestoreSubtitle = findViewById(R.id.tv_restore_subtitle)
        btnRestoreSessions = findViewById(R.id.btn_restore_sessions)
        btnRestoreSessions?.setOnClickListener { onRestoreConfirmed() }
        findViewById<View?>(R.id.btn_start_fresh)?.setOnClickListener { onStartFresh() }

        restoreOverlay?.let { overlay ->
            ViewCompat.setOnApplyWindowInsetsListener(overlay) { v, insets ->
                val bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
                insets
            }
        }
    }

    private fun showRestoreSessionsPrompt(saved: List<SessionSpec>) {
        val overlay = restoreOverlay ?: run {
            // Without the page there is nobody to ask — restore rather than strand
            // the user on the splash with no sessions.
            restoreSessionsNow(saved)
            return
        }
        pendingRestoreSpecs = saved
        restoreOverlayShowing = true

        tvRestoreSubtitle?.text = if (saved.size == 1) {
            "1 shell was running when AnLix last exited."
        } else {
            "${saved.size} shells were running when AnLix last exited."
        }
        btnRestoreSessions?.text = if (saved.size == 1) {
            "Restore 1 session"
        } else {
            "Restore ${saved.size} sessions"
        }

        val rows = layoutRestoreSessions
        rows?.removeAllViews()
        saved.forEach { spec ->
            val row = layoutInflater.inflate(R.layout.item_restore_session, rows, false)
            row.findViewById<TextView>(R.id.tv_restore_name).text = spec.name
            row.findViewById<TextView>(R.id.tv_restore_detail).text =
                "${spec.workingDir ?: "/home/ubuntu"} · ${TimeFormat.relativeTime(spec.createdAt)}"
            rows?.addView(row)
        }

        overlay.animate().cancel()
        overlay.visibility = View.VISIBLE
        overlay.alpha = 0f
        overlay.bringToFront()
        overlay.post { overlay.animate().alpha(1f).setDuration(220L).start() }
    }

    private fun hideRestoreOverlay() {
        restoreOverlayShowing = false
        pendingRestoreSpecs = null
        val overlay = restoreOverlay ?: return
        overlay.animate().cancel()
        overlay.animate()
            .alpha(0f)
            .setDuration(160L)
            .withEndAction { overlay.visibility = View.GONE }
            .start()
    }

    private fun onRestoreConfirmed() {
        val saved = pendingRestoreSpecs ?: return
        // The boot overlay is opaque and sits below this one, so the cross-fade
        // covers the handover instead of exposing the empty terminal behind it.
        hideRestoreOverlay()
        restoreSessionsNow(saved)
    }

    private fun onStartFresh() {
        hideRestoreOverlay()
        com.anlix.shell.terminal.SessionRepository.clear(this)
        createInitialSession()
    }

    private fun restoreSessionsNow(saved: List<SessionSpec>) {
        setupStartupLoadingScreen()
        lifecycleScope.launch {
            try {
                viewModel.restoreSessionsAsync(saved)
            } catch (e: Exception) {
                android.util.Log.e("MainActivity", "Session restore failed: ${e.message}", e)
            } finally {
                hasCreatedInitialSession = true
                if (viewModel.sessions.value.isEmpty()) {
                    viewModel.createSessionAsync("Main")
                }
                dismissStartupLoadingScreen()
            }
        }
    }

    private fun createInitialSession() {
        setupStartupLoadingScreen()
        lifecycleScope.launch {
            try {
                val session = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                    viewModel.createSessionAsync("Main")
                } ?: run {
                    android.util.Log.e("MainActivity", "Initial session creation timed out, attempting retry")
                    if (viewModel.sessions.value.isEmpty()) {
                        viewModel.createSessionAsync("Main")
                    } else null
                }

                if (session != null) {
                    // Check if buffer already has content or prompt
                    val proc = viewModel.getSessionProcess(session.id)
                    val isAlreadyReady = proc?.terminalBuffer?.let { buf ->
                        buf.hasPromptOrBanner() || buf.hasAnyVisibleContent()
                    } ?: false

                    if (!isAlreadyReady) {
                        // Await prompt or welcome banner with safety timeout (7.5 seconds)
                        kotlinx.coroutines.withTimeoutOrNull(7500L) {
                            viewModel.sessionReadyFlow.filter { it == session.id }.first()
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("MainActivity", "Failed to create or await initial session: ${e.message}", e)
            } finally {
                hasCreatedInitialSession = true
                dismissStartupLoadingScreen()
            }
        }
    }

    private fun isSetupComplete(): Boolean {
        val runtime = com.anlix.shell.runtime.UbuntuRuntime.getInstance(this)
        return com.anlix.shell.runtime.SetupRepository
            .reconcileComplete(this, runtime.isReady())
    }

    private fun setupToolbar() {
        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.apply {
            title = "AnLix"
            setDisplayHomeAsUpEnabled(true)
        }

        // Avoid camera notch and status bar overlapping toolbar content
        ViewCompat.setOnApplyWindowInsetsListener(toolbar) { v, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePadding(
                top = insets.top,
                left = insets.left,
                right = insets.right
            )
            windowInsets
        }
    }

    private fun setupDrawer() {
        drawerLayout = findViewById(R.id.drawer_layout)
        drawerToggle = ActionBarDrawerToggle(
            this, drawerLayout, toolbar,
            R.string.drawer_open, R.string.drawer_close
        )
        drawerLayout.addDrawerListener(drawerToggle)
        drawerToggle.syncState()
    }

    private fun setupSidebar() {
        if (supportFragmentManager.findFragmentById(R.id.fragment_sidebar) == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.fragment_sidebar, SessionSidebarFragment())
                .commit()
        }
    }

    private fun observeSessionChanges() {
        lifecycleScope.launch {
            viewModel.activeSessionId.collectLatest { sessionId ->
                if (sessionId != null) {
                    val session = viewModel.sessions.value.find { it.id == sessionId }
                    session?.let {
                        showTerminalFragment(it)
                        toolbar.subtitle = it.name
                    }
                } else if (hasCreatedInitialSession && !restoreOverlayShowing &&
                    !closingLastSession && !isFinishing && !isDestroyed &&
                    !viewModel.isRestoringSessions &&
                    viewModel.sessions.value.isEmpty()
                ) {
                    // Fallback: If sessions list becomes empty while activity remains active, spawn a fresh session
                    viewModel.createSessionAsync("Main")
                }
            }
        }
    }

    internal fun showTerminalFragment(session: TerminalSession) {
        toolbar.subtitle = session.name
        // Note: Do not dismiss startup overlay here — it is dismissed once the shell prompt is rendered
        val current = supportFragmentManager.findFragmentById(R.id.fragment_terminal)
        if (current is TerminalFragment) {
            current.switchToSession(session.id)
            return
        }

        val fragment = TerminalFragment.newInstance(session.id)
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragment_terminal, fragment, "terminal_${session.id}")
            .commitAllowingStateLoss()
    }

    private fun setupStartupLoadingScreen() {
        // A second boot cycle (restore page -> restoreSessionsNow) reuses this overlay,
        // so the dismissed latch and any in-flight timers must be cleared first.
        isStartupDismissed = false
        startupStageJob?.cancel()
        startupSafetyJob?.cancel()
        startupDismissRunnable?.let { startupLoadingOverlay?.removeCallbacks(it) }
        startupDismissRunnable = null
        logoPulseAnimator?.cancel()
        logoPulseAnimator = null

        startupLoadingOverlay?.let {
            it.animate().cancel()
            it.visibility = View.VISIBLE
            it.alpha = 1.0f
        }

        // 1. Logo breathing / pulsing animation
        ivStartupLogo?.let { logo ->
            val scaleX = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.94f, 1.05f)
            val scaleY = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.94f, 1.05f)
            logoPulseAnimator = ObjectAnimator.ofPropertyValuesHolder(logo, scaleX, scaleY).apply {
                duration = 1100
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
                start()
            }
        }

        // 2. Simulated smooth progression through realistic boot stages
        startupStageJob = lifecycleScope.launch {
            val stages = listOf(
                15 to "Connecting to Linux service...",
                35 to "Initializing PRoot userland...",
                55 to "Mounting storage & filesystems...",
                72 to "Starting Ubuntu login shell...",
                85 to "Activating Conda environment...",
                92 to "Rendering terminal console..."
            )
            val delays = listOf(200L, 400L, 500L, 600L, 700L, 600L)
            for (i in stages.indices) {
                if (isStartupDismissed) break
                renderStartupStage(stages[i].first, stages[i].second)
                kotlinx.coroutines.delay(delays[i])
            }
        }

        // 3. Fallback safety timer: Ensure overlay never hangs if PRoot takes > 8.0s
        startupSafetyJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(8000)
            if (!isStartupDismissed) {
                dismissStartupLoadingScreen(immediate = false)
            }
        }
    }

    /** Single writer for the progress bar + status line, so the percent never drifts. */
    private fun renderStartupStage(pct: Int, label: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            pbStartupProgress?.setProgress(pct, true)
        } else {
            pbStartupProgress?.progress = pct
        }
        tvStartupStatus?.text = label
        tvStartupPercent?.text = "$pct%"
    }

    private fun dismissStartupLoadingScreen(immediate: Boolean = false) {
        if (isStartupDismissed) return
        isStartupDismissed = true

        val overlay = startupLoadingOverlay ?: return
        logoPulseAnimator?.cancel()
        logoPulseAnimator = null
        startupStageJob?.cancel()
        startupStageJob = null
        startupSafetyJob?.cancel()
        startupSafetyJob = null

        if (immediate) {
            overlay.visibility = View.GONE
            return
        }

        // Complete progress to 100% and show Ready before smooth fade out
        renderStartupStage(100, "Ready")

        val dismissRunnable = Runnable {
            if (!isStartupDismissed) return@Runnable
            overlay.animate()
                .alpha(0f)
                .setDuration(320)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    // A newer cycle may have re-shown the overlay while this faded.
                    if (isStartupDismissed) overlay.visibility = View.GONE
                }
                .start()
        }
        startupDismissRunnable = dismissRunnable
        overlay.postDelayed(dismissRunnable, 150)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (drawerToggle.onOptionsItemSelected(item)) return true
        return when (item.itemId) {
            R.id.action_open_browser -> {
                openDevBrowser()
                true
            }
            R.id.action_new_session -> {
                lifecycleScope.launch {
                    val session = viewModel.createSessionAsync()
                    showTerminalFragment(session)
                    closeDrawer()
                }
                true
            }
            R.id.action_overflow -> {
                val anchor = toolbar.findViewById<View>(R.id.action_overflow)
                    ?: findViewById<View>(R.id.action_overflow)
                    ?: toolbar
                showCustomMenu(anchor)
                true
            }
            // Overflow items are handled via custom menu — intercepted here as fallback
            R.id.action_desktop_mode -> { launchDesktopMode(); true }
            R.id.action_code_ide    -> { openCodeIde(); true }
            R.id.action_files       -> { openFiles(); true }
            R.id.action_libraries   -> { openLibraries(); true }
            R.id.action_settings    -> { openSettings(); true }
            android.R.id.home       -> {
                // Home icon → open / close the navigation drawer
                if (drawerLayout.isDrawerOpen(GravityCompat.START)) {
                    drawerLayout.closeDrawer(GravityCompat.START)
                } else {
                    drawerLayout.openDrawer(GravityCompat.START)
                }
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    /** Shows the custom dark-themed anchored popup menu replacing the Android overflow popup. */
    private fun showCustomMenu(anchor: View? = null) {
        val targetAnchor = anchor
            ?: toolbar.findViewById<View>(R.id.action_overflow)
            ?: findViewById<View>(R.id.action_overflow)
            ?: toolbar
        // Desktop is an optional package download, not bundled: the menu
        // entry exists only after it is installed from Libraries & Packages.
        // The menu is rebuilt on every open, so installing the package makes
        // the entry appear without an app restart.
        val desktopInstalled = com.anlix.shell.runtime.UbuntuRuntime
            .getInstance(this).isDesktopInstalled()
        val items = mutableListOf<MenuHelper.Item>()
        if (DesktopMenuPolicy.shouldShowDesktopMenuItem(desktopInstalled)) {
            items += MenuHelper.Item.Action(
                icon = R.drawable.ic_desktop,
                title = "Desktop Mode"
            ) { launchDesktopMode() }
        }
        items += listOf(
                MenuHelper.Item.Action(
                    icon = R.drawable.ic_code,
                    title = "Code IDE"
                ) { openCodeIde() },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_files,
                    title = "Files"
                ) { openFiles() },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_library,
                    title = "Libraries & Packages"
                ) { openLibraries() },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_shield_check,
                    title = "Permissions & access"
                ) { openPermissions() },

                MenuHelper.Item.Divider,

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_settings,
                    title = "Settings"
                ) { openSettings() }
        )
        MenuHelper.show(
            context = this,
            anchor = targetAnchor,
            title = "Options",
            items = items
        )
    }

    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        // Inflate only the always-visible toolbar action items (Browser + New Session).
        // The overflow (three-dot) menu is replaced by our custom BottomSheet.
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    fun closeDrawer() = drawerLayout.closeDrawer(GravityCompat.START)
    fun openFiles() = startActivity(Intent(this, FileManagerActivity::class.java))
    fun openLibraries() = startActivity(Intent(this, LibrariesActivity::class.java))
    fun openSettings() = startActivity(Intent(this, SettingsActivity::class.java))
    fun openPermissions() = startActivity(Intent(this, PermissionsActivity::class.java))
    fun openCodeIde() {
        val intent = Intent(this, CodeIdeActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        startActivity(intent)
    }

    fun openDevBrowser(url: String? = null) {
        DevBrowserActivity.openUrl(this, url)
    }

    private fun launchDesktopMode() {
        val runtime = com.anlix.shell.runtime.UbuntuRuntime.getInstance(this)
        if (runtime.isDesktopInstalled()) {
            startActivity(Intent(this, DesktopActivity::class.java))
        } else {
            showInstallDesktopPrompt()
        }
    }

    private fun showInstallDesktopPrompt() {
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_desktop, ContextCompat.getColor(this, R.color.accent_green))
            .setTitle("Reinstall Desktop Mode?")
            .setMessage("Desktop Mode is currently not installed. Would you like to reinstall and launch the XFCE4 desktop environment now?")
            .setNeutralButton("Cancel")
            .setNegativeButton("Libraries & Packages") { openLibraries() }
            .setPositiveButton("Reinstall & Launch") { startDesktopInstallation() }
            .show()
    }

    private fun startDesktopInstallation() {
        val runtime = com.anlix.shell.runtime.UbuntuRuntime.getInstance(this)
        val pkg = PackageRepository.getCuratedPackages()
            .firstOrNull { it.id == "xfce4-desktop" }
        if (pkg == null) {
            Toast.makeText(this, "Desktop package not found in the catalogue.",
                Toast.LENGTH_LONG).show()
            return
        }
        if (runtime.isDesktopInstalled()) {
            startActivity(Intent(this, DesktopActivity::class.java))
            return
        }

        val manager = PackageInstallationManager.getInstance(this)
        if (manager.isUninstallRunning) {
            Toast.makeText(this, "Please wait until the current uninstall finishes.",
                Toast.LENGTH_LONG).show()
            return
        }

        val progressLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val progressBar = ProgressBar(this).apply { isIndeterminate = true }
        val statusTv = TextView(this).apply {
            text = "Starting package installation (takes 1-3 mins)..."
            setTextColor(android.graphics.Color.parseColor("#C9D1D9"))
            setPadding(0, (14 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        progressLayout.addView(progressBar)
        progressLayout.addView(statusTv)

        val dialog = CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_desktop, ContextCompat.getColor(this, R.color.accent_green))
            .setTitle("Installing XFCE4 & TigerVNC")
            .setMessage("Downloading and setting up graphical desktop packages...")
            .setView(progressLayout)
            .setCancelable(false)
            .show()

        // Go through PackageInstallationManager's queue like every other
        // install: running apt directly here raced the queue's dpkg lock.
        // Observe the snapshot (current state only) rather than progressEvents,
        // whose replay could deliver a previous attempt's terminal event.
        val installRequestedAt = System.currentTimeMillis()
        var finished = false
        lifecycleScope.launch {
            manager.queueSnapshot.collect { snapshot ->
                if (finished) return@collect
                val active = listOfNotNull(snapshot.running, snapshot.uninstalling)
                    .firstOrNull { it.packageId == pkg.id }
                    ?: snapshot.queued.firstOrNull { it.packageId == pkg.id }
                if (active != null) {
                    statusTv.text = active.stage.ifBlank { statusTv.text }
                    return@collect
                }
                val outcome = snapshot.history.firstOrNull {
                    it.packageId == pkg.id &&
                        it.operation ==
                            PackageInstallationManager.InstallOperation.INSTALL &&
                        (it.finishedAt ?: 0L) >= installRequestedAt - 1000L
                } ?: return@collect
                finished = true
                dialog.dismiss()
                if (isFinishing || isDestroyed) return@collect
                val success = outcome.phase ==
                    PackageInstallationManager.InstallPhase.DONE &&
                    runtime.isDesktopInstalled()
                if (success) {
                    withContext(Dispatchers.IO) { runtime.installCommandWrappers() }
                    if (isFinishing || isDestroyed) return@collect
                    Toast.makeText(this@MainActivity,
                        "Desktop Installed Successfully!", Toast.LENGTH_SHORT).show()
                    startActivity(Intent(this@MainActivity, DesktopActivity::class.java))
                } else {
                    CustomDialog.Builder(this@MainActivity)
                        .setIcon(R.drawable.ic_shield_check,
                            ContextCompat.getColor(this@MainActivity, R.color.accent_red))
                        .setTitle("Installation Incomplete")
                        .setMessage("Installation did not complete. Please check your " +
                            "internet connection or try installing via 'Libraries & Packages'.")
                        .setPositiveButton("Open Store") { openLibraries() }
                        .setNeutralButton("Dismiss")
                        .show()
                }
            }
        }
        manager.enqueueInstall(
            pkg,
            onQueued = { pos ->
                statusTv.text = "Queued behind another install (position #$pos)..."
            }
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        logoPulseAnimator?.cancel()
        logoPulseAnimator = null
        startupDismissRunnable?.let { startupLoadingOverlay?.removeCallbacks(it) }
        startupDismissRunnable = null
        startupStageJob?.cancel()
        startupSafetyJob?.cancel()
        if (serviceBindRequested) {
            serviceBindRequested = false
            try { unbindService(serviceConnection) } catch (e: Exception) { /* ignore */ }
        }
        // DO NOT stop LinuxService — Ubuntu sessions keep running
    }

    private companion object {
        const val KEY_STORAGE_ACCESS_PROMPTED = "storage_access_prompted"
        const val KEY_BATTERY_ACCESS_PROMPTED = "battery_exemption_prompted"
        const val KEY_STORAGE_RESTART_ATTEMPTED = "storage_restart_attempted"
    }
}
