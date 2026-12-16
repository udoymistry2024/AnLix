package com.mobilelinux.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import androidx.activity.result.contract.ActivityResultContracts
import com.mobilelinux.ide.extension.ExtensionJsBridge
import com.mobilelinux.ide.extension.ExtensionManager
import com.mobilelinux.ide.extension.ExtensionsAdapter
import com.mobilelinux.ide.extension.InstalledExtension
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mobilelinux.R
import com.mobilelinux.ide.*
import com.mobilelinux.runtime.UbuntuRuntime
import com.mobilelinux.service.LinuxService
import com.mobilelinux.terminal.SpecialKey
import com.mobilelinux.terminal.TerminalBuffer
import com.mobilelinux.terminal.TerminalManager
import com.mobilelinux.terminal.TerminalView
import com.mobilelinux.util.StorageHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Native Mobile Code IDE Activity.
 * Features an Acode-inspired touch UI, interactive multi-level directory picker,
 * and a genuine embedded Linux Terminal (bash in PRoot) like VS Code.
 */
class CodeIdeActivity : AppCompatActivity() {

    private val TAG = "CodeIdeActivity"

    companion object {
        private const val KEY_IDE_WELCOME_SHOWN = "initial_welcome_shown"
        private const val KEY_SAVED_OPEN_TABS = "saved_open_tabs"
        private const val KEY_ACTIVE_TAB_PATH = "saved_active_tab_path"
        private const val DRAFT_DEBOUNCE_MS = 1500L
    }

    // UI Components
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var editorWebView: WebView
    private lateinit var tvActiveFilename: TextView
    private lateinit var btnToggleTerminal: ImageView
    private lateinit var btnSaveFile: ImageView
    private lateinit var btnRunCode: MaterialButton
    private lateinit var btnUndo: ImageView
    private lateinit var btnRedo: ImageView
    private lateinit var btnIdeOverflow: ImageView
    private lateinit var btnToggleDrawer: ImageView
    private lateinit var layoutEmptyWelcome: View
    private lateinit var rvIdeTabs: RecyclerView
    private lateinit var btnNewScratchTab: ImageView
    private lateinit var extraKeysContainer: View
    private lateinit var extraKeysView: ExtraKeysView

    private var isEditorCtrlActive = false
    private var isEditorAltActive = false
    private var isEditorShiftActive = false
    private var activeFocusTarget: FocusTarget = FocusTarget.EDITOR

    private enum class FocusTarget {
        EDITOR,
        TERMINAL
    }

    private lateinit var layoutTabsBar: View
    private lateinit var layoutExecutionPanel: View
    private lateinit var layoutConsoleHeader: View
    private lateinit var layoutConsoleBody: View
    private lateinit var tvConsoleStatus: TextView
    private lateinit var ideTerminalView: TerminalView
    private lateinit var btnStopExecution: ImageView
    private lateinit var btnClearConsole: ImageView
    private lateinit var btnCloseConsole: ImageView
    private lateinit var btnToggleConsole: ImageView

    // Dynamic sizing & keyboard state tracking
    private var userConsoleHeight: Int = -1
    private var lastKeyboardVisible: Boolean = false
    private var lastImeBottom: Int = 0
    private var lastStatusBarTop: Int = 0

    // Drawer Project & File Explorer UI
    private lateinit var rvFileTree: RecyclerView
    private lateinit var tvProjectFolderName: TextView
    private lateinit var tvProjectFolderPath: TextView
    private lateinit var btnDrawerOpenFolder: ImageView
    private lateinit var btnDrawerNavigateUp: ImageView
    private lateinit var btnSwitchRoot: TextView
    private lateinit var btnDrawerNewFile: ImageView
    private lateinit var btnDrawerNewFolder: ImageView
    private lateinit var btnDrawerRefresh: ImageView

    // Data & Adapters
    private val openTabs = mutableListOf<IdeTab>()
    private var activeTabIndex = -1
    private lateinit var tabsAdapter: IdeTabsAdapter
    private lateinit var fileTreeAdapter: FileTreeAdapter
    private lateinit var codeRunner: CodeRunner

    private var currentRootDir: File? = null
    private var isEditorReady = false
    private var pendingFileToOpen: File? = null
    private var tabSwitchInProgress = false
    private var draftCaptureJob: Job? = null
    private var currentFontSize = 14
    private var isWordWrap = false

    // Real Linux Terminal Service & Multi-Terminal Sessions
    private val terminalManager: TerminalManager by lazy { TerminalManager.getInstance(applicationContext) }
    private var linuxService: LinuxService? = null
    private var isServiceBound = false
    private val ideTabs = mutableListOf<IdeTerminalTabItem>()
    private var activeIdeSessionId: String? = null
    private lateinit var rvTerminalTabs: RecyclerView
    private lateinit var btnNewTerminalTab: ImageView
    private lateinit var terminalTabAdapter: IdeTerminalTabAdapter
    private var isTerminalAttached = false
    private var isDraggingConsole = false
    // Extension Subsystem
    private val extensionManager by lazy { ExtensionManager.getInstance(this) }
    private val loadedExtensionIds = mutableSetOf<String>()
    private var extensionBridge: ExtensionJsBridge? = null
    private var isCustomEditorActive = false
    private var currentCustomEditorName = ""

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            linuxService = (binder as? LinuxService.LinuxBinder)?.getService()
            isServiceBound = true
            attachOrCreateIdeTerminalSession()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            linuxService = null
            isServiceBound = false
            isTerminalAttached = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setContentView(R.layout.activity_code_ide)

        codeRunner = CodeRunner(this)
        initViews()
        setupEdgeToEdgeInsets()
        setupProjectDirectory()
        setupTabs()
        setupFileExplorer()
        setupExtraKeys()
        setupTerminalPanel()
        setupWebView()

