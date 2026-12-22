package com.anlix.shell.ide.extension

/**
 * Permissions an extension can request in manifest.json. Everything is denied
 * by default; the user sees the list before installation.
 */
object ExtensionPermissions {
    const val FS_READ_WORKSPACE = "fs:read:workspace"
    const val FS_WRITE_WORKSPACE = "fs:write:workspace"
    const val EXEC_LINUX = "exec:linux"
    const val TERMINAL_SEND = "terminal:send"
    const val EDITOR_ACCESS = "editor:access"

    val KNOWN = setOf(FS_READ_WORKSPACE, FS_WRITE_WORKSPACE, EXEC_LINUX, TERMINAL_SEND, EDITOR_ACCESS)

    fun isKnown(permission: String): Boolean = permission in KNOWN

    fun describe(permissions: List<String>): String {
        if (permissions.isEmpty()) return "No special permissions"
        return permissions.joinToString("\n") { permission ->
            when (permission) {
                FS_READ_WORKSPACE -> "• Read files in your workspace and Linux home"
                FS_WRITE_WORKSPACE -> "• Write files in your workspace and Linux home"
                EXEC_LINUX -> "• Run commands and background processes inside Ubuntu"
                TERMINAL_SEND -> "• Send commands to your open terminal session"
                EDITOR_ACCESS -> "• Read and change the text in your open editor tab"
                else -> "• $permission (not supported — will be ignored)"
            }
        }
    }
}
