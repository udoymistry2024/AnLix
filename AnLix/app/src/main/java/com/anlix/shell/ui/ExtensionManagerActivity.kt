package com.anlix.shell.ui

import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.anlix.shell.R
import com.anlix.shell.ide.extension.ExtensionManager
import com.anlix.shell.ide.extension.ExtensionPermissions
import com.anlix.shell.ide.extension.ExtensionsAdapter
import com.anlix.shell.ide.extension.InstalledExtension
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dedicated full-screen Activity for managing Code IDE extensions.
 * Allows importing, filtering, enabling/disabling, and uninstalling custom tools and extensions.
 */
class ExtensionManagerActivity : AppCompatActivity() {

    private val extensionManager by lazy { ExtensionManager.getInstance(this) }

    private lateinit var rvExtensions: RecyclerView
    private lateinit var layoutEmptyState: View
    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: ImageView
    private lateinit var tvHeaderCount: TextView

    private lateinit var chipAll: MaterialButton
    private lateinit var chipEnabled: MaterialButton
    private lateinit var chipDisabled: MaterialButton

    private lateinit var adapter: ExtensionsAdapter

    private enum class FilterType {
        ALL, ENABLED, DISABLED
    }

    private var currentFilter = FilterType.ALL

    /** Last disk scan result; filtering/searching reuses it instead of rescanning. */
    private var allExtensions: List<InstalledExtension> = emptyList()

    private val importExtensionLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            handleImportExtension(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_extension_manager)