        // Intercept system back button / gestures - only allow exiting via 3-dot menu -> Exit IDE
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackPressed()
            }
        })

        // Bind LinuxService to power the embedded TerminalView
        bindLinuxService()

        // Restore last session tabs or show welcome/clean workspace
        restoreOrInitIdeSession()
    }

    private fun initViews() {
        drawerLayout = findViewById(R.id.drawer_layout)
        editorWebView = findViewById(R.id.editor_webview)
        tvActiveFilename = findViewById(R.id.tv_active_filename)
        btnToggleTerminal = findViewById(R.id.btn_toggle_terminal)
        btnSaveFile = findViewById(R.id.btn_save_file)
        btnRunCode = findViewById(R.id.btn_run_code)
        btnUndo = findViewById(R.id.btn_undo)
        btnRedo = findViewById(R.id.btn_redo)
        btnIdeOverflow = findViewById(R.id.btn_ide_overflow)
        btnToggleDrawer = findViewById(R.id.btn_toggle_drawer)
        layoutEmptyWelcome = findViewById(R.id.layout_empty_welcome)
        layoutTabsBar = findViewById(R.id.layout_tabs_bar)
        rvIdeTabs = findViewById(R.id.rv_ide_tabs)
        btnNewScratchTab = findViewById(R.id.btn_new_scratch_tab)
        extraKeysContainer = findViewById(R.id.extra_keys_container)
        extraKeysView = findViewById(R.id.extra_keys_view)

        layoutExecutionPanel = findViewById(R.id.layout_execution_panel)
        layoutConsoleHeader = findViewById(R.id.layout_console_header)
        layoutConsoleBody = findViewById(R.id.layout_console_body)
        tvConsoleStatus = findViewById(R.id.tv_console_status)
        ideTerminalView = findViewById(R.id.ide_terminal_view)
        btnStopExecution = findViewById(R.id.btn_stop_execution)
        btnClearConsole = findViewById(R.id.btn_clear_console)
        btnCloseConsole = findViewById(R.id.btn_close_console)
        btnToggleConsole = findViewById(R.id.btn_toggle_console)
        rvTerminalTabs = findViewById(R.id.rv_terminal_tabs)
        btnNewTerminalTab = findViewById(R.id.btn_new_terminal_tab)

        terminalTabAdapter = IdeTerminalTabAdapter(
            onTabClick = { item ->
                switchToIdeSession(item.sessionId)
            },
            onTabClose = { item ->
                closeIdeSession(item)
            },
            onTabLongClick = { item ->
                showRenameTerminalDialog(item)
            }
        )
        rvTerminalTabs.adapter = terminalTabAdapter

        btnNewTerminalTab.setOnClickListener {
            createNewIdeTerminalSession()
        }

        rvFileTree = findViewById(R.id.rv_file_tree)
        tvProjectFolderName = findViewById(R.id.tv_project_folder_name)
        tvProjectFolderPath = findViewById(R.id.tv_project_folder_path)
        btnDrawerOpenFolder = findViewById(R.id.btn_drawer_open_folder)
        btnDrawerNavigateUp = findViewById(R.id.btn_drawer_navigate_up)
        btnSwitchRoot = findViewById(R.id.btn_switch_root)
        btnDrawerNewFile = findViewById(R.id.btn_drawer_new_file)
        btnDrawerNewFolder = findViewById(R.id.btn_drawer_new_folder)
        btnDrawerRefresh = findViewById(R.id.btn_drawer_refresh)

        btnToggleDrawer.setOnClickListener {
            if (drawerLayout.isDrawerOpen(GravityCompat.START)) {
                drawerLayout.closeDrawer(GravityCompat.START)
            } else {
                drawerLayout.openDrawer(GravityCompat.START)
            }
        }

        // Quick Terminal Toggle in Toolbar
        btnToggleTerminal.setOnClickListener {
            toggleConsole()
        }

        btnSaveFile.setOnClickListener { saveCurrentFile() }
        btnRunCode.setOnClickListener { runActiveScript() }
        btnRunCode.setOnLongClickListener {
            showCustomRunDialog()
            true
        }
        btnUndo.isEnabled = false
        btnUndo.alpha = 0.35f
        btnRedo.isEnabled = false
        btnRedo.alpha = 0.35f
        btnUndo.setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
            editorWebView.evaluateJavascript("window.editorUndo();", null)
        }
        btnRedo.setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
            editorWebView.evaluateJavascript("window.editorRedo();", null)
        }
        btnIdeOverflow.setOnClickListener { showOverflowMenu(it) }

        findViewById<View>(R.id.btn_empty_open_files).setOnClickListener {
            drawerLayout.openDrawer(GravityCompat.START)
        }

        btnNewScratchTab.setOnClickListener {
            showNewFileDialog(currentRootDir ?: getDefaultLinuxHome())
        }

        // Open Folder Action -> Launches Interactive Directory Browser
        btnDrawerOpenFolder.setOnClickListener {
            showFolderPickerDialog(currentRootDir)
        }

        btnSwitchRoot.setOnClickListener {
            showFolderPickerDialog(currentRootDir)
        }

        btnDrawerNavigateUp.setOnClickListener {
            navigateUpToParentDirectory()
        }
    }

    private fun setupEdgeToEdgeInsets() {
        // Toolbar padding to prevent status bar / camera notch overlap
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.ide_toolbar)) { v, insets ->
            val statusBars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePadding(
                top = statusBars.top,
                left = statusBars.left,
                right = statusBars.right
            )
            insets
        }

        // Drawer header padding
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.drawer_header_container)) { v, insets ->
            val statusBars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePadding(top = statusBars.top)
            insets
        }

        // Lift extra keys bar & terminal above virtual keyboard and gesture nav
        ViewCompat.setOnApplyWindowInsetsListener(extraKeysContainer) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val statusBars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                WindowInsetsCompat.Type.displayCutout()
            )
            val isKeyboardVisible = ime.bottom > 0
            val bottomPadding = if (isKeyboardVisible) ime.bottom else navBars.bottom
            v.updatePadding(bottom = bottomPadding)

            adjustConsoleHeightForKeyboard(isKeyboardVisible, ime.bottom, statusBars.top)

            insets
        }
    }

    private fun calculateMaxAvailableConsoleHeight(imeBottom: Int, statusBarTop: Int): Int {
        val density = resources.displayMetrics.density
        val minTerminalHeight = (80 * density).toInt()
        val rootHeight = drawerLayout.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val toolbarHeight = findViewById<View>(R.id.ide_toolbar).height.takeIf { it > 0 } ?: (52 * density).toInt()
        val tabsHeight = if (layoutTabsBar.visibility == View.VISIBLE) {
            layoutTabsBar.height.takeIf { it > 0 } ?: (38 * density).toInt()
        } else {
            0
        }
        val consoleHeaderHeight = layoutConsoleHeader.height.takeIf { it > 0 } ?: (42 * density).toInt()
        val extraKeysHeight = extraKeysView.height.takeIf { it > 0 } ?: (78 * density).toInt()
        val dividerHeight = (4 * density).toInt()

        val fixedOverhead = statusBarTop + toolbarHeight + tabsHeight + consoleHeaderHeight + extraKeysHeight + dividerHeight + imeBottom
        // Leave at least 30dp for code editor visibility if possible
        val maxAllowed = rootHeight - fixedOverhead - (30 * density).toInt()
        return maxAllowed.coerceAtLeast(minTerminalHeight)
    }

    private fun adjustConsoleHeightForKeyboard(isKeyboardVisible: Boolean, imeBottom: Int, statusBarTop: Int) {
        lastKeyboardVisible = isKeyboardVisible
        lastImeBottom = imeBottom
        lastStatusBarTop = statusBarTop

        if (layoutConsoleBody.visibility != View.VISIBLE) return
        if (isDraggingConsole) return

        val density = resources.displayMetrics.density
        val minTerminalHeight = (80 * density).toInt()

        if (isKeyboardVisible) {
            val maxAvailableConsoleHeight = calculateMaxAvailableConsoleHeight(imeBottom, statusBarTop)
            val preferredHeight = if (userConsoleHeight > 0) userConsoleHeight else (220 * density).toInt()

            val targetHeight = if (activeFocusTarget == FocusTarget.TERMINAL) {
                minOf(preferredHeight, maxAvailableConsoleHeight)
            } else {
                // If user is editing code in editorWebView, keep console at minimum so editor has space
                minOf(minTerminalHeight, maxAvailableConsoleHeight / 2)
            }

            val params = layoutConsoleBody.layoutParams
            if (params.height != targetHeight) {
                params.height = targetHeight
                layoutConsoleBody.layoutParams = params
            }
            ideTerminalView.post {
                ideTerminalView.scrollToBottom()
            }
        } else {
            // Restore user's preferred height when keyboard closes
            if (userConsoleHeight > 0) {
                val params = layoutConsoleBody.layoutParams
                if (params.height != userConsoleHeight) {
                    params.height = userConsoleHeight
                    layoutConsoleBody.layoutParams = params
                }
            }
        }
    }

    private fun bindLinuxService() {
        LinuxService.start(this)
        bindService(
            Intent(this, LinuxService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )
    }

    private fun attachOrCreateIdeTerminalSession() {
        val tm = terminalManager
        if (isTerminalAttached && activeIdeSessionId != null) {
            val sessionProcess = tm.getSessionProcess(activeIdeSessionId!!)
            if (sessionProcess != null && sessionProcess.isAlive) {
                return
            }
        }

        // Restore any existing IDE terminal sessions from TerminalManager if available
        if (ideTabs.isEmpty()) {
            val existingSessions = tm.sessions.value.filter {
                it.name.startsWith("Terminal") || it.name == "IDE Terminal"
            }
            if (existingSessions.isNotEmpty()) {
                ideTabs.clear()
                for (sess in existingSessions) {
                    ideTabs.add(IdeTerminalTabItem(sess.id, sess.name))
                }
                val targetId = activeIdeSessionId ?: ideTabs.first().sessionId
                switchToIdeSession(targetId)
                return
            }
        } else if (activeIdeSessionId != null) {
            switchToIdeSession(activeIdeSessionId!!)
            return
        }

        // Create first session
        createNewIdeTerminalSession("Terminal 1")
    }

    private fun createNewIdeTerminalSession(customName: String? = null, initialDir: String? = null): String {
        val tm = terminalManager
        val startDir = initialDir
            ?: currentRootDir?.let { codeRunner.toLinuxPath(it) }
            ?: "/home/ubuntu"
        val sessionName = customName ?: run {
            val nextNum = ideTabs.size + 1
            "Terminal $nextNum"
        }

        val session = tm.createSession(sessionName, initialDir = startDir)
        val tabItem = IdeTerminalTabItem(session.id, sessionName)
        ideTabs.add(tabItem)

        switchToIdeSession(session.id)

        rvTerminalTabs.post {
            if (ideTabs.isNotEmpty()) {
                rvTerminalTabs.smoothScrollToPosition(ideTabs.size - 1)
            }
        }
        return session.id
    }

    private fun switchToIdeSession(sessionId: String) {
        val tm = terminalManager
        activeIdeSessionId = sessionId

        val sessionProcess = tm.getSessionProcess(sessionId)
        if (sessionProcess != null) {
            ideTerminalView.attachBuffer(sessionProcess.terminalBuffer)
            ideTerminalView.applyPreferences()
            isTerminalAttached = true

            val tabItem = ideTabs.find { it.sessionId == sessionId }
            val tabName = tabItem?.name ?: "bash"
            tvConsoleStatus.text = "Terminal ($tabName) — Ready"

            ideTerminalView.onInputListener = { data ->
                tm.sendInput(sessionId, data)
            }
            ideTerminalView.onTerminalResize = { cols, rows ->
                tm.resizeSession(sessionId, cols, rows)
            }
            ideTerminalView.onModifierChanged = { key, active ->
                if (activeFocusTarget == FocusTarget.TERMINAL) {
                    extraKeysView.setModifierActive(key, active)
                }
            }
        }

        terminalTabAdapter.submitTabs(ideTabs, activeIdeSessionId)
        ideTerminalView.scrollToBottom()
        ideTerminalView.requestFocus()
    }

    private fun closeIdeSession(item: IdeTerminalTabItem) {
        val tm = terminalManager
        try {
            tm.closeSession(item.sessionId)
        } catch (e: Exception) {
            Log.e(TAG, "Error closing session ${item.sessionId}: ${e.message}")
        }

        ideTabs.remove(item)

        if (item.sessionId == activeIdeSessionId) {
            if (ideTabs.isNotEmpty()) {
                switchToIdeSession(ideTabs.last().sessionId)
            } else {
                isTerminalAttached = false
                activeIdeSessionId = null
                ideTerminalView.attachBuffer(TerminalBuffer())
                tvConsoleStatus.text = "Terminal (bash) — Idle"
                terminalTabAdapter.submitTabs(ideTabs, null)
                // Auto-create a fresh Terminal 1 for convenience
                createNewIdeTerminalSession("Terminal 1")
            }
        } else {
            terminalTabAdapter.submitTabs(ideTabs, activeIdeSessionId)
        }
    }

    private fun showRenameTerminalDialog(item: IdeTerminalTabItem) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_file_action, null)
        val etName = dialogView.findViewById<EditText>(R.id.et_file_name)
        val til = dialogView.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.til_file_name)
        til?.hint = "Terminal name"
        etName.setText(item.name)
        etName.setSelection(etName.text.length)

        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_terminal_small, ContextCompat.getColor(this, R.color.ide_accent))
            .setTitle("Rename Terminal")
            .setMessage("Enter a new name for this terminal session:")
            .setView(dialogView)
            .setPositiveButtonWithResult("Save") {
                val newName = etName.text.toString().trim()
                if (newName.isNotEmpty()) {
                    item.name = newName
                    terminalManager.renameSession(item.sessionId, newName)
                    terminalTabAdapter.notifyDataSetChanged()
                    if (item.sessionId == activeIdeSessionId) {
                        tvConsoleStatus.text = "Terminal ($newName) — Ready"
                    }
                    true
                } else {
                    false
                }
            }
            .setNeutralButton("Cancel")
            .show()
    }

    private fun setupProjectDirectory() {
        val prefs = getSharedPreferences("ide_prefs", Context.MODE_PRIVATE)
        val savedPath = prefs.getString("last_project_root", null)
        val savedFile = savedPath?.let { File(it) }

        currentRootDir = if (savedFile != null && savedFile.exists() && savedFile.isDirectory) {
            savedFile
        } else {
            getDefaultLinuxHome()
        }
        updateProjectBanner()
    }

    private fun getDefaultLinuxHome(): File {
        val rootfs = UbuntuRuntime.getInstance(this).rootfsDir
        val home = File(rootfs, "home/ubuntu")
        if (!home.exists()) home.mkdirs()
        return home
    }

    private fun openProjectFolder(folder: File) {
        if (!folder.exists() || !folder.isDirectory) return
        currentRootDir = folder
        getSharedPreferences("ide_prefs", Context.MODE_PRIVATE).edit()
            .putString("last_project_root", folder.absolutePath)
            .apply()

        updateProjectBanner()
        fileTreeAdapter.setRootDir(folder)

        val linuxPath = codeRunner.toLinuxPath(folder)

        // Sync terminal working directory to newly opened project
        activeIdeSessionId?.takeIf { ideTabs.isNotEmpty() }?.let { sessId ->
            sendLineToTerminal(sessId, "cd ${RunCommandResolver.shellQuote(linuxPath)}")
        }

        Toast.makeText(this, "Project opened: ${folder.name}", Toast.LENGTH_SHORT).show()
    }

    private fun updateProjectBanner() {
        val dir = currentRootDir ?: return
        val rootfs = UbuntuRuntime.getInstance(this).rootfsDir
        val home = File(rootfs, "home/ubuntu")

        tvProjectFolderName.text = if (dir.absolutePath == home.absolutePath) "ubuntu (~)" else dir.name
        tvProjectFolderPath.text = codeRunner.toLinuxPath(dir)

        val parent = dir.parentFile
        val sdcardBase = StorageHelper.getSdcardMountDir(this).absolutePath
        val volumesBase = UbuntuRuntime.getInstance(this).externalVolumesDir().absolutePath
        val canGoUp = parent != null && parent.canRead() && (
            parent.absolutePath.startsWith(rootfs.absolutePath) ||
            parent.absolutePath.startsWith(sdcardBase) ||
            parent.absolutePath.startsWith(volumesBase)
        )
        btnDrawerNavigateUp.alpha = if (canGoUp) 1.0f else 0.35f
        btnDrawerNavigateUp.isEnabled = canGoUp
    }

    private fun navigateUpToParentDirectory() {
        val dir = currentRootDir ?: return
        val parent = dir.parentFile
        if (parent != null && parent.exists() && parent.isDirectory) {
            openProjectFolder(parent)
        }
    }

    /**
     * Interactive Acode-style directory picker modal.
     * Allows navigating into any subfolder, sub-subfolder, creating new folders on the fly,
     * and selecting any folder as the project root.
     */
    private fun showFolderPickerDialog(initialDir: File? = null) {
        val rootfs = UbuntuRuntime.getInstance(this).rootfsDir
        val defaultHome = File(rootfs, "home/ubuntu")
        val sharedDir = StorageHelper.getWorkspaceDir(this)
        val sdcard = StorageHelper.getSdcardMountDir(this)

        var currentBrowseDir: File = initialDir?.takeIf { it.exists() && it.isDirectory } ?: (currentRootDir ?: defaultHome)

        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_folder_picker, null)
        val tvCurrentPath = dialogView.findViewById<TextView>(R.id.tv_picker_current_path)
        val btnUp = dialogView.findViewById<ImageView>(R.id.btn_picker_up)
        val btnNewFolder = dialogView.findViewById<ImageView>(R.id.btn_picker_new_folder)
        val rvFolders = dialogView.findViewById<RecyclerView>(R.id.rv_picker_folders)
        val tvEmpty = dialogView.findViewById<TextView>(R.id.tv_picker_empty)
        val btnSelect = dialogView.findViewById<MaterialButton>(R.id.btn_picker_select_folder)
        val btnCancel = dialogView.findViewById<Button>(R.id.btn_picker_cancel)
        val btnClose = dialogView.findViewById<ImageView>(R.id.btn_picker_close)

        val chipHome = dialogView.findViewById<View>(R.id.chip_linux_home)
        val chipShared = dialogView.findViewById<View>(R.id.chip_shared_storage)
        val chipDevice = dialogView.findViewById<View>(R.id.chip_device_storage)
        val chipVolumes = dialogView.findViewById<View>(R.id.chip_mounted_volumes)

        rvFolders.layoutManager = LinearLayoutManager(this)
        val dm = resources.displayMetrics
        val preferredListHeight = (dm.heightPixels * 0.45).toInt().coerceIn((300 * dm.density).toInt(), (440 * dm.density).toInt())
        (rvFolders.parent as? View)?.layoutParams?.height = preferredListHeight

        var dialog: android.app.Dialog? = null
        lateinit var pickerAdapter: FolderPickerAdapter

        fun loadSubfolders(dir: File) {
            currentBrowseDir = dir
            tvCurrentPath.text = codeRunner.toLinuxPath(dir)

            val allEntries = dir.listFiles()
                ?.filter { !it.name.startsWith(".") }
                ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
                ?: emptyList()

            tvEmpty.visibility = if (allEntries.isEmpty()) View.VISIBLE else View.GONE
            pickerAdapter.updateFolders(allEntries)

            val parent = dir.parentFile
            val canUp = parent != null && parent.canRead()
            btnUp.alpha = if (canUp) 1.0f else 0.35f
            btnUp.isEnabled = canUp

            btnSelect.text = "Open Folder"
        }

        pickerAdapter = FolderPickerAdapter(emptyList()) { selectedSubfolder ->
            // Enter inside clicked subfolder!
            loadSubfolders(selectedSubfolder)
        }
        rvFolders.adapter = pickerAdapter

        // Initial directory loading
        loadSubfolders(currentBrowseDir)

        // Location Chips
        chipHome.setOnClickListener { loadSubfolders(defaultHome) }
        chipShared.setOnClickListener {
            if (!sharedDir.exists()) sharedDir.mkdirs()
            loadSubfolders(sharedDir)
        }
        chipDevice.setOnClickListener {
            if (sdcard.exists()) loadSubfolders(sdcard)
        }
        chipVolumes.setOnClickListener {
            val volumesDir = UbuntuRuntime.getInstance(this).externalVolumesDir()
            if (!volumesDir.exists()) volumesDir.mkdirs()
            loadSubfolders(volumesDir)
        }

        // Navigate up one level
        btnUp.setOnClickListener {
            val parent = currentBrowseDir.parentFile
            if (parent != null && parent.exists() && parent.isDirectory) {
                loadSubfolders(parent)
            }
        }

        // Create new folder right in currentBrowseDir
        btnNewFolder.setOnClickListener {
            showNewFolderDialog(currentBrowseDir) { newlyCreated ->
                loadSubfolders(newlyCreated)
            }
        }

        btnSelect.setOnClickListener {
            openProjectFolder(currentBrowseDir)
            dialog?.dismiss()
        }

        btnCancel.setOnClickListener { dialog?.dismiss() }
        btnClose.setOnClickListener { dialog?.dismiss() }

        val customDialog = android.app.Dialog(this, R.style.Theme_AnLix_CustomDialog)
        customDialog.setContentView(dialogView)
        customDialog.setCancelable(true)
        customDialog.setCanceledOnTouchOutside(true)
        val width = (dm.widthPixels - (32 * dm.density).toInt()).coerceAtMost((460 * dm.density).toInt())
        customDialog.window?.setLayout(width, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        customDialog.show()
        dialog = customDialog
    }

    private fun setupTabs() {
        tabsAdapter = IdeTabsAdapter(
            tabs = openTabs,
            selectedIndex = activeTabIndex,
            onTabClick = { index -> switchTab(index) },
            onTabClose = { index -> closeTab(index) }
        )
        rvIdeTabs.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        rvIdeTabs.adapter = tabsAdapter
    }

    private fun setupFileExplorer() {
        val root = currentRootDir ?: getDefaultLinuxHome()
        fileTreeAdapter = FileTreeAdapter(
            rootDir = root,
            onFileClick = { file ->
                openFileInEditor(file)
                drawerLayout.closeDrawer(GravityCompat.START)
            },
            onOpenAsProject = { folder ->
                openProjectFolder(folder)
            },
            onNewFile = { parentDir -> showNewFileDialog(parentDir) },
            onNewFolder = { parentDir -> showNewFolderDialog(parentDir) },
            onRename = { target -> showRenameDialog(target) },
            onDelete = { target -> confirmDelete(target) },
            onCopyPath = { target ->
                val linuxPath = codeRunner.toLinuxPath(target)
                val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newPlainText("Path", linuxPath))
                Toast.makeText(this, "Copied: $linuxPath", Toast.LENGTH_SHORT).show()
            }
        )
        rvFileTree.layoutManager = LinearLayoutManager(this)
        rvFileTree.adapter = fileTreeAdapter

        btnDrawerNewFile.setOnClickListener {
            showNewFileDialog(currentRootDir ?: getDefaultLinuxHome())
        }
        btnDrawerNewFolder.setOnClickListener {
            showNewFolderDialog(currentRootDir ?: getDefaultLinuxHome())
        }
        btnDrawerRefresh.setOnClickListener {
            fileTreeAdapter.reload()
            updateProjectBanner()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings = editorWebView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        settings.allowContentAccess = true
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.cacheMode = WebSettings.LOAD_NO_CACHE

        val bridge = IdeBridge(
            onReady = {
                runOnUiThread {
                    isEditorReady = true
                    loadAllEnabledExtensions()
                    pendingFileToOpen?.let { file ->
                        loadFileIntoEditor(file)
                        pendingFileToOpen = null
                    }
                }
            },
            onDirtyChanged = { isDirty ->
                runOnUiThread {
                    if (isDirty) {
                        scheduleDraftCapture()
                    } else {
                        draftCaptureJob?.cancel()
                    }
                    if (activeTabIndex in openTabs.indices) {
                        val tab = openTabs[activeTabIndex]
                        if (tab.isDirty != isDirty) {
                            tab.isDirty = isDirty
                            tabsAdapter.notifyItemChanged(activeTabIndex)
                            btnSaveFile.setColorFilter(
                                getColor(if (isDirty) R.color.accent_yellow else R.color.text_secondary)
                            )
                        }
                    }
                }
            },
            onCursor = { row, col ->
                runOnUiThread {
                    if (activeTabIndex in openTabs.indices) {
                        openTabs[activeTabIndex].cursorRow = row
                        openTabs[activeTabIndex].cursorCol = col
                    }
                }
            },
            onSave = {
                runOnUiThread { saveCurrentFile() }
            },
            onCopyText = { text ->
                runOnUiThread {
                    if (text.isNotEmpty()) {
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = ClipData.newPlainText("Copied Text", text)
                        clipboard.setPrimaryClip(clip)
                    }
                }
            },
            onCutText = { text ->
                runOnUiThread {
                    if (text.isNotEmpty()) {
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = ClipData.newPlainText("Cut Text", text)
                        clipboard.setPrimaryClip(clip)
                    }
                }
            },
            onPasteReq = {
                runOnUiThread {
                    pasteClipboardToEditor()
                }
            },
            onCtrlReset = {
                runOnUiThread {
                    resetEditorCtrlState()
                }
            },
            onCustomEditorChangedCallback = { isActive, editorName ->
                runOnUiThread {
                    isCustomEditorActive = isActive
                    currentCustomEditorName = editorName
                    if (isActive) {
                        btnRunCode.tooltipText = "Run in $editorName"
                    } else {
                        btnRunCode.tooltipText = "Run Code (Long-press to customize)"
                    }
                }
            },
            onUndoRedoState = { canUndo, canRedo ->
                runOnUiThread {
                    btnUndo.isEnabled = canUndo
                    btnUndo.setColorFilter(if (canUndo) getColor(R.color.text_primary) else getColor(R.color.text_secondary))
                    btnUndo.alpha = if (canUndo) 1.0f else 0.35f

                    btnRedo.isEnabled = canRedo
                    btnRedo.setColorFilter(if (canRedo) getColor(R.color.text_primary) else getColor(R.color.text_secondary))
                    btnRedo.alpha = if (canRedo) 1.0f else 0.35f
                }
            }
        )

        editorWebView.addJavascriptInterface(bridge, "IdeBridge")
        val extBridge = ExtensionJsBridge(this, editorWebView) { cmd ->
            sendCommandToActiveTerminal(cmd)
        }
        extensionBridge = extBridge
        editorWebView.addJavascriptInterface(extBridge, "ExtensionBridge")
        editorWebView.loadUrl("file:///android_asset/editor/index.html")
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupExtraKeys() {
        // Track focus target via touch & focus
        editorWebView.setOnTouchListener { _, _ ->
            activeFocusTarget = FocusTarget.EDITOR
            extraKeysView.setModifierActive("Ctrl", isEditorCtrlActive)
            extraKeysView.setModifierActive("Alt", isEditorAltActive)
            extraKeysView.setModifierActive("Shift", isEditorShiftActive)
            if (lastKeyboardVisible) {
                adjustConsoleHeightForKeyboard(true, lastImeBottom, lastStatusBarTop)
            }
            false
        }
        editorWebView.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                activeFocusTarget = FocusTarget.EDITOR
                extraKeysView.setModifierActive("Ctrl", isEditorCtrlActive)
                extraKeysView.setModifierActive("Alt", isEditorAltActive)
                extraKeysView.setModifierActive("Shift", isEditorShiftActive)
                if (lastKeyboardVisible) {
                    adjustConsoleHeightForKeyboard(true, lastImeBottom, lastStatusBarTop)
                }
            }
        }

        ideTerminalView.setOnTouchListener { _, _ ->
            activeFocusTarget = FocusTarget.TERMINAL
            extraKeysView.setModifierActive("Ctrl", ideTerminalView.isCtrlActive)
            extraKeysView.setModifierActive("Alt", ideTerminalView.isAltActive)
            extraKeysView.setModifierActive("Shift", ideTerminalView.isShiftActive)
            if (lastKeyboardVisible) {
                adjustConsoleHeightForKeyboard(true, lastImeBottom, lastStatusBarTop)
            }
            false
        }
        ideTerminalView.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                activeFocusTarget = FocusTarget.TERMINAL
                extraKeysView.setModifierActive("Ctrl", ideTerminalView.isCtrlActive)
                extraKeysView.setModifierActive("Alt", ideTerminalView.isAltActive)
                extraKeysView.setModifierActive("Shift", ideTerminalView.isShiftActive)
                if (lastKeyboardVisible) {
                    adjustConsoleHeightForKeyboard(true, lastImeBottom, lastStatusBarTop)
                }
            }
        }

        extraKeysView.onKeyListener = { action ->
            val isTerminalActive = (activeFocusTarget == FocusTarget.TERMINAL && layoutConsoleBody.visibility == View.VISIBLE)
            if (isTerminalActive) {
                handleTerminalKeyAction(action)
            } else {
                handleEditorKeyAction(action)
            }
        }
    }

    private fun handleTerminalKeyAction(action: ExtraKeysView.KeyAction) {
        ideTerminalView.requestFocus()
        when (action) {
            is ExtraKeysView.KeyAction.ToggleCtrl -> ideTerminalView.toggleCtrl()
            is ExtraKeysView.KeyAction.ToggleAlt -> ideTerminalView.toggleAlt()
            is ExtraKeysView.KeyAction.ToggleShift -> ideTerminalView.toggleShift()
            is ExtraKeysView.KeyAction.SpecialKeyAction -> ideTerminalView.sendSpecialKey(action.key)
            is ExtraKeysView.KeyAction.TextAction -> {
                for (ch in action.text) {
                    ideTerminalView.handleCharacterInput(ch)
                }
            }
            is ExtraKeysView.KeyAction.CtrlAction -> ideTerminalView.sendCtrl(action.char)
            is ExtraKeysView.KeyAction.PasteAction -> ideTerminalView.pasteClipboard()
        }
    }

    private fun handleEditorKeyAction(action: ExtraKeysView.KeyAction) {
        editorWebView.requestFocus()
        when (action) {
            is ExtraKeysView.KeyAction.ToggleCtrl -> {
                isEditorCtrlActive = !isEditorCtrlActive
                extraKeysView.setModifierActive("Ctrl", isEditorCtrlActive)
                editorWebView.evaluateJavascript("window.editorSetCtrlModifier($isEditorCtrlActive);", null)
            }
            is ExtraKeysView.KeyAction.ToggleAlt -> {
                isEditorAltActive = !isEditorAltActive
                extraKeysView.setModifierActive("Alt", isEditorAltActive)
            }
            is ExtraKeysView.KeyAction.ToggleShift -> {
                isEditorShiftActive = !isEditorShiftActive
                extraKeysView.setModifierActive("Shift", isEditorShiftActive)
            }
            is ExtraKeysView.KeyAction.SpecialKeyAction -> {
                when (action.key) {
                    SpecialKey.TAB -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('TAB');", null)
                    SpecialKey.ARROW_UP -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('UP');", null)
                    SpecialKey.ARROW_DOWN -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('DOWN');", null)
                    SpecialKey.ARROW_LEFT -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('LEFT');", null)
                    SpecialKey.ARROW_RIGHT -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('RIGHT');", null)
                    SpecialKey.HOME -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('HOME');", null)
                    SpecialKey.END -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('END');", null)
                    SpecialKey.PAGE_UP -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('PAGE_UP');", null)
                    SpecialKey.PAGE_DOWN -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('PAGE_DOWN');", null)
                    SpecialKey.DELETE -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('DELETE');", null)
                    SpecialKey.BACKSPACE -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('BACKSPACE');", null)
                    SpecialKey.ESC -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('ESC');", null)
                    SpecialKey.ENTER -> editorWebView.evaluateJavascript("window.editorInsert('\\n');", null)
                    else -> {}
                }
            }
            is ExtraKeysView.KeyAction.TextAction -> {
                if (isEditorCtrlActive) {
                    when (action.text.uppercase()) {
                        "A" -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('SELECT_ALL');", null)
                        "Z" -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('UNDO');", null)
                        "C" -> copyEditorSelectionToClipboard()
                        "X" -> cutEditorSelectionToClipboard()
                        "V" -> pasteClipboardToEditor()
                        "S" -> saveCurrentFile()
                        else -> {
                            val escaped = JSONObject.quote(action.text)
                            editorWebView.evaluateJavascript("window.editorInsert($escaped);", null)
                        }
                    }
                    resetEditorCtrlState()
                } else {
                    val escaped = JSONObject.quote(action.text)
                    editorWebView.evaluateJavascript("window.editorInsert($escaped);", null)
                }
            }
            is ExtraKeysView.KeyAction.CtrlAction -> {
                when (action.char.uppercaseChar()) {
                    'A' -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('SELECT_ALL');", null)
                    'Z' -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('UNDO');", null)
                    'C' -> copyEditorSelectionToClipboard()
                    'X' -> cutEditorSelectionToClipboard()
                    'D' -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('DUPLICATE_LINE');", null)
                    'L' -> editorWebView.evaluateJavascript("window.editorInsert('\\n');", null)
                    'E' -> editorWebView.evaluateJavascript("window.editorHandleSpecialKey('END');", null)
                    else -> {}
                }
            }
            is ExtraKeysView.KeyAction.PasteAction -> {
                pasteClipboardToEditor()
            }
        }
    }

    private fun resetEditorCtrlState() {
        if (isEditorCtrlActive) {
            isEditorCtrlActive = false
            extraKeysView.setModifierActive("Ctrl", false)
            editorWebView.evaluateJavascript("window.editorSetCtrlModifier(false);", null)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isEditorCtrlActive && event.action == KeyEvent.ACTION_DOWN && activeFocusTarget == FocusTarget.EDITOR) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_A -> {
                    editorWebView.evaluateJavascript("window.editorHandleSpecialKey('SELECT_ALL');", null)
                    resetEditorCtrlState()
                    return true
                }
                KeyEvent.KEYCODE_C -> {
                    copyEditorSelectionToClipboard()
                    resetEditorCtrlState()
                    return true
                }
                KeyEvent.KEYCODE_X -> {
                    cutEditorSelectionToClipboard()
                    resetEditorCtrlState()
                    return true
                }
                KeyEvent.KEYCODE_V -> {
                    pasteClipboardToEditor()
                    resetEditorCtrlState()
                    return true
                }
                KeyEvent.KEYCODE_Z -> {
                    editorWebView.evaluateJavascript("window.editorHandleSpecialKey('UNDO');", null)
                    resetEditorCtrlState()
                    return true
                }
                KeyEvent.KEYCODE_S -> {
                    saveCurrentFile()
                    resetEditorCtrlState()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun copyEditorSelectionToClipboard() {
        editorWebView.evaluateJavascript("window.editorGetSelectedText();") { result ->
            val text = try {
                org.json.JSONTokener(result ?: "").nextValue()?.toString() ?: ""
            } catch (e: Exception) {
                result?.trim('"', '\'') ?: ""
            }
            if (text.isNotEmpty()) {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("Copied Text", text)
                clipboard.setPrimaryClip(clip)
            }
        }
    }

    private fun cutEditorSelectionToClipboard() {
        editorWebView.evaluateJavascript("window.editorGetSelectedText();") { result ->
            val text = try {
                org.json.JSONTokener(result ?: "").nextValue()?.toString() ?: ""
            } catch (e: Exception) {
                result?.trim('"', '\'') ?: ""
            }
            if (text.isNotEmpty()) {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("Cut Text", text)
                clipboard.setPrimaryClip(clip)
                editorWebView.evaluateJavascript("window.editorDeleteSelectedText();", null)
            }
        }
    }

    private fun pasteClipboardToEditor() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip
        if (clip != null && clip.itemCount > 0) {
            val text = clip.getItemAt(0).coerceToText(this).toString()
            val escaped = JSONObject.quote(text)
            editorWebView.evaluateJavascript("window.editorInsert($escaped);", null)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTerminalPanel() {
        // Toggle when clicking header or icon
        btnToggleConsole.setOnClickListener { toggleConsole() }

        btnCloseConsole.contentDescription = "Minimize Terminal (Long-press to close all)"
        btnCloseConsole.tooltipText = "Minimize Terminal"
        btnCloseConsole.setOnClickListener {
            toggleConsole(show = false)
        }
        btnCloseConsole.setOnLongClickListener {
            showCloseAllTerminalsDialog()
            true
        }

        btnToggleTerminal.contentDescription = "Toggle Terminal"
        btnToggleTerminal.tooltipText = "Toggle Terminal"
        btnToggleConsole.contentDescription = "Minimize Terminal"
        btnToggleConsole.tooltipText = "Minimize Terminal"
        btnStopExecution.contentDescription = "Stop Process (Ctrl+C)"
        btnStopExecution.tooltipText = "Stop Process (Ctrl+C)"
        btnClearConsole.contentDescription = "Clear Terminal"
        btnClearConsole.tooltipText = "Clear Terminal"

        // Clear terminal
        btnClearConsole.setOnClickListener {
            activeIdeSessionId?.let { sessId ->
                terminalManager.sendInput(sessId, "clear\n".toByteArray())
            }
        }

        // Stop / Interrupt running command (Ctrl+C)
        btnStopExecution.setOnClickListener {
            activeIdeSessionId?.let { sessId ->
                terminalManager.sendKey(sessId, SpecialKey.CTRL_C)
            }
        }

        // Touch Drag-to-Resize on Terminal Header
        val defaultHeight = (220 * resources.displayMetrics.density).toInt()
        if (userConsoleHeight <= 0) {
            userConsoleHeight = defaultHeight
        }
        var touchStartY = 0f
        var initialHeight = 0

        layoutConsoleHeader.setOnTouchListener { _, event ->
            val minHeight = (80 * resources.displayMetrics.density).toInt()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchStartY = event.rawY
                    initialHeight = if (layoutConsoleBody.visibility == View.VISIBLE) {
                        layoutConsoleBody.height.takeIf { it > 0 } ?: defaultHeight
                    } else {
                        0
                    }
                    isDraggingConsole = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaY = touchStartY - event.rawY
                    if (Math.abs(deltaY) > 6 * resources.displayMetrics.density) {
                        isDraggingConsole = true
                    }
                    if (isDraggingConsole) {
                        if (layoutConsoleBody.visibility != View.VISIBLE) {
                            layoutConsoleBody.visibility = View.VISIBLE
                            val activeColor = getColor(R.color.ide_accent)
                            btnToggleTerminal.setColorFilter(activeColor)
                            btnToggleConsole.setColorFilter(activeColor)
                            btnStopExecution.visibility = View.VISIBLE
                            if (!isTerminalAttached) {
                                attachOrCreateIdeTerminalSession()
                            }
                            activeFocusTarget = FocusTarget.TERMINAL
                            ideTerminalView.requestFocus()
                        }
                        val newHeight = (initialHeight + deltaY).toInt()
                        if (newHeight < minHeight - (35 * resources.displayMetrics.density).toInt()) {
                            layoutConsoleBody.visibility = View.GONE
                            val inactiveColor = getColor(R.color.text_secondary)
                            btnToggleTerminal.setColorFilter(inactiveColor)
                            btnToggleConsole.setColorFilter(inactiveColor)
                            btnStopExecution.visibility = View.GONE
                            activeFocusTarget = FocusTarget.EDITOR
                            editorWebView.requestFocus()
                        } else {
                            val maxLimit = if (lastKeyboardVisible) {
                                calculateMaxAvailableConsoleHeight(lastImeBottom, lastStatusBarTop)
                            } else {
                                (resources.displayMetrics.heightPixels * 0.75).toInt()
                            }
                            val clamped = newHeight.coerceIn(minHeight, maxLimit)
                            val params = layoutConsoleBody.layoutParams
                            params.height = clamped
                            layoutConsoleBody.layoutParams = params
                            userConsoleHeight = clamped
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isDraggingConsole) {
                        if (layoutConsoleBody.visibility == View.VISIBLE) {
                            userConsoleHeight = layoutConsoleBody.height
                            ideTerminalView.post { ideTerminalView.scrollToBottom() }
                        }
                        isDraggingConsole = false
                    } else {
                        toggleConsole()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun toggleConsole(show: Boolean? = null) {
        val willShow = show ?: (layoutConsoleBody.visibility != View.VISIBLE)
        layoutConsoleBody.visibility = if (willShow) View.VISIBLE else View.GONE
        val color = getColor(if (willShow) R.color.ide_accent else R.color.text_secondary)
        btnToggleTerminal.setColorFilter(color)
        btnToggleConsole.setColorFilter(color)
        btnStopExecution.visibility = if (willShow) View.VISIBLE else View.GONE

        if (willShow) {
            if (userConsoleHeight <= 0) {
                userConsoleHeight = (220 * resources.displayMetrics.density).toInt()
            }
            val params = layoutConsoleBody.layoutParams
            params.height = userConsoleHeight
            layoutConsoleBody.layoutParams = params

            if (lastKeyboardVisible) {
                adjustConsoleHeightForKeyboard(true, lastImeBottom, lastStatusBarTop)
            }

            if (!isTerminalAttached || activeIdeSessionId == null) {
                attachOrCreateIdeTerminalSession()
            }
            activeFocusTarget = FocusTarget.TERMINAL
            ideTerminalView.requestFocus()
        } else {
            activeFocusTarget = FocusTarget.EDITOR
            editorWebView.requestFocus()
            extraKeysView.setModifierActive("Ctrl", isEditorCtrlActive)
            extraKeysView.setModifierActive("Alt", isEditorAltActive)
            extraKeysView.setModifierActive("Shift", isEditorShiftActive)
        }
    }

    // =========================================================================
    // File & Tab Operations
    // =========================================================================

    fun openFileInEditor(file: File) {
        if (!isPathAllowed(file)) {
            Toast.makeText(this, "This file is outside the IDE workspace.", Toast.LENGTH_SHORT).show()
            return
        }
        val existingIndex = openTabs.indexOfFirst { it.file.absolutePath == file.absolutePath }
        if (existingIndex != -1) {
            switchTab(existingIndex)
            return
        }

        val tab = IdeTab(file = file)
        openTabs.add(tab)
        val newIndex = openTabs.size - 1
        tabsAdapter.notifyItemInserted(newIndex)
        switchTab(newIndex)
        saveTabsState()
    }

    /**
     * Switches tabs without losing unsaved edits: if the current tab is dirty,
     * its editor content is first captured into a draft (in memory + disk) and
     * only then is the next file loaded.
     */
    private fun switchTab(index: Int) {
        if (index !in openTabs.indices) return
        if (index == activeTabIndex) return
        if (tabSwitchInProgress) return

        val oldTab = openTabs.getOrNull(activeTabIndex)
        if (oldTab != null && oldTab.isDirty && isEditorReady) {
            val targetTab = openTabs[index]
            tabSwitchInProgress = true
            draftCaptureJob?.cancel()
            editorWebView.evaluateJavascript("window.editorGetContent();") { result ->
                tabSwitchInProgress = false
                try {
                    val content = decodeJsString(result)
                    oldTab.draftContent = content
                    persistDraftAsync(oldTab.file, content)
                } catch (ignored: Exception) {
                }
                performSwitchTabByFile(targetTab)
            }
        } else {
            performSwitchTab(index)
        }
    }

    private fun performSwitchTabByFile(tab: IdeTab) {
        val index = openTabs.indexOfFirst { it === tab }
        if (index >= 0) performSwitchTab(index)
    }

    private fun performSwitchTab(index: Int) {
        if (index !in openTabs.indices) return

        activeTabIndex = index
        tabsAdapter.setSelectedIndex(index)
        rvIdeTabs.smoothScrollToPosition(index)

        val activeTab = openTabs[index]
        tvActiveFilename.text = activeTab.title
        layoutEmptyWelcome.visibility = View.GONE
        editorWebView.visibility = View.VISIBLE

        if (isEditorReady) {
            loadFileIntoEditor(activeTab.file)
        } else {
            pendingFileToOpen = activeTab.file
        }
        saveTabsState()
    }

    private fun loadFileIntoEditor(file: File) {
        if (!isPathAllowed(file)) {
            Toast.makeText(this, "This file is outside the IDE workspace.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val diskContent = if (file.exists()) file.readText() else ""
            val tab = openTabs.getOrNull(activeTabIndex)?.takeIf { it.file.absolutePath == file.absolutePath }
            val draft = tab?.draftContent ?: IdeDraftStore.load(this, file)
            val useDraft = draft != null && draft != diskContent
            if (draft != null && !useDraft) {
                IdeDraftStore.clear(this, file)
                tab?.draftContent = null
            }
            val content = if (useDraft) draft ?: diskContent else diskContent
            if (tab != null && useDraft) tab.draftContent = draft

            val mode = IdeTab.detectMode(file.name)
            val jsonPath = JSONObject.quote(file.absolutePath)
            val jsonContent = JSONObject.quote(content)
            val jsonMode = JSONObject.quote(mode)

            editorWebView.evaluateJavascript(
                "window.editorSetFile($jsonPath, $jsonContent, $jsonMode, $useDraft);",
                null
            )
            btnSaveFile.setColorFilter(
                getColor(if (useDraft) R.color.accent_yellow else R.color.text_secondary)
            )
            if (tab != null && useDraft) {
                tab.isDirty = true
                tabsAdapter.notifyItemChanged(activeTabIndex)
                Toast.makeText(
                    this,
                    "Recovered unsaved changes for ${file.name}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load file: ${e.message}", e)
            Toast.makeText(this, "Error reading file: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Saves the active tab. [onComplete] is invoked on the UI thread with the
     * result so callers can sequence "save then run/close/exit" safely.
     */
    private fun saveCurrentFile(onComplete: ((Boolean) -> Unit)? = null) {
        if (activeTabIndex !in openTabs.indices) {
            onComplete?.invoke(false)
            return
        }
        if (!isEditorReady) {
            Toast.makeText(this, "Editor is still loading", Toast.LENGTH_SHORT).show()
            onComplete?.invoke(false)
            return
        }
        val activeTab = openTabs[activeTabIndex]

        editorWebView.evaluateJavascript("window.editorGetContent();") { result ->
            var success = false
            try {
                val content = decodeJsString(result)
                if (!isPathAllowed(activeTab.file)) {
                    throw SecurityException("File is outside the IDE workspace")
                }
                activeTab.file.parentFile?.mkdirs()
                activeTab.file.writeText(content)

                IdeDraftStore.clear(this, activeTab.file)
                activeTab.draftContent = null
                activeTab.isDirty = false
                editorWebView.evaluateJavascript("window.editorMarkClean();", null)

                val idx = openTabs.indexOfFirst { it === activeTab }
                if (idx >= 0) {
                    tabsAdapter.notifyItemChanged(idx)
                    if (idx == activeTabIndex) {
                        btnSaveFile.setColorFilter(getColor(R.color.text_secondary))
                    }
                }
                success = true
            } catch (e: Exception) {
                Log.e(TAG, "Save error: ${e.message}", e)
                Toast.makeText(this, "Failed to save: ${e.message}", Toast.LENGTH_SHORT).show()
            }
            onComplete?.invoke(success)
        }
    }

    private fun saveAllDirtyTabs(onComplete: (Boolean) -> Unit) {
        val activeTab = openTabs.getOrNull(activeTabIndex)
        saveCurrentFile { activeOk ->
            var allOk = activeOk || activeTab?.isDirty != true
            for (tab in openTabs) {
                if (tab === activeTab || !tab.isDirty) continue
                val content = tab.draftContent
                if (content == null) {
                    allOk = false
                    continue
                }
                try {
                    if (!isPathAllowed(tab.file)) {
                        allOk = false
                        continue
                    }
                    tab.file.parentFile?.mkdirs()
                    tab.file.writeText(content)
                    IdeDraftStore.clear(this, tab.file)
                    tab.draftContent = null
                    tab.isDirty = false
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to save ${tab.file.name}: ${e.message}")
                    allOk = false
                }
            }
            tabsAdapter.notifyDataSetChanged()
            onComplete(allOk)
        }
    }

    private fun closeTab(index: Int) {
        if (index !in openTabs.indices) return
        val tab = openTabs[index]

        if (tab.isDirty) {
            CustomDialog.Builder(this)
                .setIcon(R.drawable.ic_save, ContextCompat.getColor(this, R.color.accent_yellow))
                .setTitle("Unsaved Changes")
                .setMessage("Save changes to \"${tab.title}\" before closing?")
                .setPositiveButton("Save & Close") {
                    if (index == activeTabIndex) {
                        saveCurrentFile { ok -> if (ok) performCloseTab(tab) }
                    } else {
                        val content = tab.draftContent
                        if (content == null) {
                            performCloseTab(tab)
                        } else {
                            try {
                                if (!isPathAllowed(tab.file)) {
                                    throw SecurityException("File is outside the IDE workspace")
                                }
                                tab.file.parentFile?.mkdirs()
                                tab.file.writeText(content)
                                IdeDraftStore.clear(this, tab.file)
                                tab.draftContent = null
                                tab.isDirty = false
                                performCloseTab(tab)
                            } catch (e: Exception) {
                                Toast.makeText(this, "Failed to save: ${e.message}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
                .setNegativeButton("Discard", destructive = true) {
                    IdeDraftStore.clear(this, tab.file)
                    tab.draftContent = null
                    tab.isDirty = false
                    performCloseTab(tab)
                }
                .setNeutralButton("Cancel")
                .show()
        } else {
            performCloseTab(tab)
        }
    }

    private fun performCloseTab(index: Int) {
        val tab = openTabs.getOrNull(index) ?: return
        performCloseTab(tab)
    }

    private fun performCloseTab(tab: IdeTab) {
        val index = openTabs.indexOfFirst { it === tab }
        if (index < 0) return
        val wasActive = index == activeTabIndex

        openTabs.removeAt(index)
        tabsAdapter.notifyItemRemoved(index)

        if (openTabs.isEmpty()) {
            activeTabIndex = -1
            tvActiveFilename.text = "AnLix IDE"
            editorWebView.visibility = View.INVISIBLE
            layoutEmptyWelcome.visibility = View.VISIBLE
        } else if (wasActive) {
            val nextIndex = index.coerceAtMost(openTabs.size - 1)
            performSwitchTab(nextIndex)
        } else {
            if (index < activeTabIndex) activeTabIndex--
            tabsAdapter.setSelectedIndex(activeTabIndex)
            if (activeTabIndex in openTabs.indices) {
                tvActiveFilename.text = openTabs[activeTabIndex].title
            }
        }
        saveTabsState()
    }

    // =========================================================================
    // Draft autosave & path safety
    // =========================================================================

    /** Debounced draft capture for the active editor tab. */
    private fun scheduleDraftCapture() {
        if (!isEditorReady) return
        draftCaptureJob?.cancel()
        draftCaptureJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(DRAFT_DEBOUNCE_MS)
            captureActiveDraft()
        }
    }

    private fun captureActiveDraft(onCaptured: ((String?) -> Unit)? = null) {
        if (!isEditorReady || activeTabIndex !in openTabs.indices) {
            onCaptured?.invoke(null)
            return
        }
        val tab = openTabs[activeTabIndex]
        editorWebView.evaluateJavascript("window.editorGetContent();") { result ->
            val content = try {
                decodeJsString(result)
            } catch (e: Exception) {
                null
            }
            if (content != null && openTabs.getOrNull(activeTabIndex) === tab) {
                tab.draftContent = content
                persistDraftAsync(tab.file, content)
            }
            onCaptured?.invoke(content)
        }
    }

    private fun persistDraftAsync(file: File, content: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            IdeDraftStore.save(this@CodeIdeActivity, file, content)
        }
    }

    private fun decodeJsString(result: String?): String {
        if (result.isNullOrEmpty() || result == "null") return ""
        return if (result.startsWith("\"") && result.endsWith("\"")) {
            try {
                org.json.JSONTokener(result).nextValue() as? String ?: result
            } catch (e: Exception) {
                result
            }
        } else {
            result
        }
    }

    private fun isPathAllowed(file: File): Boolean {
        val target = try {
            file.canonicalFile
        } catch (e: Exception) {
            return false
        }
        val roots = try {
            listOf(
                UbuntuRuntime.getInstance(this).rootfsDir.canonicalFile,
                StorageHelper.getSdcardMountDir(this).canonicalFile,
                UbuntuRuntime.getInstance(this).externalVolumesDir().canonicalFile
            )
        } catch (e: Exception) {
            return false
        }
        return roots.any { root ->
            target.path == root.path || target.path.startsWith(root.path + File.separator)
        }
    }

    // =========================================================================
    // Execution Runner -> Executes Directly in Integrated Terminal (VS Code Style)
    // =========================================================================

    private fun runActiveScript() {
        if (activeTabIndex !in openTabs.indices) {
            Toast.makeText(this, "No file open to run", Toast.LENGTH_SHORT).show()
            return
        }

        if (isCustomEditorActive) {
            editorWebView.evaluateJavascript("window.editorRunCustomEditor && window.editorRunCustomEditor();", null)
            return
        }

        val activeTab = openTabs[activeTabIndex]
        val file = activeTab.file

        // Persist before running so the executed file matches the editor buffer.
        saveCurrentFile { saved ->
            if (!saved) return@saveCurrentFile

            val plan = codeRunner.planForFile(file)
            when (plan.kind) {
                RunKind.OPEN_BROWSER -> DevBrowserActivity.openUrl(this, "file://${file.absolutePath}")
                RunKind.NOT_RUNNABLE ->
                    Toast.makeText(this, plan.reason, Toast.LENGTH_LONG).show()
                RunKind.RUN -> executeCommandInTerminal(file, plan.wrappedCommand())
            }
        }
    }

    private fun showCustomRunDialog() {
        if (activeTabIndex !in openTabs.indices) {
            Toast.makeText(this, "No file open to run", Toast.LENGTH_SHORT).show()
            return
        }

        val activeTab = openTabs[activeTabIndex]
        saveCurrentFile { saved ->
            if (!saved) return@saveCurrentFile
            val file = activeTab.file
            val plan = codeRunner.planForFile(file)
            if (plan.kind != RunKind.RUN) {
                Toast.makeText(this, plan.reason.ifBlank { "This file cannot be run in a terminal" }, Toast.LENGTH_LONG).show()
                return@saveCurrentFile
            }

            val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_file_action, null)
            val etCommand = dialogView.findViewById<EditText>(R.id.et_file_name)
            val til = dialogView.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.til_file_name)
            til?.hint = "Run command"
            etCommand.setText(plan.command)
            etCommand.setSelection(etCommand.text.length)

            CustomDialog.Builder(this)
                .setIcon(R.drawable.ic_play, ContextCompat.getColor(this, R.color.accent_green))
                .setTitle("Run Configuration")
                .setMessage("Runs in the file's folder (${codeRunner.linuxDirOf(file)}):")
                .setView(dialogView)
                .setPositiveButtonWithResult("Run") {
                    val customCmd = etCommand.text.toString().trim()
                    if (customCmd.isNotEmpty()) {
                        executeCommandInTerminal(file, customCmd)
                        true
                    } else {
                        false
                    }
                }
                .setNeutralButton("Cancel")
                .show()
        }
    }

    private var pendingTerminalLineJob: Job? = null

    /**
     * Runs [command] in the integrated terminal, always from the directory that holds [file].
     * A terminal is created in that directory when the IDE has none, so Run works with zero tabs open.
     */
    private fun executeCommandInTerminal(file: File, command: String) {
        toggleConsole(show = true)
        activeFocusTarget = FocusTarget.TERMINAL

        val dir = codeRunner.linuxDirOf(file)
        val existing = activeIdeSessionId?.takeIf { id ->
            ideTabs.isNotEmpty() && terminalManager.getSessionProcess(id)?.isAlive == true
        }
        val sessId = existing ?: createNewIdeTerminalSession(initialDir = dir)

        sendLineToTerminal(sessId, "cd ${RunCommandResolver.shellQuote(dir)} && $command")
    }

    /**
     * Types [line] into the session's shell. A freshly created PTY needs seconds before bash reads
     * stdin, and TerminalManager.sendInput() drops writes to a dead session without throwing, so
     * the line is queued until the session reports its first output (or 20s pass).
     */
    private fun sendLineToTerminal(sessionId: String, line: String) {
        val tm = terminalManager
        pendingTerminalLineJob?.cancel()

        if (tm.getSessionProcess(sessionId)?.terminalBuffer?.hasAnyVisibleContent() == true) {
            deliverLine(sessionId, line)
            return
        }

        tvConsoleStatus.text = "Starting terminal…"
        pendingTerminalLineJob = lifecycleScope.launch {
            withTimeoutOrNull(20_000L) { tm.sessionReadyFlow.first { it == sessionId } }
            delay(250L)
            if (tm.getSessionProcess(sessionId) == null) {
                tvConsoleStatus.text = statusLabel(sessionId, "Idle")
                Toast.makeText(this@CodeIdeActivity, "Terminal did not start. Tap Run again.", Toast.LENGTH_LONG).show()
            } else {
                deliverLine(sessionId, line)
            }
        }
    }

    private fun deliverLine(sessionId: String, line: String) {
        terminalManager.sendInput(sessionId, "$line\n".toByteArray())
        tvConsoleStatus.text = statusLabel(sessionId, "Ready")
        ideTerminalView.scrollToBottom()
        ideTerminalView.requestFocus()
    }

    private fun statusLabel(sessionId: String, state: String) =
        "Terminal (${ideTabs.find { it.sessionId == sessionId }?.name ?: "bash"}) — $state"

    // =========================================================================
    // Dialogs & Actions
    // =========================================================================

    private fun showNewFileDialog(parentDir: File) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_file_action, null)
        val etName = dialogView.findViewById<EditText>(R.id.et_file_name)
        val til = dialogView.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.til_file_name)
        til?.hint = "File name (e.g. main.py, test.c)"

        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_file_plus, ContextCompat.getColor(this, R.color.ide_accent))
            .setTitle("New File")
            .setMessage("Create a new file in ${parentDir.name}:")
            .setView(dialogView)
            .setPositiveButtonWithResult("Create") {
                val name = etName.text.toString().trim()
                if (name.isNotEmpty()) {
                    val newFile = File(parentDir, name)
                    if (!newFile.exists()) {
                        newFile.createNewFile()
                        fileTreeAdapter.reload()
                        openFileInEditor(newFile)
                        Toast.makeText(this, "Created $name", Toast.LENGTH_SHORT).show()
                        true
                    } else {
                        Toast.makeText(this, "File already exists", Toast.LENGTH_SHORT).show()
                        false
                    }
                } else {
                    Toast.makeText(this, "Please enter a file name", Toast.LENGTH_SHORT).show()
                    false
                }
            }
            .setNeutralButton("Cancel")
            .show()
    }

    private fun showNewFolderDialog(parentDir: File, onCreated: ((File) -> Unit)? = null) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_file_action, null)
        val etName = dialogView.findViewById<EditText>(R.id.et_file_name)
        val til = dialogView.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.til_file_name)
        til?.hint = "Folder name"

        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_folder_plus, ContextCompat.getColor(this, R.color.accent_green))
            .setTitle("New Folder")
            .setMessage("Create a new folder in ${parentDir.name}:")
            .setView(dialogView)
            .setPositiveButtonWithResult("Create") {
                val name = etName.text.toString().trim()
                if (name.isNotEmpty()) {
                    val newFolder = File(parentDir, name)
                    if (!newFolder.exists() && newFolder.mkdirs()) {
                        fileTreeAdapter.reload()
                        Toast.makeText(this, "Created folder $name", Toast.LENGTH_SHORT).show()
                        onCreated?.invoke(newFolder)
                        true
                    } else {
                        Toast.makeText(this, "Could not create folder or already exists", Toast.LENGTH_SHORT).show()
                        false
                    }
                } else {
                    Toast.makeText(this, "Please enter a folder name", Toast.LENGTH_SHORT).show()
                    false
                }
            }
            .setNeutralButton("Cancel")
            .show()
    }

    private fun showRenameDialog(target: File) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_file_action, null)
        val etName = dialogView.findViewById<EditText>(R.id.et_file_name)
        val til = dialogView.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.til_file_name)
        til?.hint = "New name"
        etName.setText(target.name)
        etName.setSelection(etName.text.length)

        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_edit, ContextCompat.getColor(this, R.color.accent_yellow))
            .setTitle("Rename")
            .setMessage("Rename \"${target.name}\" to:")
            .setView(dialogView)
            .setPositiveButtonWithResult("Rename") {
                val newName = etName.text.toString().trim()
                if (newName.isNotEmpty() && newName != target.name) {
                    val dest = File(target.parentFile, newName)
                    if (target.renameTo(dest)) {
                        openTabs.find { it.file.absolutePath == target.absolutePath }?.let { tab ->
                            val idx = openTabs.indexOf(tab)
                            tab.draftContent?.let { content -> IdeDraftStore.save(this, dest, content) }
                            IdeDraftStore.clear(this, target)
                            openTabs[idx] = tab.copy(
                                file = dest,
                                title = dest.name,
                                mode = IdeTab.detectMode(dest.name)
                            )
                            tabsAdapter.notifyItemChanged(idx)
                            if (activeTabIndex == idx) tvActiveFilename.text = dest.name
                        }
                        saveTabsState()
                        fileTreeAdapter.reload()
                        updateProjectBanner()
                        Toast.makeText(this, "Renamed to $newName", Toast.LENGTH_SHORT).show()
                        true
                    } else {
                        Toast.makeText(this, "Failed to rename", Toast.LENGTH_SHORT).show()
                        false
                    }
                } else {
                    false
                }
            }
            .setNeutralButton("Cancel")
            .show()
    }

    private fun confirmDelete(target: File) {
        val type = if (target.isDirectory) "folder" else "file"
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_trash, ContextCompat.getColor(this, R.color.accent_red))
            .setTitle("Delete $type?")
            .setMessage("Are you sure you want to permanently delete \"${target.name}\"?")
            .setPositiveButton("Delete", destructive = true) {
                if (target.isDirectory) {
                    val tabsToClose = openTabs.filter { it.file.absolutePath.startsWith(target.absolutePath) }
                    for (tab in tabsToClose) {
                        IdeDraftStore.clear(this, tab.file)
                        tab.draftContent = null
                        performCloseTab(tab)
                    }
                    target.deleteRecursively()
                } else {
                    openTabs.firstOrNull { it.file.absolutePath == target.absolutePath }?.let { tab ->
                        IdeDraftStore.clear(this, tab.file)
                        tab.draftContent = null
                        performCloseTab(tab)
                    }
                    target.delete()
                }
                saveTabsState()
                fileTreeAdapter.reload()
                updateProjectBanner()
                Toast.makeText(this, "Deleted ${target.name}", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Cancel")
            .show()
    }

    private fun showOverflowMenu(anchor: View) {
        MenuHelper.show(
            context = this,
            anchor = anchor,
            title = "Code IDE",
            items = listOf(
                MenuHelper.Item.Action(
                    icon = R.drawable.ic_code,
                    title = "Find / Replace"
                ) { editorWebView.evaluateJavascript("window.editorFind();", null) },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_settings,
                    title = if (isWordWrap) "Disable Word Wrap" else "Enable Word Wrap",
                    badge = if (isWordWrap) "ON" else null
                ) {
                    isWordWrap = !isWordWrap
                    editorWebView.evaluateJavascript("window.editorSetWordWrap($isWordWrap);", null)
                },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_extension,
                    title = "Extensions",
                    badge = "${extensionManager.getEnabledExtensions().size} Active"
                ) {
                    startActivity(Intent(this, ExtensionManagerActivity::class.java))
                },

                MenuHelper.Item.Divider,

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_add_session,
                    title = "Increase Font (${currentFontSize + 2}px)"
                ) {
                    currentFontSize += 2
                    editorWebView.evaluateJavascript("window.editorSetFontSize($currentFontSize);", null)
                },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_settings,
                    title = "Decrease Font (${currentFontSize - 2}px)",
                    enabled = currentFontSize > 10
                ) {
                    if (currentFontSize > 10) currentFontSize -= 2
                    editorWebView.evaluateJavascript("window.editorSetFontSize($currentFontSize);", null)
                },

                MenuHelper.Item.Divider,

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_globe,
                    title = "Theme: One Dark"
                ) { editorWebView.evaluateJavascript("window.editorSetTheme('one_dark');", null) },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_globe,
                    title = "Theme: Monokai"
                ) { editorWebView.evaluateJavascript("window.editorSetTheme('monokai');", null) },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_globe,
                    title = "Theme: Dracula"
                ) { editorWebView.evaluateJavascript("window.editorSetTheme('dracula');", null) },

                MenuHelper.Item.Divider,

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_arrow_back,
                    title = "Minimize to Terminal"
                ) { minimizeToTerminal() },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_close,
                    title = "Close All Tabs",
                    destructive = true
                ) { confirmCloseAllTabs() },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_close,
                    title = "Exit IDE",
                    destructive = true
                ) { confirmAndExitIde() }
            )
        )
    }

    private fun confirmCloseAllTabs() {
        if (openTabs.isEmpty()) return
        val dirtyCount = openTabs.count { it.isDirty }
        if (dirtyCount == 0) {
            while (openTabs.isNotEmpty()) performCloseTab(openTabs.last())
            return
        }
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_save, ContextCompat.getColor(this, R.color.accent_yellow))
            .setTitle("Close All Tabs")
            .setMessage("You have $dirtyCount unsaved file(s). Save them before closing all tabs?")
            .setNeutralButton("Cancel")
            .setNegativeButton("Discard All", destructive = true) {
                for (tab in openTabs) {
                    IdeDraftStore.clear(this, tab.file)
                    tab.draftContent = null
                    tab.isDirty = false
                }
                while (openTabs.isNotEmpty()) performCloseTab(openTabs.last())
            }
            .setPositiveButton("Save All & Close") {
                saveAllDirtyTabs { ok ->
                    if (ok) {
                        while (openTabs.isNotEmpty()) performCloseTab(openTabs.last())
                    } else {
                        Toast.makeText(
                            this,
                            "Some files could not be saved; tabs were kept open.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .show()
    }

    private fun confirmAndExitIde() {
        val unsavedCount = openTabs.count { it.isDirty }
        if (unsavedCount > 0) {
            CustomDialog.Builder(this)
                .setIcon(R.drawable.ic_close, ContextCompat.getColor(this, R.color.accent_red))
                .setTitle("Exit Code IDE")
                .setMessage("You have $unsavedCount unsaved file(s). Do you want to save before exiting?")
                .setNeutralButton("Cancel")
                .setNegativeButton("Exit Without Saving", destructive = true) {
                    saveTabsState()
                    finish()
                }
                .setPositiveButton("Save & Exit") {
                    saveAllDirtyTabs { ok ->
                        if (ok) {
                            saveTabsState()
                            finish()
                        } else {
                            Toast.makeText(
                                this,
                                "Some files could not be saved; IDE kept open.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
                .show()
        } else {
            saveTabsState()
            finish()
        }
    }

    private fun saveTabsState() {
        try {
            val prefs = getSharedPreferences("ide_prefs", Context.MODE_PRIVATE)
            val tabPaths = JSONArray()
            for (tab in openTabs) {
                tabPaths.put(tab.file.absolutePath)
            }
            val activePath = if (activeTabIndex in openTabs.indices) {
                openTabs[activeTabIndex].file.absolutePath
            } else null

            prefs.edit()
                .putString(KEY_SAVED_OPEN_TABS, tabPaths.toString())
                .putString(KEY_ACTIVE_TAB_PATH, activePath)
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Error saving tabs state: ${e.message}")
        }
    }

    private fun restoreOrInitIdeSession() {
        val prefs = getSharedPreferences("ide_prefs", Context.MODE_PRIVATE)
        val welcomeShown = prefs.getBoolean(KEY_IDE_WELCOME_SHOWN, false)
        if (!welcomeShown) {
            // First time user launch: create hello.py welcome script
            prefs.edit().putBoolean(KEY_IDE_WELCOME_SHOWN, true).apply()
            val root = currentRootDir ?: getDefaultLinuxHome()
            val exampleFile = File(root, "hello.py")
            if (!exampleFile.exists()) {
                try {
                    exampleFile.writeText(
                        "# Welcome to AnLix Code IDE!\n" +
                        "# Write, edit and run Python, C, Node.js and Bash scripts natively.\n\n" +
                        "def main():\n" +
                        "    print(\"Hello from AnLix Code IDE!\")\n" +
                        "    print(\"Powered by Ubuntu 24.04 PRoot Engine.\")\n\n" +
                        "if __name__ == '__main__':\n" +
                        "    main()\n"
                    )
                } catch (ignored: Exception) {}
            }
            openFileInEditor(exampleFile)
            saveTabsState()
            return
        }

        // Subsequent runs: Restore last opened tabs
        val savedTabsRaw = prefs.getString(KEY_SAVED_OPEN_TABS, null)
        val savedActivePath = prefs.getString(KEY_ACTIVE_TAB_PATH, null)

        if (!savedTabsRaw.isNullOrEmpty()) {
            try {
                val jsonArr = JSONArray(savedTabsRaw)
                val filesToOpen = mutableListOf<File>()
                for (i in 0 until jsonArr.length()) {
                    val path = jsonArr.optString(i)
                    if (!path.isNullOrEmpty()) {
                        val file = File(path)
                        if (file.exists() && file.isFile) {
                            filesToOpen.add(file)
                        }
                    }
                }

                if (filesToOpen.isNotEmpty()) {
                    for (file in filesToOpen) {
                        val tab = IdeTab(file = file)
                        openTabs.add(tab)
                    }
                    tabsAdapter.notifyDataSetChanged()

                    var targetIdx = -1
                    if (!savedActivePath.isNullOrEmpty()) {
                        targetIdx = openTabs.indexOfFirst { it.file.absolutePath == savedActivePath }
                    }
                    if (targetIdx == -1) targetIdx = openTabs.size - 1
                    switchTab(targetIdx)
                    return
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to restore tabs: ${e.message}")
            }
        }

        // If no tabs were restored or all were closed by user: keep clean workspace
        openTabs.clear()
        activeTabIndex = -1
        tvActiveFilename.text = "AnLix IDE"
        editorWebView.visibility = View.INVISIBLE
        layoutEmptyWelcome.visibility = View.VISIBLE
    }

    private fun minimizeToTerminal() {
        saveTabsState()
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        startActivity(intent)
        Toast.makeText(this, "Code IDE running in background", Toast.LENGTH_SHORT).show()
    }

    private fun showCloseAllTerminalsDialog() {
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_trash, ContextCompat.getColor(this, R.color.accent_red))
            .setTitle("Close All Terminals")
            .setMessage("Do you want to terminate all open IDE terminal sessions?")
            .setPositiveButton("Close All", destructive = true) {
                val tm = terminalManager
                for (tab in ideTabs.toList()) {
                    try {
                        tm.closeSession(tab.sessionId)
                    } catch (ignored: Exception) {}
                }
                ideTabs.clear()
                activeIdeSessionId = null
                isTerminalAttached = false
                ideTerminalView.attachBuffer(TerminalBuffer())
                tvConsoleStatus.text = "Terminal (bash) — Idle"
                terminalTabAdapter.submitTabs(ideTabs, null)
                toggleConsole(show = false)
            }
            .setNeutralButton("Cancel")
            .show()
    }

    override fun onDestroy() {
        val tm = terminalManager
        for (tab in ideTabs.toList()) {
            try {
                tm.closeSession(tab.sessionId)
            } catch (ignored: Exception) {}
        }
        ideTabs.clear()
        activeIdeSessionId = null

        if (isServiceBound) {
            try {
                unbindService(serviceConnection)
            } catch (ignored: Exception) {}
            isServiceBound = false
        }
        try {
            com.mobilelinux.ide.extension.KernelSessionManager.getInstance(this).stopAll()
        } catch (ignored: Exception) {}
        extensionBridge?.destroy()
        extensionBridge = null
        super.onDestroy()
    }

    override fun onPause() {
        super.onPause()
        saveTabsState()
        // Flush the dirty buffer to the draft store so backgrounding or process
        // death cannot lose recent edits.
        if (activeTabIndex in openTabs.indices && openTabs[activeTabIndex].isDirty) {
            captureActiveDraft()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.data?.path?.let { filePath ->
            val file = File(filePath)
            if (file.exists() && file.isFile) {
                openFileInEditor(file)
            }
        }
    }

    private fun showNavigationDialog() {
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_code, ContextCompat.getColor(this, R.color.ide_accent))
            .setTitle("Code IDE Navigation")
            .setMessage("Do you want to minimize Code IDE (keep running in background) or exit completely?")
            .setNeutralButton("Cancel")
            .setNegativeButton("Exit IDE", destructive = true) {
                confirmAndExitIde()
            }
            .setPositiveButton("Minimize") {
                minimizeToTerminal()
            }
            .show()
    }

    override fun onResume() {
        super.onResume()
        if (isEditorReady) {
            syncExtensionsWithWebView()
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Extension Subsystem Methods
    // ──────────────────────────────────────────────────────────────────────────

    private fun loadAllEnabledExtensions() {
        if (!isEditorReady) return
        val enabled = extensionManager.getEnabledExtensions()
        for (ext in enabled) {
            loadExtensionIntoWebView(ext)
            loadedExtensionIds.add(ext.id)
        }
    }

    private fun syncExtensionsWithWebView() {
        val allExts = extensionManager.getInstalledExtensions()
        val currentEnabledIds = allExts.filter { it.isEnabled }.map { it.id }.toSet()

        // Unload extensions that were disabled or uninstalled in ExtensionManagerActivity
        val toUnload = loadedExtensionIds - currentEnabledIds
        for (id in toUnload) {
            unloadExtensionFromWebView(id)
        }

        // Load extensions that are enabled and not yet loaded
        for (ext in allExts.filter { it.isEnabled }) {
            if (!loadedExtensionIds.contains(ext.id)) {
                loadExtensionIntoWebView(ext)
                loadedExtensionIds.add(ext.id)
            }
        }
    }

    private fun loadExtensionIntoWebView(ext: InstalledExtension) {
        if (!isEditorReady) return
        try {
            val scriptFile = ext.mainScriptFile
            if (!scriptFile.exists()) return
            val jsCode = scriptFile.readText(Charsets.UTF_8)
            val cssCode = ext.stylesFile?.takeIf { it.exists() }?.readText(Charsets.UTF_8) ?: ""
            val safeJs = JSONObject.quote(jsCode)
            val safeCss = JSONObject.quote(cssCode)
            val safeId = JSONObject.quote(ext.id)
            val eval = "window.loadExtension && window.loadExtension($safeId, $safeJs, $safeCss);"
            editorWebView.evaluateJavascript(eval, null)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load extension into webview: ${ext.id}", e)
        }
    }

    private fun unloadExtensionFromWebView(extId: String) {
        if (!isEditorReady) return
        val safeId = JSONObject.quote(extId)
        editorWebView.evaluateJavascript("window.unloadExtension && window.unloadExtension($safeId);", null)
        loadedExtensionIds.remove(extId)
    }

    private fun sendCommandToActiveTerminal(cmd: String) {
        runOnUiThread {
            toggleConsole(show = true)
            if (activeIdeSessionId == null) {
                createNewIdeTerminalSession()
            }
            activeIdeSessionId?.let { sessId ->
                terminalManager.sendInput(sessId, (cmd.trimEnd() + "\n").toByteArray())
            }
        }
    }

    private fun handleBackPressed() {
        if (drawerLayout.isDrawerOpen(GravityCompat.START)) {
            drawerLayout.closeDrawer(GravityCompat.START)
        } else if (layoutConsoleBody.visibility == View.VISIBLE) {
            toggleConsole(show = false)
        } else {
            showNavigationDialog()
        }
    }

    @SuppressLint("MissingSuperCall")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        handleBackPressed()
    }
}
