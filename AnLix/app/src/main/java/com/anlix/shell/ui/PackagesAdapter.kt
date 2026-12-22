package com.anlix.shell.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.anlix.shell.R
import com.anlix.shell.model.LinuxPackage
import com.anlix.shell.model.PackageCompat
import com.anlix.shell.service.InstallQueueOps

class PackagesAdapter(
    private val onInstallClick: (LinuxPackage) -> Unit,
    private val onLaunchClick: (LinuxPackage) -> Unit,
    private val onActivateClick: (LinuxPackage) -> Unit,
    private val onCopyClick: (LinuxPackage) -> Unit,
    private val onUninstallClick: (LinuxPackage) -> Unit,
    private val onCancelClick: (LinuxPackage) -> Unit
) : RecyclerView.Adapter<PackagesAdapter.PackageViewHolder>() {

    private val items = mutableListOf<LinuxPackage>()

    /** id -> index in [items], rebuilt on every submit. */
    private var indexById: Map<String, Int> = emptyMap()

    /**
     * Snapshot of each row's rendered state at the last submit. The
     * LinuxPackage objects themselves are mutated in place by scans and
     * install events, so DiffUtil cannot compare old vs new objects —
     * it compares this snapshot against the live state instead.
     */
    private var rowStates: Map<String, RowState> = emptyMap()

    private var recyclerView: RecyclerView? = null

    override fun onAttachedToRecyclerView(rv: RecyclerView) {
        super.onAttachedToRecyclerView(rv)
        recyclerView = rv
    }

    override fun onDetachedFromRecyclerView(rv: RecyclerView) {
        if (recyclerView === rv) recyclerView = null
        super.onDetachedFromRecyclerView(rv)
    }

    /**
     * Install progress ticks arrive while the user may be flinging the
     * list; notify* during layout/scroll throws IllegalStateException and
     * crashes the app mid-install. Defer to the next frame instead.
     */
    private fun safeNotify(block: () -> Unit) {
        val rv = recyclerView
        if (rv != null && rv.isComputingLayout) {
            rv.post { runCatching(block) }
        } else {
            block()
        }
    }

    private data class RowState(
        val isInstalled: Boolean,
        val isInstalling: Boolean,
        val isUninstalling: Boolean,
        val isActivated: Boolean,
        val isActivating: Boolean,
        val statusText: String,
        val progressPercent: Int
    ) {
        companion object {
            fun of(pkg: LinuxPackage) = RowState(
                pkg.isInstalled, pkg.isInstalling, pkg.isUninstalling,
                pkg.isActivated, pkg.isActivating, pkg.statusText, pkg.progressPercent
            )
        }
    }

    /**
     * Incremental update: only rows whose rendered state changed (or that
     * entered/left the filtered list) are rebound, instead of the whole
     * 391-row list on every scan result and every search keystroke.
     */
    fun submitList(newItems: List<LinuxPackage>) {
        val oldItems = items.toList()
        val oldStates = rowStates
        val sameOrder = oldItems.size == newItems.size &&
            oldItems.indices.all { oldItems[it].id == newItems[it].id }

        items.clear()
        items.addAll(newItems)
        indexById = newItems.mapIndexed { index, pkg -> pkg.id to index }.toMap()
        rowStates = newItems.associate { it.id to RowState.of(it) }

        if (oldItems.isEmpty()) {
            safeNotify { notifyDataSetChanged() }
            return
        }
        if (sameOrder) {
            // Scan-result path: identical list, a few rows flipped state.
            newItems.forEachIndexed { index, pkg ->
                if (oldStates[pkg.id] != RowState.of(pkg)) {
                    safeNotify { notifyItemChanged(index) }
                }
            }
            return
        }
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldItems.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldItems[oldPos].id == newItems[newPos].id
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldStates[oldItems[oldPos].id] == RowState.of(newItems[newPos])
        })
        safeNotify { diff.dispatchUpdatesTo(this) }
    }

    fun updateItem(pkgId: String) {
        val index = indexById[pkgId] ?: return
        items.getOrNull(index)?.let { pkg ->
            rowStates = rowStates + (pkgId to RowState.of(pkg))
        }
        safeNotify { notifyItemChanged(index) }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PackageViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_package_card, parent, false)
        return PackageViewHolder(view)
    }

    override fun onBindViewHolder(holder: PackageViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class PackageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvName: TextView = itemView.findViewById(R.id.tv_pkg_name)
        private val tvVersion: TextView = itemView.findViewById(R.id.tv_pkg_version)
        private val tvCategory: TextView = itemView.findViewById(R.id.tv_pkg_category)
        private val tvDesc: TextView = itemView.findViewById(R.id.tv_pkg_desc)
        private val tvStatus: TextView = itemView.findViewById(R.id.tv_pkg_status)
        private val layoutInstalling: LinearLayout = itemView.findViewById(R.id.layout_installing)
        private val tvInstallingLabel: TextView = itemView.findViewById(R.id.tv_installing_label)
        private val pbPkgHorizontal: ProgressBar = itemView.findViewById(R.id.pb_pkg_horizontal)
        private val layoutInstalled: LinearLayout = itemView.findViewById(R.id.layout_installed)
        private val btnUninstall: ImageButton = itemView.findViewById(R.id.btn_uninstall)
        private val btnCopyCmd: ImageButton = itemView.findViewById(R.id.btn_copy_cmd)
        private val btnLaunch: Button = itemView.findViewById(R.id.btn_launch)
        private val btnActivate: Button = itemView.findViewById(R.id.btn_activate)
        private val btnInstall: Button = itemView.findViewById(R.id.btn_install)
        private val btnCancel: Button = itemView.findViewById(R.id.btn_cancel)

        fun bind(pkg: LinuxPackage) {
            tvName.text = pkg.name
            tvVersion.text = pkg.version
            tvCategory.text = pkg.category.displayName
            tvDesc.text = pkg.description

            // Only queued / running installs offer an abort
            btnCancel.visibility = View.GONE

            // Universal Copy Command Icon for all packages
            btnCopyCmd.visibility = View.VISIBLE
            btnCopyCmd.setOnClickListener {
                onCopyClick(pkg)
            }

            // Permanent Delete / Clean Uninstall Button
            btnUninstall.setOnClickListener {
                onUninstallClick(pkg)
            }

            if (pkg.id == "miniconda") {
                when {
                    pkg.isUninstalling -> {
                        layoutInstalling.visibility = View.VISIBLE
                        btnInstall.visibility = View.GONE
                        btnActivate.visibility = View.GONE
                        layoutInstalled.visibility = View.GONE
                        btnLaunch.visibility = View.GONE
                        btnUninstall.visibility = View.GONE
                        tvStatus.text = if (pkg.statusText.isNotEmpty()) pkg.statusText else "Uninstalling Conda & environments..."
                        if (pkg.progressPercent >= 0) {
                            tvInstallingLabel.text = "Uninstalling ${pkg.progressPercent}%"
                            pbPkgHorizontal.visibility = View.VISIBLE
                            pbPkgHorizontal.isIndeterminate = false
                            pbPkgHorizontal.progress = pkg.progressPercent
                        } else {
                            tvInstallingLabel.text = "Uninstalling..."
                            pbPkgHorizontal.visibility = View.VISIBLE
                            pbPkgHorizontal.isIndeterminate = true
                        }
                    }
                    pkg.isInstalling -> {
                        layoutInstalling.visibility = View.VISIBLE
                        btnInstall.visibility = View.GONE
                        btnActivate.visibility = View.GONE
                        layoutInstalled.visibility = View.GONE
                        btnLaunch.visibility = View.GONE
                        btnUninstall.visibility = View.GONE
                        btnCancel.visibility = View.VISIBLE
                        btnCancel.text = if (InstallQueueOps.isQueued(pkg.statusText)) "Remove" else "Cancel"
                        tvStatus.text = if (pkg.statusText.isNotEmpty()) pkg.statusText else "Installing Conda in background..."

                        if (pkg.progressPercent >= 0) {
                            tvInstallingLabel.text = "Installing ${pkg.progressPercent}%"
                            pbPkgHorizontal.visibility = View.VISIBLE
                            pbPkgHorizontal.isIndeterminate = false
                            pbPkgHorizontal.progress = pkg.progressPercent
                        } else {
                            tvInstallingLabel.text = if (pkg.statusText.contains("Queue", ignoreCase = true) || pkg.statusText.contains("Pending", ignoreCase = true)) "In Queue" else "Installing..."
                            pbPkgHorizontal.visibility = View.VISIBLE
                            pbPkgHorizontal.isIndeterminate = true
                        }
                    }
                    pkg.isActivating -> {
                        layoutInstalling.visibility = View.VISIBLE
                        btnInstall.visibility = View.GONE
                        btnActivate.visibility = View.GONE
                        layoutInstalled.visibility = View.GONE
                        btnLaunch.visibility = View.GONE
                        btnUninstall.visibility = View.GONE
                        tvInstallingLabel.text = "Activating..."
                        pbPkgHorizontal.visibility = View.VISIBLE
                        pbPkgHorizontal.isIndeterminate = true
                        tvStatus.text = if (pkg.statusText.isNotEmpty()) pkg.statusText else "Activating Conda base environment..."
                    }
                    pkg.isInstalled && !pkg.isActivated -> {
                        // Conda is installed but not yet activated -> show Red Activate button + Trash icon
                        layoutInstalling.visibility = View.GONE
                        pbPkgHorizontal.visibility = View.GONE
                        btnInstall.visibility = View.GONE
                        layoutInstalled.visibility = View.GONE
                        btnLaunch.visibility = View.GONE
                        btnActivate.visibility = View.VISIBLE
                        btnUninstall.visibility = View.VISIBLE
                        tvStatus.text = if (pkg.statusText.isNotEmpty()) pkg.statusText else "Installed. Click Activate to enable."
                    }
                    pkg.isInstalled && pkg.isActivated -> {
                        // Conda is installed and active -> show Installed badge + Trash icon
                        layoutInstalling.visibility = View.GONE
                        pbPkgHorizontal.visibility = View.GONE
                        btnInstall.visibility = View.GONE
                        btnActivate.visibility = View.GONE
                        layoutInstalled.visibility = View.VISIBLE
                        btnUninstall.visibility = View.VISIBLE
                        btnLaunch.visibility = if (pkg.launchUrl != null) View.VISIBLE else View.GONE
                        btnLaunch.text = "Open Web"
                        tvStatus.text = "Active & Ready (base)"
                    }
                    else -> {
                        // Conda not yet installed
                        layoutInstalling.visibility = View.GONE
                        pbPkgHorizontal.visibility = View.GONE
                        btnInstall.visibility = View.VISIBLE
                        btnActivate.visibility = View.GONE
                        layoutInstalled.visibility = View.GONE
                        btnLaunch.visibility = View.GONE
                        btnUninstall.visibility = View.GONE
                        tvStatus.text = if (pkg.statusText.isNotEmpty()) pkg.statusText else "Ready to install"
                    }
                }
            } else {
                btnActivate.visibility = View.GONE
                when {
                    pkg.isUninstalling -> {
                        layoutInstalling.visibility = View.VISIBLE
                        btnInstall.visibility = View.GONE
                        layoutInstalled.visibility = View.GONE
                        btnLaunch.visibility = View.GONE
                        btnUninstall.visibility = View.GONE
                        tvStatus.text = if (pkg.statusText.isNotEmpty()) pkg.statusText else "Uninstalling ${pkg.name}..."
                        if (pkg.progressPercent >= 0) {
                            tvInstallingLabel.text = "Uninstalling ${pkg.progressPercent}%"
                            pbPkgHorizontal.visibility = View.VISIBLE
                            pbPkgHorizontal.isIndeterminate = false
                            pbPkgHorizontal.progress = pkg.progressPercent
                        } else {
                            tvInstallingLabel.text = "Uninstalling..."
                            pbPkgHorizontal.visibility = View.VISIBLE
                            pbPkgHorizontal.isIndeterminate = true
                        }
                    }
                    pkg.isInstalling -> {
                        layoutInstalling.visibility = View.VISIBLE
                        btnInstall.visibility = View.GONE
                        layoutInstalled.visibility = View.GONE
                        btnLaunch.visibility = View.GONE
                        btnUninstall.visibility = View.GONE
                        btnCancel.visibility = View.VISIBLE
                        btnCancel.text = if (InstallQueueOps.isQueued(pkg.statusText)) "Remove" else "Cancel"
                        val cleanStatus = if (pkg.statusText.isNotEmpty() &&
                            !pkg.statusText.equals("Installed and ready", ignoreCase = true) &&
                            !pkg.statusText.equals("Ready to install", ignoreCase = true)) {
                            pkg.statusText
                        } else {
                            "Installing ${pkg.name} in background..."
                        }
                        tvStatus.text = cleanStatus

                        if (pkg.progressPercent >= 0) {
                            tvInstallingLabel.text = "Installing ${pkg.progressPercent}%"
                            pbPkgHorizontal.visibility = View.VISIBLE
                            pbPkgHorizontal.isIndeterminate = false
                            pbPkgHorizontal.progress = pkg.progressPercent
                        } else {
                            tvInstallingLabel.text = if (pkg.statusText.contains("Queue", ignoreCase = true) || pkg.statusText.contains("Pending", ignoreCase = true)) "In Queue" else "Installing..."
                            pbPkgHorizontal.visibility = View.VISIBLE
                            pbPkgHorizontal.isIndeterminate = true
                        }
                    }
                    pkg.isInstalled -> {
                        layoutInstalling.visibility = View.GONE
                        pbPkgHorizontal.visibility = View.GONE
                        btnInstall.visibility = View.GONE
                        layoutInstalled.visibility = View.VISIBLE
                        btnUninstall.visibility = if (PackageCompat.isProtected(pkg.id)) View.GONE else View.VISIBLE
                        btnLaunch.visibility = if (pkg.launchUrl != null || pkg.category == com.anlix.shell.model.PackageCategory.DESKTOP_APPS) View.VISIBLE else View.GONE
                        btnLaunch.text = if (pkg.category == com.anlix.shell.model.PackageCategory.DESKTOP_APPS || pkg.id == "xfce4-desktop") "Open Desktop" else "Open Web"
                        tvStatus.text = when {
                            PackageCompat.isProtected(pkg.id) -> "Installed · protected system component"
                            pkg.statusText.isNotEmpty() && !pkg.statusText.contains("Uninstall", ignoreCase = true) -> pkg.statusText
                            else -> "Installed and ready"
                        }
                    }
                    else -> {
                        layoutInstalling.visibility = View.GONE
                        pbPkgHorizontal.visibility = View.GONE
                        btnInstall.visibility = View.VISIBLE
                        layoutInstalled.visibility = View.GONE
                        btnLaunch.visibility = View.GONE
                        btnUninstall.visibility = View.GONE
                        tvStatus.text = if (pkg.statusText.isNotEmpty()) pkg.statusText else "Ready to install"
                    }
                }
            }

            if (PackageCompat.isProtected(pkg.id)) {
                btnUninstall.visibility = View.GONE
            }

            btnInstall.setOnClickListener {
                onInstallClick(pkg)
            }

            btnCancel.setOnClickListener {
                onCancelClick(pkg)
            }

            btnActivate.setOnClickListener {
                onActivateClick(pkg)
            }

            btnLaunch.setOnClickListener {
                onLaunchClick(pkg)
            }
        }
    }
}