        setupEdgeToEdgeInsets()
        initViews()
        setupListeners()
        loadExtensions()
    }

    private fun setupEdgeToEdgeInsets() {
        val initialPaddingStart = (8 * resources.displayMetrics.density).toInt()
        val initialPaddingEnd = (16 * resources.displayMetrics.density).toInt()

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.toolbar_extension_manager)) { v, insets ->
            val statusBars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.updatePadding(
                top = statusBars.top,
                left = statusBars.left + initialPaddingStart,
                right = statusBars.right + initialPaddingEnd
            )
            insets
        }

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rv_extensions)) { v, insets ->
            val navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.updatePadding(bottom = (24 * resources.displayMetrics.density).toInt() + navBars.bottom)
            insets
        }
    }

    private fun initViews() {
        rvExtensions = findViewById(R.id.rv_extensions)
        layoutEmptyState = findViewById(R.id.layout_empty_state)
        etSearch = findViewById(R.id.et_search_extensions)
        btnClearSearch = findViewById(R.id.btn_clear_search)
        tvHeaderCount = findViewById(R.id.tv_header_count)

        chipAll = findViewById(R.id.chip_filter_all)
        chipEnabled = findViewById(R.id.chip_filter_enabled)
        chipDisabled = findViewById(R.id.chip_filter_disabled)

        rvExtensions.layoutManager = LinearLayoutManager(this)

        adapter = ExtensionsAdapter(
            allExtensions = emptyList(),
            onToggle = { ext, isEnabled ->
                lifecycleScope.launch(Dispatchers.IO) {
                    extensionManager.setExtensionEnabled(ext.id, isEnabled)
                    withContext(Dispatchers.Main) { updateCountsAndFilter() }
                }
            },
            onDelete = { ext ->
                showDeleteConfirmation(ext)
            }
        )
        rvExtensions.adapter = adapter
    }

    private fun setupListeners() {
        findViewById<View>(R.id.btn_back).setOnClickListener {
            finish()
        }

        val importAction = {
            try {
                importExtensionLauncher.launch(arrayOf("*/*", "application/zip", "application/octet-stream"))
            } catch (e: Exception) {
                Toast.makeText(this, "File picker error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<View>(R.id.btn_toolbar_import).setOnClickListener { importAction() }
        findViewById<View>(R.id.btn_empty_import).setOnClickListener { importAction() }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                btnClearSearch.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                applyCurrentFilter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnClearSearch.setOnClickListener {
            etSearch.text.clear()
        }

        chipAll.setOnClickListener {
            currentFilter = FilterType.ALL
            updateFilterChipStyles()
            applyCurrentFilter()
        }

        chipEnabled.setOnClickListener {
            currentFilter = FilterType.ENABLED
            updateFilterChipStyles()
            applyCurrentFilter()
        }

        chipDisabled.setOnClickListener {
            currentFilter = FilterType.DISABLED
            updateFilterChipStyles()
            applyCurrentFilter()
        }
    }

    private fun loadExtensions() {
        updateCountsAndFilter()
    }

    private fun updateCountsAndFilter() {
        // Disk scan off the main thread; UI update back on it.
        lifecycleScope.launch {
            val all = withContext(Dispatchers.IO) { extensionManager.getInstalledExtensions() }
            allExtensions = all
            val enabledCount = all.count { it.isEnabled }
            val disabledCount = all.size - enabledCount

            tvHeaderCount.text = "${all.size} installed, $enabledCount active"

            chipAll.text = "All (${all.size})"
            chipEnabled.text = "Enabled ($enabledCount)"
            chipDisabled.text = "Disabled ($disabledCount)"

            applyCurrentFilter()
        }
    }

    private fun applyCurrentFilter() {
        val all = allExtensions
        val filteredByTab = when (currentFilter) {
            FilterType.ALL -> all
            FilterType.ENABLED -> all.filter { it.isEnabled }
            FilterType.DISABLED -> all.filter { !it.isEnabled }
        }

        val searchQuery = etSearch.text?.toString()?.trim()
        val finalList = if (searchQuery.isNullOrBlank()) {
            filteredByTab
        } else {
            val q = searchQuery.lowercase()
            filteredByTab.filter {
                it.name.lowercase().contains(q) ||
                it.description.lowercase().contains(q) ||
                it.author.lowercase().contains(q) ||
                it.id.lowercase().contains(q)
            }
        }

        adapter.updateList(finalList)
        // Empty state reflects the filtered result, not just "nothing installed".
        if (finalList.isEmpty()) {
            val title = findViewById<android.widget.TextView>(R.id.tv_empty_title)
            val subtitle = findViewById<android.widget.TextView>(R.id.tv_empty_subtitle)
            when {
                all.isEmpty() -> {
                    title.text = "No Extensions Installed"
                    subtitle.text = "Install custom language tools, formatters, and " +
                        "snippets from device storage (.alx or .zip)."
                }
                !searchQuery.isNullOrBlank() -> {
                    title.text = "No matches"
                    subtitle.text = "No extension matches \"$searchQuery\". " +
                        "Try a different search."
                }
                else -> {
                    title.text = "Nothing here"
                    subtitle.text = "No extensions in this filter yet."
                }
            }
        }
        layoutEmptyState.visibility = if (finalList.isEmpty()) View.VISIBLE else View.GONE
        rvExtensions.visibility = if (finalList.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateFilterChipStyles() {
        val activeTextColor = ContextCompat.getColor(this, R.color.ide_accent)
        val defaultTextColor = ContextCompat.getColor(this, R.color.text_secondary)

        fun styleChip(chip: MaterialButton, isActive: Boolean) {
            chip.strokeColor = ContextCompat.getColorStateList(this, if (isActive) R.color.ide_accent else R.color.border_color)
            chip.setTextColor(if (isActive) activeTextColor else defaultTextColor)
        }

        styleChip(chipAll, currentFilter == FilterType.ALL)
        styleChip(chipEnabled, currentFilter == FilterType.ENABLED)
        styleChip(chipDisabled, currentFilter == FilterType.DISABLED)
    }

    private fun handleImportExtension(uri: Uri) {
        // Refuse anything that is not a .alx/.zip package before touching
        // it: a file without the extension must never install and show
        // enabled while silently not working.
        val displayName = queryDisplayName(uri)
        if (!com.anlix.shell.ide.extension.ExtensionValidator
                .isSupportedPackageName(displayName)
        ) {
            showImportError(
                IllegalArgumentException(
                    com.anlix.shell.ide.extension.ExtensionValidator
                        .unsupportedPackageMessage(displayName)
                )
            )
            return
        }
        lifecycleScope.launch {
            // Copy the package once; inspect and install read the same staged
            // bytes so the archive cannot be swapped after the prompt (TOCTOU).
            val staged = withContext(Dispatchers.IO) {
                runCatching { extensionManager.stageExtensionPackage(uri) }
            }.getOrElse { e ->
                showImportError(e)
                return@launch
            }
            val manifest = withContext(Dispatchers.IO) {
                runCatching { extensionManager.inspectExtensionFile(staged) }
            }.getOrElse { e ->
                withContext(Dispatchers.IO) { staged.delete() }
                showImportError(e)
                return@launch
            }

            val replacing = extensionManager.getInstalledExtensions()
                .any { it.id == manifest.id }
            // No silent install: extension scripts run inside the editor
            // page, so even a zero-permission extension can see the open
            // file. Every install gets the trust prompt.

            val message = buildString {
                append(manifest.name)
                append(" v")
                append(manifest.version)
                if (manifest.author.isNotBlank()) {
                    append(" by ")
                    append(manifest.author)
                }
                append("\n\nThis extension provides:\n")
                append(com.anlix.shell.ide.extension.ExtensionValidator
                    .describeContributions(manifest))
                append("\n\nThis extension requests:\n")
                append(ExtensionPermissions.describe(manifest.permissions))
                if (replacing) {
                    append("\n\nThis will REPLACE the installed extension with the same id.")
                }
                append("\n\nNote: extension code runs inside the editor and can see " +
                    "the file you have open. Only install extensions from " +
                    "sources you trust.")
            }

            CustomDialog.Builder(this@ExtensionManagerActivity)
                .setIcon(R.drawable.ic_extension, ContextCompat.getColor(this@ExtensionManagerActivity, R.color.ide_accent))
                .setTitle("Extension Permissions")
                .setMessage(message)
                .setNeutralButton("Cancel")
                .setPositiveButton("Install") { installExtension(staged) }
                .show()
            // If the prompt is cancelled the staged copy stays in cache and is
            // cleaned up by the next stageExtensionPackage() call.
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(
                uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: uri.lastPathSegment
        } catch (e: Exception) {
            uri.lastPathSegment
        }
    }

    private fun installExtension(staged: File) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val installed = extensionManager.importExtensionFromFile(staged)
                withContext(Dispatchers.Main) {
                    updateCountsAndFilter()
                    Toast.makeText(this@ExtensionManagerActivity, "Extension '${installed.name}' installed successfully!", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                showImportError(e)
            } finally {
                try { staged.delete() } catch (ignored: Exception) {}
            }
        }
    }

    private fun showImportError(e: Throwable) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            CustomDialog.Builder(this)
                .setIcon(R.drawable.ic_extension, ContextCompat.getColor(this, R.color.accent_red))
                .setTitle("Import Failed")
                .setMessage(e.message ?: "Invalid extension package archive.")
                .setPositiveButton("Dismiss")
                .show()
        }
    }



    private fun showDeleteConfirmation(ext: InstalledExtension) {
        CustomDialog.Builder(this)
            .setIcon(R.drawable.ic_trash, ContextCompat.getColor(this, R.color.accent_red))
            .setTitle("Uninstall Extension?")
            .setMessage("Are you sure you want to uninstall '${ext.name}' (v${ext.version})? All associated files and settings will be permanently deleted.")
            .setPositiveButton("Uninstall", destructive = true) {
                lifecycleScope.launch(Dispatchers.IO) {
                    extensionManager.deleteExtension(ext.id)
                    withContext(Dispatchers.Main) {
                        updateCountsAndFilter()
                        Toast.makeText(this@ExtensionManagerActivity, "Extension '${ext.name}' uninstalled", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNeutralButton("Cancel")
            .show()
    }
}
