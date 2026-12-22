package com.anlix.shell.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.util.Log
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.*
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.anlix.shell.runtime.UbuntuRuntime
import kotlinx.coroutines.launch
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.anlix.shell.AnLixApp
import com.anlix.shell.BuildConfig
import com.anlix.shell.R
import com.anlix.shell.data.BrowserHistoryDbHelper
import com.anlix.shell.data.BrowserHistoryItem
import com.anlix.shell.ui.devtools.ConsoleEntry
import com.anlix.shell.ui.devtools.DevToolsPanel
import com.anlix.shell.ui.devtools.InterceptedRequest
import java.net.URLEncoder
import java.util.Collections
import java.util.UUID
import kotlin.math.max

data class BrowserTab(
    val id: String = UUID.randomUUID().toString(),
    var title: String = "Google",
    var url: String = DevBrowserActivity.DEFAULT_HOME_URL,
    val webView: WebView,
    var isDesktopMode: Boolean = false,
    /** Downscaled page thumbnail for the tab switcher card. */
    var preview: Bitmap? = null,
    var desktopScriptHandler: ScriptHandler? = null,
    // Clipboard bridge trust is per tab: one tab on localhost must never
    // unlock the bridge for another tab showing an untrusted site.
    @Volatile var trustedBridgePage: Boolean = false,
    @Volatile var destroyed: Boolean = false,
    /** DevTools: page console messages for this tab only. */
    val consoleEntries: MutableList<ConsoleEntry> =
        Collections.synchronizedList(mutableListOf()),
    /** DevTools: requests observed for this tab (pass-through, in-memory). */
    val networkRequests: MutableList<InterceptedRequest> =
        Collections.synchronizedList(mutableListOf()),
    /** Start of the current navigation, for filtering the network list. */
    @Volatile var lastNavigationMs: Long = 0L
)

class DevBrowserActivity : AppCompatActivity() {

    private lateinit var webviewContainer: FrameLayout
    private lateinit var etUrl: EditText
    private lateinit var btnClearUrl: ImageButton
    private lateinit var btnHome: ImageButton
    private lateinit var btnTabSwitcher: FrameLayout
    private lateinit var tvTabCount: TextView
    private lateinit var btnMenu: ImageButton
    private lateinit var progressBar: ProgressBar
    private lateinit var ivSslIndicator: ImageView
    private lateinit var layoutError: LinearLayout
    private lateinit var tvErrorDesc: TextView
    private lateinit var btnRetry: Button
    private lateinit var topBar: LinearLayout
    private lateinit var layoutSuggestions: LinearLayout
    private var suggestionJob: kotlinx.coroutines.Job? = null

    // Tab Switcher Overlay Views
    private lateinit var layoutTabSwitcher: LinearLayout
    private lateinit var tabSwitcherTopBar: LinearLayout
    private lateinit var btnNewTab: MaterialButton
    private lateinit var btnCloseAllTabs: MaterialButton
    private lateinit var btnCloseTabSwitcher: MaterialButton
    private lateinit var rvTabGrid: RecyclerView
    private lateinit var tabGridAdapter: TabGridAdapter

    // Intent debouncing
    private var lastIntentUrl: String? = null
    private var lastIntentTime: Long = 0L

    // Tabs state
    private val tabs = mutableListOf<BrowserTab>()
    private var activeTabIndex = 0
    private val currentTab: BrowserTab?
        get() = if (tabs.isNotEmpty() && activeTabIndex in tabs.indices) tabs[activeTabIndex] else null

    private var defaultUserAgent: String = ""
    private lateinit var devToolsContainer: FrameLayout
    private var devToolsPanel: DevToolsPanel? = null
    private var lastBottomInset: Int = 0
    private lateinit var historyDb: BrowserHistoryDbHelper

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var jupyterPatchScript: String? = null
    private var desktopModeScriptTemplate: String? = null

    private fun getJupyterPatchScript(): String {
        if (jupyterPatchScript == null) {
            jupyterPatchScript = try {
                assets.open("scripts/jupyter-mobile-patch.js").bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                Log.e("DevBrowser", "Failed to load jupyter-mobile-patch.js", e)
                ""
            }
        }
        return jupyterPatchScript ?: ""
    }

    private fun injectJupyterMobilePatchIfNeeded(view: WebView?, url: String?) {
        if (view == null || url == null) return
        // Loopback only: a public site with /tree or /lab in its path
        // (e.g. github.com/user/repo/tree/main) must not get the patch.
        val uri = try { Uri.parse(url) } catch (e: Exception) { return }
        if (!isLoopbackHost(uri.host)) return
        val path = (uri.path ?: "").lowercase()
        if (uri.port == 8888 || path.startsWith("/tree") || path.startsWith("/notebooks/") ||
            path.startsWith("/lab") || path.contains("jupyter")) {
            val script = getJupyterPatchScript()
            if (script.isNotEmpty()) {
                view.evaluateJavascript(script, null)
            }
        }
    }

    private fun getDesktopModeScript(): String {
        if (desktopModeScriptTemplate == null) {
            desktopModeScriptTemplate = try {
                assets.open("scripts/desktop-mode.js").bufferedReader().use { it.readText() }
                    .replace("__DESKTOP_UA__", DESKTOP_USER_AGENT)
            } catch (e: Exception) {
                Log.e("DevBrowser", "Failed to load desktop-mode.js", e)
                ""
            }
        }
        return desktopModeScriptTemplate ?: ""
    }

    private fun supportsDocumentStartScript(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

    private fun removeDesktopScript(tab: BrowserTab) {
        try {
            tab.desktopScriptHandler?.remove()
        } catch (e: Exception) {
            Log.w("DevBrowser", "Failed to remove desktop script: ${e.message}")
        }
        tab.desktopScriptHandler = null
    }

    private fun applyDesktopMode(tab: BrowserTab) {
        val settings = tab.webView.settings
        settings.userAgentString = DESKTOP_USER_AGENT
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true

        removeDesktopScript(tab)
        if (supportsDocumentStartScript()) {
            val script = getDesktopModeScript()
            if (script.isNotEmpty()) {
                try {
                    tab.desktopScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                        tab.webView,
                        script,
                        setOf("*")
                    )
                } catch (e: Exception) {
                    Log.w("DevBrowser", "Document-start desktop script failed: ${e.message}")
                }
            }
        }
    }

    private fun disableDesktopMode(tab: BrowserTab) {
        removeDesktopScript(tab)
        tab.webView.settings.userAgentString = defaultUserAgent
    }

    private fun injectDesktopModeIfNeeded(view: WebView?, tab: BrowserTab) {
        if (view == null || !tab.isDesktopMode) return
        if (supportsDocumentStartScript() && tab.desktopScriptHandler != null) return
        val script = getDesktopModeScript()
        if (script.isNotEmpty()) {
            view.evaluateJavascript(script, null)
        }
    }

    private fun reloadWithFreshCache(tab: BrowserTab) {
        tab.webView.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        tab.webView.reload()
        tab.webView.postDelayed({
            if (tab.destroyed || isDestroyed || tab !in tabs) return@postDelayed
            if (tab.webView.settings.cacheMode != WebSettings.LOAD_DEFAULT) {
                tab.webView.settings.cacheMode = WebSettings.LOAD_DEFAULT
            }
        }, 1500L)
    }

    private fun injectForceDarkUniversal(view: WebView?) {
        if (view == null) return
        val darkScript = """
            (function() {
                try {
                    var meta = document.querySelector('meta[name="color-scheme"]');
                    if (!meta) {
                        meta = document.createElement('meta');
                        meta.name = 'color-scheme';
                        (document.head || document.documentElement).appendChild(meta);
                    }
                    meta.content = 'dark';
                    if (document.documentElement) {
                        document.documentElement.style.colorScheme = 'dark';
                    }
                } catch(e) {}
            })();
        """.trimIndent()
        view.evaluateJavascript(darkScript, null)
    }
    private fun isLoopbackHost(host: String?): Boolean =
        host?.lowercase() in setOf("localhost", "127.0.0.1", "::1")

