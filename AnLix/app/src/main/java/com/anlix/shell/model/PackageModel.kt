package com.anlix.shell.model

enum class PackageCategory(val displayName: String) {
    ALL("All"),
    DESKTOP_APPS("Desktop Apps"),
    CYBER_SECURITY("Cyber Security"),
    DATA_SCIENCE("AI & Data Science"),
    RUNTIMES("Languages & Runtimes"),
    DEV_TOOLS("Developer Tools"),
    DATABASES("Databases & Web"),
    UTILITIES("System & Networking")
}

data class LinuxPackage(
    val id: String,
    val name: String,
    val category: PackageCategory,
    val version: String,
    val description: String,
    val installCommand: String,
    val checkInstalledCommand: String,
    val launchUrl: String? = null,
    val uninstallCommand: String? = null,
    @Volatile var isInstalled: Boolean = false,
    @Volatile var isInstalling: Boolean = false,
    @Volatile var isUninstalling: Boolean = false,
    @Volatile var isActivated: Boolean = false,
    @Volatile var isActivating: Boolean = false,
    @Volatile var statusText: String = "",
    @Volatile var progressPercent: Int = -1,
    @Volatile var lastErrorLog: String? = null
) {

    /**
     * Check command used by install/uninstall gates. Python packages are
     * installed by pkg-install-python into every environment it finds, so the
     * gate must probe the same environments instead of only PATH python3.
     */
    val runtimeCheckCommand: String by lazy {
        val modules = PackageCompat.parsePkgInstallPythonInvocations(installCommand)
            .map { it.moduleName }
            .distinct()
        if (modules.isEmpty()) {
            PackageCompat.wrapCheckCommand(checkInstalledCommand)
        } else {
            // Every module must be present (fastapi without uvicorn is not
            // installed); the catalog check remains as a whole-package
            // alternative for entries whose binary comes from elsewhere.
            "(" + modules.joinToString(" && ") { "/usr/local/bin/pkg-check-python $it" } +
                ") || (" + PackageCompat.wrapCheckCommand(checkInstalledCommand) + ")"
        }
    }
}
