package com.anlix.shell.ui.devtools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.anlix.shell.R
import com.anlix.shell.ui.CustomDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Native DevTools panel docked under the active browser tab.
 *
 * Elements / Console / Network / Resources / Sources / Info / Snippets all
 * operate on the host's *active* tab only, through evaluateJavascript (see
 * [DevToolsJs]). No JavascriptInterface is exposed to the page for DevTools,
 * and every dialog goes through the shared [CustomDialog] component.
 *
 * Honest limits (also stated in the UI where relevant): WebView gives the
 * app no debugger protocol, so Sources has no breakpoints/stepping and a
 * cross-origin script body can only be read when CORS allows the fetch;
 * Network response bodies/headers are not available for pass-through loads,
 * only the observed request plus PerformanceResourceTiming facts.
 */
class DevToolsPanel(
    context: Context,
    private val host: Host
) : LinearLayout(context) {

    interface Host {
        /** WebView of the currently active tab, or null. */
        fun devToolsWebView(): WebView?

        /** Stable key of the active tab; stale async results are dropped. */
        fun devToolsTabKey(): String?

        fun consoleEntries(): List<ConsoleEntry>
        fun clearConsoleEntries()
        fun networkRequests(): List<InterceptedRequest>
        fun clearNetworkRequests()

        /** User tapped the panel's close button. */
        fun onDevToolsClose()
    }

    enum class Tab(val label: String) {
        ELEMENTS("Elements"),
        CONSOLE("Console"),
        NETWORK("Network"),
        RESOURCES("Resources"),
        SOURCES("Sources"),
        INFO("Info"),
        SNIPPETS("Snippets")
    }

    private val handler = Handler(Looper.getMainLooper())
    private var currentTab: Tab = Tab.ELEMENTS
    private val tabChips = mutableMapOf<Tab, TextView>()
    private lateinit var contentFrame: FrameLayout
    private val tabViews = mutableMapOf<Tab, View>()
    private var pickButton: TextView? = null

    // Elements state
    private var treeNodes: List<DomNode> = emptyList()
    private var treeTruncated = false
    private val collapsedIds = mutableSetOf<Int>()
    private var selectedId: Int? = null
    private var detail: ElementDetail? = null
    private var detailVisible = false
    private lateinit var treeAdapter: SimpleAdapter<DomNode>
    private lateinit var treeStatus: TextView
    private lateinit var breadcrumbRow: LinearLayout
    private lateinit var elementsTreePage: LinearLayout
    private lateinit var elementsDetailPage: LinearLayout
    private lateinit var detailContent: LinearLayout
    private var picking = false
    private var heightBeforePick: Int = 0
    private var pickPoll: Runnable? = null

    // Console state
    private val consoleRows = mutableListOf<ConsoleEntry>()
    /** Input/result rows created by the runner, kept apart from page logs. */
    private val syntheticConsoleRows = mutableListOf<ConsoleEntry>()
    private lateinit var consoleAdapter: SimpleAdapter<ConsoleEntry>
    private lateinit var consoleList: RecyclerView
    private lateinit var consoleInput: EditText
    private val consoleHistory = mutableListOf<String>()
    private var consoleHistoryIndex = -1

    // Network state
    private var networkRows: List<NetworkRow> = emptyList()
    private lateinit var networkAdapter: SimpleAdapter<NetworkRow>
    private lateinit var networkStatus: TextView

    // Resources / Sources / Info / Snippets containers
    private lateinit var resourcesContent: LinearLayout
    private lateinit var sourcesListPage: LinearLayout
    private lateinit var sourcesViewerPage: LinearLayout
    private lateinit var sourcesListContent: LinearLayout
    private lateinit var sourceViewerContent: LinearLayout
    private var sourceItems: List<SourceItem> = emptyList()
    private lateinit var infoContent: LinearLayout
    private lateinit var snippetsContent: LinearLayout
    private var snippets: MutableList<Snippet> = mutableListOf()

    private var asyncCounter = 0

    init {
        orientation = VERTICAL
        setBackgroundColor(color(R.color.sidebar_bg))
        buildChrome()
        snippets = loadSnippets().toMutableList()
    }

    // ------------------------------------------------------------------
    // Chrome: drag handle, header, tab strip
    // ------------------------------------------------------------------

    private fun buildChrome() {
        // Drag handle (resize) + divider
        val handle = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(48), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(6)
                bottomMargin = dp(2)
            }
            background = roundedBg(color(R.color.border_color), color(R.color.border_color), 2)
            contentDescription = "Drag to resize DevTools"
        }
        val handleArea = FrameLayout(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            addView(handle)
            setOnTouchListener { _, event -> onHandleTouch(event) }
        }
        addView(handleArea)

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(2), dp(4), dp(2))
            setBackgroundColor(color(R.color.toolbar_bg))
        }
        header.addView(TextView(context).apply {
            text = "DevTools"
            textSize = 14f
            typeface = font(R.font.inter_bold)
            setTextColor(color(R.color.text_primary))
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        })
        pickButton = smallButton("Pick element") { togglePick() }
        header.addView(pickButton)
        header.addView(iconButton(R.drawable.ic_refresh, "Refresh") { refreshCurrent() })
        header.addView(iconButton(R.drawable.ic_close, "Close DevTools") { closePanel() })
        addView(header)
        addView(divider())

        val strip = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        for (tab in Tab.values()) {
            val chip = TextView(context).apply {
                text = tab.label
                textSize = 13f
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                isClickable = true
                isFocusable = true
                setOnClickListener { showTab(tab) }
            }
            tabChips[tab] = chip
            strip.addView(chip)
        }
        addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(color(R.color.toolbar_bg))
            addView(strip)
        })
        addView(divider())

        contentFrame = FrameLayout(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
        }
        addView(contentFrame)
        styleTabChips()
    }

    private var dragStartY = 0f
    private var dragStartHeight = 0

    private fun onHandleTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragStartY = event.rawY
                dragStartHeight = height
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val screenH = resources.displayMetrics.heightPixels
                val newHeight = (dragStartHeight + (dragStartY - event.rawY).toInt())
                    .coerceIn(dp(180), (screenH * 0.88f).toInt())
                layoutParams = layoutParams.apply { height = newHeight }
                return true
            }
        }
        return false
    }

    private fun styleTabChips() {
        for ((tab, chip) in tabChips) {
            val selected = tab == currentTab
            chip.background = roundedBg(
                if (selected) color(R.color.accent_green) else color(R.color.card_bg),
                if (selected) color(R.color.accent_green) else color(R.color.border_color),
                14
            )
            chip.setTextColor(
                color(if (selected) R.color.terminal_bg else R.color.text_secondary)
            )
            chip.typeface = font(if (selected) R.font.inter_bold else R.font.inter_regular)
        }
        pickButton?.let { button ->
            button.background = roundedBg(
                if (picking) color(R.color.accent_green) else color(R.color.card_bg),
                if (picking) color(R.color.accent_green) else color(R.color.border_color),
                8
            )
            button.setTextColor(
                color(if (picking) R.color.terminal_bg else R.color.text_primary)
            )
        }
    }

    // ------------------------------------------------------------------
    // Public API used by the activity
    // ------------------------------------------------------------------

    fun showTab(tab: Tab) {
        currentTab = tab
        styleTabChips()
        val view = tabViews.getOrPut(tab) { buildTabView(tab) }
        contentFrame.removeAllViews()
        contentFrame.addView(
            view,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        refreshCurrent()
    }

    fun currentTab(): Tab = currentTab

    /** Active tab changed: drop per-page state and reload the visible tab. */
    fun onTabChanged() {
        stopPicking(restoreHeight = true)
        resetPageState()
        rebuildConsoleRows()
        if (::consoleAdapter.isInitialized) consoleAdapter.notifyDataSetChanged()
        if (visibility == VISIBLE) refreshCurrent()
    }

    /** Active tab finished loading a (new) page. */
    fun onPageFinished() {
        stopPicking(restoreHeight = true)
        resetPageState()
        // The activity cleared this tab's page logs for the new navigation.
        rebuildConsoleRows()
        if (::consoleAdapter.isInitialized) consoleAdapter.notifyDataSetChanged()
        if (visibility == VISIBLE && currentTab != Tab.CONSOLE &&
            currentTab != Tab.SNIPPETS
        ) {
            refreshCurrent()
        }
    }

    fun onConsoleEntry(entry: ConsoleEntry) {
        consoleRows.add(entry)
        while (consoleRows.size > 600) consoleRows.removeAt(0)
        if (::consoleAdapter.isInitialized && currentTab == Tab.CONSOLE) {
            consoleAdapter.notifyDataSetChanged()
            scrollConsoleToBottom()
        }
    }

    /** Back press: cancel pick / leave detail or source viewer first. */
    fun handleBack(): Boolean {
        if (picking) {
            stopPicking(restoreHeight = true)
            return true
        }
        if (currentTab == Tab.ELEMENTS && detailVisible) {
            showTreePage()
            return true
        }
        if (currentTab == Tab.SOURCES &&
            ::sourcesViewerPage.isInitialized &&
            sourcesViewerPage.visibility == VISIBLE
        ) {
            sourcesViewerPage.visibility = GONE
            sourcesListPage.visibility = VISIBLE
            return true
        }
        return false
    }

    /** Re-reads the visible tab (e.g. an HTTP error just landed). */
    fun refreshVisibleTab() {
        if (visibility == VISIBLE) refreshCurrent()
    }

    /** Activity is going away: stop polling and drop pending callbacks. */
    fun dispose() {
        stopPicking(restoreHeight = false)
        handler.removeCallbacksAndMessages(null)
    }

    /** Panel is being hidden by the activity. */
    fun onPanelHidden() {
        stopPicking(restoreHeight = true)
        eval(DevToolsJs.highlightScript(null)) { }
    }

    private fun resetPageState() {
        treeNodes = emptyList()
        treeTruncated = false
        collapsedIds.clear()
        selectedId = null
        detail = null
        detailVisible = false
        networkRows = emptyList()
        sourceItems = emptyList()
        syntheticConsoleRows.clear()
        if (::treeAdapter.isInitialized) treeAdapter.notifyDataSetChanged()
        if (::networkAdapter.isInitialized) networkAdapter.notifyDataSetChanged()
        if (::elementsTreePage.isInitialized) {
            elementsTreePage.visibility = VISIBLE
            elementsDetailPage.visibility = GONE
        }
        if (::sourcesListPage.isInitialized) {
            sourcesListPage.visibility = VISIBLE
            sourcesViewerPage.visibility = GONE
        }
        updateBreadcrumb()
    }

    private fun closePanel() {
        onPanelHidden()
        host.onDevToolsClose()
    }

    private fun refreshCurrent() {
        when (currentTab) {
            Tab.ELEMENTS -> {
                refreshTree()
                if (detailVisible) reloadDetail()
            }
            Tab.CONSOLE -> {
                rebuildConsoleRows()
                if (::consoleAdapter.isInitialized) {
                    consoleAdapter.notifyDataSetChanged()
                    scrollConsoleToBottom()
                }
            }
            Tab.NETWORK -> refreshNetwork()
            Tab.RESOURCES -> refreshResources()
            Tab.SOURCES -> refreshSources()
            Tab.INFO -> refreshInfo()
            Tab.SNIPPETS -> renderSnippets()
        }
    }

    private fun buildTabView(tab: Tab): View = when (tab) {
        Tab.ELEMENTS -> buildElementsTab()
        Tab.CONSOLE -> buildConsoleTab()
        Tab.NETWORK -> buildNetworkTab()
        Tab.RESOURCES -> buildResourcesTab()
        Tab.SOURCES -> buildSourcesTab()
        Tab.INFO -> buildInfoTab()
        Tab.SNIPPETS -> buildSnippetsTab()
    }

    // ------------------------------------------------------------------
    // JS evaluation plumbing
    // ------------------------------------------------------------------

    private fun eval(script: String, callback: (Map<String, Any?>?) -> Unit) {
        val webView = host.devToolsWebView()
        if (webView == null) {
            callback(null)
            return
        }
        val tabKey = host.devToolsTabKey()
        try {
            webView.evaluateJavascript(script) { raw ->
                // Drop results that belong to a tab the user already left.
                if (host.devToolsTabKey() != tabKey) return@evaluateJavascript
                callback(DevToolsJs.parsePayload(raw))
            }
        } catch (e: Exception) {
            callback(null)
        }
    }

    /**
     * Runs a script that registers a promise under a token (fetch, caches,
     * IndexedDB) and polls for its result. [startScript] receives the token.
     */
    private fun evalAsync(
        startScript: (String) -> String,
        callback: (Map<String, Any?>?) -> Unit
    ) {
        val token = "dt" + (++asyncCounter) + "_" + System.nanoTime()
        eval(startScript(token)) { payload ->
            if (!DevToolsJs.isOk(payload)) {
                callback(payload)
                return@eval
            }
            if (payload?.get("pending") != true) {
                callback(payload)
                return@eval
            }
            var attempts = 0
            lateinit var poll: Runnable
            poll = Runnable {
                attempts++
                eval(DevToolsJs.asyncPollScript(token)) { result ->
                    when {
                        result == null || !DevToolsJs.isOk(result) -> callback(result)
                        result["pending"] == true && attempts < 80 ->
                            handler.postDelayed(poll, 150)
                        result["pending"] == true -> callback(
                            mapOf(
                                "ok" to false,
                                "error" to "Timed out waiting for the page."
                            )
                        )
                        else -> callback(result)
                    }
                }
            }
            handler.postDelayed(poll, 120)
        }
    }

    private fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard =
            context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("$label copied")
    }

    // ------------------------------------------------------------------
    // Small view helpers (AnLix design system: sidebar/card surfaces,
    // border_color strokes, Inter type, accent_green primary)
    // ------------------------------------------------------------------

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun color(res: Int): Int = ContextCompat.getColor(context, res)

    private fun font(res: Int): Typeface? = ResourcesCompat.getFont(context, res)

    private fun roundedBg(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(1), stroke)
        }

    private fun divider(): View = View(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(1))
        setBackgroundColor(color(R.color.border_color))
    }

    private fun label(
        text: String,
        size: Float = 13f,
        colorRes: Int = R.color.text_primary,
        bold: Boolean = false,
        monospace: Boolean = false
    ): TextView = TextView(context).apply {
        this.text = text
        textSize = size
        setTextColor(color(colorRes))
        typeface = when {
            monospace -> Typeface.MONOSPACE
            bold -> font(R.font.inter_bold)
            else -> font(R.font.inter_regular)
        }
    }

    private fun smallButton(
        text: String,
        colorRes: Int = R.color.text_primary,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        this.text = text
        textSize = 12.5f
        typeface = font(R.font.inter_medium)
        setTextColor(color(colorRes))
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(7), dp(10), dp(7))
        background = roundedBg(color(R.color.card_bg), color(R.color.border_color), 8)
        layoutParams = LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) }
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun iconButton(iconRes: Int, description: String, onClick: () -> Unit): ImageButton =
        ImageButton(context).apply {
            setImageResource(iconRes)
            contentDescription = description
            setBackgroundResource(android.R.color.transparent)
            imageTintList = android.content.res.ColorStateList.valueOf(
                color(R.color.text_secondary)
            )
            layoutParams = LayoutParams(dp(38), dp(38))
            setPadding(dp(9), dp(9), dp(9), dp(9))
            setOnClickListener { onClick() }
        }

    private fun sectionHeader(text: String): TextView = label(
        text, size = 12f, colorRes = R.color.text_secondary, bold = true
    ).apply {
        setPadding(dp(12), dp(14), dp(12), dp(6))
    }

    private fun emptyLabel(text: String): TextView = label(
        text, size = 13f, colorRes = R.color.text_secondary
    ).apply {
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(28), dp(20), dp(28))
    }

    private fun noteLabel(text: String): TextView = label(
        text, size = 11.5f, colorRes = R.color.text_secondary
    ).apply {
        setPadding(dp(12), dp(6), dp(12), dp(10))
    }

    /** Tappable list row with a title, optional subtitle and trailing view. */
    private fun listRow(
        title: String,
        subtitle: String? = null,
        titleColor: Int = R.color.text_primary,
        monospaceTitle: Boolean = false,
        trailing: View? = null,
        onClick: (() -> Unit)? = null
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(9), dp(8), dp(9))
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
            )
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }
        val texts = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(label(title, 13f, titleColor, monospace = monospaceTitle).apply {
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (!subtitle.isNullOrEmpty()) {
            texts.addView(label(subtitle, 11.5f, R.color.text_secondary).apply {
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        row.addView(texts)
        if (trailing != null) row.addView(trailing)
        return row
    }

    /** Tall monospace editor for dialog bodies (HTML, code, values). */
    private fun codeInput(initial: String, hint: String, heightDp: Int = 200): EditText =
        EditText(context).apply {
            setText(initial)
            setSelection(text.length)
            this.hint = hint
            background = ContextCompat.getDrawable(context, R.drawable.bg_dialog_input)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextColor(color(R.color.text_primary))
            setHintTextColor(color(R.color.text_hint))
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp)
            )
        }

    private fun twoFieldInput(
        firstHint: String,
        firstValue: String,
        secondHint: String,
        secondValue: String,
        secondMultiline: Boolean = false
    ): Triple<LinearLayout, EditText, EditText> {
        val first = CustomDialog.createInput(context, firstHint, firstValue)
        val second = CustomDialog.createInput(
            context, secondHint, secondValue, multiline = secondMultiline
        )
        second.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }
        val container = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(first)
            addView(second)
        }
        return Triple(container, first, second)
    }

    // ------------------------------------------------------------------
    // Elements tab
    // ------------------------------------------------------------------

    private fun buildElementsTab(): View {
        val root = FrameLayout(context)

        // Tree page
        elementsTreePage = LinearLayout(context).apply { orientation = VERTICAL }
        val toolbar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
        }
        treeStatus = label("Loading DOM…", 12f, R.color.text_secondary).apply {
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        toolbar.addView(treeStatus)
        toolbar.addView(smallButton("Expand") {
            collapsedIds.clear()
            treeAdapter.notifyDataSetChanged()
        })
        toolbar.addView(smallButton("Collapse") {
            collapsedIds.clear()
            treeNodes.filter { it.depth >= 3 && it.childCount > 0 }
                .forEach { collapsedIds.add(it.id) }
            treeAdapter.notifyDataSetChanged()
        })
        elementsTreePage.addView(toolbar)

        treeAdapter = SimpleAdapter(
            items = { DevToolsJs.visibleTreeRows(treeNodes, collapsedIds) },
            create = { createTreeRow() },
            bind = { view, node, _ -> bindTreeRow(view, node) }
        )
        elementsTreePage.addView(RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = treeAdapter
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
        })

        // Breadcrumb + Details bar
        elementsTreePage.addView(divider())
        val bottomBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(6))
            setBackgroundColor(color(R.color.toolbar_bg))
        }
        breadcrumbRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        bottomBar.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            addView(breadcrumbRow)
        })
        bottomBar.addView(smallButton("Details", R.color.accent_green) {
            val id = selectedId
            if (id == null) toast("Select an element first") else openDetail(id)
        })
        elementsTreePage.addView(bottomBar)
        root.addView(elementsTreePage)

        // Detail page
        elementsDetailPage = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = GONE
        }
        val detailBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(12), dp(4))
            setBackgroundColor(color(R.color.toolbar_bg))
        }
        detailBar.addView(iconButton(R.drawable.ic_arrow_back, "Back to element tree") {
            showTreePage()
        })
        detailBar.addView(label("Element", 14f, bold = true).apply {
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        })
        elementsDetailPage.addView(detailBar)
        elementsDetailPage.addView(divider())
        detailContent = LinearLayout(context).apply { orientation = VERTICAL }
        elementsDetailPage.addView(ScrollView(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
            addView(detailContent)
        })
        root.addView(elementsDetailPage)
        return root
    }

    private fun createTreeRow(): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(5), dp(8), dp(5))
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        row.addView(View(context)) // indent spacer (index 0)
        row.addView(label("·", 12f, R.color.text_secondary).apply { // toggle (1)
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(dp(22), LayoutParams.WRAP_CONTENT)
        })
        row.addView(label("", 12f, R.color.accent_blue, monospace = true).apply { // (2)
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        return row
    }

    private fun bindTreeRow(view: View, node: DomNode) {
        val row = view as LinearLayout
        val indent = row.getChildAt(0)
        indent.layoutParams = LayoutParams(dp(14) * node.depth.coerceAtMost(14), dp(1))
        val toggle = row.getChildAt(1) as TextView
        toggle.text = when {
            node.childCount == 0 -> "·"
            node.id in collapsedIds -> "▸"
            else -> "▾"
        }
        toggle.setOnClickListener {
            if (node.childCount > 0) {
                if (!collapsedIds.remove(node.id)) collapsedIds.add(node.id)
                treeAdapter.notifyDataSetChanged()
            }
        }
        val text = row.getChildAt(2) as TextView
        text.text = DevToolsJs.nodeLabel(node) + if (node.hidden) "  (hidden)" else ""
        text.alpha = if (node.hidden) 0.45f else 1f
        row.setBackgroundColor(
            if (node.id == selectedId) color(R.color.ide_accent_soft)
            else android.graphics.Color.TRANSPARENT
        )
        row.setOnClickListener { selectElement(node.id, openDetail = false) }
        row.setOnLongClickListener {
            selectElement(node.id, openDetail = true)
            true
        }
    }

    private fun refreshTree(after: (() -> Unit)? = null) {
        if (!::treeAdapter.isInitialized) return
        eval(DevToolsJs.serializeTreeScript()) { payload ->
            if (!DevToolsJs.isOk(payload)) {
                treeStatus.text = DevToolsJs.errorOf(payload)
                after?.invoke()
                return@eval
            }
            treeNodes = DevToolsJs.parseTree(payload)
            treeTruncated = payload?.get("truncated") == true
            if (collapsedIds.isEmpty() && selectedId == null) {
                // Start readable: fold very deep subtrees on first load.
                treeNodes.filter { it.depth >= 6 && it.childCount > 0 }
                    .forEach { collapsedIds.add(it.id) }
            }
            // Selection may point at a node that no longer exists.
            if (selectedId != null && treeNodes.none { it.id == selectedId }) {
                selectedId = null
            }
            treeStatus.text = buildString {
                append(treeNodes.size).append(" elements")
                if (treeTruncated) {
                    append(" (first ").append(DevToolsJs.MAX_TREE_NODES)
                    append(" shown — page is larger)")
                }
                append(" · tap to select, long-press for details")
            }
            treeAdapter.notifyDataSetChanged()
            updateBreadcrumb()
            after?.invoke()
        }
    }

    private fun selectElement(id: Int, openDetail: Boolean) {
        selectedId = id
        treeAdapter.notifyDataSetChanged()
        updateBreadcrumb()
        eval(DevToolsJs.highlightScript(id)) { payload ->
            if (!DevToolsJs.isOk(payload)) toast(DevToolsJs.errorOf(payload))
        }
        if (openDetail) openDetail(id)
    }

    private fun updateBreadcrumb() {
        if (!::breadcrumbRow.isInitialized) return
        breadcrumbRow.removeAllViews()
        val id = selectedId
        if (id == null) {
            breadcrumbRow.addView(
                label("No element selected", 12f, R.color.text_secondary)
                    .apply { setPadding(dp(4), dp(6), dp(4), dp(6)) }
            )
            return
        }
        val chain = DevToolsJs.breadcrumb(treeNodes, id)
        chain.forEachIndexed { index, node ->
            if (index > 0) {
                breadcrumbRow.addView(
                    label("›", 12f, R.color.text_secondary)
                        .apply { setPadding(dp(2), dp(6), dp(2), dp(6)) }
                )
            }
            val chipText = node.tag +
                if (node.idAttr.isNotEmpty()) "#" + node.idAttr else ""
            breadcrumbRow.addView(label(
                chipText, 12f,
                if (node.id == id) R.color.accent_green else R.color.accent_blue,
                monospace = true
            ).apply {
                setPadding(dp(6), dp(6), dp(6), dp(6))
                isClickable = true
                setOnClickListener { selectElement(node.id, openDetail = false) }
            })
        }
    }

    private fun showTreePage() {
        detailVisible = false
        elementsDetailPage.visibility = GONE
        elementsTreePage.visibility = VISIBLE
    }

    private fun openDetail(id: Int) {
        detailVisible = true
        elementsTreePage.visibility = GONE
        elementsDetailPage.visibility = VISIBLE
        detailContent.removeAllViews()
        detailContent.addView(emptyLabel("Loading element…"))
        eval(DevToolsJs.elementDetailScript(id)) { payload ->
            val loaded = DevToolsJs.parseDetail(payload)
            if (loaded == null) {
                detailContent.removeAllViews()
                detailContent.addView(emptyLabel(DevToolsJs.errorOf(payload)))
                return@eval
            }
            detail = loaded
            renderDetail(loaded)
        }
    }

    private fun reloadDetail() {
        val id = detail?.id ?: selectedId ?: return
        eval(DevToolsJs.elementDetailScript(id)) { payload ->
            val loaded = DevToolsJs.parseDetail(payload)
            if (loaded != null) {
                detail = loaded
                if (detailVisible) renderDetail(loaded)
            }
        }
    }

    private fun renderDetail(d: ElementDetail) {
        detailContent.removeAllViews()

        detailContent.addView(label(
            DevToolsJs.detailTitle(d), 15f, R.color.accent_blue,
            bold = true, monospace = true
        ).apply { setPadding(dp(12), dp(12), dp(12), dp(2)) })
        detailContent.addView(label(
            "${d.rectWidth} × ${d.rectHeight} at (${d.rectX}, ${d.rectY}) · " +
                "${d.childCount} child elements" + if (d.hidden) " · hidden" else "",
            12f, R.color.text_secondary
        ).apply { setPadding(dp(12), 0, dp(12), dp(2)) })
        detailContent.addView(label(d.selector, 11.5f, R.color.text_secondary, monospace = true)
            .apply {
                setPadding(dp(12), 0, dp(12), dp(8))
                setTextIsSelectable(true)
            })

        // Action grid
        detailContent.addView(actionRow(
            smallButton("Edit HTML") { editHtml(d) },
            smallButton("Edit Text") { editText(d) },
            smallButton(if (d.hidden) "Show" else "Hide") { toggleHidden(d) }
        ))
        detailContent.addView(actionRow(
            smallButton("Copy HTML") { copyToClipboard("HTML", d.outerHtml) },
            smallButton("Copy Selector") { copyToClipboard("Selector", d.selector) },
            smallButton("Scroll To") {
                eval(DevToolsJs.scrollIntoViewScript(d.id)) { payload ->
                    if (!DevToolsJs.isOk(payload)) toast(DevToolsJs.errorOf(payload))
                }
            }
        ))
        detailContent.addView(actionRow(
            smallButton("Refresh") { reloadDetail() },
            smallButton("Delete", R.color.accent_red) { confirmDelete(d) },
            View(context)
        ))

        // Attributes
        detailContent.addView(sectionHeader("ATTRIBUTES"))
        if (d.attributes.isEmpty()) {
            detailContent.addView(noteLabel("No attributes."))
        }
        for (attr in d.attributes) {
            detailContent.addView(listRow(
                title = attr.name,
                subtitle = attr.value,
                titleColor = R.color.accent_orange,
                monospaceTitle = true,
                trailing = iconButton(R.drawable.ic_close, "Remove attribute ${attr.name}") {
                    mutate(DevToolsJs.removeAttributeScript(d.id, attr.name))
                }
            ) { editAttribute(d, attr.name, attr.value) })
            detailContent.addView(divider())
        }
        detailContent.addView(addButtonRow("Add attribute") { editAttribute(d, "", "") })

        // Inline styles
        detailContent.addView(sectionHeader("INLINE STYLE (element.style)"))
        if (d.inlineStyle.isEmpty()) {
            detailContent.addView(noteLabel("No inline style properties."))
        }
        for (prop in d.inlineStyle) {
            detailContent.addView(listRow(
                title = prop.name,
                subtitle = prop.value +
                    if (prop.priority.isNotEmpty()) " !" + prop.priority else "",
                titleColor = R.color.accent_cyan,
                monospaceTitle = true,
                trailing = iconButton(R.drawable.ic_close, "Remove style ${prop.name}") {
                    mutate(DevToolsJs.removeStyleScript(d.id, prop.name))
                }
            ) { editStyle(d, prop.name, prop.value) })
            detailContent.addView(divider())
        }
        detailContent.addView(addButtonRow("Add style property") { editStyle(d, "", "") })

        // Computed styles (tap = set as inline override)
        detailContent.addView(sectionHeader("COMPUTED STYLE — tap to override inline"))
        for (prop in d.computedStyle) {
            detailContent.addView(listRow(
                title = prop.name,
                subtitle = prop.value,
                titleColor = R.color.text_secondary,
                monospaceTitle = true
            ) { editStyle(d, prop.name, prop.value) })
            detailContent.addView(divider())
        }
        detailContent.addView(noteLabel(
            "Edits apply to the live page immediately and last until reload. " +
                "They do not change the site's files."
        ))
    }

    private fun actionRow(vararg views: View): LinearLayout =
        LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(dp(12), dp(4), dp(6), dp(4))
            for (view in views) {
                view.layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(6) }
                addView(view)
            }
        }

    private fun addButtonRow(text: String, onClick: () -> Unit): LinearLayout =
        LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
            addView(smallButton("+ $text", R.color.accent_green, onClick))
        }

    /** Runs a DOM mutation, then refreshes tree + detail from the live page. */
    private fun mutate(script: String, after: (() -> Unit)? = null) {
        eval(script) { payload ->
            if (!DevToolsJs.isOk(payload)) {
                toast(DevToolsJs.errorOf(payload))
                return@eval
            }
            refreshTree {
                reloadDetail()
                after?.invoke()
            }
        }
    }

    private fun editHtml(d: ElementDetail) {
        if (d.outerHtmlTruncated) {
            CustomDialog.Builder(context)
                .setIcon(R.drawable.ic_code, color(R.color.accent_yellow))
                .setTitle("Element HTML is too large")
                .setMessage(
                    "This element's HTML is larger than " +
                        "${DevToolsJs.MAX_OUTER_HTML_CHARS / 1000} KB, so it cannot be " +
                        "edited safely here without losing the rest. Edit a smaller " +
                        "child element instead."
                )
                .setPositiveButton("OK")
                .show()
            return
        }
        val input = codeInput(d.outerHtml, "<div>…</div>", heightDp = 240)
        CustomDialog.Builder(context)
            .setIcon(R.drawable.ic_code, color(R.color.accent_green))
            .setTitle("Edit HTML — ${d.tag}")
            .setMessage("Replaces this element in the live page.")
            .setView(input)
            .setNeutralButton("Cancel")
            .setPositiveButtonWithResult("Apply") {
                val html = input.text.toString().trim()
                if (html.isEmpty()) {
                    toast("HTML cannot be empty — use Delete to remove the element")
                    false
                } else {
                    val parentId = treeNodes.firstOrNull { it.id == d.id }?.parentId
                    mutate(DevToolsJs.setOuterHtmlScript(d.id, html)) {
                        // The old node is gone; select its parent instead.
                        selectedId = parentId?.takeIf { it > 0 }
                        detail = null
                        showTreePage()
                        treeAdapter.notifyDataSetChanged()
                        updateBreadcrumb()
                    }
                    true
                }
            }
            .show()
    }

    private fun editText(d: ElementDetail) {
        val input = codeInput(d.text, "Text content", heightDp = 160)
        CustomDialog.Builder(context)
            .setIcon(R.drawable.ic_edit, color(R.color.accent_green))
            .setTitle("Edit Text — ${d.tag}")
            .setMessage(
                if (d.childCount > 0) {
                    "Warning: this element has ${d.childCount} child elements. " +
                        "Setting its text removes them."
                } else {
                    "Sets the element's text in the live page."
                }
            )
            .setView(input)
            .setNeutralButton("Cancel")
            .setPositiveButton("Apply") {
                mutate(DevToolsJs.setTextScript(d.id, input.text.toString()))
            }
            .show()
    }

    private fun editAttribute(d: ElementDetail, name: String, value: String) {
        val (container, nameInput, valueInput) = twoFieldInput(
            "Attribute name (e.g. class)", name,
            "Value", value, secondMultiline = true
        )
        CustomDialog.Builder(context)
            .setIcon(R.drawable.ic_code, color(R.color.accent_green))
            .setTitle(if (name.isEmpty()) "Add Attribute" else "Edit Attribute")
            .setView(container)
            .setNeutralButton("Cancel")
            .setPositiveButtonWithResult("Apply") {
                val attrName = nameInput.text.toString().trim()
                if (!DevToolsJs.isValidAttributeName(attrName)) {
                    toast("Invalid attribute name")
                    false
                } else {
                    mutate(
                        DevToolsJs.setAttributeScript(
                            d.id, attrName, valueInput.text.toString()
                        )
                    )
                    true
                }
            }
            .show()
    }

    private fun editStyle(d: ElementDetail, name: String, value: String) {
        val (container, nameInput, valueInput) = twoFieldInput(
            "Property (e.g. color, font-size, --accent)", name,
            "Value (e.g. red, 20px)", value
        )
        CustomDialog.Builder(context)
            .setIcon(R.drawable.ic_code, color(R.color.accent_cyan))
            .setTitle(if (name.isEmpty()) "Add Style Property" else "Edit Style")
            .setMessage("Applied as inline style on the live element.")
            .setView(container)
            .setNeutralButton("Cancel")
            .setPositiveButtonWithResult("Apply") {
                val property = nameInput.text.toString().trim().lowercase()
                val rawValue = valueInput.text.toString().trim()
                val important = rawValue.endsWith("!important", ignoreCase = true)
                val cleanValue = if (important) {
                    rawValue.dropLast("!important".length).trim()
                } else rawValue
                when {
                    !DevToolsJs.isValidStyleProperty(property) -> {
                        toast("Invalid CSS property name")
                        false
                    }
                    cleanValue.isEmpty() -> {
                        toast("Value cannot be empty — use ✕ to remove the property")
                        false
                    }
                    else -> {
                        eval(
                            DevToolsJs.setStyleScript(
                                d.id, property, cleanValue,
                                if (important) "important" else ""
                            )
                        ) { payload ->
                            if (!DevToolsJs.isOk(payload)) {
                                toast(DevToolsJs.errorOf(payload))
                                return@eval
                            }
                            val applied = payload?.get("applied") as? String ?: ""
                            if (applied.isEmpty()) {
                                toast("The browser rejected that value for $property")
                            }
                            refreshTree { reloadDetail() }
                        }
                        true
                    }
                }
            }
            .show()
    }

    private fun toggleHidden(d: ElementDetail) {
        mutate(DevToolsJs.setHiddenScript(d.id, hidden = !d.hidden))
    }

    private fun confirmDelete(d: ElementDetail) {
        CustomDialog.Builder(context)
            .setIcon(R.drawable.ic_trash, color(R.color.accent_red))
            .setTitle("Delete Element")
            .setMessage(
                "Remove <${d.tag}> and everything inside it from the live page? " +
                    "Reloading the page brings it back."
            )
            .setNeutralButton("Cancel")
            .setPositiveButton("Delete", destructive = true) {
                mutate(DevToolsJs.deleteElementScript(d.id)) {
                    selectedId = null
                    detail = null
                    showTreePage()
                    treeAdapter.notifyDataSetChanged()
                    updateBreadcrumb()
                }
            }
            .show()
    }

    // ------------------------------------------------------------------
    // Element picker (tap on the page itself)
    // ------------------------------------------------------------------

    private fun togglePick() {
        if (picking) stopPicking(restoreHeight = true) else startPicking()
    }

    private fun startPicking() {
        if (host.devToolsWebView() == null) {
            toast("No page is open")
            return
        }
        if (currentTab != Tab.ELEMENTS) showTab(Tab.ELEMENTS)
        showTreePage()
        eval(DevToolsJs.pickStartScript()) { payload ->
            if (!DevToolsJs.isOk(payload)) {
                toast(DevToolsJs.errorOf(payload))
                return@eval
            }
            picking = true
            styleTabChips()
            // Shrink the panel so most of the page is tappable.
            heightBeforePick = height
            layoutParams = layoutParams.apply {
                height = (resources.displayMetrics.heightPixels * 0.30f).toInt()
            }
            toast("Tap an element on the page")
            schedulePickPoll()
        }
    }

    private fun schedulePickPoll() {
        pickPoll?.let { handler.removeCallbacks(it) }
        lateinit var poll: Runnable
        poll = Runnable {
            if (!picking) return@Runnable
            eval(DevToolsJs.pickPollScript()) { payload ->
                if (!picking) return@eval
                val pickedId = (payload?.get("pickedId") as? Number)?.toInt() ?: 0
                if (pickedId > 0) {
                    stopPicking(restoreHeight = true)
                    refreshTree {
                        // Expand ancestors so the picked node is visible.
                        val chain = DevToolsJs.breadcrumb(treeNodes, pickedId)
                        chain.forEach { collapsedIds.remove(it.id) }
                        selectElement(pickedId, openDetail = true)
                    }
                } else {
                    handler.postDelayed(poll, 250)
                }
            }
        }
        pickPoll = poll
        handler.postDelayed(poll, 250)
    }

    private fun stopPicking(restoreHeight: Boolean) {
        if (!picking) return
        picking = false
        pickPoll?.let { handler.removeCallbacks(it) }
        pickPoll = null
        styleTabChips()
        eval(DevToolsJs.pickStopScript()) { }
        if (restoreHeight && heightBeforePick > 0) {
            layoutParams = layoutParams.apply { height = heightBeforePick }
            heightBeforePick = 0
        }
    }

    // ------------------------------------------------------------------
    // Console tab
    // ------------------------------------------------------------------

    private fun buildConsoleTab(): View {
        val root = LinearLayout(context).apply { orientation = VERTICAL }
        val toolbar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
        }
        toolbar.addView(label(
            "Page console + JavaScript runner", 12f, R.color.text_secondary
        ).apply { layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f) })
        toolbar.addView(smallButton("Clear") {
            host.clearConsoleEntries()
            syntheticConsoleRows.clear()
            consoleRows.clear()
            consoleAdapter.notifyDataSetChanged()
        })
        root.addView(toolbar)

        consoleAdapter = SimpleAdapter(
            items = { consoleRows },
            create = { createConsoleRow() },
            bind = { view, entry, _ -> bindConsoleRow(view, entry) }
        )
        consoleList = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = consoleAdapter
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(consoleList)
        root.addView(divider())

        val inputRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(dp(10), dp(8), dp(10), dp(10))
            setBackgroundColor(color(R.color.toolbar_bg))
        }
        consoleInput = EditText(context).apply {
            hint = "JavaScript…  (\$0 = selected element)"
            background = ContextCompat.getDrawable(context, R.drawable.bg_dialog_input)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextColor(color(R.color.text_primary))
            setHintTextColor(color(R.color.text_hint))
            textSize = 13f
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 1
            maxLines = 4
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(6) }
        }
        inputRow.addView(consoleInput)
        inputRow.addView(smallButton("↑") { stepConsoleHistory(-1) })
        inputRow.addView(smallButton("↓") { stepConsoleHistory(1) })
        inputRow.addView(smallButton("Run", R.color.accent_green) {
            runConsoleCode(consoleInput.text.toString())
        })
        root.addView(inputRow)
        return root
    }

    private fun createConsoleRow(): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        row.addView(label("", 11f, bold = true, monospace = true).apply { // level (0)
            layoutParams = LayoutParams(dp(52), LayoutParams.WRAP_CONTENT)
        })
        row.addView(label("", 12.5f, monospace = true).apply { // message (1)
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            setTextIsSelectable(true)
        })
        return row
    }

    private fun bindConsoleRow(view: View, entry: ConsoleEntry) {
        val row = view as LinearLayout
        val level = row.getChildAt(0) as TextView
        val message = row.getChildAt(1) as TextView
        val (levelText, levelColor) = when (entry.level.uppercase()) {
            "ERROR" -> "error" to R.color.accent_red
            "WARNING", "WARN" -> "warn" to R.color.accent_yellow
            "INPUT" -> "›" to R.color.accent_green
            "RESULT" -> "‹" to R.color.accent_blue
            "DEBUG" -> "debug" to R.color.text_secondary
            else -> "log" to R.color.text_secondary
        }
        level.text = levelText
        level.setTextColor(color(levelColor))
        val source = if (entry.source.isNotEmpty() && entry.level.uppercase() !in
            setOf("INPUT", "RESULT")
        ) {
            "\n" + DevToolsJs.maskSensitiveUrl(entry.source) +
                if (entry.line > 0) ":" + entry.line else ""
        } else ""
        message.text = entry.message + source
        message.setTextColor(
            color(
                when (entry.level.uppercase()) {
                    "ERROR" -> R.color.accent_red
                    "WARNING", "WARN" -> R.color.accent_yellow
                    "INPUT" -> R.color.accent_green
                    else -> R.color.text_primary
                }
            )
        )
    }

    /** Page logs (host) merged with runner input/result rows, by time. */
    private fun rebuildConsoleRows() {
        consoleRows.clear()
        consoleRows.addAll(host.consoleEntries())
        consoleRows.addAll(syntheticConsoleRows)
        consoleRows.sortBy { it.timeMs }
    }

    private fun scrollConsoleToBottom() {
        if (::consoleList.isInitialized && consoleRows.isNotEmpty()) {
            consoleList.post { consoleList.scrollToPosition(consoleRows.size - 1) }
        }
    }

    private fun stepConsoleHistory(direction: Int) {
        if (consoleHistory.isEmpty()) return
        consoleHistoryIndex = when {
            consoleHistoryIndex < 0 && direction < 0 -> consoleHistory.size - 1
            else -> (consoleHistoryIndex + direction)
                .coerceIn(0, consoleHistory.size - 1)
        }
        consoleInput.setText(consoleHistory[consoleHistoryIndex])
        consoleInput.setSelection(consoleInput.text.length)
    }

    /** Runs code from the console input or a snippet; output lands here. */
    private fun runConsoleCode(code: String, echoLabel: String? = null) {
        val trimmed = code.trim()
        if (trimmed.isEmpty()) return
        if (currentTab != Tab.CONSOLE) showTab(Tab.CONSOLE)
        val inputEntry = ConsoleEntry(
                level = "INPUT",
                message = echoLabel ?: trimmed,
                source = "",
                line = 0,
                timeMs = System.currentTimeMillis()
            )
        syntheticConsoleRows.add(inputEntry)
        consoleRows.add(inputEntry)
        if (echoLabel == null) {
            consoleHistory.add(trimmed)
            consoleHistoryIndex = -1
            consoleInput.text.clear()
        }
        consoleAdapter.notifyDataSetChanged()
        scrollConsoleToBottom()
        eval(DevToolsJs.consoleEvalScript(trimmed, selectedId)) { payload ->
            val entry = if (DevToolsJs.isOk(payload)) {
                ConsoleEntry(
                    level = "RESULT",
                    message = payload?.get("text") as? String ?: "undefined",
                    source = "",
                    line = 0,
                    timeMs = System.currentTimeMillis()
                )
            } else {
                ConsoleEntry(
                    level = "ERROR",
                    message = DevToolsJs.errorOf(payload),
                    source = "",
                    line = 0,
                    timeMs = System.currentTimeMillis()
                )
            }
            syntheticConsoleRows.add(entry)
            consoleRows.add(entry)
            consoleAdapter.notifyDataSetChanged()
            scrollConsoleToBottom()
        }
    }

    // ------------------------------------------------------------------
    // Network tab
    // ------------------------------------------------------------------

    private fun buildNetworkTab(): View {
        val root = LinearLayout(context).apply { orientation = VERTICAL }
        val toolbar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
        }
        networkStatus = label("Loading…", 12f, R.color.text_secondary).apply {
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        toolbar.addView(networkStatus)
        toolbar.addView(smallButton("Clear") {
            host.clearNetworkRequests()
            eval(DevToolsJs.clearPerformanceScript()) { refreshNetwork() }
        })
        root.addView(toolbar)

        networkAdapter = SimpleAdapter(
            items = { networkRows },
            create = { createNetworkRow() },
            bind = { view, row, _ -> bindNetworkRow(view, row) }
        )
        root.addView(RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = networkAdapter
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
        })
        root.addView(noteLabel(
            "Requests are observed as the page loads. Status, size and time come " +
                "from the browser's resource timing when it exposes them; \"—\" means " +
                "WebView did not report that fact. Response bodies/headers are not " +
                "available for pass-through loads in WebView. Token-like URL values " +
                "are masked."
        ))
        return root
    }

    private fun createNetworkRow(): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(12), dp(7))
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        row.addView(label("—", 12f, bold = true, monospace = true).apply { // status (0)
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(dp(40), LayoutParams.WRAP_CONTENT)
                .apply { marginEnd = dp(8) }
        })
        val texts = LinearLayout(context).apply { // (1)
            orientation = VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(label("", 12.5f, monospace = true).apply {
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        })
        texts.addView(label("", 11f, R.color.text_secondary).apply {
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        row.addView(texts)
        row.addView(label("", 11f, R.color.text_secondary, monospace = true).apply { // (2)
            gravity = Gravity.END
        })
        return row
    }

    private fun bindNetworkRow(view: View, row: NetworkRow) {
        val container = view as LinearLayout
        val status = container.getChildAt(0) as TextView
        status.text = row.status?.toString() ?: "—"
        status.setTextColor(color(
            when {
                row.error != null -> R.color.accent_red
                row.status == null -> R.color.text_secondary
                row.status in 200..299 -> R.color.accent_green
                row.status in 300..399 -> R.color.accent_blue
                else -> R.color.accent_red
            }
        ))
        val texts = container.getChildAt(1) as LinearLayout
        (texts.getChildAt(0) as TextView).text =
            DevToolsJs.urlFileName(DevToolsJs.maskSensitiveUrl(row.url))
        (texts.getChildAt(1) as TextView).text = buildString {
            append(row.method)
            if (row.type.isNotEmpty()) append(" · ").append(row.type)
            if (row.mainFrame) append(" · document")
            if (row.error != null) append(" · ").append(row.error)
        }
        (container.getChildAt(2) as TextView).text =
            DevToolsJs.formatBytes(row.sizeBytes) + "\n" +
                DevToolsJs.formatDurationMs(row.durationMs)
        container.setOnClickListener { showNetworkDetail(row) }
    }

    private fun refreshNetwork() {
        if (!::networkAdapter.isInitialized) return
        val intercepted = host.networkRequests()
        eval(DevToolsJs.performanceResourcesScript()) { payload ->
            val performance = DevToolsJs.parsePerformance(payload)
            networkRows = DevToolsJs.mergeNetwork(intercepted, performance)
            val totalSize = networkRows.sumOf { it.sizeBytes }
            networkStatus.text = "${networkRows.size} requests · " +
                DevToolsJs.formatBytes(totalSize) + " transferred (reported)"
            networkAdapter.notifyDataSetChanged()
        }
    }

    private fun showNetworkDetail(row: NetworkRow) {
        val maskedUrl = DevToolsJs.maskSensitiveUrl(row.url)
        val body = buildString {
            append("URL\n").append(maskedUrl).append("\n\n")
            append("Method: ").append(row.method).append('\n')
            append("Type: ").append(row.type.ifEmpty { "—" }).append('\n')
            append("Status: ").append(row.status?.toString() ?: "not reported").append('\n')
            append("Size: ").append(DevToolsJs.formatBytes(row.sizeBytes)).append('\n')
            append("Time: ").append(DevToolsJs.formatDurationMs(row.durationMs)).append('\n')
            if (row.protocol.isNotEmpty()) {
                append("Protocol: ").append(row.protocol).append('\n')
            }
            if (row.error != null) append("Error: ").append(row.error).append('\n')
        }
        CustomDialog.Builder(context)
            .setIcon(R.drawable.ic_globe, color(R.color.accent_blue))
            .setTitle(DevToolsJs.urlFileName(maskedUrl))
            .setMessage(body)
            .setNeutralButton("Close")
            .setPositiveButton("Copy URL") { copyToClipboard("URL", maskedUrl) }
            .show()
    }

    // ------------------------------------------------------------------
    // Resources tab: storage, cookies, caches, IndexedDB
    // ------------------------------------------------------------------

    private fun buildResourcesTab(): View {
        resourcesContent = LinearLayout(context).apply { orientation = VERTICAL }
        return ScrollView(context).apply { addView(resourcesContent) }
    }

    private fun refreshResources() {
        if (!::resourcesContent.isInitialized) return
        resourcesContent.removeAllViews()
        resourcesContent.addView(emptyLabel("Loading storage…"))
        eval(DevToolsJs.storageListScript()) { payload ->
            resourcesContent.removeAllViews()
            if (!DevToolsJs.isOk(payload)) {
                resourcesContent.addView(emptyLabel(DevToolsJs.errorOf(payload)))
                return@eval
            }
            val origin = payload?.get("origin") as? String ?: ""
            if (origin.isNotEmpty()) {
                resourcesContent.addView(noteLabel("Origin: $origin"))
            }
            renderStorageSection(
                DevToolsJs.StorageArea.LOCAL,
                DevToolsJs.parseStorageItems(payload?.get("local"))
            )
            renderStorageSection(
                DevToolsJs.StorageArea.SESSION,
                DevToolsJs.parseStorageItems(payload?.get("session"))
            )
            renderCookieSection(DevToolsJs.parseStorageItems(payload?.get("cookies")))
            renderCacheSection()
            renderIndexedDbSection()
        }
    }

    private fun renderStorageSection(
        area: DevToolsJs.StorageArea,
        items: List<StorageItem>
    ) {
        resourcesContent.addView(sectionHeader(area.label.uppercase()))
        if (items.isEmpty()) {
            resourcesContent.addView(noteLabel("Empty."))
        }
        for (item in items) {
            resourcesContent.addView(listRow(
                title = item.key,
                subtitle = item.valuePreview +
                    "  (${item.valueLength} chars)",
                titleColor = R.color.accent_orange,
                monospaceTitle = true,
                trailing = iconButton(R.drawable.ic_close, "Delete ${item.key}") {
                    confirmRemoveStorage(area, item.key)
                }
            ) { editStorageValue(area, item.key) })
            resourcesContent.addView(divider())
        }
        resourcesContent.addView(addButtonRow("Add to ${area.label}") {
            addStorageValue(area)
        })
    }

    private fun editStorageValue(area: DevToolsJs.StorageArea, key: String) {
        eval(DevToolsJs.storageGetScript(area, key)) { payload ->
            if (!DevToolsJs.isOk(payload)) {
                toast(DevToolsJs.errorOf(payload))
                return@eval
            }
            val value = payload?.get("value") as? String ?: ""
            val input = codeInput(value, "Value", heightDp = 180)
            CustomDialog.Builder(context)
                .setIcon(R.drawable.ic_library, color(R.color.accent_green))
                .setTitle(key)
                .setMessage("${area.label} value. Saving writes to the page's storage.")
                .setView(input)
                .setNeutralButton("Cancel")
                .setNegativeButton("Delete", destructive = true) {
                    eval(DevToolsJs.storageRemoveScript(area, key)) { refreshResources() }
                }
                .setPositiveButton("Save") {
                    eval(
                        DevToolsJs.storageSetScript(area, key, input.text.toString())
                    ) { result ->
                        if (!DevToolsJs.isOk(result)) toast(DevToolsJs.errorOf(result))
                        refreshResources()
                    }
                }
                .show()
        }
    }

    private fun addStorageValue(area: DevToolsJs.StorageArea) {
        val (container, keyInput, valueInput) = twoFieldInput(
            "Key", "", "Value", "", secondMultiline = true
        )
        CustomDialog.Builder(context)
            .setIcon(R.drawable.ic_library, color(R.color.accent_green))
            .setTitle("Add to ${area.label}")
            .setView(container)
            .setNeutralButton("Cancel")
            .setPositiveButtonWithResult("Save") {
                val key = keyInput.text.toString().trim()
                if (key.isEmpty()) {
                    toast("Key cannot be empty")
                    false
                } else {
                    eval(
                        DevToolsJs.storageSetScript(
                            area, key, valueInput.text.toString()
                        )
                    ) { result ->
                        if (!DevToolsJs.isOk(result)) toast(DevToolsJs.errorOf(result))
                        refreshResources()
                    }
                    true
                }
            }
            .show()
    }

    private fun confirmRemoveStorage(area: DevToolsJs.StorageArea, key: String) {
        CustomDialog.Builder(context)
            .setIcon(R.drawable.ic_trash, color(R.color.accent_red))
            .setTitle("Delete Storage Item")
            .setMessage("Remove \"$key\" from ${area.label}?")
            .setNeutralButton("Cancel")
            .setPositiveButton("Delete", destructive = true) {
                eval(DevToolsJs.storageRemoveScript(area, key)) { refreshResources() }
            }
            .show()
    }

    private fun renderCookieSection(items: List<StorageItem>) {
        resourcesContent.addView(sectionHeader("COOKIES (visible to JavaScript)"))
        resourcesContent.addView(noteLabel(
            "HttpOnly cookies are never exposed to page JavaScript, so they " +
                "cannot be listed or edited here. Values are only shown when " +
                "you open a cookie."
        ))
        if (items.isEmpty()) {
            resourcesContent.addView(noteLabel("No JavaScript-visible cookies."))
        }
        for (item in items) {
            resourcesContent.addView(listRow(
                title = item.key,
                subtitle = "${item.valueLength} chars — tap to view/edit",
                titleColor = R.color.accent_orange,
                monospaceTitle = true,
                trailing = iconButton(R.drawable.ic_close, "Delete cookie ${item.key}") {
                    eval(DevToolsJs.cookieDeleteScript(item.key)) { refreshResources() }
                }
            ) { editCookie(item.key) })
            resourcesContent.addView(divider())
        }
        resourcesContent.addView(addButtonRow("Add cookie") { editCookie("") })
    }

    private fun editCookie(name: String) {
        if (name.isEmpty()) {
            showCookieDialog("", "")
            return
        }
        eval(DevToolsJs.cookieGetScript(name)) { payload ->
            val value = payload?.get("value") as? String ?: ""
            showCookieDialog(name, value)
        }
    }

    private fun showCookieDialog(name: String, value: String) {
        val (container, nameInput, valueInput) = twoFieldInput(
            "Cookie name", name, "Value", value, secondMultiline = true
        )
        CustomDialog.Builder(context)
            .setIcon(R.drawable.ic_library, color(R.color.accent_green))
            .setTitle(if (name.isEmpty()) "Add Cookie" else "Edit Cookie")
            .setMessage("Saved for path=/ on this origin.")
            .setView(container)
            .setNeutralButton("Cancel")
            .setPositiveButtonWithResult("Save") {
                val cookieName = nameInput.text.toString().trim()
                if (!DevToolsJs.isValidCookieName(cookieName)) {
                    toast("Invalid cookie name")
                    false
                } else {
                    eval(
                        DevToolsJs.cookieSetScript(
                            cookieName, valueInput.text.toString()
                        )
                    ) { refreshResources() }
                    true
                }
            }
            .show()
    }

    private fun renderCacheSection() {
        val container = LinearLayout(context).apply { orientation = VERTICAL }
        container.addView(sectionHeader("CACHE STORAGE"))
        container.addView(noteLabel("Loading…"))
        resourcesContent.addView(container)
        evalAsync({ token -> DevToolsJs.cacheListAsyncScript(token) }) { payload ->
            container.removeAllViews()
            container.addView(sectionHeader("CACHE STORAGE"))
            when {
                payload?.get("supported") == false ->
                    container.addView(noteLabel(
                        "Not available on this page (needs a secure context)."
                    ))
                !DevToolsJs.isOk(payload) ->
                    container.addView(noteLabel(DevToolsJs.errorOf(payload)))
                else -> {
                    @Suppress("UNCHECKED_CAST")
                    val names = ((payload?.get("value") as? Map<*, *>)
                        ?.get("names") as? List<*>)?.mapNotNull { it as? String }
                        ?: emptyList()
                    if (names.isEmpty()) container.addView(noteLabel("No caches."))
                    for (name in names) {
                        container.addView(listRow(
                            title = name,
                            monospaceTitle = true,
                            trailing = iconButton(
                                R.drawable.ic_trash, "Delete cache $name"
                            ) { confirmDeleteCache(name) }
                        ))
                        container.addView(divider())
                    }
                }
            }
        }
    }

    private fun confirmDeleteCache(name: String) {
        CustomDialog.Builder(context)
            .setIcon(R.drawable.ic_trash, color(R.color.accent_red))
            .setTitle("Delete Cache")
            .setMessage("Delete the \"$name\" cache storage for this origin?")
            .setNeutralButton("Cancel")
            .setPositiveButton("Delete", destructive = true) {
                evalAsync({ token -> DevToolsJs.cacheDeleteAsyncScript(token, name) }) {
                    refreshResources()
                }
            }
            .show()
    }

    private fun renderIndexedDbSection() {
        val container = LinearLayout(context).apply { orientation = VERTICAL }
        container.addView(sectionHeader("INDEXEDDB"))
        container.addView(noteLabel("Loading…"))
        resourcesContent.addView(container)
        evalAsync({ token -> DevToolsJs.indexedDbListAsyncScript(token) }) { payload ->
            container.removeAllViews()
            container.addView(sectionHeader("INDEXEDDB"))
            when {
                payload?.get("supported") == false ->
                    container.addView(noteLabel(
                        "Database listing is not supported by this WebView."
                    ))
                !DevToolsJs.isOk(payload) ->
                    container.addView(noteLabel(DevToolsJs.errorOf(payload)))
                else -> {
                    @Suppress("UNCHECKED_CAST")
                    val names = ((payload?.get("value") as? Map<*, *>)
                        ?.get("names") as? List<*>)?.mapNotNull { it as? String }
                        ?: emptyList()
                    if (names.isEmpty()) {
                        container.addView(noteLabel("No databases."))
                    }
                    for (name in names) {
                        container.addView(listRow(title = name, monospaceTitle = true))
                        container.addView(divider())
                    }
                    container.addView(noteLabel(
                        "Names only — inspecting records needs page code " +
                            "(use the Console), deleting a database is not offered."
                    ))
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Sources tab
    // ------------------------------------------------------------------

    private fun buildSourcesTab(): View {
        val root = FrameLayout(context)
        sourcesListPage = LinearLayout(context).apply { orientation = VERTICAL }
        sourcesListContent = LinearLayout(context).apply { orientation = VERTICAL }
        sourcesListPage.addView(ScrollView(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
            addView(sourcesListContent)
        })
        sourcesListPage.addView(noteLabel(
            "View-only: WebView exposes no debugger protocol to apps, so " +
                "breakpoints and stepping are not possible here. Page HTML is " +
                "the live serialized DOM (after scripts ran), not the original file."
        ))
        root.addView(sourcesListPage)

        sourcesViewerPage = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = GONE
        }
        val viewerBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(12), dp(4))
            setBackgroundColor(color(R.color.toolbar_bg))
        }
        viewerBar.addView(iconButton(R.drawable.ic_arrow_back, "Back to sources") {
            sourcesViewerPage.visibility = GONE
            sourcesListPage.visibility = VISIBLE
        })
        viewerBar.addView(label("Source", 14f, bold = true).apply {
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        })
        sourcesViewerPage.addView(viewerBar)
        sourcesViewerPage.addView(divider())
        sourceViewerContent = LinearLayout(context).apply { orientation = VERTICAL }
        sourcesViewerPage.addView(ScrollView(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
            addView(sourceViewerContent)
        })
        root.addView(sourcesViewerPage)
        return root
    }

    private fun refreshSources() {
        if (!::sourcesListContent.isInitialized) return
        sourcesListContent.removeAllViews()
        sourcesListContent.addView(emptyLabel("Loading sources…"))
        eval(DevToolsJs.sourcesListScript()) { payload ->
            sourcesListContent.removeAllViews()
            if (!DevToolsJs.isOk(payload)) {
                sourcesListContent.addView(emptyLabel(DevToolsJs.errorOf(payload)))
                return@eval
            }
            sourceItems = DevToolsJs.parseSources(payload)
            if (sourceItems.isEmpty()) {
                sourcesListContent.addView(emptyLabel("No sources found on this page."))
                return@eval
            }
            for (item in sourceItems) {
                sourcesListContent.addView(listRow(
                    title = item.label,
                    subtitle = when (item.kind) {
                        "page" -> DevToolsJs.maskSensitiveUrl(item.url)
                        "script" -> "Script · " + DevToolsJs.maskSensitiveUrl(item.url)
                        "style" -> "Stylesheet · " + DevToolsJs.maskSensitiveUrl(item.url)
                        "inline-script" -> "Inline script"
                        "inline-style" -> "Inline style"
                        else -> item.kind
                    },
                    titleColor = when (item.kind) {
                        "page" -> R.color.accent_green
                        "style", "inline-style" -> R.color.accent_cyan
                        else -> R.color.accent_yellow
                    },
                    monospaceTitle = true
                ) { openSource(item) })
                sourcesListContent.addView(divider())
            }
        }
    }

    private fun openSource(item: SourceItem) {
        sourcesListPage.visibility = GONE
        sourcesViewerPage.visibility = VISIBLE
        sourceViewerContent.removeAllViews()
        sourceViewerContent.addView(emptyLabel("Loading ${item.label}…"))
        val show: (Map<String, Any?>?) -> Unit = { payload ->
            renderSource(item, payload)
        }
        when (item.kind) {
            "page" -> eval(DevToolsJs.pageSourceScript(), show)
            "inline-script", "inline-style" ->
                eval(DevToolsJs.inlineSourceScript(item.elementId), show)
            else -> evalAsync(
                { token -> DevToolsJs.sourceFetchAsyncScript(token, item.url) }
            ) { payload ->
                @Suppress("UNCHECKED_CAST")
                val value = payload?.get("value") as? Map<String, Any?>
                if (DevToolsJs.isOk(payload) && value != null) {
                    renderSource(item, value + ("ok" to true))
                } else {
                    renderSource(
                        item,
                        mapOf(
                            "ok" to false,
                            "error" to (DevToolsJs.errorOf(payload) +
                                "\n\nCross-origin files can only be read when the " +
                                "server sends CORS headers; WebView has no other " +
                                "way to expose a subresource body.")
                        )
                    )
                }
            }
        }
    }

    private fun renderSource(item: SourceItem, payload: Map<String, Any?>?) {
        sourceViewerContent.removeAllViews()
        sourceViewerContent.addView(label(
            item.label, 14f, bold = true, monospace = true
        ).apply { setPadding(dp(12), dp(10), dp(12), dp(2)) })
        if (item.url.isNotEmpty()) {
            sourceViewerContent.addView(label(
                DevToolsJs.maskSensitiveUrl(item.url), 11.5f, R.color.text_secondary
            ).apply { setPadding(dp(12), 0, dp(12), dp(4)) })
        }
        if (!DevToolsJs.isOk(payload)) {
            sourceViewerContent.addView(emptyLabel(DevToolsJs.errorOf(payload)))
            return
        }
        val text = payload?.get("text") as? String ?: ""
        val total = (payload?.get("totalLength") as? Number)?.toLong() ?: text.length.toLong()
        val status = (payload?.get("status") as? Number)?.toInt()
        val meta = buildString {
            if (status != null && status > 0) append("HTTP ").append(status).append(" · ")
            append(DevToolsJs.formatBytes(total))
            if (payload?.get("truncated") == true) {
                append(" · showing first ")
                    .append(DevToolsJs.formatBytes(text.length.toLong()))
            }
        }
        sourceViewerContent.addView(label(meta, 12f, R.color.text_secondary)
            .apply { setPadding(dp(12), 0, dp(12), dp(6)) })
        sourceViewerContent.addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(dp(12), 0, dp(12), dp(6))
            addView(smallButton("Copy Source") { copyToClipboard("Source", text) })
        })
        sourceViewerContent.addView(HorizontalScrollView(context).apply {
            addView(label(text, 11.5f, monospace = true).apply {
                setPadding(dp(12), dp(8), dp(12), dp(16))
                setTextIsSelectable(true)
            })
        })
    }

    // ------------------------------------------------------------------
    // Info tab
    // ------------------------------------------------------------------

    private fun buildInfoTab(): View {
        infoContent = LinearLayout(context).apply { orientation = VERTICAL }
        return ScrollView(context).apply { addView(infoContent) }
    }

    private fun refreshInfo() {
        if (!::infoContent.isInitialized) return
        infoContent.removeAllViews()
        infoContent.addView(emptyLabel("Loading page info…"))
        eval(DevToolsJs.infoScript()) { payload ->
            infoContent.removeAllViews()
            if (!DevToolsJs.isOk(payload)) {
                infoContent.addView(emptyLabel(DevToolsJs.errorOf(payload)))
                return@eval
            }
            for ((name, value) in DevToolsJs.parseInfoRows(payload)) {
                val displayValue =
                    if (name == "URL") DevToolsJs.maskSensitiveUrl(value) else value
                infoContent.addView(listRow(
                    title = name,
                    subtitle = displayValue,
                    titleColor = R.color.text_secondary
                ) { copyToClipboard(name, displayValue) })
                infoContent.addView(divider())
            }
            infoContent.addView(noteLabel("Tap a row to copy its value."))
        }
    }

    // ------------------------------------------------------------------
    // Snippets tab (app-private storage, run only on explicit tap)
    // ------------------------------------------------------------------

    private fun buildSnippetsTab(): View {
        val root = LinearLayout(context).apply { orientation = VERTICAL }
        val toolbar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
        }
        toolbar.addView(label(
            "Saved JavaScript, stored only in AnLix", 12f, R.color.text_secondary
        ).apply { layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f) })
        toolbar.addView(smallButton("New Snippet", R.color.accent_green) {
            editSnippet(null)
        })
        root.addView(toolbar)
        snippetsContent = LinearLayout(context).apply { orientation = VERTICAL }
        root.addView(ScrollView(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
            addView(snippetsContent)
        })
        return root
    }

    private fun loadSnippets(): List<Snippet> {
        val prefs = context.getSharedPreferences(SNIPPET_PREFS, Context.MODE_PRIVATE)
        return DevToolsJs.parseSnippets(prefs.getString(SNIPPET_KEY, null))
    }

    private fun saveSnippets() {
        context.getSharedPreferences(SNIPPET_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(SNIPPET_KEY, DevToolsJs.serializeSnippets(snippets))
            .apply()
    }

    private fun renderSnippets() {
        if (!::snippetsContent.isInitialized) return
        snippetsContent.removeAllViews()
        if (snippets.isEmpty()) {
            snippetsContent.addView(emptyLabel(
                "No snippets yet.\nCreate one to run saved JavaScript on the " +
                    "current page with one tap. Snippets never run automatically."
            ))
            return
        }
        val dateFormat = SimpleDateFormat("d MMM yyyy, HH:mm", Locale.US)
        for (snippet in snippets) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(9), dp(8), dp(9))
            }
            val texts = LinearLayout(context).apply {
                orientation = VERTICAL
                layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            }
            texts.addView(label(snippet.name, 13.5f, bold = true).apply {
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            texts.addView(label(
                dateFormat.format(Date(snippet.updatedMs)) +
                    " · " + snippet.code.lineSequence().firstOrNull().orEmpty(),
                11.5f, R.color.text_secondary, monospace = true
            ).apply {
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            row.addView(texts)
            row.addView(smallButton("Run", R.color.accent_green) {
                runConsoleCode(snippet.code, echoLabel = "▶ " + snippet.name)
            })
            row.addView(smallButton("Edit") { editSnippet(snippet) })
            row.addView(iconButton(R.drawable.ic_trash, "Delete snippet ${snippet.name}") {
                confirmDeleteSnippet(snippet)
            })
            snippetsContent.addView(row)
            snippetsContent.addView(divider())
        }
    }

    private fun editSnippet(existing: Snippet?) {
        val nameInput = CustomDialog.createInput(
            context, "Snippet name", existing?.name ?: ""
        )
        val codeInput = codeInput(
            existing?.code ?: "",
            "// JavaScript to run on the current page",
            heightDp = 200
        )
        val container = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(nameInput)
            addView(codeInput.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(200)
                ).apply { topMargin = dp(10) }
            })
        }
        CustomDialog.Builder(context)
            .setIcon(R.drawable.ic_code, color(R.color.accent_green))
            .setTitle(if (existing == null) "New Snippet" else "Edit Snippet")
            .setMessage("Stored only inside AnLix. Runs only when you tap Run.")
            .setView(container)
            .setNeutralButton("Cancel")
            .setPositiveButtonWithResult("Save") {
                val name = nameInput.text.toString().trim()
                val code = codeInput.text.toString()
                when {
                    name.isEmpty() -> {
                        toast("Snippet name cannot be empty")
                        false
                    }
                    code.isBlank() -> {
                        toast("Snippet code cannot be empty")
                        false
                    }
                    code.length > DevToolsJs.MAX_CONSOLE_CODE_CHARS -> {
                        toast("Snippet is too large")
                        false
                    }
                    else -> {
                        val now = System.currentTimeMillis()
                        if (existing == null) {
                            snippets.add(
                                0,
                                Snippet(UUID.randomUUID().toString(), name, code, now)
                            )
                        } else {
                            val index = snippets.indexOfFirst { it.id == existing.id }
                            if (index >= 0) {
                                snippets[index] = existing.copy(
                                    name = name, code = code, updatedMs = now
                                )
                            }
                        }
                        saveSnippets()
                        renderSnippets()
                        true
                    }
                }
            }
            .show()
    }

    private fun confirmDeleteSnippet(snippet: Snippet) {
        CustomDialog.Builder(context)
            .setIcon(R.drawable.ic_trash, color(R.color.accent_red))
            .setTitle("Delete Snippet")
            .setMessage("Delete \"${snippet.name}\"?")
            .setNeutralButton("Cancel")
            .setPositiveButton("Delete", destructive = true) {
                snippets.removeAll { it.id == snippet.id }
                saveSnippets()
                renderSnippets()
            }
            .show()
    }

    companion object {
        private const val SNIPPET_PREFS = "anlix_devtools_snippets"
        private const val SNIPPET_KEY = "snippets_json"
    }
}

/** Minimal RecyclerView adapter driven by lambdas over a live item list. */
private class SimpleAdapter<T>(
    private val items: () -> List<T>,
    private val create: (ViewGroup) -> View,
    private val bind: (View, T, Int) -> Unit
) : RecyclerView.Adapter<SimpleAdapter.Holder>() {

    class Holder(view: View) : RecyclerView.ViewHolder(view)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(create(parent))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val list = items()
        if (position in list.indices) bind(holder.itemView, list[position], position)
    }

    override fun getItemCount(): Int = items().size
}