    /**
     * file:// is limited to places the user actually keeps pages: the guest
     * home directories inside the rootfs, the app-specific external dir and
     * shared storage. App-private data (shared_prefs, databases, the rest of
     * the rootfs) is never loadable, and canonical paths stop symlink escapes.
     */
    private fun isAllowedFileUrl(url: String?): Boolean {
        val uri = try { Uri.parse(url ?: return false) } catch (e: Exception) { return false }
        if (uri.scheme?.lowercase() != "file") return false
        val path = uri.path ?: return false
        val canonical = try {
            java.io.File(path).canonicalPath
        } catch (e: Exception) {
            return false
        }
        val roots = listOfNotNull(
            java.io.File(filesDir, "ubuntu-rootfs/home"),
            java.io.File(filesDir, "ubuntu-rootfs/root"),
            getExternalFilesDir(null),
            Environment.getExternalStorageDirectory()
        )
        return roots.any { root ->
            val rootPath = try { root.canonicalPath } catch (e: Exception) { return@any false }
            canonical == rootPath || canonical.startsWith(rootPath + java.io.File.separator)
        }
    }

    /**
     * Clipboard bridge trust: only the Jupyter origin (loopback port 8888,
     * where the in-page patch needs copy/paste) and allowed local files.
     * Any other loopback dev server — and every remote site — gets no
     * clipboard access, so a random local page or a site the user opened
     * cannot read/overwrite the system clipboard.
     */
    private fun isTrustedBridgeUrl(url: String?): Boolean {
        val value = url?.trim() ?: return false
        // file:// is NOT trusted (D5): any local HTML the user opens could
        // otherwise read/overwrite the system clipboard. Jupyter only.
        if (value.lowercase().startsWith("file://")) return false
        val uri = try { Uri.parse(value) } catch (e: Exception) { return false }
        return DevBrowserGuards.isJupyterOrigin(uri.scheme, uri.host, uri.port)
    }

    /** History must not persist credentials carried in the query string. */
    private fun sanitizeHistoryUrl(url: String): String {
        val uri = try { Uri.parse(url) } catch (e: Exception) { return url }
        val query = uri.encodedQuery ?: return url
        val sensitive = setOf("token", "password", "passwd", "key", "api_key", "apikey",
            "auth", "access_token", "secret", "session")
        val kept = query.split("&").filter { part ->
            part.substringBefore("=").lowercase() !in sensitive
        }
        if (kept.size == query.split("&").size) return url
        return uri.buildUpon()
            .encodedQuery(kept.joinToString("&").ifEmpty { null })
            .fragment(null)
            .build().toString()
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uris = if (result.resultCode == RESULT_OK && result.data != null) {
            val data = result.data
            if (data?.clipData != null) {
                val clipData = data.clipData!!
                val list = mutableListOf<Uri>()
                for (i in 0 until clipData.itemCount) {
                    list.add(clipData.getItemAt(i).uri)
                }
                list.toTypedArray()
            } else if (data?.data != null) {
                arrayOf(data.data!!)
            } else null
        } else null

        filePathCallback?.onReceiveValue(uris)
        filePathCallback = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_dev_browser)

        historyDb = BrowserHistoryDbHelper.getInstance(this)
        defaultUserAgent = try {
            WebSettings.getDefaultUserAgent(this)
        } catch (e: Exception) {
            ""
        }

        try {
            WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        } catch (ignored: Exception) {}

        initViews()
        initWindowInsets()
        initAddressBar()
        initQuickChips()
        initTabSwitcherOverlay()
        initBackNavigation()

        val initialUrl = intent.getStringExtra(EXTRA_URL) ?: DEFAULT_HOME_URL
        createNewTab(initialUrl, select = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val url = intent.getStringExtra(EXTRA_URL)
        if (!url.isNullOrEmpty()) {
            val now = System.currentTimeMillis()
            if (url == lastIntentUrl && (now - lastIntentTime) < 2000L) {
                // Ignore rapid duplicate trigger
                return
            }
            lastIntentUrl = url
            lastIntentTime = now

            closeTabSwitcher()

            // If the currently active tab is a clean blank or default home tab with no navigation history, reuse it
            val active = currentTab
            val activeWeb = active?.webView
            val isBlankOrHome = activeWeb != null &&
                    !activeWeb.canGoBack() &&
                    (active.url == "about:blank" || active.url == DEFAULT_HOME_URL || activeWeb.url == "about:blank" || activeWeb.url == null)

            if (isBlankOrHome && active != null) {
                loadTargetUrlInTab(active, url)
            } else {
                createNewTab(url, select = true)
            }
        }
    }

    private fun initViews() {
        webviewContainer = findViewById(R.id.webview_container)
        etUrl = findViewById(R.id.et_browser_url)
        btnClearUrl = findViewById(R.id.btn_clear_url)
        btnHome = findViewById(R.id.btn_browser_home)
        btnTabSwitcher = findViewById(R.id.btn_tab_switcher)
        tvTabCount = findViewById(R.id.tv_tab_count)
        btnMenu = findViewById(R.id.btn_browser_menu)
        progressBar = findViewById(R.id.pb_browser)
        ivSslIndicator = findViewById(R.id.iv_ssl_indicator)
        layoutError = findViewById(R.id.layout_browser_error)
        tvErrorDesc = findViewById(R.id.tv_error_desc)
        btnRetry = findViewById(R.id.btn_retry_load)
        topBar = findViewById(R.id.browser_top_bar)
        layoutSuggestions = findViewById(R.id.layout_url_suggestions)
        devToolsContainer = findViewById(R.id.devtools_container)

        btnHome.setOnClickListener {
            loadTargetUrl(DEFAULT_HOME_URL)
        }

        btnTabSwitcher.setOnClickListener {
            openTabSwitcher()
        }

        btnMenu.setOnClickListener { v ->
            showOverflowMenu(v)
        }

        btnRetry.setOnClickListener {
            layoutError.visibility = View.GONE
            currentTab?.webView?.reload()
        }
    }

