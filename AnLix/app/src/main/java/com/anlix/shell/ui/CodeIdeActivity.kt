package com.anlix.shell.ui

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
import com.anlix.shell.ide.extension.ExtensionJsBridge
import com.anlix.shell.ide.extension.ExtensionManager
import com.anlix.shell.ide.extension.ExtensionsAdapter
import com.anlix.shell.ide.extension.InstalledExtension
import com.anlix.shell.ide.extension.KernelSessionManager
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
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
import com.anlix.shell.R
import com.anlix.shell.ide.*
import com.anlix.shell.ide.lsp.LanguageServerManager
import com.anlix.shell.ide.lsp.LanguageServers
import com.anlix.shell.ide.lsp.LspJson
import com.anlix.shell.runtime.UbuntuRuntime
import com.anlix.shell.service.LinuxService
import com.anlix.shell.terminal.SpecialKey
import com.anlix.shell.terminal.TerminalBuffer
import com.anlix.shell.terminal.TerminalManager
import com.anlix.shell.terminal.TerminalView
import com.anlix.shell.files.FileOperations
import com.anlix.shell.storage.StorageVolumeScanner
import com.anlix.shell.util.StorageHelper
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

    /** Files the user explicitly chose to open despite looking binary. */
    private val binaryOpenConfirmed = mutableSetOf<String>()

    companion object {
        private const val KEY_IDE_WELCOME_SHOWN = "initial_welcome_shown"
        private const val KEY_SAVED_OPEN_TABS = "saved_open_tabs"
        private const val KEY_ACTIVE_TAB_PATH = "saved_active_tab_path"
        private const val DRAFT_DEBOUNCE_MS = 1500L
        private const val KEY_RECENT_PROJECTS = "recent_project_roots"
        private const val MAX_PICKER_ENTRIES = 1000
        private const val MAX_GIT_ROWS = 500
        private const val MAX_DIFF_BYTES = 262144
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

    // Last real user gesture (touch/key). IdeBridge clipboard/save calls
    // from the editor realm are only honoured right after one, so an
    // extension script cannot silently read/write the clipboard or trigger
    // a save on its own (shared-realm partial mitigation).
    @Volatile private var lastUserGestureAtMs: Long = 0L

    private fun noteUserGesture() {
        lastUserGestureAtMs = android.os.SystemClock.uptimeMillis()
    }

    /** One gesture authorises one clipboard operation (E3). */
    private fun consumeUserGesture(): Boolean {
        if (!hasRecentUserGesture()) return false
        lastUserGestureAtMs = 0L
        return true
    }

    private fun hasRecentUserGesture(): Boolean =
        android.os.SystemClock.uptimeMillis() - lastUserGestureAtMs <= 1_200L

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN ||
            ev.actionMasked == MotionEvent.ACTION_UP
        ) {
            noteUserGesture()
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        noteUserGesture()
    }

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
    private lateinit var etDrawerFilter: EditText
    private lateinit var tvDrawerSelection: TextView
    private lateinit var btnDrawerPaste: ImageView

    // Drawer copy/cut clipboard (paths only; paste re-validates each one).
    private var drawerClipboard: List<File> = emptyList()
    private var drawerClipboardCut: Boolean = false

    // Data & Adapters
    private val openTabs = mutableListOf<IdeTab>()
    private var activeTabIndex = -1
    private lateinit var tabsAdapter: IdeTabsAdapter
    private lateinit var fileTreeAdapter: FileTreeAdapter
    private lateinit var codeRunner: CodeRunner

    private var currentRootDir: File? = null
    private var isEditorReady = false
    private var pendingFileToOpen: File? = null
    /** (file path, 1-based line, 0-based column) from a project-search
     *  hit or go-to-definition, applied once that file's content actually
     *  reaches the editor. A fixed delay raced slow loads and jumped in
     *  the previous file instead. */
    private var pendingGotoLine: Triple<String, Int, Int>? = null

    // Language server / IntelliSense (step 6): one optional server at a
    // time, only while this IDE is in front with a supported file open.
    private lateinit var languageServerManager: LanguageServerManager
    private var lspSyncJob: Job? = null
    private var lspSignatureSeq: Int = 0
    private var tabSwitchInProgress = false
    private var draftCaptureJob: Job? = null
    private var currentFontSize = 14
    private var isWordWrap = false

    // Real Linux Terminal Service & Multi-Terminal Sessions
    private val terminalManager: TerminalManager by lazy { TerminalManager.getInstance(applicationContext) }
    private var linuxService: LinuxService? = null
    private var isServiceBound = false
    private val ideTabs = mutableListOf<IdeTerminalTabItem>()

    /** Sessions this activity created (vs adopted pre-existing ones). */
    private val ownedIdeSessionIds = mutableSetOf<String>()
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
        languageServerManager = LanguageServerManager(this, codeRunner) { event ->
            handleLspEvent(event)
        }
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

        // A file handed over at launch (e.g. tapped in the file manager)
        // opens on top of the restored session. onNewIntent covers the
        // already-running case; a fresh launch never reaches it.
        intent.data?.path?.let { filePath ->
            val file = File(filePath)
            if (file.exists() && file.isFile) {
                openFileInEditor(file)
            }
        }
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
        etDrawerFilter = findViewById(R.id.et_drawer_filter)
        tvDrawerSelection = findViewById(R.id.tv_drawer_selection)
        btnDrawerPaste = findViewById(R.id.btn_drawer_paste)
        etDrawerFilter.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {
                if (::fileTreeAdapter.isInitialized) {
                    fileTreeAdapter.setFilter(c?.toString().orEmpty())
                }
            }
            override fun afterTextChanged(e: android.text.Editable?) {}
        })
        tvDrawerSelection.setOnClickListener { showSelectionActions(it) }
        btnDrawerPaste.setOnClickListener {
            pasteInto(currentRootDir ?: getDefaultLinuxHome())
        }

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

    private fun createNewIdeTerminalSession(customName: String? = null, initialDir: String? = null) {
        lifecycleScope.launch { createNewIdeTerminalSessionAsync(customName, initialDir) }
    }

    private suspend fun createNewIdeTerminalSessionAsync(
        customName: String? = null,
        initialDir: String? = null
    ): String {
        val tm = terminalManager
        val startDir = initialDir
            ?: currentRootDir?.let { codeRunner.toLinuxPath(it) }
            ?: "/home/ubuntu"
        val sessionName = customName ?: run {
            val nextNum = ideTabs.size + 1
            "Terminal $nextNum"
        }

        // Session creation spawns PRoot and touches disk; never on main thread.
        val session = tm.createSessionAsync(sessionName, initialDir = startDir)
        ownedIdeSessionIds.add(session.id)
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
        ownedIdeSessionIds.remove(item.sessionId)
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
        if (!folder.exists() || !folder.isDirectory || !isPathAllowed(folder)) return
        currentRootDir = folder
        val prefs = getSharedPreferences("ide_prefs", Context.MODE_PRIVATE)
        val recent = RecentProjects.updated(recentProjectPaths(), folder.absolutePath)
        prefs.edit()
            .putString("last_project_root", folder.absolutePath)
            .putString(KEY_RECENT_PROJECTS, JSONArray(recent).toString())
            .apply()

        updateProjectBanner()
        fileTreeAdapter.setRootDir(folder)

        val linuxPath = codeRunner.toLinuxPath(folder)

        // Sync terminal working directory to newly opened project
        activeIdeSessionId?.takeIf { ideTabs.isNotEmpty() }?.let { sessId ->
            sendLineToTerminal(sessId, "cd ${RunCommandResolver.shellQuote(linuxPath)}")
        }

        Toast.makeText(this, "Project opened: ${folder.name}", Toast.LENGTH_SHORT).show()
        refreshGitTreeColors()
        // The language server is scoped to the project root; a new root
        // restarts it for the still-open file.
        openTabs.getOrNull(activeTabIndex)?.takeIf { it.contentLoaded }?.let { tab ->
            languageServerManager.onActiveFile(tab.file, folder, null)
        }
    }

    private fun recentProjectPaths(): List<String> {
        val raw = getSharedPreferences("ide_prefs", Context.MODE_PRIVATE)
            .getString(KEY_RECENT_PROJECTS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { p -> p.isNotBlank() } }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun updateProjectBanner() {
        val dir = currentRootDir ?: return
        val rootfs = UbuntuRuntime.getInstance(this).rootfsDir
        val home = File(rootfs, "home/ubuntu")

        tvProjectFolderName.text = if (dir.absolutePath == home.absolutePath) "ubuntu (~)" else dir.name
        tvProjectFolderPath.text = codeRunner.toLinuxPath(dir)

        val parent = dir.parentFile
        val canGoUp = parent != null && parent.canRead() && isPathAllowed(parent)
        btnDrawerNavigateUp.alpha = if (canGoUp) 1.0f else 0.35f
        btnDrawerNavigateUp.isEnabled = canGoUp
    }

    private fun navigateUpToParentDirectory() {
        val dir = currentRootDir ?: return
        val parent = dir.parentFile
        if (parent != null && parent.exists() && parent.isDirectory && isPathAllowed(parent)) {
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

        var currentBrowseDir: File =
            initialDir?.takeIf { it.isDirectory && isPathAllowed(it) }
                ?: currentRootDir?.takeIf { it.isDirectory && isPathAllowed(it) }
                ?: defaultHome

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
        val extraChips = dialogView.findViewById<LinearLayout>(R.id.ll_picker_extra_chips)
        val etPickerPath = dialogView.findViewById<EditText>(R.id.et_picker_path)
        val btnPickerGo = dialogView.findViewById<View>(R.id.btn_picker_go_path)
        val cbPickerHidden = dialogView.findViewById<CheckBox>(R.id.cb_picker_hidden)
        var pickerShowHidden = false

        rvFolders.layoutManager = LinearLayoutManager(this)
        val dm = resources.displayMetrics
        // Cap the list so header + chips + buttons still fit short
        // (landscape) displays instead of pushing actions off-screen.
        val listMaxDp = DialogSizing.bodyMaxHeightDp(
            screenHeightDp = (dm.heightPixels / dm.density).toInt(),
            hasIcon = true,
            hasTitle = true,
            buttonRows = 1
        ).coerceAtMost(440)
        val preferredListHeight = (dm.heightPixels * 0.45).toInt()
            .coerceIn((180 * dm.density).toInt(), (listMaxDp * dm.density).toInt())
        (rvFolders.parent as? View)?.layoutParams?.height = preferredListHeight

        var dialog: android.app.Dialog? = null
        lateinit var pickerAdapter: FolderPickerAdapter

        fun loadSubfolders(dir: File) {
            // Never browse above the allowed roots (rootfs / sdcard / volumes).
            if (!isPathAllowed(dir)) {
                Toast.makeText(
                    this@CodeIdeActivity,
                    "That folder is outside the IDE workspace",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
            if (!dir.isDirectory) {
                Toast.makeText(
                    this@CodeIdeActivity,
                    "That folder is gone or not readable (storage may have been removed)",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            currentBrowseDir = dir
            tvCurrentPath.text = codeRunner.toLinuxPath(dir)

            val allEntries = dir.listFiles()
                ?.filter { pickerShowHidden || !it.name.startsWith(".") }
                ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
                ?: emptyList()

            // A folder with tens of thousands of entries (camera roll,
            // downloads) must not freeze the picker building rows.
            val shownEntries = allEntries.take(MAX_PICKER_ENTRIES)
            if (shownEntries.size < allEntries.size) {
                Toast.makeText(
                    this,
                    "Showing first ${shownEntries.size} of ${allEntries.size} entries",
                    Toast.LENGTH_SHORT
                ).show()
            }
            tvEmpty.visibility = if (allEntries.isEmpty()) View.VISIBLE else View.GONE
            pickerAdapter.updateFolders(shownEntries)

            val parent = dir.parentFile
            val canUp = parent != null && parent.canRead() && isPathAllowed(parent)
            btnUp.alpha = if (canUp) 1.0f else 0.35f
            btnUp.isEnabled = canUp

            btnSelect.text = "Open Folder"
        }

        pickerAdapter = FolderPickerAdapter(
            emptyList(),
            onFolderClick = { selectedSubfolder -> loadSubfolders(selectedSubfolder) },
            onFileClick = { file ->
                // Direct open: no need to make the parent a project first.
                dialog?.dismiss()
                drawerLayout.closeDrawer(GravityCompat.START)
                openFileInEditor(file)
            }
        )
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

        cbPickerHidden.setOnCheckedChangeListener { _, checked ->
            pickerShowHidden = checked
            loadSubfolders(currentBrowseDir)
        }

        fun goToTypedPath() {
            val typed = etPickerPath.text.toString().trim()
            if (typed.isBlank()) return
            val target = resolveTypedPath(typed)
            when {
                target == null -> Toast.makeText(
                    this, "Path not found or outside the IDE workspace", Toast.LENGTH_LONG
                ).show()
                target.isDirectory -> loadSubfolders(target)
                target.isFile -> {
                    dialog?.dismiss()
                    drawerLayout.closeDrawer(GravityCompat.START)
                    openFileInEditor(target)
                }
            }
        }
        btnPickerGo.setOnClickListener { goToTypedPath() }
        etPickerPath.setOnEditorActionListener { _, _, _ -> goToTypedPath(); true }

        // Recent projects + phone storage + removable OTG/SD volumes.
        fun addPickerChip(label: String, dir: File) {
            val chip = com.google.android.material.button.MaterialButton(
                this, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = label
                textSize = 11f
                isAllCaps = false
                setTextColor(ContextCompat.getColor(this@CodeIdeActivity, R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, (34 * resources.displayMetrics.density).toInt()
                ).apply { marginEnd = (6 * resources.displayMetrics.density).toInt() }
                setOnClickListener { loadSubfolders(dir) }
            }
            extraChips.addView(chip)
        }
        val phoneStorage = File("/storage/emulated/0")
        if (phoneStorage.isDirectory && phoneStorage.canRead()) {
            addPickerChip("Phone storage", phoneStorage)
        }
        lifecycleScope.launch {
            val volumes = withContext(Dispatchers.IO) {
                runCatching { StorageVolumeScanner(this@CodeIdeActivity).scan() }
                    .getOrDefault(emptyList())
            }
            for (volume in volumes.filter { it.removable && !it.hostPath.isNullOrBlank() }) {
                val dir = File(volume.hostPath!!)
                if (dir.isDirectory && dir.canRead()) {
                    addPickerChip("OTG: ${volume.label}", dir)
                }
            }
        }
        for (recentPath in recentProjectPaths()) {
            val dir = File(recentPath)
            if (dir.isDirectory && dir.absolutePath != currentBrowseDir.absolutePath) {
                addPickerChip("Recent: ${dir.name}", dir)
            }
        }

        // Navigate up one level
        btnUp.setOnClickListener {
            val parent = currentBrowseDir.parentFile
            if (parent != null && parent.exists() && parent.isDirectory && isPathAllowed(parent)) {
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
        val width = (DialogSizing.widthDp((dm.widthPixels / dm.density).toInt())
            .coerceAtLeast(320) * dm.density).toInt()
            .coerceAtMost(dm.widthPixels - (32 * dm.density).toInt())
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
            onDeleteMany = { targets -> confirmDeleteMany(targets) },
            onCopyPath = { target ->
                val linuxPath = codeRunner.toLinuxPath(target)
                val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newPlainText("Path", linuxPath))
                Toast.makeText(this, "Copied: $linuxPath", Toast.LENGTH_SHORT).show()
            },
            onCopyFiles = { targets -> setDrawerClipboard(targets, cut = false) },
            onCutFiles = { targets -> setDrawerClipboard(targets, cut = true) },
            onPasteInto = { dest -> pasteInto(dest) },
            onDuplicate = { target -> duplicateFile(target) },
            onTerminalHere = { dir -> openTerminalHere(dir) },
            onSelectionChanged = { count -> updateSelectionBar(count) },
            hasClipboard = { drawerClipboard.isNotEmpty() }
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
            refreshGitTreeColors()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings = editorWebView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.cacheMode = WebSettings.LOAD_NO_CACHE

        // The editor page is the only navigation allowed: IdeBridge and
        // ExtensionBridge must never be exposed to a remote/other file page.
        editorWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return true
                return !url.startsWith("file:///android_asset/editor/")
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return url == null || !url.startsWith("file:///android_asset/editor/")
            }
        }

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
                        scheduleLspSync()
                    } else {
                        draftCaptureJob?.cancel()
                    }
                    if (activeTabIndex in openTabs.indices) {
                        val tab = openTabs[activeTabIndex]
                        if (isDirty) tab.editGeneration++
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
                // Ctrl+S / editor save shortcut only; extension scripts
                // calling IdeBridge.onSaveShortcut() without a gesture are
                // ignored. The toolbar save button calls saveCurrentFile()
                // directly and is unaffected.
                if (hasRecentUserGesture()) {
                    runOnUiThread { saveCurrentFile() }
                }
            },
            onCopyText = { text ->
                if (consumeUserGesture()) runOnUiThread {
                    if (text.isNotEmpty()) {
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = ClipData.newPlainText("Copied Text", text)
                        clipboard.setPrimaryClip(clip)
                    }
                }
            },
            onCutText = { text ->
                if (consumeUserGesture()) runOnUiThread {
                    if (text.isNotEmpty()) {
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = ClipData.newPlainText("Cut Text", text)
                        clipboard.setPrimaryClip(clip)
                    }
                }
            },
            onPasteReq = {
                if (consumeUserGesture()) runOnUiThread {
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
            },
            onCompletionRequest = { requestId, row, col, prefix ->
                runOnUiThread { handleLspCompletionRequest(requestId, row, col, prefix) }
            },
            onSignatureHelpRequest = { row, col ->
                runOnUiThread { handleLspSignatureRequest(row, col) }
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
                editorWebView.evaluateJavascript(
                    "window.editorSetAltModifier && window.editorSetAltModifier($isEditorAltActive);",
                    null
                )
            }
            is ExtraKeysView.KeyAction.ToggleShift -> {
                isEditorShiftActive = !isEditorShiftActive
                extraKeysView.setModifierActive("Shift", isEditorShiftActive)
                editorWebView.evaluateJavascript(
                    "window.editorSetShiftModifier && window.editorSetShiftModifier($isEditorShiftActive);",
                    null
                )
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
                // Alt/Shift are one-shot for navigation keys (JS consumes them).
                resetEditorAltShiftState()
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
                } else if (isEditorAltActive) {
                    // Alt+letter: common editor operations.
                    when (action.text.uppercase()) {
                        "D" -> editorWebView.evaluateJavascript(
                            "window.editorHandleSpecialKey('DUPLICATE_LINE');", null
                        )
                        "B" -> editorWebView.evaluateJavascript(
                            "window.editorHandleSpecialKey('LEFT');", null
                        )
                        "F" -> editorWebView.evaluateJavascript(
                            "window.editorHandleSpecialKey('RIGHT');", null
                        )
                        else -> {
                            val escaped = JSONObject.quote(action.text)
                            editorWebView.evaluateJavascript("window.editorInsert($escaped);", null)
                        }
                    }
                    resetEditorAltShiftState()
                } else {
                    val text = if (isEditorShiftActive) shiftTransform(action.text) else action.text
                    val escaped = JSONObject.quote(text)
                    editorWebView.evaluateJavascript("window.editorInsert($escaped);", null)
                    resetEditorAltShiftState()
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

    private fun resetEditorAltShiftState() {
        if (isEditorAltActive) {
            isEditorAltActive = false
            extraKeysView.setModifierActive("Alt", false)
            editorWebView.evaluateJavascript(
                "window.editorSetAltModifier && window.editorSetAltModifier(false);", null
            )
        }
        if (isEditorShiftActive) {
            isEditorShiftActive = false
            extraKeysView.setModifierActive("Shift", false)
            editorWebView.evaluateJavascript(
                "window.editorSetShiftModifier && window.editorSetShiftModifier(false);", null
            )
        }
    }

    /** Shifted form of extra-keys text (letters and common symbols). */
    private fun shiftTransform(text: String): String {
        val shifted = mapOf(
            '1' to '!', '2' to '@', '3' to '#', '4' to '$', '5' to '%',
            '6' to '^', '7' to '&', '8' to '*', '9' to '(', '0' to ')',
            '-' to '_', '=' to '+', '[' to '{', ']' to '}', '\\' to '|',
            ';' to ':', '\'' to '"', ',' to '<', '.' to '>', '/' to '?',
            '`' to '~'
        )
        return text.map { ch -> shifted[ch] ?: ch.uppercaseChar() }.joinToString("")
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) noteUserGesture()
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
        val canonical = IdeFileGuard.canonicalKey(file)
        val existingIndex = openTabs.indexOfFirst { IdeFileGuard.canonicalKey(it.file) == canonical }
        if (existingIndex != -1) {
            switchTab(existingIndex)
            return
        }
        if (openTabs.size >= IdeFileGuard.MAX_TABS) {
            Toast.makeText(
                this,
                "Too many open tabs (${IdeFileGuard.MAX_TABS}). Close one first.",
                Toast.LENGTH_LONG
            ).show()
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
        val tab = openTabs.getOrNull(activeTabIndex)
            ?.takeIf { it.file.absolutePath == file.absolutePath }
        // Until this file's own content reaches the editor, Save/Run must
        // refuse: the editor still shows the previous file (C1).
        tab?.contentLoaded = false
        tab?.readOnlyReason = null
        val inMemoryDraft = tab?.draftContent
        // Size guard: Ace + the JS bridge cannot handle huge files; loading
        // one would freeze/OOM the IDE on low-end phones.
        if (file.isFile && file.length() > IdeFileGuard.MAX_EDITOR_BYTES) {
            Toast.makeText(
                this,
                "\"${file.name}\" is too large to edit " +
                    "(${file.length() / (1024 * 1024)} MB, limit " +
                    "${IdeFileGuard.MAX_EDITOR_BYTES / (1024 * 1024)} MB). " +
                    "Open it in the terminal instead.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        // Disk read off the main thread; apply only if this tab is still active.
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    if (file.isFile &&
                        file.absolutePath !in binaryOpenConfirmed &&
                        IdeFileGuard.looksBinary(file)
                    ) {
                        throw IdeFileGuard.BinaryFileException(file.name)
                    }
                    val bytes = if (file.exists()) file.readBytes() else ByteArray(0)
                    val strict = IdeFileGuard.decodeUtf8Strict(bytes)
                    val nonUtf8 = strict == null
                    val diskContent = strict ?: String(bytes, Charsets.UTF_8)
                    val draft = inMemoryDraft ?: IdeDraftStore.load(this@CodeIdeActivity, file)
                    val useDraft = draft != null && draft != diskContent && !nonUtf8
                    if (draft != null && !useDraft) {
                        IdeDraftStore.clear(this@CodeIdeActivity, file)
                    }
                    LoadResult(
                        if (useDraft) draft ?: diskContent else diskContent,
                        draft, useDraft, nonUtf8, IdeFileGuard.contentHash(diskContent)
                    )
                }
            }
            loaded.onSuccess { (content, draft, useDraft, nonUtf8, diskHash) ->
                if (openTabs.getOrNull(activeTabIndex)?.file?.absolutePath != file.absolutePath) {
                    return@onSuccess
                }
                if (tab != null) {
                    tab.draftContent = if (useDraft) draft else null
                    tab.contentLoaded = true
                    tab.lastSavedHash = diskHash
                    tab.readOnlyReason = if (nonUtf8) {
                        "This file is not valid UTF-8 text. It is open read-only " +
                            "so saving cannot corrupt it. Convert it in the terminal first."
                    } else null
                    if (nonUtf8) {
                        Toast.makeText(
                            this@CodeIdeActivity, tab.readOnlyReason, Toast.LENGTH_LONG
                        ).show()
                    }
                }
                val mode = IdeTab.detectMode(file.name)
                val jsonPath = JSONObject.quote(file.absolutePath)
                val jsonContent = JSONObject.quote(content)
                val jsonMode = JSONObject.quote(mode)

                editorWebView.evaluateJavascript(
                    "window.editorSetFile($jsonPath, $jsonContent, $jsonMode, $useDraft);",
                    null
                )
                // IntelliSense follows the active file: starts the right
                // server, stops the previous language's, syncs this text
                // (draft included) as didOpen.
                languageServerManager.onActiveFile(file, currentRootDir, content)
                pendingGotoLine?.takeIf { it.first == file.absolutePath }?.let { pending ->
                    pendingGotoLine = null
                    editorWebView.evaluateJavascript(
                        "window.editorGotoLine(${pending.second}, ${pending.third});", null
                    )
                }
                btnSaveFile.setColorFilter(
                    getColor(if (useDraft) R.color.accent_yellow else R.color.text_secondary)
                )
                if (tab != null && useDraft) {
                    tab.isDirty = true
                    tabsAdapter.notifyItemChanged(activeTabIndex)
                    Toast.makeText(
                        this@CodeIdeActivity,
                        "Recovered unsaved changes for ${file.name}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { e ->
                if (e is IdeFileGuard.BinaryFileException) {
                    CustomDialog.Builder(this@CodeIdeActivity)
                        .setTitle("Binary file?")
                        .setMessage(
                            "\"${file.name}\" looks like a binary file, not text. " +
                                "Opening and saving it in the editor can corrupt it."
                        )
                        .setPositiveButton("Open anyway") {
                            binaryOpenConfirmed.add(file.absolutePath)
                            loadFileIntoEditor(file)
                        }
                        .setNeutralButton("Cancel")
                        .show()
                    return@onFailure
                }
                Log.e(TAG, "Failed to load file: ${e.message}", e)
                Toast.makeText(
                    this@CodeIdeActivity,
                    "Error reading file: ${e.message}",
                    Toast.LENGTH_SHORT
                ).show()
            }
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
        if (!activeTab.contentLoaded) {
            Toast.makeText(
                this,
                "\"${activeTab.title}\" did not load into the editor, so it cannot be saved.",
                Toast.LENGTH_LONG
            ).show()
            onComplete?.invoke(false)
            return
        }
        activeTab.readOnlyReason?.let { reason ->
            Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
            onComplete?.invoke(false)
            return
        }
        val generationAtSave = activeTab.editGeneration

        editorWebView.evaluateJavascript(
            "window.editorWillSaveFile && window.editorWillSaveFile(${JSONObject.quote(activeTab.file.absolutePath)});",
            null
        )
        editorWebView.evaluateJavascript("window.editorGetContent();") { result ->
            val content = decodeJsString(result)
            // Clean file: re-saving would only churn mtime/mode (C3).
            if (!activeTab.isDirty &&
                IdeFileGuard.contentHash(content) == activeTab.lastSavedHash
            ) {
                onComplete?.invoke(true)
                return@evaluateJavascript
            }
            lifecycleScope.launch {
                val writeResult = withContext(Dispatchers.IO) {
                    runCatching {
                        if (!isPathAllowed(activeTab.file)) {
                            throw SecurityException("File is outside the IDE workspace")
                        }
                        activeTab.file.parentFile?.mkdirs()
                        IdeFileGuard.atomicWriteText(activeTab.file, content)
                    }
                }
                val success = writeResult.isSuccess
                if (success) {
                    languageServerManager.onDocumentSaved(activeTab.file, content)
                    activeTab.lastSavedHash = IdeFileGuard.contentHash(content)
                    // Edits made while the write ran are not in the saved
                    // snapshot: keep the tab dirty and keep their draft (C2).
                    val editedDuringSave = activeTab.editGeneration != generationAtSave
                    if (editedDuringSave) {
                        activeTab.isDirty = true
                        captureActiveDraft()
                        Toast.makeText(
                            this@CodeIdeActivity,
                            "Saved, but newer edits are still unsaved.",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        withContext(Dispatchers.IO) {
                            IdeDraftStore.clear(this@CodeIdeActivity, activeTab.file)
                        }
                        activeTab.draftContent = null
                        activeTab.isDirty = false
                        editorWebView.evaluateJavascript("window.editorMarkClean();", null)
                    }
                    val idx = openTabs.indexOfFirst { it === activeTab }
                    if (idx >= 0) {
                        tabsAdapter.notifyItemChanged(idx)
                        if (idx == activeTabIndex) {
                            btnSaveFile.setColorFilter(getColor(R.color.text_secondary))
                        }
                    }
                } else {
                    val e = writeResult.exceptionOrNull()
                    Log.e(TAG, "Save error: ${e?.message}", e)
                    Toast.makeText(
                        this@CodeIdeActivity,
                        "Failed to save: ${e?.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                onComplete?.invoke(success && activeTab.editGeneration == generationAtSave)
            }
        }
    }

    private fun saveAllDirtyTabs(onComplete: (Boolean) -> Unit) {
        val activeTab = openTabs.getOrNull(activeTabIndex)
        saveCurrentFile { activeOk ->
            val inactiveDirty = openTabs.filter { it !== activeTab && it.isDirty }
            lifecycleScope.launch {
                var allOk = activeOk || activeTab?.isDirty != true
                for (tab in inactiveDirty) {
                    if (!tab.contentLoaded || tab.readOnlyReason != null) {
                        allOk = false
                        continue
                    }
                    val content = tab.draftContent
                        ?: withContext(Dispatchers.IO) { IdeDraftStore.load(this@CodeIdeActivity, tab.file) }
                    if (content == null) {
                        allOk = false
                        continue
                    }
                    val saved = withContext(Dispatchers.IO) {
                        runCatching {
                            if (!isPathAllowed(tab.file)) {
                                throw SecurityException("File is outside the IDE workspace")
                            }
                            tab.file.parentFile?.mkdirs()
                            IdeFileGuard.atomicWriteText(tab.file, content)
                            IdeDraftStore.clear(this@CodeIdeActivity, tab.file)
                        }.isSuccess
                    }
                    if (saved) {
                        tab.draftContent = null
                        tab.isDirty = false
                    } else {
                        Log.e(TAG, "Failed to save ${tab.file.name}")
                        allOk = false
                    }
                }
                tabsAdapter.notifyDataSetChanged()
                onComplete(allOk)
            }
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
                        // Inactive dirty tab: save from its captured draft.
                        // If no draft exists, keep the tab open instead of
                        // silently discarding unsaved changes.
                        lifecycleScope.launch {
                            val content = tab.draftContent ?: withContext(Dispatchers.IO) {
                                IdeDraftStore.load(this@CodeIdeActivity, tab.file)
                            }
                            if (content == null) {
                                Toast.makeText(
                                    this@CodeIdeActivity,
                                    "Could not save \"${tab.title}\"; tab kept open.",
                                    Toast.LENGTH_LONG
                                ).show()
                                return@launch
                            }
                            val saved = withContext(Dispatchers.IO) {
                                runCatching {
                                    if (!isPathAllowed(tab.file)) {
                                        throw SecurityException("File is outside the IDE workspace")
                                    }
                                    tab.file.parentFile?.mkdirs()
                                    IdeFileGuard.atomicWriteText(tab.file, content)
                                    IdeDraftStore.clear(this@CodeIdeActivity, tab.file)
                                }
                            }
                            if (saved.isSuccess) {
                                tab.draftContent = null
                                tab.isDirty = false
                                performCloseTab(tab)
                            } else {
                                Toast.makeText(
                                    this@CodeIdeActivity,
                                    "Failed to save: ${saved.exceptionOrNull()?.message}",
                                    Toast.LENGTH_SHORT
                                ).show()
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
            // No file open: the language server stops with it.
            languageServerManager.onActiveFile(null, currentRootDir, null)
            editorWebView.evaluateJavascript(
                "window.editorClearDiagnostics && window.editorClearDiagnostics();" +
                    "window.editorHideSignature && window.editorHideSignature();",
                null
            )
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
            val ok = IdeDraftStore.save(this@CodeIdeActivity, file, content)
            if (!ok) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@CodeIdeActivity,
                        "Unsaved changes for ${file.name} are too large to keep as a draft. Save soon.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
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
                StorageHelper.getWorkspaceDir(this).canonicalFile,
                StorageHelper.getSdcardMountDir(this).canonicalFile,
                UbuntuRuntime.getInstance(this).externalVolumesDir().canonicalFile,
                // Removable OTG/SD volumes mount under /storage/<uuid> and
                // are browsable in the file manager, so a text file tapped
                // there must open here too. (A volume scan per call would
                // jank: this check runs on every tab switch and save.)
                File("/storage").canonicalFile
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

        val tabForRun = openTabs[activeTabIndex]
        if (!tabForRun.contentLoaded || tabForRun.readOnlyReason != null) {
            Toast.makeText(
                this,
                tabForRun.readOnlyReason
                    ?: "\"${tabForRun.title}\" did not load, so it cannot be run.",
                Toast.LENGTH_LONG
            ).show()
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
                RunKind.OPEN_BROWSER -> DevBrowserActivity.openUrl(this, android.net.Uri.fromFile(file).toString())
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
        if (existing != null) {
            sendLineToTerminal(existing, "cd ${RunCommandResolver.shellQuote(dir)} && $command")
        } else {
            lifecycleScope.launch {
                val sessId = createNewIdeTerminalSessionAsync(initialDir = dir)
                sendLineToTerminal(sessId, "cd ${RunCommandResolver.shellQuote(dir)} && $command")
            }
        }
    }

    /**
     * Types [line] into the session's shell. A freshly created PTY needs seconds before bash reads
     * stdin, and TerminalManager.sendInput() drops writes to a dead session without throwing, so
     * the line is queued until the session reports its first output (or 20s pass).
     */
    private fun sendLineToTerminal(sessionId: String, line: String) {
        val tm = terminalManager
        if (pendingTerminalLineJob?.isActive == true) {
            Toast.makeText(
                this, "Terminal is still starting — tap Run again in a moment.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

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

    /**
     * A dialog entry name must be a single path segment inside the allowed
     * workspace — `../`, `/` or `\` would escape the parent directory.
     */
    private fun resolveDialogEntry(parentDir: File, name: String): File? {
        if (name.isBlank() || name == "." || name == ".." ||
            name.contains('/') || name.contains('\\') || name.contains('\u0000')
        ) {
            return null
        }
        val target = File(parentDir, name)
        return try {
            val parentCanonical = parentDir.canonicalFile
            val targetCanonical = target.canonicalFile
            if (targetCanonical.parentFile?.path != parentCanonical.path) return null
            target.takeIf { isPathAllowed(it) }
        } catch (e: Exception) {
            null
        }
    }

    private fun showNewFileDialog(parentDir: File) {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_file_action, null)
        val etName = dialogView.findViewById<EditText>(R.id.et_file_name)
        val til = dialogView.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.til_file_name)
        til?.hint = "File name or path (e.g. main.py, src/main.py)"

        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_file_plus, ContextCompat.getColor(this, R.color.ide_accent))
            .setTitle("New File")
            .setMessage("Create a new file in ${parentDir.name}:")
            .setView(dialogView)
            .setPositiveButtonWithResult("Create") {
                val name = etName.text.toString().trim()
                val newFile = resolveNestedEntry(parentDir, name)
                if (newFile != null) {
                    if (!newFile.exists()) {
                        val created = runCatching {
                            newFile.parentFile?.mkdirs()
                            newFile.createNewFile()
                        }.getOrDefault(false)
                        if (!created) {
                            Toast.makeText(
                                this,
                                "Could not create $name (folder may be read-only or gone)",
                                Toast.LENGTH_LONG
                            ).show()
                            return@setPositiveButtonWithResult false
                        }
                        fileTreeAdapter.reload()
                        openFileInEditor(newFile)
                        Toast.makeText(this, "Created $name", Toast.LENGTH_SHORT).show()
                        true
                    } else {
                        Toast.makeText(this, "File already exists", Toast.LENGTH_SHORT).show()
                        false
                    }
                } else {
                    Toast.makeText(this, "Enter a file name or relative path like src/main.py", Toast.LENGTH_SHORT).show()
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
                val newFolder = resolveDialogEntry(parentDir, name)
                if (newFolder != null) {
                    if (!newFolder.exists() &&
                        runCatching { newFolder.mkdirs() }.getOrDefault(false)
                    ) {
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
                val dest = target.parentFile?.let { resolveDialogEntry(it, newName) }
                if (dest != null && newName != target.name && !dest.exists()) {
                    if (target.renameTo(dest)) {
                        // Remap the renamed file AND every open tab below a
                        // renamed folder, or saves recreate the old path (C7).
                        val targetPath = target.absolutePath
                        openTabs.indices.forEach { idx ->
                            val tab = openTabs[idx]
                            val path = tab.file.absolutePath
                            if (path == targetPath ||
                                path.startsWith(targetPath + File.separator)
                            ) {
                                val newFile = File(dest.absolutePath + path.removePrefix(targetPath))
                                tab.draftContent?.let { content ->
                                    IdeDraftStore.save(this, newFile, content)
                                }
                                IdeDraftStore.clear(this, tab.file)
                                openTabs[idx] = tab.copy(
                                    file = newFile,
                                    title = newFile.name,
                                    mode = IdeTab.detectMode(newFile.name)
                                )
                                tabsAdapter.notifyItemChanged(idx)
                                if (activeTabIndex == idx) tvActiveFilename.text = newFile.name
                            }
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
                    Toast.makeText(
                        this,
                        "Enter a plain new name that does not already exist",
                        Toast.LENGTH_SHORT
                    ).show()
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
                if (!isPathAllowed(target)) {
                    Toast.makeText(this, "This path is outside the IDE workspace.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                // Boundary-aware match: deleting /app must not close /app2 tabs.
                val targetPath = target.absolutePath
                val tabsToClose = openTabs.filter {
                    it.file.absolutePath == targetPath ||
                        it.file.absolutePath.startsWith(targetPath + File.separator)
                }
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        for (tab in tabsToClose) {
                            IdeDraftStore.clear(this@CodeIdeActivity, tab.file)
                        }
                        if (target.isDirectory) com.anlix.shell.runtime.RuntimeGuards.deleteTreeGuarded(target) else target.delete()
                    }
                    for (tab in tabsToClose) {
                        tab.draftContent = null
                        performCloseTab(tab)
                    }
                    saveTabsState()
                    fileTreeAdapter.reload()
                    updateProjectBanner()
                    Toast.makeText(
                        this@CodeIdeActivity,
                        "Deleted ${target.name}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNeutralButton("Cancel")
            .show()
    }

    // =========================================================================
    // Explorer power features (steps 1-2): clipboard, selection, paths
    // =========================================================================

    /** Maps a typed Linux/host path to a real file inside the allowed roots. */
    private fun resolveTypedPath(typed: String): File? {
        val rootfs = UbuntuRuntime.getInstance(this).rootfsDir
        val home = File(rootfs, "home/ubuntu")
        val candidates = when {
            typed == "~" -> listOf(home)
            typed.startsWith("~/") -> listOf(File(home, typed.removePrefix("~/")))
            typed.startsWith("/") -> listOf(
                File(typed),
                File(rootfs, typed.removePrefix("/"))
            )
            else -> listOf(File(currentRootDir ?: home, typed))
        }
        return candidates.firstOrNull { it.exists() && isPathAllowed(it) }
    }

    /** New-file entry that may contain relative folders, e.g. src/main.py. */
    private fun resolveNestedEntry(parentDir: File, name: String): File? {
        if (name.isBlank() || name.startsWith("/") || name.contains('\\') ||
            name.contains('\u0000')
        ) return null
        val segments = name.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty() || segments.any { it == "." || it == ".." }) return null
        val target = segments.fold(parentDir) { dir, segment -> File(dir, segment) }
        return try {
            val parentCanonical = parentDir.canonicalFile.path
            val targetCanonical = target.canonicalFile.path
            if (!targetCanonical.startsWith(parentCanonical + File.separator)) return null
            target.takeIf { isPathAllowed(it) }
        } catch (e: Exception) {
            null
        }
    }

    private fun setDrawerClipboard(targets: List<File>, cut: Boolean) {
        val allowed = targets.filter { isPathAllowed(it) }
        // Selecting a folder AND a file inside it would move the folder
        // first and then fail on the vanished child; keep only the roots.
        drawerClipboard = allowed.filter { candidate ->
            allowed.none { other ->
                other !== candidate &&
                    candidate.absolutePath.startsWith(other.absolutePath + File.separator)
            }
        }
        drawerClipboardCut = cut
        btnDrawerPaste.visibility = if (drawerClipboard.isEmpty()) View.GONE else View.VISIBLE
        Toast.makeText(
            this,
            "${if (cut) "Cut" else "Copied"} ${drawerClipboard.size} item(s). " +
                "Open a folder menu or tap Paste to place them.",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun updateSelectionBar(count: Int) {
        if (count == 0) {
            tvDrawerSelection.visibility = View.GONE
        } else {
            tvDrawerSelection.visibility = View.VISIBLE
            tvDrawerSelection.text = "$count selected ▾"
        }
    }

    private fun showSelectionActions(anchor: View) {
        val targets = fileTreeAdapter.selectedFiles()
        if (targets.isEmpty()) return
        MenuHelper.show(
            context = this,
            anchor = anchor,
            title = "${targets.size} selected",
            items = listOf(
                MenuHelper.Item.Action(R.drawable.ic_copy, "Copy") {
                    setDrawerClipboard(targets, cut = false)
                    fileTreeAdapter.clearSelection()
                },
                MenuHelper.Item.Action(R.drawable.ic_cut, "Cut") {
                    setDrawerClipboard(targets, cut = true)
                    fileTreeAdapter.clearSelection()
                },
                MenuHelper.Item.Action(R.drawable.ic_close, "Clear Selection") {
                    fileTreeAdapter.clearSelection()
                },
                MenuHelper.Item.Divider,
                MenuHelper.Item.Action(R.drawable.ic_trash, "Delete Selected", destructive = true) {
                    confirmDeleteMany(targets)
                }
            )
        )
    }

    private fun confirmDeleteMany(targets: List<File>) {
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_trash, ContextCompat.getColor(this, R.color.accent_red))
            .setTitle("Delete ${targets.size} item(s)?")
            .setMessage("This permanently deletes the selected files/folders.")
            .setPositiveButton("Delete", destructive = true) {
                // Same tab/draft cleanup as single delete, or saving a
                // still-open tab would resurrect a deleted file.
                val tabsToClose = openTabs.filter { tab ->
                    targets.any { target ->
                        tab.file.absolutePath == target.absolutePath ||
                            tab.file.absolutePath.startsWith(
                                target.absolutePath + File.separator
                            )
                    }
                }
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        for (tab in tabsToClose) {
                            IdeDraftStore.clear(this@CodeIdeActivity, tab.file)
                        }
                        for (target in targets) {
                            if (!isPathAllowed(target)) continue
                            if (target.isDirectory) {
                                com.anlix.shell.runtime.RuntimeGuards.deleteTreeGuarded(target)
                            } else target.delete()
                        }
                    }
                    for (tab in tabsToClose) {
                        tab.draftContent = null
                        performCloseTab(tab)
                    }
                    saveTabsState()
                    fileTreeAdapter.clearSelection()
                    fileTreeAdapter.reload()
                    refreshGitTreeColors()
                    Toast.makeText(this@CodeIdeActivity, "Deleted", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("Cancel")
            .show()
    }

    private fun pasteInto(destDir: File) {
        if (drawerClipboard.isEmpty()) {
            Toast.makeText(this, "Nothing copied yet", Toast.LENGTH_SHORT).show()
            return
        }
        if (!destDir.isDirectory || !isPathAllowed(destDir)) {
            Toast.makeText(this, "That folder is outside the IDE workspace", Toast.LENGTH_SHORT).show()
            return
        }
        val sources = drawerClipboard
        val cut = drawerClipboardCut
        // Refuse pasting a folder into itself or its own child.
        val destPath = destDir.absolutePath
        if (sources.any { src ->
                destPath == src.absolutePath ||
                    destPath.startsWith(src.absolutePath + File.separator)
            }
        ) {
            Toast.makeText(this, "Cannot paste a folder into itself", Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                if (cut) FileOperations.moveAll(sources, destDir)
                else FileOperations.copyAll(sources, destDir)
            }
            if (cut && result.isSuccess) {
                drawerClipboard = emptyList()
                btnDrawerPaste.visibility = View.GONE
            }
            fileTreeAdapter.clearSelection()
            fileTreeAdapter.reload()
            refreshGitTreeColors()
            val message = if (result.isSuccess) {
                "${if (cut) "Moved" else "Copied"} ${result.succeeded} item(s)"
            } else {
                "Done with ${result.failures.size} problem(s): " +
                    (result.failures.firstOrNull()?.message ?: "unknown error")
            }
            Toast.makeText(this@CodeIdeActivity, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun duplicateFile(target: File) {
        if (!target.isFile || !isPathAllowed(target)) return
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val parent = target.parentFile ?: return@runCatching false
                    val dotfile = target.name.startsWith(".") &&
                        target.name.count { it == '.' } == 1
                    val base = if (dotfile) target.name else target.nameWithoutExtension
                    val ext = if (dotfile) "" else target.extension
                    var candidate = File(parent, if (ext.isBlank()) "$base copy" else "$base copy.$ext")
                    var n = 2
                    while (candidate.exists()) {
                        candidate = File(parent, if (ext.isBlank()) "$base copy $n" else "$base copy $n.$ext")
                        n++
                    }
                    target.copyTo(candidate)
                    true
                }.getOrDefault(false)
            }
            fileTreeAdapter.reload()
            Toast.makeText(
                this@CodeIdeActivity,
                if (ok) "Duplicated ${target.name}" else "Could not duplicate",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun openTerminalHere(dir: File) {
        drawerLayout.closeDrawer(GravityCompat.START)
        toggleConsole(true)
        val linuxPath = codeRunner.toLinuxPath(dir)
        val sessionId = activeIdeSessionId
        if (sessionId != null && ideTabs.isNotEmpty()) {
            sendLineToTerminal(sessionId, "cd ${RunCommandResolver.shellQuote(linuxPath)}")
        } else {
            createNewIdeTerminalSession(initialDir = linuxPath)
        }
    }

    private fun revealActiveFile() {
        val tab = openTabs.getOrNull(activeTabIndex)
        if (tab == null) {
            Toast.makeText(this, "No file open", Toast.LENGTH_SHORT).show()
            return
        }
        drawerLayout.openDrawer(GravityCompat.START)
        if (etDrawerFilter.text.isNotEmpty()) etDrawerFilter.setText("")
        val position = fileTreeAdapter.reveal(tab.file)
        if (position >= 0) {
            rvFileTree.scrollToPosition(position)
        } else {
            Toast.makeText(this, "Active file is outside the current project folder", Toast.LENGTH_LONG).show()
        }
    }

    private fun showRecentProjectsDialog() {
        val recents = recentProjectPaths()
            .map { File(it) }
            .filter { it.isDirectory && isPathAllowed(it) }
        if (recents.isEmpty()) {
            Toast.makeText(this, "No recent projects yet", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = recents.map { "${it.name}\n${codeRunner.toLinuxPath(it)}" }
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_folder_open)
            .setTitle("Recent Projects")
            .setItems(labels) { which -> openProjectFolder(recents[which]) }
            .setNeutralButton("Cancel")
            .show()
    }

    // =========================================================================
    // Step 3: project-wide search / replace
    // =========================================================================

    private fun showProjectSearchDialog() {
        val root = currentRootDir ?: getDefaultLinuxHome()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val etQuery = CustomDialog.createInput(this, hint = "Search in project…")
        val etReplace = CustomDialog.createInput(
            this, hint = "Replace with… (for Replace All)"
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * resources.displayMetrics.density).toInt() }
        }
        val tvStatus = CustomDialog.createHintText(
            this,
            "Searches text files in ${root.name} (skips .git, node_modules, binary files)."
        )
        val listView = CustomDialog.createList(this, heightDp = 300)
        container.addView(etQuery)
        container.addView(etReplace)
        container.addView(tvStatus)
        container.addView(listView)

        var hits: List<ProjectSearchHit> = emptyList()
        lateinit var dialog: android.app.Dialog
        dialog = CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_search)
            .setTitle("Search in Project")
            .setView(container)
            .setPositiveButtonWithResult("Search") {
                val query = etQuery.text.toString()
                if (query.isEmpty()) return@setPositiveButtonWithResult false
                if (!root.isDirectory) {
                    tvStatus.text =
                        "Project folder is gone or not readable: ${root.absolutePath}"
                    return@setPositiveButtonWithResult false
                }
                tvStatus.text = "Searching…"
                lifecycleScope.launch {
                    hits = withContext(Dispatchers.IO) { ProjectSearch.search(root, query) }
                    val rootPath = root.absolutePath
                    val labels = hits.map { hit ->
                        val rel = hit.file.absolutePath.removePrefix(rootPath + File.separator)
                        "$rel:${hit.line}\n${hit.text}"
                    }
                    listView.adapter = CustomDialog.createListAdapter(
                        this@CodeIdeActivity, labels, monospace = true
                    )
                    tvStatus.text = if (hits.size >= ProjectSearch.MAX_HITS) {
                        "${hits.size} matches (showing first ${ProjectSearch.MAX_HITS}). Tap one to open."
                    } else {
                        "${hits.size} match(es). Tap one to open at that line."
                    }
                }
                false // keep the dialog open to show results
            }
            .setNeutralButtonWithResult("Replace All") {
                val query = etQuery.text.toString()
                val replacement = etReplace.text.toString()
                if (query.isEmpty()) return@setNeutralButtonWithResult false
                CustomDialog.Builder(this@CodeIdeActivity)
                    .setIcon(R.drawable.ic_edit, ContextCompat.getColor(this@CodeIdeActivity, R.color.accent_yellow))
                    .setTitle("Replace all in project?")
                    .setMessage(
                        "Every \"$query\" in text files under ${root.name} becomes \"$replacement\". " +
                            "Clean open tabs reload from disk; tabs with unsaved changes keep " +
                            "their buffer, and saving one afterwards overwrites the replaced " +
                            "file. This cannot be undone from here."
                    )
                    .setPositiveButton("Replace All") {
                        lifecycleScope.launch {
                            val result = withContext(Dispatchers.IO) {
                                ProjectSearch.replaceAll(root, query, replacement)
                            }
                            fileTreeAdapter.reload()
                            refreshGitTreeColors()
                            val changedPaths = result.changedFiles
                                .map { IdeFileGuard.canonicalKey(it) }.toSet()
                            val affectedTabs = openTabs.filter {
                                IdeFileGuard.canonicalKey(it.file) in changedPaths
                            }
                            val dirtyAffected = affectedTabs.count { it.isDirty }
                            val activeTab = openTabs.getOrNull(activeTabIndex)
                            if (activeTab != null && activeTab in affectedTabs &&
                                !activeTab.isDirty
                            ) {
                                loadFileIntoEditor(activeTab.file)
                            }
                            if (dirtyAffected > 0) {
                                Toast.makeText(
                                    this@CodeIdeActivity,
                                    "$dirtyAffected open file(s) with unsaved changes also " +
                                        "changed on disk. Saving them will overwrite the replace.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            tvStatus.text =
                                "Replaced ${result.replacements} occurrence(s) in ${result.filesChanged} file(s)." +
                                    if (result.truncated) " Project is large; only the first files were scanned." else ""
                            Toast.makeText(
                                this@CodeIdeActivity,
                                "Replaced ${result.replacements} in ${result.filesChanged} file(s)",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    .setNeutralButton("Cancel")
                    .show()
                false // keep the search dialog open behind the confirm
            }
            .setNegativeButton("Close")
            .show()
        listView.setOnItemClickListener { _, _, position, _ ->
            val hit = hits.getOrNull(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            drawerLayout.closeDrawer(GravityCompat.START)
            pendingGotoLine = Triple(hit.file.absolutePath, hit.line, 0)
            openFileInEditor(hit.file)
            // Already-open-and-loaded tab: no load will consume the
            // pending jump, so apply it now.
            val activeTab = openTabs.getOrNull(activeTabIndex)
            if (activeTab != null &&
                activeTab.file.absolutePath == hit.file.absolutePath &&
                activeTab.contentLoaded
            ) {
                pendingGotoLine = null
                editorWebView.evaluateJavascript(
                    "window.editorGotoLine(${hit.line});", null
                )
            }
        }
    }

    // =========================================================================
    // Step 4: Git panel
    // =========================================================================

    private suspend fun runGit(root: File, args: String, timeoutSeconds: Long = 60): Pair<Int, String> {
        val linuxPath = codeRunner.toLinuxPath(root)
        // A project folder can come from a pendrive: its .git/config must
        // not turn an automatic status refresh into command execution.
        // Env config outranks repo config and is inherited by the second
        // git in compound args (branch/commit). Commit hooks still run —
        // committing is an explicit user action.
        val command = "cd ${RunCommandResolver.shellQuote(linuxPath)} && " +
            "GIT_TERMINAL_PROMPT=0 GIT_CONFIG_COUNT=3 " +
            "GIT_CONFIG_KEY_0=core.fsmonitor GIT_CONFIG_VALUE_0=false " +
            "GIT_CONFIG_KEY_1=diff.external GIT_CONFIG_VALUE_1= " +
            "GIT_CONFIG_KEY_2=core.pager GIT_CONFIG_VALUE_2=cat " +
            "git $args"
        return UbuntuRuntime.getInstance(this).runCommand(
            command, timeoutSeconds = timeoutSeconds, repairAptOnFailure = false
        )
    }

    private fun refreshGitTreeColors() {
        val root = currentRootDir ?: return
        // The repo root may be an ancestor of the project folder.
        var dir: File? = root
        var inRepo = false
        var hops = 0
        while (dir != null && hops < 16) {
            if (File(dir, ".git").exists()) { inRepo = true; break }
            val parent = dir.parentFile
            if (parent == null || !isPathAllowed(parent)) break
            dir = parent
            hops++
        }
        if (!inRepo) {
            if (::fileTreeAdapter.isInitialized) fileTreeAdapter.setGitStatus(emptyMap())
            return
        }
        lifecycleScope.launch {
            val (code, output) = runCatching {
                runGit(
                    root,
                    "status --porcelain=v1 -uall" + GitStatusParser.STATUS_META_SUFFIX,
                    timeoutSeconds = 30
                )
            }.getOrDefault(-1 to "")
            if (code == 0 && ::fileTreeAdapter.isInitialized) {
                fileTreeAdapter.setGitStatus(
                    GitStatusParser.statusByPath(
                        GitStatusParser.parseStatusWithMeta(output).changes
                    )
                )
            }
        }
    }

    private fun showGitPanel() {
        val root = currentRootDir ?: getDefaultLinuxHome()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val tvStatus = CustomDialog.createHintText(this, "Loading git status…")
        val listView = CustomDialog.createList(this, heightDp = 320)
        container.addView(tvStatus)
        container.addView(listView)
        var changes: List<GitChange> = emptyList()
        var displayedChanges: List<GitChange> = emptyList()

        fun refresh() {
            tvStatus.text = "Loading git status…"
            lifecycleScope.launch {
                val (code, output) = runCatching {
                    runGit(
                        root,
                        "status --porcelain=v1 -uall" + GitStatusParser.STATUS_META_SUFFIX
                    )
                }.getOrDefault(-1 to "Could not run git.")
                when {
                    GitStatusParser.looksLikeGitMissing(output, code) ->
                        tvStatus.text = "Git is not installed in Ubuntu yet. Install it from Libraries, then reopen this panel."
                    GitStatusParser.looksLikeNotARepo(output) ->
                        tvStatus.text = "This folder is not a git repository. Run \"git init\" in the terminal to start one."
                    code != 0 ->
                        tvStatus.text = "Git said: ${output.trim().take(300)}"
                    else -> {
                        val snapshot = GitStatusParser.parseStatusWithMeta(output)
                        val branch = snapshot.branch
                        changes = snapshot.changes
                        if (::fileTreeAdapter.isInitialized) {
                            fileTreeAdapter.setGitStatus(GitStatusParser.statusByPath(changes))
                        }
                        tvStatus.text = buildString {
                            if (branch.isNotBlank()) append("Branch: $branch\n")
                            append(
                                when {
                                    changes.isEmpty() ->
                                        "Working tree clean. Nothing to commit."
                                    changes.size > MAX_GIT_ROWS ->
                                        "${changes.size} changed file(s), showing first " +
                                            "$MAX_GIT_ROWS. Tap one to see its diff."
                                    else ->
                                        "${changes.size} changed file(s). Tap one to see its diff."
                                }
                            )
                        }
                        displayedChanges = changes.take(MAX_GIT_ROWS)
                        listView.adapter = CustomDialog.createListAdapter(
                            this@CodeIdeActivity,
                            displayedChanges.map { "${it.label}  ${it.path}" },
                            monospace = true
                        )
                    }
                }
            }
        }

        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_file_git)
            .setTitle("Git — ${root.name}")
            .setView(container)
            .setPositiveButtonWithResult("Commit") {
                if (changes.isEmpty()) {
                    Toast.makeText(this, "Nothing to commit", Toast.LENGTH_SHORT).show()
                    return@setPositiveButtonWithResult false
                }
                val etMessage = CustomDialog.createInput(this, hint = "Commit message")
                CustomDialog.Builder(this)
                    .setIcon(R.drawable.ic_file_git)
                    .setTitle("Commit ${changes.size} file(s)")
                    .setMessage("Stages everything (git add -A) and commits.")
                    .setView(etMessage)
                    .setPositiveButtonWithResult("Commit") {
                        val message = etMessage.text.toString().trim()
                        if (message.isBlank()) {
                            Toast.makeText(this, "Write a commit message first", Toast.LENGTH_SHORT).show()
                            return@setPositiveButtonWithResult false
                        }
                        lifecycleScope.launch {
                            val (code, output) = runCatching {
                                runGit(
                                    root,
                                    "add -A && git commit -m ${RunCommandResolver.shellQuote(message)}",
                                    timeoutSeconds = 120
                                )
                            }.getOrDefault(-1 to "Commit failed.")
                            Toast.makeText(
                                this@CodeIdeActivity,
                                if (code == 0) "Committed." else output.trim().take(300),
                                Toast.LENGTH_LONG
                            ).show()
                            refresh()
                        }
                        true
                    }
                    .setNeutralButton("Cancel")
                    .show()
                false // keep the git panel open behind the commit dialog
            }
            .setNeutralButton("Push") {
                // Push may need credentials; the terminal can ask interactively.
                // Nothing secret is read or stored by the panel. One single
                // line: a separate delayed "git push" was silently dropped
                // whenever the terminal was still starting (and never sent
                // at all when no session existed yet).
                drawerLayout.closeDrawer(GravityCompat.START)
                toggleConsole(true)
                val linuxPath = codeRunner.toLinuxPath(root)
                val line = "cd ${RunCommandResolver.shellQuote(linuxPath)} && git push"
                val sessionId = activeIdeSessionId
                if (sessionId != null && ideTabs.isNotEmpty()) {
                    sendLineToTerminal(sessionId, line)
                } else {
                    lifecycleScope.launch {
                        val newId = createNewIdeTerminalSessionAsync(initialDir = linuxPath)
                        sendLineToTerminal(newId, line)
                    }
                }
                Toast.makeText(
                    this,
                    "Running git push in the terminal so it can ask for credentials if needed.",
                    Toast.LENGTH_LONG
                ).show()
            }
            .setNegativeButton("Close")
            .show()
        refresh()
        listView.setOnItemClickListener { _, _, position, _ ->
            val change = displayedChanges.getOrNull(position) ?: return@setOnItemClickListener
            lifecycleScope.launch {
                val quoted = RunCommandResolver.shellQuote(change.path)
                val args = if (change.isUntracked) {
                    "diff --no-ext-diff --no-textconv --no-index -- /dev/null $quoted" +
                        " | head -c $MAX_DIFF_BYTES; true"
                } else {
                    "diff --no-ext-diff --no-textconv HEAD -- $quoted" +
                        " | head -c $MAX_DIFF_BYTES"
                }
                val (_, output) = runCatching { runGit(root, args) }
                    .getOrDefault(-1 to "Could not load diff.")
                showDiffDialog(change, output.ifBlank { "(no diff — file may be binary or already staged clean)" })
            }
        }
    }

    private fun showDiffDialog(change: GitChange, diff: String) {
        val scroll = ScrollView(this)
        val tv = TextView(this).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11f
            setPadding(32, 24, 32, 24)
            val spannable = android.text.SpannableStringBuilder()
            for (line in diff.lines().take(600)) {
                val start = spannable.length
                spannable.append(line).append('\n')
                val color = when {
                    line.startsWith("+") && !line.startsWith("+++") ->
                        ContextCompat.getColor(this@CodeIdeActivity, R.color.accent_green)
                    line.startsWith("-") && !line.startsWith("---") ->
                        ContextCompat.getColor(this@CodeIdeActivity, R.color.accent_red)
                    line.startsWith("@@") ->
                        ContextCompat.getColor(this@CodeIdeActivity, R.color.accent_yellow)
                    else -> ContextCompat.getColor(this@CodeIdeActivity, R.color.text_primary)
                }
                spannable.setSpan(
                    android.text.style.ForegroundColorSpan(color),
                    start, spannable.length,
                    android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            text = spannable
        }
        scroll.addView(tv)
        scroll.background = ContextCompat.getDrawable(this, R.drawable.bg_dialog_input)
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_file_git)
            .setTitle("${change.label}: ${change.path}")
            .setView(scroll)
            .setPositiveButton("Open File") {
                val root = currentRootDir ?: return@setPositiveButton
                val file = File(root, change.path)
                if (file.isFile) openFileInEditor(file)
            }
            .setNeutralButton("Close")
            .show()
    }

    // =========================================================================
    // Step 5: command palette + format
    // =========================================================================

    private fun showCommandPalette() {
        val commands: List<Pair<String, () -> Unit>> = listOf(
            "Open Folder / Change Project" to { showFolderPickerDialog(currentRootDir) },
            "Recent Projects" to { showRecentProjectsDialog() },
            "New File" to { showNewFileDialog(currentRootDir ?: getDefaultLinuxHome()) },
            "New Folder" to { showNewFolderDialog(currentRootDir ?: getDefaultLinuxHome()) },
            "Save File" to { saveCurrentFile() },
            "Run File" to { runActiveScript() },
            "Find / Replace in File" to {
                editorWebView.evaluateJavascript("window.editorFind();", null)
            },
            "Search in Project" to { showProjectSearchDialog() },
            "Git Panel" to { showGitPanel() },
            "Format Document" to { formatActiveDocument() },
            "Go to Definition" to { goToDefinition() },
            "Parameter Hint" to {
                editorWebView.evaluateJavascript(
                    "window.editorRequestSignatureHelp && window.editorRequestSignatureHelp();",
                    null
                )
            },
            "Toggle IntelliSense (Language Server)" to { toggleIntelliSense() },
            "Install Language Server (Libraries)" to {
                startActivity(Intent(this, LibrariesActivity::class.java))
            },
            "Reveal Active File in Explorer" to { revealActiveFile() },
            "Collapse All Folders" to { fileTreeAdapter.collapseAll() },
            "Toggle Terminal" to { toggleConsole() },
            "Open Terminal Here" to { openTerminalHere(currentRootDir ?: getDefaultLinuxHome()) },
            "Paste Copied Files Here" to { pasteInto(currentRootDir ?: getDefaultLinuxHome()) },
            "Show/Hide Hidden Files" to {
                fileTreeAdapter.setShowHiddenFiles(!fileTreeAdapter.showHiddenFiles)
            },
            "Extensions" to {
                startActivity(Intent(this, ExtensionManagerActivity::class.java))
            },
            "Close All Tabs" to { confirmCloseAllTabs() }
        )
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val etFilter = CustomDialog.createInput(this, hint = "Type a command…")
        val listView = CustomDialog.createList(this, heightDp = 340).apply {
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                topMargin = (10 * resources.displayMetrics.density).toInt()
            }
        }
        container.addView(etFilter)
        container.addView(listView)
        var shown = commands
        fun bind() {
            listView.adapter = CustomDialog.createListAdapter(
                this, shown.map { it.first }
            )
        }
        bind()
        etFilter.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {
                val query = c?.toString()?.trim()?.lowercase().orEmpty()
                shown = if (query.isBlank()) commands
                    else commands.filter { it.first.lowercase().contains(query) }
                bind()
            }
            override fun afterTextChanged(e: android.text.Editable?) {}
        })
        val dialog = CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_search)
            .setTitle("Command Palette")
            .setView(container)
            .setNeutralButton("Close")
            .show()
        listView.setOnItemClickListener { _, _, position, _ ->
            val command = shown.getOrNull(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            command.second.invoke()
        }
    }

    private fun formatActiveDocument() {
        val tab = openTabs.getOrNull(activeTabIndex)
        if (tab == null) {
            Toast.makeText(this, "No file open", Toast.LENGTH_SHORT).show()
            return
        }
        if (!CodeFormatter.isSupported(tab.file.name)) {
            Toast.makeText(
                this,
                "Format is not supported for ${tab.file.name} yet. " +
                    "Supported: JSON, CSS, HTML/XML, JS/TS, Java/Kotlin, C/C++, Go, Rust, PHP, Python (trim only).",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        editorWebView.evaluateJavascript("window.editorGetContent();") { result ->
            // The callback is async: if the user switched tabs meanwhile,
            // applying this file's formatted text would overwrite the
            // newly shown file's buffer.
            if (openTabs.getOrNull(activeTabIndex) !== tab) return@evaluateJavascript
            val content = decodeJsString(result)
            val formatted = CodeFormatter.format(tab.file.name, content)
            when {
                formatted == null -> Toast.makeText(
                    this,
                    "Could not format safely (syntax may be incomplete). Nothing was changed.",
                    Toast.LENGTH_LONG
                ).show()
                formatted == content -> Toast.makeText(
                    this, "Already formatted", Toast.LENGTH_SHORT
                ).show()
                else -> {
                    val js = "window.editorApplyFormatted(${JSONObject.quote(formatted)});"
                    editorWebView.evaluateJavascript(js, null)
                    Toast.makeText(this, "Formatted. Save to keep it.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // =========================================================================
    // Step 6: Language server / IntelliSense
    // =========================================================================

    private fun handleLspEvent(event: LanguageServerManager.Event) {
        if (isFinishing || isDestroyed) return
        when (event) {
            is LanguageServerManager.Event.Diagnostics -> {
                val activeTab = openTabs.getOrNull(activeTabIndex) ?: return
                if (activeTab.file.absolutePath != event.hostPath) return
                val js = "window.editorSetDiagnostics && window.editorSetDiagnostics(" +
                    "${JSONObject.quote(event.hostPath)}, ${LspJson.stringify(event.items)});"
                editorWebView.evaluateJavascript(js, null)
            }
            is LanguageServerManager.Event.ServerMissing -> {
                CustomDialog.Builder(this)
                    .setIcon(
                        R.drawable.ic_code,
                        ContextCompat.getColor(this, R.color.ide_accent)
                    )
                    .setTitle("${event.spec.displayName} IntelliSense")
                    .setMessage(
                        "Real ${event.spec.displayName} suggestions, error underlines " +
                            "and go-to-definition need the \"${event.spec.catalogName}\" " +
                            "package. It is not bundled with the app, so install it " +
                            "once from Libraries. Until then, basic keyword " +
                            "suggestions keep working."
                    )
                    .setPositiveButton("Open Libraries") {
                        startActivity(Intent(this, LibrariesActivity::class.java))
                    }
                    .setNeutralButton("Later")
                    .show()
            }
            is LanguageServerManager.Event.ServerReady -> {
                // Quiet: diagnostics/completions appearing is the signal.
            }
            is LanguageServerManager.Event.ServerFailed -> {
                Toast.makeText(
                    this,
                    "${event.spec.displayName} language server stopped. " +
                        "Basic keyword suggestions still work.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /** Debounced unsaved-text sync so diagnostics follow typing. */
    private fun scheduleLspSync() {
        lspSyncJob?.cancel()
        lspSyncJob = lifecycleScope.launch {
            delay(500)
            val tab = openTabs.getOrNull(activeTabIndex) ?: return@launch
            if (!isEditorReady || !tab.contentLoaded) return@launch
            editorWebView.evaluateJavascript("window.editorGetContent();") { result ->
                if (openTabs.getOrNull(activeTabIndex) !== tab) {
                    return@evaluateJavascript
                }
                val content = decodeJsString(result)
                lifecycleScope.launch {
                    languageServerManager.syncNow(tab.file, currentRootDir, content)
                }
            }
        }
    }

    /**
     * Captures the editor text, syncs it to the server (starting it if
     * needed), then runs [action] with the active file and its content.
     */
    private fun withLspDocumentSynced(action: suspend (File, String) -> Unit) {
        val tab = openTabs.getOrNull(activeTabIndex)
        if (tab == null || !isEditorReady || !tab.contentLoaded) {
            Toast.makeText(this, "No file open", Toast.LENGTH_SHORT).show()
            return
        }
        editorWebView.evaluateJavascript("window.editorGetContent();") { result ->
            if (openTabs.getOrNull(activeTabIndex) !== tab) return@evaluateJavascript
            val content = decodeJsString(result)
            lifecycleScope.launch {
                languageServerManager.syncNow(tab.file, currentRootDir, content)
                action(tab.file, content)
            }
        }
    }

    private fun handleLspCompletionRequest(
        requestId: Int,
        row: Int,
        col: Int,
        prefix: String
    ) {
        fun deliver(items: List<Map<String, Any?>>) {
            val js = "window.editorDeliverCompletions && " +
                "window.editorDeliverCompletions($requestId, ${LspJson.stringify(items)});"
            editorWebView.evaluateJavascript(js, null)
        }
        val tab = openTabs.getOrNull(activeTabIndex)
        if (tab == null || !isEditorReady || !tab.contentLoaded ||
            LanguageServers.specFor(tab.file.name) == null ||
            !languageServerManager.isEnabled()
        ) {
            deliver(emptyList())
            return
        }
        editorWebView.evaluateJavascript("window.editorGetContent();") { result ->
            if (openTabs.getOrNull(activeTabIndex) !== tab) {
                deliver(emptyList())
                return@evaluateJavascript
            }
            val content = decodeJsString(result)
            val lines = content.split('\n')
            val lineText = lines.getOrNull(row).orEmpty()
            val trigger = if (prefix.isEmpty() && col > 0 &&
                lineText.getOrNull(col - 1) == '.'
            ) {
                "."
            } else {
                null
            }
            lifecycleScope.launch {
                languageServerManager.syncNow(tab.file, currentRootDir, content)
                val items = languageServerManager.completion(
                    tab.file,
                    row.coerceAtLeast(0),
                    col.coerceAtLeast(0),
                    trigger
                ).orEmpty()
                withContext(Dispatchers.Main) { deliver(items) }
            }
        }
    }

    private fun handleLspSignatureRequest(row: Int, col: Int) {
        val tab = openTabs.getOrNull(activeTabIndex) ?: return
        if (!isEditorReady || !tab.contentLoaded ||
            LanguageServers.specFor(tab.file.name) == null ||
            !languageServerManager.isEnabled()
        ) {
            return
        }
        val seq = ++lspSignatureSeq
        editorWebView.evaluateJavascript("window.editorGetContent();") { result ->
            if (openTabs.getOrNull(activeTabIndex) !== tab) return@evaluateJavascript
            val content = decodeJsString(result)
            lifecycleScope.launch {
                languageServerManager.syncNow(tab.file, currentRootDir, content)
                val signature = languageServerManager.signatureHelp(
                    tab.file,
                    row.coerceAtLeast(0),
                    col.coerceAtLeast(0)
                )
                withContext(Dispatchers.Main) {
                    if (seq != lspSignatureSeq) return@withContext
                    if (openTabs.getOrNull(activeTabIndex) !== tab) return@withContext
                    val js = if (signature != null) {
                        "window.editorShowSignature && " +
                            "window.editorShowSignature(${LspJson.stringify(signature)});"
                    } else {
                        "window.editorHideSignature && window.editorHideSignature();"
                    }
                    editorWebView.evaluateJavascript(js, null)
                }
            }
        }
    }

    private fun intelliSenseUnavailableMessage(file: File): String? {
        val spec = LanguageServers.specFor(file.name)?.first
            ?: return "IntelliSense is available for Python and " +
                "TypeScript/JavaScript files. Install a language server " +
                "from Libraries to use it there."
        if (!languageServerManager.isEnabled()) {
            return "IntelliSense is off. Turn on \"Language Server\" in " +
                "the IDE menu (IntelliSense section)."
        }
        if (!languageServerManager.isInstalled(spec)) {
            return "\"${spec.catalogName}\" is not installed yet. " +
                "Install it from Libraries, then reopen this file."
        }
        return null
    }

    private fun goToDefinition() {
        val tab = openTabs.getOrNull(activeTabIndex)
        if (tab == null) {
            Toast.makeText(this, "No file open", Toast.LENGTH_SHORT).show()
            return
        }
        intelliSenseUnavailableMessage(tab.file)?.let { message ->
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            return
        }
        val row = (tab.cursorRow - 1).coerceAtLeast(0)
        val col = (tab.cursorCol - 1).coerceAtLeast(0)
        withLspDocumentSynced { file, _ ->
            val target = languageServerManager.definition(file, row, col)
            withContext(Dispatchers.Main) {
                if (target == null) {
                    Toast.makeText(
                        this@CodeIdeActivity,
                        "No definition found here. Put the cursor on a " +
                            "function, class or variable name first.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@withContext
                }
                val hostFile = languageServerManager.hostFileForUri(target.uri)
                val root = languageServerManager.effectiveRootFor(file, currentRootDir)
                when {
                    hostFile == null || !isPathAllowed(hostFile) ->
                        Toast.makeText(
                            this@CodeIdeActivity,
                            "That definition is outside the IDE workspace.",
                            Toast.LENGTH_LONG
                        ).show()
                    !com.anlix.shell.ide.lsp.GuestPathMapper.isInside(hostFile, root) ->
                        Toast.makeText(
                            this@CodeIdeActivity,
                            "That definition is outside the project folder " +
                                "(${root.name}), so it was not opened.",
                            Toast.LENGTH_LONG
                        ).show()
                    !hostFile.isFile ->
                        Toast.makeText(
                            this@CodeIdeActivity,
                            "Definition file not found: ${hostFile.name}",
                            Toast.LENGTH_LONG
                        ).show()
                    else -> {
                        val line = target.line + 1
                        val column = target.character
                        val activeTab = openTabs.getOrNull(activeTabIndex)
                        if (activeTab != null &&
                            activeTab.file.absolutePath == hostFile.absolutePath &&
                            activeTab.contentLoaded
                        ) {
                            editorWebView.evaluateJavascript(
                                "window.editorGotoLine($line, $column);", null
                            )
                        } else {
                            pendingGotoLine = Triple(hostFile.absolutePath, line, column)
                            openFileInEditor(hostFile)
                        }
                    }
                }
            }
        }
    }

    private fun toggleIntelliSense() {
        val enable = !languageServerManager.isEnabled()
        languageServerManager.setEnabled(enable)
        if (enable) {
            Toast.makeText(
                this,
                "IntelliSense on. It runs only while a Python or " +
                    "TypeScript/JavaScript file is open in the IDE.",
                Toast.LENGTH_LONG
            ).show()
            val tab = openTabs.getOrNull(activeTabIndex)
            if (isEditorReady && tab != null && tab.contentLoaded) {
                editorWebView.evaluateJavascript("window.editorGetContent();") { result ->
                    if (openTabs.getOrNull(activeTabIndex) === tab) {
                        languageServerManager.onActiveFile(
                            tab.file, currentRootDir, decodeJsString(result)
                        )
                    }
                }
            }
        } else {
            editorWebView.evaluateJavascript(
                "window.editorClearDiagnostics && window.editorClearDiagnostics();" +
                    "window.editorHideSignature && window.editorHideSignature();",
                null
            )
            Toast.makeText(
                this,
                "IntelliSense off. Basic keyword suggestions still work.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun showOverflowMenu(anchor: View) {
        // Categorised, collapsible sections (build 19): the menu opens as a
        // short category list instead of filling the screen; tapping a
        // section expands it in place, and open sections are remembered.
        MenuHelper.show(
            context = this,
            anchor = anchor,
            title = "Code IDE",
            maxHeightFraction = 0.55f,
            items = listOf(
                MenuHelper.Item.Action(
                    icon = R.drawable.ic_search,
                    title = "Command Palette"
                ) { showCommandPalette() },

                MenuHelper.Item.Section(
                    icon = R.drawable.ic_code,
                    title = "Edit",
                    items = listOf(
                        MenuHelper.Item.Action(
                            icon = R.drawable.ic_code,
                            title = "Find / Replace"
                        ) { editorWebView.evaluateJavascript("window.editorFind();", null) },
                        MenuHelper.Item.Action(
                            icon = R.drawable.ic_code,
                            title = "Format Document"
                        ) { formatActiveDocument() }
                    )
                ),

                MenuHelper.Item.Section(
                    icon = R.drawable.ic_folder_open,
                    title = "Project",
                    items = listOf(
                        MenuHelper.Item.Action(
                            icon = R.drawable.ic_search,
                            title = "Search in Project"
                        ) { showProjectSearchDialog() },
                        MenuHelper.Item.Action(
                            icon = R.drawable.ic_file_git,
                            title = "Git Panel"
                        ) { showGitPanel() },
                        MenuHelper.Item.Action(
                            icon = R.drawable.ic_folder_open,
                            title = "Recent Projects"
                        ) { showRecentProjectsDialog() },
                        MenuHelper.Item.Action(
                            icon = R.drawable.ic_folder,
                            title = "Reveal Active File"
                        ) { revealActiveFile() },
                        MenuHelper.Item.Action(
                            icon = R.drawable.ic_folder,
                            title = "Collapse All Folders"
                        ) { fileTreeAdapter.collapseAll() }
                    )
                ),

                MenuHelper.Item.Section(
                    icon = R.drawable.ic_settings,
                    title = "View",
                    items = listOf(
                        MenuHelper.Item.Action(
                            icon = R.drawable.ic_settings,
                            title = if (isWordWrap) "Disable Word Wrap" else "Enable Word Wrap",
                            badge = if (isWordWrap) "ON" else null
                        ) {
                            isWordWrap = !isWordWrap
                            editorWebView.evaluateJavascript("window.editorSetWordWrap($isWordWrap);", null)
                        },
                        MenuHelper.Item.Action(
                            icon = R.drawable.ic_settings,
                            title = if (fileTreeAdapter.showHiddenFiles) "Hide Hidden Files" else "Show Hidden Files",
                            badge = if (fileTreeAdapter.showHiddenFiles) "ON" else null
                        ) {
                            fileTreeAdapter.setShowHiddenFiles(!fileTreeAdapter.showHiddenFiles)
                        },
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
                        ) { editorWebView.evaluateJavascript("window.editorSetTheme('dracula');", null) }
                    )
                ),

                MenuHelper.Item.Section(
                    icon = R.drawable.ic_code,
                    title = "IntelliSense",
                    items = listOf(
                        MenuHelper.Item.Action(
                            icon = R.drawable.ic_code,
                            title = if (languageServerManager.isEnabled()) {
                                "Language Server: On"
                            } else {
                                "Language Server: Off"
                            },
                            badge = languageServerManager.runningSpec()?.displayName
                                ?: if (languageServerManager.isEnabled()) "ON" else "OFF"
                        ) { toggleIntelliSense() },
                        MenuHelper.Item.Action(
                            icon = R.drawable.ic_search,
                            title = "Go to Definition"
                        ) { goToDefinition() },
                        MenuHelper.Item.Action(
                            icon = R.drawable.ic_code,
                            title = "Parameter Hint"
                        ) {
                            editorWebView.evaluateJavascript(
                                "window.editorRequestSignatureHelp && " +
                                    "window.editorRequestSignatureHelp();",
                                null
                            )
                        },
                        MenuHelper.Item.Action(
                            icon = R.drawable.ic_extension,
                            title = "Install Language Server…"
                        ) {
                            startActivity(
                                Intent(this, LibrariesActivity::class.java)
                            )
                        }
                    )
                ),

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_extension,
                    title = "Extensions",
                    badge = "${loadedExtensionIds.size} Active"
                ) {
                    startActivity(Intent(this, ExtensionManagerActivity::class.java))
                },

                MenuHelper.Item.Section(
                    icon = R.drawable.ic_close,
                    title = "Session",
                    items = listOf(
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
                    // Discard means discard: clear drafts so unsaved content
                    // does not resurrect on the next launch.
                    draftCaptureJob?.cancel()
                    val dirtyTabs = openTabs.filter { it.isDirty }
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            for (tab in dirtyTabs) {
                                IdeDraftStore.clear(this@CodeIdeActivity, tab.file)
                                tab.draftContent = null
                                tab.isDirty = false
                            }
                        }
                        saveTabsState()
                        finish()
                    }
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
                    val seen = mutableSetOf<String>()
                    for (file in filesToOpen) {
                        if (openTabs.size >= IdeFileGuard.MAX_TABS) break
                        if (!seen.add(IdeFileGuard.canonicalKey(file))) continue
                        val tab = IdeTab(file = file)
                        openTabs.add(tab)
                    }
                    // Dirty restore (C5): a surviving draft means unsaved work.
                    lifecycleScope.launch(Dispatchers.IO) {
                        for (tab in openTabs.toList()) {
                            val draft = IdeDraftStore.load(this@CodeIdeActivity, tab.file)
                            if (draft != null) {
                                withContext(Dispatchers.Main) {
                                    tab.isDirty = true
                                    tab.draftContent = draft
                                    val idx = openTabs.indexOf(tab)
                                    if (idx >= 0) tabsAdapter.notifyItemChanged(idx)
                                }
                            }
                        }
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
        draftCaptureJob?.cancel()
        lspSyncJob?.cancel()
        // IDE closed: the language server never outlives it.
        if (::languageServerManager.isInitialized) {
            languageServerManager.shutdown()
        }
        pendingTerminalLineJob?.cancel()
        val tm = terminalManager
        // Only sessions this activity created are closed; adopted
        // pre-existing terminal sessions belong to the main terminal.
        for (sessionId in ownedIdeSessionIds.toList()) {
            try {
                tm.closeSession(sessionId)
            } catch (ignored: Exception) {}
        }
        ownedIdeSessionIds.clear()
        ideTabs.clear()
        activeIdeSessionId = null

        if (isServiceBound) {
            try {
                unbindService(serviceConnection)
            } catch (ignored: Exception) {}
            isServiceBound = false
        }
        try {
            KernelSessionManager.getInstance(this).stopAll()
        } catch (ignored: Exception) {}
        extensionBridge?.destroy()
        extensionBridge = null
        // Destroy the WebView so it (and the bridges holding this activity)
        // does not leak after the IDE closes.
        try {
            editorWebView.stopLoading()
            editorWebView.removeJavascriptInterface("IdeBridge")
            editorWebView.removeJavascriptInterface("ExtensionBridge")
            (editorWebView.parent as? ViewGroup)?.removeView(editorWebView)
            editorWebView.destroy()
        } catch (ignored: Exception) {}
        super.onDestroy()
    }

    override fun onPause() {
        super.onPause()
        // IDE in background: stop the language server (RAM back to the
        // phone); resume restarts it for the still-open file.
        if (::languageServerManager.isInitialized) {
            languageServerManager.suspend()
        }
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
        if (::languageServerManager.isInitialized) {
            languageServerManager.resume()
            // Re-sync with the editor's current (possibly unsaved) text;
            // also picks up a server installed in Libraries meanwhile.
            val tab = openTabs.getOrNull(activeTabIndex)
            if (isEditorReady && tab != null && tab.contentLoaded) {
                editorWebView.evaluateJavascript("window.editorGetContent();") { result ->
                    if (openTabs.getOrNull(activeTabIndex) === tab) {
                        languageServerManager.onActiveFile(
                            tab.file, currentRootDir, decodeJsString(result)
                        )
                    }
                }
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Extension Subsystem Methods
    // ──────────────────────────────────────────────────────────────────────────

    private fun loadAllEnabledExtensions() {
        if (!isEditorReady) return
        lifecycleScope.launch {
            val enabled = withContext(Dispatchers.IO) { extensionManager.getEnabledExtensions() }
            for (ext in enabled) {
                if (loadedExtensionIds.add(ext.id)) {
                    loadExtensionIntoWebView(ext)
                }
            }
        }
    }

    private fun syncExtensionsWithWebView() {
        lifecycleScope.launch {
            val allExts = withContext(Dispatchers.IO) { extensionManager.getInstalledExtensions() }
            val currentEnabledIds = allExts.filter { it.isEnabled }.map { it.id }.toSet()

            // Unload extensions that were disabled or uninstalled in ExtensionManagerActivity
            val toUnload = loadedExtensionIds - currentEnabledIds
            for (id in toUnload) {
                unloadExtensionFromWebView(id)
            }

            // Load extensions that are enabled and not yet loaded
            for (ext in allExts.filter { it.isEnabled }) {
                if (loadedExtensionIds.add(ext.id)) {
                    loadExtensionIntoWebView(ext)
                }
            }
        }
    }

    private fun loadExtensionIntoWebView(ext: InstalledExtension) {
        if (!isEditorReady) return
        lifecycleScope.launch {
            try {
                val (jsCode, cssCode) = withContext(Dispatchers.IO) {
                    val scriptFile = ext.mainScriptFile
                    if (!scriptFile.isFile) return@withContext null to ""
                    // Activation cap: a multi-MB main.js would OOM the
                    // evaluateJavascript bridge; fail with a visible error.
                    if (scriptFile.length() > 4L * 1024 * 1024) {
                        throw IllegalStateException(
                            "Extension entry point is larger than 4 MB and " +
                                "cannot be activated safely."
                        )
                    }
                    scriptFile.readText(Charsets.UTF_8) to
                        (ext.stylesFile?.takeIf {
                            it.isFile && it.length() <= 1024L * 1024
                        }?.readText(Charsets.UTF_8) ?: "")
                }
                if (jsCode == null) {
                    loadedExtensionIds.remove(ext.id)
                    extensionManager.setActivationError(
                        ext.id,
                        "Entry point '${ext.manifest.main}' is missing from the installed package."
                    )
                    return@launch
                }
                // Fresh capability token per load; only this extension's
                // API closure receives it.
                val token = extensionBridge?.issueToken(ext.id) ?: return@launch
                val safeJs = JSONObject.quote(jsCode)
                val safeCss = JSONObject.quote(cssCode)
                val safeId = JSONObject.quote(ext.id)
                val safeToken = JSONObject.quote(token)
                val perms = org.json.JSONArray(
                    extensionManager.approvedPermissions(ext).toList()
                ).toString()
                val eval = "window.loadExtension && window.loadExtension($safeId, $safeJs, $safeCss, $safeToken, $perms);"
                editorWebView.evaluateJavascript(eval) { result ->
                    val decoded = decodeJsString(result)
                    when {
                        decoded == "ok" -> {
                            if (ext.contributes.customEditors.isNotEmpty()) {
                                // Activation ran, but did the provider
                                // actually register? If not, say so in
                                // Extension Manager instead of "Active".
                                editorWebView.evaluateJavascript(
                                    "window.extensionHasCustomEditorProvider && " +
                                        "window.extensionHasCustomEditorProvider($safeId);"
                                ) { probe ->
                                    if (probe == "true") {
                                        extensionManager.setActivationError(ext.id, null)
                                    } else {
                                        loadedExtensionIds.remove(ext.id)
                                        extensionManager.setActivationError(
                                            ext.id,
                                            "Custom editor provider did not register. " +
                                                "Check the 'editor:access' permission and " +
                                                "the registerProvider call in the extension."
                                        )
                                    }
                                }
                            } else {
                                extensionManager.setActivationError(ext.id, null)
                            }
                        }
                        decoded.startsWith("error:") -> {
                            loadedExtensionIds.remove(ext.id)
                            extensionManager.setActivationError(
                                ext.id, decoded.removePrefix("error:").trim()
                            )
                        }
                        else -> {
                            loadedExtensionIds.remove(ext.id)
                            extensionManager.setActivationError(
                                ext.id, "Extension failed to activate (no result from editor)."
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                loadedExtensionIds.remove(ext.id)
                extensionManager.setActivationError(
                    ext.id, e.message ?: "Failed to load extension."
                )
                Log.e(TAG, "Failed to load extension into webview: ${ext.id}", e)
            }
        }
    }

    private fun unloadExtensionFromWebView(extId: String) {
        loadedExtensionIds.remove(extId)
        extensionBridge?.revokeToken(extId)
        try {
            KernelSessionManager.getInstance(this).stopExtension(extId)
        } catch (ignored: Exception) {}
        if (!isEditorReady) return
        val safeId = JSONObject.quote(extId)
        editorWebView.evaluateJavascript("window.unloadExtension && window.unloadExtension($safeId);", null)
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

/**
 * Editor file safety: size limit, binary detection and atomic saves.
 * Pure file logic (no Android APIs) so it is unit-testable.
 */
internal data class LoadResult(
    val content: String, val draft: String?, val useDraft: Boolean,
    val nonUtf8: Boolean, val diskHash: String
)

internal object IdeFileGuard {

    /** Files larger than this are refused by the editor (10 MB). */
    const val MAX_EDITOR_BYTES: Long = 10L * 1024 * 1024
    const val MAX_TABS: Int = 20

    fun canonicalKey(file: File): String = try {
        file.canonicalPath
    } catch (e: Exception) {
        file.absolutePath
    }

    fun contentHash(content: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Strict UTF-8 decode; null when bytes are not valid UTF-8 (C3). */
    fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (e: Exception) {
        null
    }

    class BinaryFileException(name: String) :
        Exception("\"$name\" looks like a binary file")

    /**
     * Heuristic binary check on the first 8 KB: a NUL byte, or a high
     * share of non-text control bytes, means "not source text". UTF-8
     * multibyte text (Bangla, emoji) has no bytes below 0x20 except
     * tab/newline/CR, so it is never flagged.
     */
    fun looksBinary(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        val sample = ByteArray(8192)
        val read = try {
            file.inputStream().use { it.read(sample) }
        } catch (e: Exception) {
            return false
        }
        if (read <= 0) return false
        var control = 0
        for (i in 0 until read) {
            val b = sample[i].toInt() and 0xFF
            if (b == 0) return true
            if (b < 0x09 || (b in 0x0E..0x1F) || b == 0x7F) control++
        }
        return control * 100 / read > 10
    }

    /**
     * Writes via a temp file in the same directory + rename, so a crash or
     * power loss mid-save leaves either the old or the new content, never a
     * truncated file. The executable bit of the original is preserved.
     */
    fun atomicWriteText(file: File, content: String) {
        // Write through a symlink to its target so the link itself survives.
        val target = if (java.nio.file.Files.isSymbolicLink(file.toPath())) {
            try { file.canonicalFile } catch (e: Exception) { file }
        } else file
        val parent = target.parentFile
        parent?.mkdirs()
        val perms = try {
            java.nio.file.Files.getPosixFilePermissions(target.toPath())
        } catch (e: Exception) {
            null
        }
        val tmp = File.createTempFile(".anlix-tmp-", ".tmp", parent)
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (perms != null) {
                try {
                    java.nio.file.Files.setPosixFilePermissions(tmp.toPath(), perms)
                } catch (ignored: Exception) {}
            } else if (target.exists() && target.canExecute()) {
                tmp.setExecutable(true, false)
            }
            if (!tmp.renameTo(target)) {
                // Rename over an existing file can fail on some filesystems;
                // copy+fsync rather than truncating in place blindly.
                java.io.FileOutputStream(target).use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8)); out.fd.sync()
                }
                tmp.delete()
            }
            // fsync the directory so the rename itself is durable.
            try {
                java.nio.channels.FileChannel.open(
                    parent.toPath(), java.nio.file.StandardOpenOption.READ
                ).use { it.force(true) }
            } catch (ignored: Exception) {}
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }
}
