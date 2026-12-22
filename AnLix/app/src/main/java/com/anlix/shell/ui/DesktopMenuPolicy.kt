package com.anlix.shell.ui

/**
 * The desktop environment is an optional download (Libraries & Packages ->
 * XFCE4 Desktop & TigerVNC), not part of the bundled rootfs. The overflow
 * menu therefore only offers Desktop Mode once the desktop package is
 * actually installed; before that the entry does not exist at all.
 */
object DesktopMenuPolicy {
    fun shouldShowDesktopMenuItem(desktopInstalled: Boolean): Boolean = desktopInstalled
}