    private fun initWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(topBar) { v, insets ->
            val sysInsets = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                v.paddingLeft,
                sysInsets.top + dpToPx(4),
                v.paddingRight,
                v.paddingBottom
            )
            insets
        }

        tabSwitcherTopBar = findViewById(R.id.tab_switcher_top_bar)
        ViewCompat.setOnApplyWindowInsetsListener(tabSwitcherTopBar) { v, insets ->
            val sysInsets = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or
                WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                v.paddingLeft,
                sysInsets.top + dpToPx(4),
                v.paddingRight,
                v.paddingBottom
            )
            insets
        }

        val rootLayout: View = findViewById(R.id.layout_dev_browser_root)
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { _, insets ->
            val navAndImeInsets = insets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or
                WindowInsetsCompat.Type.ime()
            )
            lastBottomInset = navAndImeInsets.bottom
            applyBottomInset()
            rvTabGrid.setPadding(
                dpToPx(8), dpToPx(8), dpToPx(8), lastBottomInset + dpToPx(8)
            )
            insets
        }
    }

    private fun initAddressBar() {
        etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                val input = etUrl.text.toString().trim()
                if (input.isNotEmpty()) {
                    hideSuggestions()
                    loadTargetUrl(input)
                    hideKeyboard()
                }
                true
            } else false
        }

        etUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                btnClearUrl.visibility = if (!s.isNullOrEmpty() && etUrl.isFocused) View.VISIBLE else View.GONE
                // Only user typing drives suggestions; programmatic setText
                // (page loads, tab switches) happens while unfocused.
                if (etUrl.isFocused) scheduleSuggestions(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        etUrl.setOnFocusChangeListener { _, hasFocus ->
            btnClearUrl.visibility = if (hasFocus && etUrl.text.isNotEmpty()) View.VISIBLE else View.GONE
            if (hasFocus) {
                // Chrome behaviour: first tap selects the whole URL so it can
                // be deleted/copied in one tap. Delayed past the touch that
                // placed the cursor, which would otherwise undo selectAll.
                etUrl.postDelayed({
                    if (etUrl.isFocused) etUrl.selectAll()
                }, 80L)
            } else {
                hideSuggestions()
            }
        }

        btnClearUrl.setOnClickListener {
            etUrl.text.clear()
        }
    }

    /** Jupyter now requires the app-generated token; append it for loopback only. */
    private fun jupyterLabUrl(): String {
        val token = try {
            UbuntuRuntime.getInstance(applicationContext).ensureJupyterToken()
        } catch (e: Exception) { "" }
        return if (token.isNotBlank()) "http://127.0.0.1:8888/lab?token=$token"
        else "http://127.0.0.1:8888/lab"
    }

    private fun initQuickChips() {
        findViewById<TextView>(R.id.chip_jupyter).setOnClickListener {
            loadTargetUrl(jupyterLabUrl())
        }
        findViewById<TextView>(R.id.chip_port_3000).setOnClickListener {
            loadTargetUrl("http://127.0.0.1:3000")
        }
        findViewById<TextView>(R.id.chip_port_5000).setOnClickListener {
            loadTargetUrl("http://127.0.0.1:5000")
        }
        findViewById<TextView>(R.id.chip_port_8000).setOnClickListener {
            loadTargetUrl("http://127.0.0.1:8000")
        }
        findViewById<TextView>(R.id.chip_port_8080).setOnClickListener {
            loadTargetUrl("http://127.0.0.1:8080")
        }
        findViewById<TextView>(R.id.chip_google).setOnClickListener {
            loadTargetUrl("https://www.google.com")
        }
        findViewById<TextView>(R.id.chip_github).setOnClickListener {
            loadTargetUrl("https://github.com")
        }
    }

    private fun initTabSwitcherOverlay() {
        layoutTabSwitcher = findViewById(R.id.layout_tab_switcher)
        btnNewTab = findViewById(R.id.btn_new_tab)
        btnCloseAllTabs = findViewById(R.id.btn_close_all_tabs)
        btnCloseTabSwitcher = findViewById(R.id.btn_close_tab_switcher)
        rvTabGrid = findViewById(R.id.rv_tab_grid)

        rvTabGrid.layoutManager = GridLayoutManager(this, 2)
        tabGridAdapter = TabGridAdapter(
            onTabSelected = { index ->
                switchTab(index)
                closeTabSwitcher()
            },
            onTabClosed = { index ->
                closeTab(index)
            }
        )
        rvTabGrid.adapter = tabGridAdapter

        btnNewTab.setOnClickListener {
            closeTabSwitcher()
            createNewTab(DEFAULT_HOME_URL, select = true)
        }

        btnCloseAllTabs.setOnClickListener {
            showCloseAllTabsConfirmationDialog()
        }

        btnCloseTabSwitcher.setOnClickListener {
            closeTabSwitcher()
        }
    }

    private fun showCloseAllTabsConfirmationDialog() {
        val count = tabs.size
        val isSingleCleanTab = count == 1 && (tabs.first().url == DEFAULT_HOME_URL || tabs.first().url == "about:blank")
        if (isSingleCleanTab) {
            Toast.makeText(this, "Only a single home tab is open", Toast.LENGTH_SHORT).show()
            return
        }

        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_close, ContextCompat.getColor(this, R.color.accent_red))
            .setTitle("Close All Tabs")
            .setMessage("Are you sure you want to close all $count tabs? A clean home tab will be opened.")
            .setNeutralButton("Cancel")
            .setPositiveButton("Close All", destructive = true) {
                closeAllTabs()
            }
            .show()
    }

    private fun closeAllTabs() {
        for (tab in tabs) {
            tab.destroyed = true
            tab.preview?.recycle()
            tab.preview = null
            tab.trustedBridgePage = false
            try {
                removeDesktopScript(tab)
                webviewContainer.removeView(tab.webView)
                tab.webView.stopLoading()
                tab.webView.loadUrl("about:blank")
                tab.webView.destroy()
            } catch (ignored: Exception) {}
        }
        tabs.clear()

        // Create a single clean new tab with default home URL
        createNewTab(DEFAULT_HOME_URL, select = true)
        tabGridAdapter.notifyDataSetChanged()
        closeTabSwitcher()
        Toast.makeText(this, "All tabs closed", Toast.LENGTH_SHORT).show()
    }

    private fun initBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val panel = devToolsPanel
                if (panel != null && devToolsContainer.visibility == View.VISIBLE) {
                    if (!panel.handleBack()) hideDevTools()
                    return
                }
                if (layoutTabSwitcher.visibility == View.VISIBLE) {
                    closeTabSwitcher()
                    return
                }

                val activeWeb = currentTab?.webView
                if (activeWeb != null && activeWeb.canGoBack()) {
                    activeWeb.goBack()
                } else if (tabs.size > 1) {
                    closeTab(activeTabIndex)
                } else {
                    showExitConfirmationDialog()
                }
            }
        })
    }

    /** True when the RAM-tier tab cap is reached (see [AnLixApp.maxBrowserTabs]). */
    private fun isTabCapReached(): Boolean =
        tabs.isNotEmpty() && tabs.size >= AnLixApp.maxBrowserTabs

    private fun showTabCapMessage() {
        Toast.makeText(
            this,
            "Tab limit reached (${AnLixApp.maxBrowserTabs} for this device's RAM). " +
                "Close a tab to open a new one.",
            Toast.LENGTH_LONG
        ).show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createNewTab(
        initialUrl: String = DEFAULT_HOME_URL,
        select: Boolean = true,
        desktopMode: Boolean = false
    ): BrowserTab {
        // RAM-tier tab cap: every tab is a live WebView. At the cap, keep
        // the current tab (loading a real URL into it so the link is not
        // lost) instead of allocating another WebView or crashing.
        if (isTabCapReached()) {
            showTabCapMessage()
            val current = currentTab ?: tabs.last()
            if (initialUrl != DEFAULT_HOME_URL && initialUrl != "about:blank") {
                loadTargetUrlInTab(current, initialUrl)
            }
            return current
        }
        val webView = WebView(this)
        val tab = BrowserTab(
            url = initialUrl,
            webView = webView,
            isDesktopMode = desktopMode
        )

        val settings = webView.settings
        if (defaultUserAgent.isEmpty()) {
            defaultUserAgent = settings.userAgentString
        }

        // Modern Web Standards
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        @Suppress("DEPRECATION")
        settings.databaseEnabled = true
        settings.allowFileAccess = true
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false

        // Viewport & Scale
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false

        // Mixed content is blocked: an https page must not pull http subresources.
        // Plain-http loopback dev servers are unaffected (they are not https pages).
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.mediaPlaybackRequiresUserGesture = false
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.setSupportMultipleWindows(true)

        // Native system clipboard bridge for in-page Javascript. Every call is
        // gated by this tab's own trustedBridgePage flag (loopback/allowed file).
        webView.addJavascriptInterface(BrowserClipboardBridge(this, tab), "AnLixClipboard")

        // Force Dark Mode & Algorithmic Darkening for all websites and localhost servers
        webView.setBackgroundColor(android.graphics.Color.parseColor("#121212"))
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
                WebSettingsCompat.setForceDark(settings, WebSettingsCompat.FORCE_DARK_ON)
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK_STRATEGY)) {
                WebSettingsCompat.setForceDarkStrategy(
                    settings,
                    WebSettingsCompat.DARK_STRATEGY_PREFER_WEB_THEME_OVER_USER_AGENT_DARKENING
                )
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, true)
            }
        } catch (e: Throwable) {
            Log.w("DevBrowser", "AndroidX WebKit Force Dark setup: ${e.message}")
        }

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            try {
                @Suppress("DEPRECATION")
                settings.forceDark = WebSettings.FORCE_DARK_ON
            } catch (ignored: Throwable) {}
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            try {
                settings.isAlgorithmicDarkeningAllowed = true
            } catch (ignored: Throwable) {}
        }

        if (desktopMode) {
            applyDesktopMode(tab)
        }

        // Web Client
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                tab.trustedBridgePage = isTrustedBridgeUrl(url)
                tab.lastNavigationMs = System.currentTimeMillis()
                synchronized(tab.consoleEntries) { tab.consoleEntries.clear() }
                view?.settings?.let {
                    if (it.cacheMode != WebSettings.LOAD_DEFAULT) {
                        it.cacheMode = WebSettings.LOAD_DEFAULT
                    }
                }
                injectForceDarkUniversal(view)
                injectDesktopModeIfNeeded(view, tab)
                url?.let {
                    tab.url = it
                    if (isTabActive(tab)) {
                        progressBar.visibility = View.VISIBLE
                        layoutError.visibility = View.GONE
                        if (!etUrl.isFocused) {
                            etUrl.setText(it)
                        }
                        updateSslIndicator(it)
                    }
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                tab.trustedBridgePage = isTrustedBridgeUrl(url)
                injectForceDarkUniversal(view)
                injectDesktopModeIfNeeded(view, tab)
                url?.let {
                    tab.url = it
                    val pageTitle = view?.title ?: tab.title
                    tab.title = if (pageTitle.isNotBlank() && !pageTitle.startsWith("http")) pageTitle else it

                    if (isTabActive(tab)) {
                        progressBar.visibility = View.GONE
                        if (!etUrl.isFocused) {
                            etUrl.setText(it)
                        }
                        updateSslIndicator(it)
                    }

                    // Save to local private history
                    historyDb.addHistory(tab.title, sanitizeHistoryUrl(it))
                    // Refresh the tab-card thumbnail once rendering settles.
                    view?.postDelayed({ captureTabPreview(tab) }, 600L)

                    // Desktop tabs keep Jupyter's full desktop layout untouched.
                    if (!tab.isDesktopMode) {
                        injectJupyterMobilePatchIfNeeded(view, it)
                    }
                    if (isTabActive(tab) &&
                        devToolsContainer.visibility == View.VISIBLE
                    ) {
                        devToolsPanel?.onPageFinished()
                    }
                }
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                val url = error?.url ?: ""
                // Self-signed certificates are only auto-accepted on loopback.
                val sslHost = try { Uri.parse(url).host?.lowercase() } catch (e: Exception) { null }
                if (isLoopbackHost(sslHost)) {
                    handler?.proceed()
                } else if (isFinishing || isDestroyed) {
                    handler?.cancel()
                } else {
                    // The handler must be answered exactly once, including when
                    // the dialog is dismissed with Back/outside touch.
                    var answered = false
                    fun answer(proceed: Boolean) {
                        if (answered) return
                        answered = true
                        if (proceed) handler?.proceed() else handler?.cancel()
                    }
                    CustomDialog.Builder(this@DevBrowserActivity)
                        .setIcon(R.drawable.ic_shield_check, ContextCompat.getColor(this@DevBrowserActivity, R.color.accent_yellow))
                        .setTitle("SSL Certificate Warning")
                        .setMessage("The certificate for '${url.take(50)}' is not trusted.\n\nDo you want to proceed anyway?")
                        .setPositiveButton("Proceed (Unsafe)", destructive = true) { answer(true) }
                        .setNeutralButton("Cancel") { answer(false) }
                        .setOnCancelListener { answer(false) }
                        .show()
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                request?.url?.toString()?.let { failing ->
                    synchronized(tab.networkRequests) {
                        tab.networkRequests.lastOrNull { it.url == failing }?.error =
                            error?.description?.toString() ?: "Load failed"
                    }
                }
                if (request?.isForMainFrame == true && isTabActive(tab)) {
                    val failingUrl = request.url.toString()
                    val errCode = error?.errorCode ?: -1
                    val errDesc = error?.description ?: "Unknown error"
                    Log.e("DevBrowser", "onReceivedError ($errCode): $errDesc for $failingUrl")
                    progressBar.visibility = View.GONE
                    layoutError.visibility = View.VISIBLE
                    val hint = if (failingUrl.startsWith("file://", ignoreCase = true)) {
                        "Ensure the local HTML file exists and is accessible."
                    } else {
                        "Ensure your local server (e.g. Jupyter, Node.js, Flask) is actively running in the terminal."
                    }
                    tvErrorDesc.text = "Could not connect to:\n$failingUrl\n\n$hint"
                }
            }

            /**
             * DevTools Network tab: observe requests without touching them.
             * Returning null keeps the load pass-through (cookies, cache and
             * TLS stay exactly as WebView handles them); the trade-off is
             * that response bodies/headers are not visible here.
             */
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString()
                if (url != null &&
                    (url.startsWith("http://", ignoreCase = true) ||
                        url.startsWith("https://", ignoreCase = true))
                ) {
                    synchronized(tab.networkRequests) {
                        tab.networkRequests.add(
                            InterceptedRequest(
                                url = url,
                                method = request.method ?: "GET",
                                mainFrame = request.isForMainFrame,
                                startMs = System.currentTimeMillis()
                            )
                        )
                        while (tab.networkRequests.size > 400) {
                            tab.networkRequests.removeAt(0)
                        }
                    }
                }
                return null
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                val url = request?.url?.toString() ?: return
                val status = errorResponse?.statusCode ?: return
                synchronized(tab.networkRequests) {
                    tab.networkRequests.lastOrNull { it.url == url }?.status = status
                }
                if (isTabActive(tab) &&
                    devToolsContainer.visibility == View.VISIBLE
                ) {
                    devToolsPanel?.refreshVisibleTab()
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false

                if (scheme == "javascript" || scheme == "data" || scheme == "intent" ||
                    scheme == "content") {
                    return true
                }
                if (scheme == "file") {
                    // Only user page locations may load; app-private files are blocked.
                    return !isAllowedFileUrl(uri.toString())
                }
                if (scheme == "http" || scheme == "https" || scheme == "about") {
                    return false
                }

                // Custom schemes launch other apps: never auto-launch. A page
                // redirect (no user gesture) is dropped; a tapped link asks first.
                if (request?.hasGesture() != true) return true
                if (!isFinishing && !isDestroyed) {
                    CustomDialog.Builder(this@DevBrowserActivity)
                        .setIcon(R.drawable.ic_globe, ContextCompat.getColor(this@DevBrowserActivity, R.color.accent_yellow))
                        .setTitle("Open in another app?")
                        .setMessage("This page wants to open:\n${uri.toString().take(120)}")
                        .setPositiveButton("Open") {
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
                                    addCategory(Intent.CATEGORY_BROWSABLE)
                                })
                            } catch (e: Exception) {
                                Toast.makeText(this@DevBrowserActivity,
                                    "No app can open this link", Toast.LENGTH_SHORT).show()
                            }
                        }
                        .setNeutralButton("Cancel")
                        .show()
                }
                return true
            }
        }

        // WebChrome Client
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (isTabActive(tab)) {
                    progressBar.progress = newProgress
                    if (newProgress >= 100) {
                        progressBar.visibility = View.GONE
                    }
                }
                if (newProgress >= 65 && !tab.isDesktopMode) {
                    injectJupyterMobilePatchIfNeeded(view, view?.url)
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                super.onReceivedTitle(view, title)
                if (!title.isNullOrEmpty()) {
                    tab.title = title
                    if (isTabActive(tab) && !etUrl.isFocused && !title.startsWith("http")) {
                        etUrl.hint = title
                    }
                }
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                consoleMessage?.let {
                    val entry = ConsoleEntry(
                        level = it.messageLevel().name,
                        message = it.message() ?: "",
                        source = it.sourceId() ?: "",
                        line = it.lineNumber(),
                        timeMs = System.currentTimeMillis()
                    )
                    synchronized(tab.consoleEntries) {
                        tab.consoleEntries.add(entry)
                        while (tab.consoleEntries.size > 500) {
                            tab.consoleEntries.removeAt(0)
                        }
                    }
                    if (isTabActive(tab) &&
                        devToolsContainer.visibility == View.VISIBLE
                    ) {
                        runOnUiThread { devToolsPanel?.onConsoleEntry(entry) }
                    }
                }
                return true
            }

            // Support target="_blank" links opening in a new tab without collision (requires user gesture)
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                if (!isUserGesture) {
                    return false
                }
                if (isTabCapReached()) {
                    // Returning the current tab's WebView as the popup
                    // transport would hijack the page the user is reading.
                    showTabCapMessage()
                    return false
                }
                val newTab = createNewTab(
                    "about:blank",
                    select = true,
                    desktopMode = tab.isDesktopMode
                )
                val transport = resultMsg?.obj as? WebView.WebViewTransport
                transport?.webView = newTab.webView
                resultMsg?.sendToTarget()
                return true
            }

            // File chooser for uploads (Jupyter, forms)
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@DevBrowserActivity.filePathCallback?.onReceiveValue(null)
                this@DevBrowserActivity.filePathCallback = filePathCallback

                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        type = "*/*"
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (e: Exception) {
                    this@DevBrowserActivity.filePathCallback = null
                    false
                }
            }

            // Camera/microphone permissions are intentionally not requested by this app.
            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.deny()
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                super.onPermissionRequestCanceled(request)
            }

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                CustomDialog.Builder(this@DevBrowserActivity)
                    .setTitle("Alert")
                    .setMessage(message ?: "")
                    .setPositiveButton("OK") { result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                CustomDialog.Builder(this@DevBrowserActivity)
                    .setTitle("Confirm")
                    .setMessage(message ?: "")
                    .setPositiveButton("OK") { result?.confirm() }
                    .setNeutralButton("Cancel") { result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean {
                val input = CustomDialog.createInput(
                    this@DevBrowserActivity,
                    initialText = defaultValue ?: ""
                )
                CustomDialog.Builder(this@DevBrowserActivity)
                    .setTitle("Prompt")
                    .setMessage(message ?: "")
                    .setView(input)
                    .setPositiveButton("OK") { result?.confirm(input.text.toString()) }
                    .setNeutralButton("Cancel") { result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }
        }

        // Native Downloads. Only http(s) may reach DownloadManager:
        // file/content/data/blob URLs from a page must not turn into
        // local-file reads or writes, and the server-supplied filename is
        // sanitized so it cannot traverse out of Downloads.
        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            try {
                if (!DevBrowserGuards.isDownloadableScheme(url)) {
                    Toast.makeText(
                        this,
                        "Download blocked: only http/https downloads are supported.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setDownloadListener
                }
                val fileName = DevBrowserGuards.sanitizeDownloadFileName(
                    URLUtil.guessFileName(url, contentDisposition, mimetype)
                )
                val request = DownloadManager.Request(Uri.parse(url)).apply {
                    setMimeType(mimetype)
                    addRequestHeader("User-Agent", userAgent)
                    setDescription("Downloading file from AnLix...")
                    setTitle(fileName)
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(
                        Environment.DIRECTORY_DOWNLOADS,
                        fileName
                    )
                }
                val dm = getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                dm?.enqueue(request)
                Toast.makeText(this, "Downloading file to Downloads folder...", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Download error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        tabs.add(tab)
        updateTabCountDisplay()

        if (select) {
            switchTab(tabs.size - 1)
        }

        loadTargetUrlInTab(tab, initialUrl)
        if (!select) {
            // Background tab: load was kicked off, now park its timers and
            // rendering until the user switches to it.
            try { tab.webView.onPause() } catch (ignored: Exception) {}
        }
        return tab
    }

    private fun isTabActive(tab: BrowserTab): Boolean {
        return currentTab?.id == tab.id
    }

    private fun switchTab(index: Int) {
        if (index !in tabs.indices) return
        val previousTab = currentTab
        activeTabIndex = index
        val tab = tabs[index]

        // Only the visible WebView runs: pause the tab being left (its
        // timers/rendering stop; state is kept) and resume the new one.
        // WebView.pauseTimers() is deliberately not used — it is global
        // and would freeze the active tab too.
        if (previousTab != null && previousTab.id != tab.id && !previousTab.destroyed) {
            captureTabPreview(previousTab)
            try { previousTab.webView.onPause() } catch (ignored: Exception) {}
        }
        try { tab.webView.onResume() } catch (ignored: Exception) {}

        webviewContainer.removeAllViews()
        val parent = tab.webView.parent as? ViewGroup
        parent?.removeView(tab.webView)
        webviewContainer.addView(
            tab.webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        etUrl.setText(tab.webView.url ?: tab.url)
        updateSslIndicator(tab.webView.url ?: tab.url)
        layoutError.visibility = View.GONE
        progressBar.visibility = if (tab.webView.progress < 100) View.VISIBLE else View.GONE

        updateTabCountDisplay()
        if (::devToolsContainer.isInitialized &&
            devToolsContainer.visibility == View.VISIBLE
        ) {
            devToolsPanel?.onTabChanged()
        }
    }

    private fun closeTab(index: Int) {
        if (index !in tabs.indices) return
        val tabToClose = tabs.removeAt(index)
        tabToClose.destroyed = true
        tabToClose.preview?.recycle()
        tabToClose.preview = null
        tabToClose.trustedBridgePage = false

        try {
            removeDesktopScript(tabToClose)
            webviewContainer.removeView(tabToClose.webView)
            tabToClose.webView.stopLoading()
            tabToClose.webView.destroy()
        } catch (ignored: Exception) {}

        if (tabs.isEmpty()) {
            createNewTab(DEFAULT_HOME_URL, select = true)
        } else {
            if (index < activeTabIndex) {
                // Tabs after the closed one shift left; keep pointing at the
                // same active tab instead of silently switching to its neighbour.
                activeTabIndex -= 1
            } else if (activeTabIndex == index) {
                activeTabIndex = max(0, index - 1)
            }
            if (activeTabIndex >= tabs.size) {
                activeTabIndex = tabs.size - 1
            }
            switchTab(activeTabIndex)
        }

        updateTabCountDisplay()
        tabGridAdapter.notifyDataSetChanged()
    }

    private fun updateTabCountDisplay() {
        tvTabCount.text = DevBrowserGuards.formatTabCount(tabs.size)
    }

    /**
     * Snapshots the visible page into a small bitmap for the tab card.
     * Capped at 360px wide so many tabs stay cheap on low-RAM phones;
     * a blank/failed capture keeps the previous preview.
     */
    private fun captureTabPreview(tab: BrowserTab) {
        if (tab.destroyed) return
        val wv = tab.webView
        val w = wv.width
        val h = wv.height
        if (w <= 0 || h <= 0) return
        try {
            val targetW = minOf(w, 360)
            val targetH = (h.toLong() * targetW / w).toInt().coerceIn(1, 480)
            val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            canvas.scale(targetW.toFloat() / w, targetH.toFloat() / h)
            wv.draw(canvas)
            tab.preview?.recycle()
            tab.preview = bitmap
        } catch (e: Exception) {
            Log.w("DevBrowser", "Tab preview capture failed: ${e.message}")
        }
    }

    private fun openTabSwitcher() {
        hideDevTools()
        hideKeyboard()
        hideSuggestions()
        currentTab?.let { captureTabPreview(it) }
        layoutTabSwitcher.visibility = View.VISIBLE
        tabGridAdapter.notifyDataSetChanged()
    }

    private fun closeTabSwitcher() {
        layoutTabSwitcher.visibility = View.GONE
    }

    private fun loadTargetUrl(input: String) {
        val tab = currentTab ?: return
        loadTargetUrlInTab(tab, input)
    }

    private fun loadTargetUrlInTab(tab: BrowserTab, input: String) {
        val trimmed = input.trim()
        val finalUrl = when {
            trimmed.isEmpty() || trimmed == "about:blank" -> "about:blank"
            trimmed.startsWith("file://", ignoreCase = true) -> trimmed
            trimmed.startsWith("/") -> "file://$trimmed"
            trimmed.startsWith("content://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("localhost", ignoreCase = true) || trimmed.startsWith("127.0.0.1") || trimmed.startsWith("0.0.0.0") -> "http://$trimmed"
            trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
            else -> "https://www.google.com/search?q=" + URLEncoder.encode(trimmed, "UTF-8")
        }

        if (finalUrl.startsWith("file://", ignoreCase = true) && !isAllowedFileUrl(finalUrl)) {
            Toast.makeText(this,
                "Local files can only be opened from your home, workspace or shared storage",
                Toast.LENGTH_LONG).show()
            return
        }
        if (finalUrl.startsWith("content://", ignoreCase = true)) {
            Toast.makeText(this, "content:// links cannot be opened in the dev browser",
                Toast.LENGTH_LONG).show()
            return
        }
        tab.trustedBridgePage = false
        tab.url = finalUrl
        if (isTabActive(tab)) {
            layoutError.visibility = View.GONE
            etUrl.setText(if (finalUrl == "about:blank") "" else finalUrl)
            etUrl.clearFocus()
        }
        if (finalUrl != "about:blank") {
            tab.webView.loadUrl(finalUrl)
        }
    }

    private fun updateSslIndicator(url: String) {
        if (url.startsWith("https://", ignoreCase = true)) {
            ivSslIndicator.setImageResource(R.drawable.ic_shield_check)
            ivSslIndicator.imageTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(this, R.color.accent_green)
            )
        } else if (url.startsWith("file://", ignoreCase = true) || url.startsWith("/")) {
            ivSslIndicator.setImageResource(R.drawable.ic_code)
            ivSslIndicator.imageTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(this, R.color.accent_green)
            )
        } else if (isLoopbackHost(try { Uri.parse(url).host } catch (e: Exception) { null })) {
            ivSslIndicator.setImageResource(R.drawable.ic_globe)
            ivSslIndicator.imageTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(this, R.color.accent_yellow)
            )
        } else {
            ivSslIndicator.setImageResource(R.drawable.ic_globe)
            ivSslIndicator.imageTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(this, R.color.text_secondary)
            )
        }
    }

    private fun hideSuggestions() {
        suggestionJob?.cancel()
        if (::layoutSuggestions.isInitialized) {
            layoutSuggestions.visibility = View.GONE
            layoutSuggestions.removeAllViews()
        }
    }

    /**
     * Chrome-style omnibox suggestions while typing: matching history first,
     * then Google search suggestions. Debounced; offline simply yields
     * history only. Queries that look like local/private addresses
     * (loopback, file, token-bearing) are never sent to the network.
     */
    private fun scheduleSuggestions(rawQuery: String) {
        val query = rawQuery.trim()
        suggestionJob?.cancel()
        if (query.isEmpty()) {
            hideSuggestions()
            return
        }
        suggestionJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(250)
            val history = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                historyDb.getHistory(query).take(4)
            }
            val searchTerms = if (DevBrowserGuards.shouldFetchSearchSuggestions(query)) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    fetchSearchSuggestions(query)
                }
            } else emptyList()
            if (!etUrl.isFocused || etUrl.text.toString().trim() != query) return@launch
            showSuggestions(history, searchTerms, query)
        }
    }

    private fun fetchSearchSuggestions(query: String): List<String> {
        return try {
            val url = "https://suggestqueries.google.com/complete/search?client=firefox&q=" +
                URLEncoder.encode(query, "UTF-8")
            val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 2000
                readTimeout = 2000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            DevBrowserGuards.parseSearchSuggestions(body).take(5)
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun showSuggestions(
        history: List<BrowserHistoryItem>,
        searchTerms: List<String>,
        query: String
    ) {
        layoutSuggestions.removeAllViews()
        val rows = mutableListOf<Pair<String, String>>() // title to target
        for (item in history) rows.add(item.title to item.url)
        for (term in DevBrowserGuards.mergeSuggestions(
            history.map { it.title }, searchTerms, query
        )) {
            rows.add(term to term)
        }
        if (rows.isEmpty()) {
            layoutSuggestions.visibility = View.GONE
            return
        }
        for ((title, target) in rows.take(7)) {
            val isHistory = history.any { it.url == target && it.title == title }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dpToPx(14), dpToPx(10), dpToPx(14), dpToPx(10))
                isClickable = true
                isFocusable = true
                setBackgroundResource(R.drawable.bg_popup_item)
                setOnClickListener {
                    hideSuggestions()
                    etUrl.clearFocus()
                    hideKeyboard()
                    loadTargetUrl(target)
                }
            }
            val icon = ImageView(this).apply {
                setImageResource(if (isHistory) R.drawable.ic_history else R.drawable.ic_search)
                layoutParams = LinearLayout.LayoutParams(dpToPx(18), dpToPx(18))
                    .apply { marginEnd = dpToPx(12) }
            }
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            texts.addView(TextView(this).apply {
                text = title
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@DevBrowserActivity, R.color.text_primary))
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            if (isHistory) {
                texts.addView(TextView(this).apply {
                    text = target
                    textSize = 11f
                    setTextColor(ContextCompat.getColor(this@DevBrowserActivity, R.color.text_secondary))
                    setSingleLine(true)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }
            row.addView(icon)
            row.addView(texts)
            layoutSuggestions.addView(row)
        }
        layoutSuggestions.visibility = View.VISIBLE
    }

    private fun showOverflowMenu(anchor: View) {
        val tab = currentTab
        val isDesktopMode = tab?.isDesktopMode ?: false

        MenuHelper.show(
            context = this,
            anchor = anchor,
            title = "Browser",
            items = listOf(
                MenuHelper.Item.Action(
                    icon = R.drawable.ic_refresh,
                    title = "Refresh"
                ) { tab?.webView?.reload() },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_add_session,
                    title = "New Tab"
                ) { createNewTab(DEFAULT_HOME_URL, select = true) },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_history,
                    title = "History"
                ) { showHistoryBottomSheet() },

                MenuHelper.Item.Divider,

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_globe,
                    title = "Desktop Site",
                    checked = isDesktopMode
                ) {
                    if (tab != null) {
                        tab.isDesktopMode = !tab.isDesktopMode
                        if (tab.isDesktopMode) {
                            applyDesktopMode(tab)
                        } else {
                            disableDesktopMode(tab)
                        }
                        reloadWithFreshCache(tab)
                        Toast.makeText(
                            this,
                            if (tab.isDesktopMode) "Desktop site enabled" else "Mobile site enabled",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_code,
                    title = "Inspect Element"
                ) { toggleDevTools(DevToolsPanel.Tab.ELEMENTS) },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_terminal_small,
                    title = "Console"
                ) { toggleDevTools(DevToolsPanel.Tab.CONSOLE) },

                MenuHelper.Item.Divider,

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_globe,
                    title = "Copy URL"
                ) {
                    val currentUrl = tab?.webView?.url ?: etUrl.text.toString()
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText("URL", currentUrl))
                    Toast.makeText(this, "URL copied to clipboard", Toast.LENGTH_SHORT).show()
                },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_globe,
                    title = "External Browser"
                ) {
                    val currentUrl = tab?.webView?.url ?: etUrl.text.toString()
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(currentUrl)))
                    } catch (e: Exception) {
                        Toast.makeText(this, "Could not open external browser: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_settings,
                    title = "Clear Cache"
                ) {
                    tab?.webView?.clearCache(true)
                    tab?.webView?.clearHistory()
                    WebStorage.getInstance().deleteAllData()
                    CookieManager.getInstance().removeAllCookies(null)
                    Toast.makeText(this, "Cache and cookies cleared", Toast.LENGTH_SHORT).show()
                    tab?.webView?.reload()
                },

                MenuHelper.Item.Divider,

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_close,
                    title = "Close Tab",
                    destructive = true
                ) { closeTab(activeTabIndex) },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_arrow_back,
                    title = "Minimize"
                ) { minimizeToTerminal() },

                MenuHelper.Item.Action(
                    icon = R.drawable.ic_close,
                    title = "Exit Browser",
                    destructive = true
                ) { finish() }
            )
        )
    }

    // ------------------------------------------------------------------
    // DevTools panel (native; replaces the old view-only inspect injection)
    // ------------------------------------------------------------------

    private val devToolsHost = object : DevToolsPanel.Host {
        override fun devToolsWebView(): WebView? = currentTab?.webView

        override fun devToolsTabKey(): String? = currentTab?.id

        override fun consoleEntries(): List<ConsoleEntry> {
            val tab = currentTab ?: return emptyList()
            return synchronized(tab.consoleEntries) { tab.consoleEntries.toList() }
        }

        override fun clearConsoleEntries() {
            currentTab?.let { tab ->
                synchronized(tab.consoleEntries) { tab.consoleEntries.clear() }
            }
        }

        override fun networkRequests(): List<InterceptedRequest> {
            val tab = currentTab ?: return emptyList()
            // Only the current navigation (small grace window for the
            // document request, which is intercepted just before
            // onPageStarted stamps lastNavigationMs).
            val since = tab.lastNavigationMs - 1500L
            return synchronized(tab.networkRequests) {
                tab.networkRequests.filter { it.startMs >= since }
            }
        }

        override fun clearNetworkRequests() {
            currentTab?.let { tab ->
                synchronized(tab.networkRequests) { tab.networkRequests.clear() }
            }
        }

        override fun onDevToolsClose() {
            hideDevTools()
        }
    }

    private fun toggleDevTools(tab: DevToolsPanel.Tab) {
        if (devToolsContainer.visibility == View.VISIBLE &&
            devToolsPanel?.currentTab() == tab
        ) {
            hideDevTools()
            return
        }
        closeTabSwitcher()
        val panel = devToolsPanel ?: DevToolsPanel(this, devToolsHost).also { created ->
            created.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.55f).toInt()
            )
            devToolsContainer.addView(created)
            devToolsPanel = created
        }
        devToolsContainer.visibility = View.VISIBLE
        panel.visibility = View.VISIBLE
        applyBottomInset()
        panel.showTab(tab)
    }

    private fun hideDevTools() {
        if (!::devToolsContainer.isInitialized) return
        if (devToolsContainer.visibility != View.VISIBLE) return
        devToolsPanel?.onPanelHidden()
        devToolsContainer.visibility = View.GONE
        applyBottomInset()
    }

    /**
     * The keyboard/nav inset pads the page when DevTools is closed, and
     * lifts the panel (so the console input stays visible) when it is open.
     */
    private fun applyBottomInset() {
        if (!::devToolsContainer.isInitialized) return
        val panelOpen = devToolsContainer.visibility == View.VISIBLE
        webviewContainer.setPadding(0, 0, 0, if (panelOpen) 0 else lastBottomInset)
        devToolsContainer.setPadding(0, 0, 0, if (panelOpen) lastBottomInset else 0)
    }

    private fun showHistoryBottomSheet() {
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_browser_history, null)
        dialog.setContentView(view)

        val rvHistory = view.findViewById<RecyclerView>(R.id.rv_history)
        val tvEmpty = view.findViewById<TextView>(R.id.tv_empty_history)
        val etSearch = view.findViewById<EditText>(R.id.et_search_history)
        val btnClearAll = view.findViewById<MaterialButton>(R.id.btn_clear_all_history)

        rvHistory.layoutManager = LinearLayoutManager(this)
        val historyList = mutableListOf<BrowserHistoryItem>()
        val historyAdapter = HistoryAdapter(
            historyList,
            onItemClicked = { item ->
                loadTargetUrl(item.url)
                dialog.dismiss()
            },
            onItemDeleted = { item ->
                historyDb.deleteItem(item.id)
                historyList.remove(item)
                rvHistory.adapter?.notifyDataSetChanged()
                tvEmpty.visibility = if (historyList.isEmpty()) View.VISIBLE else View.GONE
            }
        )
        rvHistory.adapter = historyAdapter

        var historyJob: kotlinx.coroutines.Job? = null
        fun refreshList(query: String? = null) {
            // SQLite search runs on IO, debounced per keystroke.
            historyJob?.cancel()
            historyJob = lifecycleScope.launch {
                kotlinx.coroutines.delay(150)
                val results = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    historyDb.getHistory(query)
                }
                if (!dialog.isShowing) return@launch
                historyList.clear()
                historyList.addAll(results)
                historyAdapter.notifyDataSetChanged()
                tvEmpty.visibility = if (historyList.isEmpty()) View.VISIBLE else View.GONE
            }
        }

        refreshList()

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refreshList(s?.toString())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnClearAll.setOnClickListener {
            CustomDialog.Builder(this)
                .setIcon(R.drawable.ic_trash, ContextCompat.getColor(this, R.color.accent_red))
                .setTitle("Clear Browsing History")
                .setMessage("Are you sure you want to clear all browsing history? This cannot be undone.")
                .setPositiveButton("Clear All", destructive = true) {
                    historyDb.clearAllHistory()
                    refreshList()
                    Toast.makeText(this, "Browsing history cleared", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("Cancel")
                .show()
        }

        dialog.show()
    }

    private fun minimizeToTerminal() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        startActivity(intent)
        Toast.makeText(this, "Browser running in background", Toast.LENGTH_SHORT).show()
    }

    private fun showExitConfirmationDialog() {
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_globe, ContextCompat.getColor(this, R.color.accent_green))
            .setTitle("Browser Navigation")
            .setMessage("Do you want to minimize the browser (keep tabs running in background) or exit completely?")
            .setNeutralButton("Cancel")
            .setNegativeButton("Exit Browser", destructive = true) {
                finish()
            }
            .setPositiveButton("Minimize") {
                minimizeToTerminal()
            }
            .show()
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(etUrl.windowToken, 0)
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    override fun onPause() {
        // The whole browser is inactive now; park every WebView. Inactive
        // tabs are already paused, pausing again is a no-op for them.
        for (tab in tabs) {
            if (!tab.destroyed) {
                try { tab.webView.onPause() } catch (ignored: Exception) {}
            }
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        // Only the visible tab resumes; the rest stay parked.
        currentTab?.let { tab ->
            if (!tab.destroyed) {
                try { tab.webView.onResume() } catch (ignored: Exception) {}
            }
        }
    }

    override fun onDestroy() {
        devToolsPanel?.dispose()
        devToolsPanel = null
        for (tab in tabs) {
            tab.destroyed = true
            tab.trustedBridgePage = false
            try {
                tab.webView.stopLoading()
                tab.webView.destroy()
            } catch (ignored: Exception) {}
        }
        tabs.clear()
        super.onDestroy()
    }

    // Tab Switcher Grid Adapter
    inner class TabGridAdapter(
        private val onTabSelected: (Int) -> Unit,
        private val onTabClosed: (Int) -> Unit
    ) : RecyclerView.Adapter<TabGridAdapter.TabViewHolder>() {

        inner class TabViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val container: LinearLayout = itemView.findViewById(R.id.card_tab_container)
            val tvTitle: TextView = itemView.findViewById(R.id.tv_tab_title)
            val tvUrl: TextView = itemView.findViewById(R.id.tv_tab_url)
            val ivPreview: ImageView = itemView.findViewById(R.id.iv_tab_preview)
            val btnCloseTab: ImageButton = itemView.findViewById(R.id.btn_close_tab)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TabViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_browser_tab, parent, false)
            return TabViewHolder(v)
        }

        override fun onBindViewHolder(holder: TabViewHolder, position: Int) {
            val tab = tabs[position]
            holder.tvTitle.text = tab.title.ifBlank { "New Tab" }
            holder.tvUrl.text = tab.url
            val preview = tab.preview
            if (preview != null && !preview.isRecycled) {
                holder.ivPreview.scaleType = ImageView.ScaleType.CENTER_CROP
                holder.ivPreview.setImageBitmap(preview)
            } else {
                holder.ivPreview.scaleType = ImageView.ScaleType.CENTER_INSIDE
                holder.ivPreview.setImageResource(R.drawable.ic_globe)
            }

            val isActive = position == activeTabIndex
            holder.container.setBackgroundResource(
                if (isActive) R.drawable.bg_tab_card_active else R.drawable.bg_tab_card_inactive
            )

            holder.container.setOnClickListener {
                val pos = holder.adapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onTabSelected(pos)
                }
            }

            holder.btnCloseTab.setOnClickListener {
                val pos = holder.adapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onTabClosed(pos)
                }
            }
        }

        override fun getItemCount(): Int = tabs.size
    }

    // History List Adapter
    inner class HistoryAdapter(
        private val items: List<BrowserHistoryItem>,
        private val onItemClicked: (BrowserHistoryItem) -> Unit,
        private val onItemDeleted: (BrowserHistoryItem) -> Unit
    ) : RecyclerView.Adapter<HistoryAdapter.HistoryViewHolder>() {

        inner class HistoryViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val tvTitle: TextView = itemView.findViewById(R.id.tv_history_title)
            val tvUrl: TextView = itemView.findViewById(R.id.tv_history_url)
            val tvTime: TextView = itemView.findViewById(R.id.tv_history_time)
            val btnDelete: ImageButton = itemView.findViewById(R.id.btn_delete_history_item)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HistoryViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_browser_history, parent, false)
            return HistoryViewHolder(v)
        }

        override fun onBindViewHolder(holder: HistoryViewHolder, position: Int) {
            val item = items[position]
            holder.tvTitle.text = item.title
            holder.tvUrl.text = item.url
            holder.tvTime.text = DateUtils.getRelativeTimeSpanString(
                item.timestamp,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS
            )

            holder.itemView.setOnClickListener {
                onItemClicked(item)
            }

            holder.btnDelete.setOnClickListener {
                onItemDeleted(item)
            }
        }

        override fun getItemCount(): Int = items.size
    }

    inner class BrowserClipboardBridge(
        private val context: Context,
        private val tab: BrowserTab
    ) {
        private var memoryClipboard: String = ""

        @JavascriptInterface
        fun copyText(text: String?) {
            if (!tab.trustedBridgePage || tab.destroyed) return
            if (text.isNullOrEmpty()) return
            if (text.length > DevBrowserGuards.MAX_CLIPBOARD_CHARS) return
            memoryClipboard = text
            runOnUiThread {
                try {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = ClipData.newPlainText("AnLix Code", text)
                    clipboard.setPrimaryClip(clip)
                } catch (e: Exception) {
                    Log.e("DevBrowser", "Failed to copy text to system clipboard", e)
                }
            }
        }

        @JavascriptInterface
        fun pasteText(): String {
            if (!tab.trustedBridgePage || tab.destroyed) return ""
            var result = memoryClipboard
            val latch = java.util.concurrent.CountDownLatch(1)
            runOnUiThread {
                try {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = clipboard.primaryClip
                    if (clip != null && clip.itemCount > 0) {
                        val sys = clip.getItemAt(0).coerceToText(context)?.toString() ?: ""
                        if (sys.isNotEmpty()) {
                            result = sys
                            memoryClipboard = sys
                        }
                    }
                } catch (e: Exception) {
                    Log.e("DevBrowser", "Failed to paste text from system clipboard on UI thread", e)
                } finally {
                    latch.countDown()
                }
            }
            try {
                latch.await(600, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (ignored: Exception) {}
            return result.take(DevBrowserGuards.MAX_CLIPBOARD_CHARS)
        }
    }

    companion object {
        const val EXTRA_URL = "extra_url"
        const val DEFAULT_HOME_URL = "https://www.google.com"
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

        fun openUrl(context: Context, url: String? = null) {
            val intent = Intent(context, DevBrowserActivity::class.java).apply {
                if (!url.isNullOrEmpty()) {
                    putExtra(EXTRA_URL, url)
                }
                flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or (if (context !is Activity) Intent.FLAG_ACTIVITY_NEW_TASK else 0)
            }
            context.startActivity(intent)
        }
    }
}

/**
 * Pure origin/filename rules for the Dev Browser clipboard bridge and
 * download listener. Kept Android-free for unit tests.
 */
internal object DevBrowserGuards {

    const val MAX_CLIPBOARD_CHARS: Int = 256 * 1024

    /** Tab-count badge: exact up to 99, then "99+" like Chrome. */
    fun formatTabCount(count: Int): String = when {
        count <= 0 -> "0"
        count > 99 -> "99+"
        else -> count.toString()
    }

    /** Local/private input must never leave the device as a search query. */
    fun shouldFetchSearchSuggestions(query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return false
        if (q.startsWith("file:") || q.startsWith("content:") || q.startsWith("/")) return false
        if (q.contains("token=") || q.contains("password")) return false
        val host = q.substringAfter("://", q).substringBefore("/").substringBefore(":")
        if (host in setOf("localhost", "127.0.0.1", "0.0.0.0", "::1")) return false
        return true
    }

    /** Parses Google's ["query",["a","b",...]] suggestion payload. */
    fun parseSearchSuggestions(body: String): List<String> {
        val start = body.indexOf(",[")
        if (start < 0) return emptyList()
        val inner = body.substring(start + 2)
        val end = inner.indexOf(']')
        if (end < 0) return emptyList()
        val listPart = inner.substring(0, end)
        val results = mutableListOf<String>()
        var i = 0
        while (i < listPart.length) {
            if (listPart[i] != '"') { i++; continue }
            val sb = StringBuilder()
            i++
            while (i < listPart.length && listPart[i] != '"') {
                if (listPart[i] == '\\' && i + 1 < listPart.length) {
                    when (listPart[i + 1]) {
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'u' -> {
                            val hex = listPart.substring(i + 2, minOf(i + 6, listPart.length))
                            hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                            i += 4
                        }
                        else -> sb.append(listPart[i + 1])
                    }
                    i += 2
                } else {
                    sb.append(listPart[i]); i++
                }
            }
            i++
            val value = sb.toString().trim()
            if (value.isNotEmpty()) results.add(value)
        }
        return results
    }

    /** Search terms minus anything already shown from history or typed. */
    fun mergeSuggestions(
        historyTitles: List<String>,
        searchTerms: List<String>,
        query: String
    ): List<String> {
        val seen = historyTitles.map { it.trim().lowercase() }.toMutableSet()
        seen.add(query.trim().lowercase())
        return searchTerms.filter { seen.add(it.trim().lowercase()) }
    }

    /** Jupyter is the only loopback origin trusted with the clipboard. */
    fun isJupyterOrigin(scheme: String?, host: String?, port: Int): Boolean {
        val s = scheme?.lowercase() ?: return false
        if (s != "http" && s != "https") return false
        val h = host?.lowercase() ?: return false
        if (h !in setOf("localhost", "127.0.0.1", "::1")) return false
        // Uri.port is -1 when absent; Jupyter always runs on 8888 here.
        return port == 8888
    }

    /** DownloadManager may only fetch http(s); everything else is refused. */
    fun isDownloadableScheme(url: String?): Boolean {
        val value = url?.trim()?.lowercase() ?: return false
        return value.startsWith("http://") || value.startsWith("https://")
    }

    /**
     * Makes a server-supplied download filename safe: strips any directory
     * part, path separators and control characters, removes leading dots
     * (no hidden files, no ".."), and caps the length while keeping the
     * extension. Falls back to a plain name when nothing usable remains.
     */
    fun sanitizeDownloadFileName(raw: String?): String {
        var name = raw?.trim().orEmpty()
        // Drop any directory component, both separator styles.
        name = name.substringAfterLast('/').substringAfterLast('\\')
        name = name.filter { ch -> ch.code >= 0x20 && ch.code != 0x7F }
        name = name.replace(Regex("[<>:\"\\|?*]"), "_")
        name = name.trim().trimStart('.').trim()
        if (name.isEmpty() || name == "." || name == "..") return "download"
        val maxLength = 180
        if (name.length > maxLength) {
            val dot = name.lastIndexOf('.')
            name = if (dot > 0 && name.length - dot <= 16) {
                val ext = name.substring(dot)
                name.substring(0, maxLength - ext.length) + ext
            } else {
                name.substring(0, maxLength)
            }
        }
        return name
    }
}
