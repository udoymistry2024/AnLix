package com.anlix.shell.storage

/**
 * How AnLix can reach a storage volume on a non-rooted phone. This is the honest
 * answer to "can I use this pendrive from Ubuntu?" and it differs per OEM, so it is
 * reported rather than assumed.
 */
enum class AccessMode {
    /** All-files access is granted and the volume is readable at /storage/<uuid>. */
    ALL_FILES_BIND,

    /** Reachable only through a SAF tree, which is FUSE-backed and must be imported. */
    SAF_TREE,

    /** Only the app-specific folder on that volume is reachable. */
    APP_STAGING,

    /** Kernel/permissions refuse everything; nothing AnLix can do about it. */
    NONE
}

/**
 * One storage volume as AnLix sees it. [guestPath] is the path that actually works
 * inside Ubuntu, and is null when nothing works yet — [hint] then explains why.
 */
data class VolumeDescriptor(
    val uuid: String,
    val label: String,
    val state: String,
    val primary: Boolean,
    val removable: Boolean,
    val totalBytes: Long,
    val freeBytes: Long,
    val guestPath: String?,
    val accessMode: AccessMode,
    val readOnly: Boolean,
    val importedPath: String?,
    /**
     * Host mount root of this volume (e.g. /storage/XXXX-XXXX), or null when
     * Android did not expose one. The file manager browses this path
     * directly; [guestPath] is only the name Ubuntu sees it by.
     */
    val hostPath: String? = null
) {
    val isAccessible: Boolean get() = guestPath != null || importedPath != null

    /** Free/total as an integer percentage, or -1 when the size is unknown. */
    val usedPercent: Int
        get() = if (totalBytes <= 0L) -1
        else ((totalBytes - freeBytes) * 100 / totalBytes).toInt().coerceIn(0, 100)
}
