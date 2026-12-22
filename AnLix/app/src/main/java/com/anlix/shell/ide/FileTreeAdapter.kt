package com.anlix.shell.ide

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.anlix.shell.R
import com.anlix.shell.ui.MenuHelper
import java.io.File

data class FileTreeNode(
    val file: File,
    val level: Int,
    val isDirectory: Boolean,
    var isExpanded: Boolean = false
)

/**
 * Hierarchical tree adapter for Code IDE's left file manager drawer.
 *
 * Expanded folders survive reload() (refresh/rename/delete used to collapse
 * the whole tree), a name filter flattens matching files, long-press starts
 * multi-select, and git status colours file names when supplied.
 */
class FileTreeAdapter(
    private var rootDir: File,
    private val onFileClick: (File) -> Unit,
    private val onOpenAsProject: (folder: File) -> Unit,
    private val onNewFile: (parentDir: File) -> Unit,
    private val onNewFolder: (parentDir: File) -> Unit,
    private val onRename: (target: File) -> Unit,
    private val onDelete: (target: File) -> Unit,
    private val onDeleteMany: (targets: List<File>) -> Unit = {},
    private val onCopyPath: (target: File) -> Unit,
    private val onCopyFiles: (targets: List<File>) -> Unit = {},
    private val onCutFiles: (targets: List<File>) -> Unit = {},
    private val onPasteInto: (destDir: File) -> Unit = {},
    private val onDuplicate: (target: File) -> Unit = {},
    private val onTerminalHere: (dir: File) -> Unit = {},
    private val onSelectionChanged: (count: Int) -> Unit = {},
    private val hasClipboard: () -> Boolean = { false }
) : RecyclerView.Adapter<FileTreeAdapter.NodeViewHolder>() {

    private val visibleNodes = mutableListOf<FileTreeNode>()
    private val expandedPaths = mutableSetOf<String>()
    private val selectedPaths = mutableSetOf<String>()
    private var filterQuery: String = ""
    private var gitStatusByRelativePath: Map<String, String> = emptyMap()
    /** Ancestor folder -> status, precomputed so binding a row is O(1)
     *  instead of scanning every changed path for every visible row. */
    private var gitStatusByAncestor: Map<String, String> = emptyMap()

    var showHiddenFiles: Boolean = false
        private set

    fun setShowHiddenFiles(show: Boolean) {
        if (showHiddenFiles == show) return
        showHiddenFiles = show
        reload()
    }

    fun getRootDir(): File = rootDir
    val selectionCount: Int get() = selectedPaths.size
    fun selectedFiles(): List<File> = selectedPaths.map { File(it) }

    fun clearSelection() {
        if (selectedPaths.isEmpty()) return
        selectedPaths.clear()
        onSelectionChanged(0)
        notifyDataSetChanged()
    }

    fun setFilter(query: String) {
        val cleaned = query.trim().lowercase()
        if (filterQuery == cleaned) return
        filterQuery = cleaned
        reload()
    }

    fun setGitStatus(statusByRelativePath: Map<String, String>) {
        gitStatusByRelativePath = statusByRelativePath
        val ancestors = mutableMapOf<String, String>()
        for ((path, code) in statusByRelativePath) {
            var parent = path.substringBeforeLast('/', "")
            while (parent.isNotEmpty()) {
                ancestors.putIfAbsent(parent, code)
                parent = parent.substringBeforeLast('/', "")
            }
        }
        gitStatusByAncestor = ancestors
        notifyDataSetChanged()
    }

    fun collapseAll() {
        expandedPaths.clear()
        reload()
    }

    init { reload() }

    fun setRootDir(newRoot: File) {
        if (newRoot.absolutePath != rootDir.absolutePath) {
            expandedPaths.clear()
            selectedPaths.clear()
            onSelectionChanged(0)
        }
        rootDir = newRoot
        reload()
    }

    fun reload() {
        // Drop selections whose files are gone (deleted/renamed elsewhere)
        // so the selection bar never counts ghosts.
        if (selectedPaths.isNotEmpty()) {
            val before = selectedPaths.size
            selectedPaths.removeAll { path ->
                !java.nio.file.Files.exists(
                    File(path).toPath(),
                    java.nio.file.LinkOption.NOFOLLOW_LINKS
                )
            }
            if (selectedPaths.size != before) onSelectionChanged(selectedPaths.size)
        }
        visibleNodes.clear()
        if (filterQuery.isBlank()) {
            appendChildren(rootDir, 0)
        } else {
            filterScanned = 0
            appendFiltered(rootDir)
        }
        notifyDataSetChanged()
    }

    private fun isVisibleEntry(file: File): Boolean =
        showHiddenFiles || !file.name.startsWith(".") || file.name in ALWAYS_VISIBLE_DOTFILES

    private fun sortedChildren(dir: File): List<File> =
        (try { dir.listFiles()?.toList() } catch (e: Exception) { null } ?: emptyList())
            .filter { isVisibleEntry(it) }
            .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))

    private fun appendChildren(dir: File, level: Int) {
        for (child in sortedChildren(dir)) {
            val expanded = child.isDirectory && child.absolutePath in expandedPaths
            visibleNodes.add(FileTreeNode(child, level, child.isDirectory, expanded))
            if (expanded) appendChildren(child, level + 1)
        }
    }

    private var filterScanned = 0

    private fun appendFiltered(dir: File) {
        // Bounded scan: filtering runs on the UI thread per keystroke, so
        // a huge tree (or a symlink cycle, which is never followed here)
        // must not hang the drawer. Results cap alone was not enough —
        // a query with no matches still walked everything.
        if (visibleNodes.size >= MAX_FILTER_RESULTS ||
            filterScanned >= MAX_FILTER_SCANNED
        ) return
        for (child in sortedChildren(dir)) {
            if (visibleNodes.size >= MAX_FILTER_RESULTS ||
                filterScanned >= MAX_FILTER_SCANNED
            ) return
            filterScanned++
            if (child.name.lowercase().contains(filterQuery)) {
                visibleNodes.add(FileTreeNode(child, 0, child.isDirectory, false))
            }
            if (child.isDirectory && child.name !in ProjectSearch.SKIPPED_DIRS &&
                !java.nio.file.Files.isSymbolicLink(child.toPath())
            ) {
                appendFiltered(child)
            }
        }
    }

    fun reveal(file: File): Int {
        val rootPath = rootDir.absolutePath
        val targetPath = file.absolutePath
        if (!targetPath.startsWith(rootPath + File.separator)) return -1
        var parent = file.parentFile
        while (parent != null && parent.absolutePath != rootPath &&
            parent.absolutePath.startsWith(rootPath)
        ) {
            expandedPaths.add(parent.absolutePath)
            parent = parent.parentFile
        }
        val relative = targetPath.removePrefix(rootPath + File.separator)
        if (relative.split(File.separator).any { it.startsWith(".") }) {
            showHiddenFiles = true
        }
        filterQuery = ""
        reload()
        return visibleNodes.indexOfFirst { it.file.absolutePath == targetPath }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): NodeViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_file_tree, parent, false)
        return NodeViewHolder(view)
    }

    override fun onBindViewHolder(holder: NodeViewHolder, position: Int) {
        val node = visibleNodes[position]
        val context = holder.itemView.context
        val indentPx = (node.level * 16 * context.resources.displayMetrics.density).toInt()
        holder.indentSpace.layoutParams.width = indentPx
        holder.indentSpace.requestLayout()

        val selected = node.file.absolutePath in selectedPaths
        holder.tvName.text = if (filterQuery.isBlank()) node.file.name else relativeLabel(node.file)
        holder.itemView.setBackgroundColor(
            if (selected) Color.argb(70, 76, 175, 80) else Color.TRANSPARENT
        )
        holder.tvName.setTextColor(gitColorFor(node, context))

        if (node.isDirectory) {
            holder.ivChevron.visibility = View.VISIBLE
            holder.ivChevron.rotation = if (node.isExpanded) 90f else 0f
            FileIconProvider.applyToFileImageView(holder.ivTypeIcon, node.file.name, true)
        } else {
            holder.ivChevron.visibility = View.INVISIBLE
            FileIconProvider.applyToFileImageView(holder.ivTypeIcon, node.file.name, false)
        }

        holder.itemView.setOnClickListener {
            val pos = holder.adapterPosition
            if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
            val current = visibleNodes[pos]
            when {
                selectedPaths.isNotEmpty() -> toggleSelection(current)
                current.isDirectory && filterQuery.isBlank() -> toggleFolder(current)
                current.isDirectory -> onOpenAsProject(current.file)
                else -> onFileClick(current.file)
            }
        }
        holder.itemView.setOnLongClickListener {
            val pos = holder.adapterPosition
            if (pos != RecyclerView.NO_POSITION) toggleSelection(visibleNodes[pos])
            true
        }
        holder.ivMoreBtn.setOnClickListener { v -> showContextMenu(v, node.file) }
    }

    private fun relativeLabel(file: File): String {
        val rootPath = rootDir.absolutePath
        val path = file.absolutePath
        return if (path.startsWith(rootPath + File.separator)) {
            path.removePrefix(rootPath + File.separator)
        } else file.name
    }

    private fun gitColorFor(node: FileTreeNode, context: android.content.Context): Int {
        val relative = relativeLabel(node.file)
        val code = gitStatusByRelativePath[relative]
            ?: gitStatusByAncestor[relative]
        val colorRes = when {
            code == null -> R.color.text_primary
            code.contains('D') -> R.color.accent_red
            code == "??" || code.contains('A') -> R.color.accent_green
            else -> R.color.accent_yellow
        }
        return ContextCompat.getColor(context, colorRes)
    }

    private fun toggleSelection(node: FileTreeNode) {
        val path = node.file.absolutePath
        if (!selectedPaths.remove(path)) selectedPaths.add(path)
        onSelectionChanged(selectedPaths.size)
        notifyDataSetChanged()
    }

    private fun toggleFolder(node: FileTreeNode) {
        val path = node.file.absolutePath
        if (node.isExpanded) expandedPaths.remove(path) else expandedPaths.add(path)
        reload()
    }

    private fun showContextMenu(anchor: View, file: File) {
        val items = mutableListOf<MenuHelper.Item>()
        val targets = if (file.absolutePath in selectedPaths && selectedPaths.size > 1) {
            selectedFiles()
        } else listOf(file)
        if (file.isDirectory) {
            items.add(MenuHelper.Item.Action(R.drawable.ic_folder_open, "Open as Project") { onOpenAsProject(file) })
            items.add(MenuHelper.Item.Action(R.drawable.ic_file_plus, "New File Inside") { onNewFile(file) })
            items.add(MenuHelper.Item.Action(R.drawable.ic_folder_plus, "New Folder Inside") { onNewFolder(file) })
            items.add(MenuHelper.Item.Action(R.drawable.ic_terminal_small, "Open Terminal Here") { onTerminalHere(file) })
            if (hasClipboard()) {
                items.add(MenuHelper.Item.Action(R.drawable.ic_paste, "Paste Here") { onPasteInto(file) })
            }
            items.add(MenuHelper.Item.Divider)
        } else {
            items.add(MenuHelper.Item.Action(R.drawable.ic_code, "Open File") { onFileClick(file) })
            items.add(MenuHelper.Item.Action(R.drawable.ic_terminal_small, "Open Terminal Here") {
                file.parentFile?.let { onTerminalHere(it) }
            })
            items.add(MenuHelper.Item.Divider)
        }
        items.add(MenuHelper.Item.Action(R.drawable.ic_copy, "Copy") { onCopyFiles(targets) })
        items.add(MenuHelper.Item.Action(R.drawable.ic_cut, "Cut") { onCutFiles(targets) })
        if (!file.isDirectory) {
            items.add(MenuHelper.Item.Action(R.drawable.ic_copy, "Duplicate") { onDuplicate(file) })
        }
        items.add(MenuHelper.Item.Action(R.drawable.ic_check, "Select") {
            if (file.absolutePath !in selectedPaths) {
                selectedPaths.add(file.absolutePath)
                onSelectionChanged(selectedPaths.size)
                notifyDataSetChanged()
            }
        })
        items.add(MenuHelper.Item.Action(R.drawable.ic_edit, "Rename") { onRename(file) })
        items.add(MenuHelper.Item.Action(R.drawable.ic_copy, "Copy Path") { onCopyPath(file) })
        items.add(MenuHelper.Item.Divider)
        items.add(MenuHelper.Item.Action(
            R.drawable.ic_trash,
            if (targets.size > 1) "Delete ${targets.size} Selected" else "Delete",
            destructive = true
        ) {
            if (targets.size > 1) onDeleteMany(targets) else onDelete(file)
        })

        MenuHelper.show(
            context = anchor.context,
            anchor = anchor,
            title = if (targets.size > 1) "${targets.size} items" else file.name,
            items = items
        )
    }

    override fun getItemCount(): Int = visibleNodes.size

    private companion object {
        const val MAX_FILTER_RESULTS = 300
        const val MAX_FILTER_SCANNED = 5000
        val ALWAYS_VISIBLE_DOTFILES = setOf(
            ".bashrc", ".gitignore", ".env", ".env.example", ".dockerignore"
        )
    }

    class NodeViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val indentSpace: View = itemView.findViewById(R.id.indent_space)
        val ivChevron: ImageView = itemView.findViewById(R.id.iv_chevron)
        val ivTypeIcon: ImageView = itemView.findViewById(R.id.iv_type_icon)
        val tvName: TextView = itemView.findViewById(R.id.tv_name)
        val ivMoreBtn: ImageView = itemView.findViewById(R.id.iv_more_btn)
    }
}
