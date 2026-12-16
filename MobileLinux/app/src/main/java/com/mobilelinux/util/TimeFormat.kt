package com.mobilelinux.util

/** Coarse "how long ago" labels for shell/session history rows. */
object TimeFormat {

    private const val MINUTE_MS = 60_000L
    private const val HOUR_MINUTES = 60L
    private const val DAY_MINUTES = 1440L

    fun relativeTime(epochMs: Long?, now: Long = System.currentTimeMillis()): String {
        if (epochMs == null) return "just now"
        val minutes = (now - epochMs) / MINUTE_MS
        return when {
            minutes < 1 -> "just now"
            minutes < HOUR_MINUTES -> "${minutes}m ago"
            minutes < DAY_MINUTES -> "${minutes / HOUR_MINUTES}h ago"
            else -> "${minutes / DAY_MINUTES}d ago"
        }
    }
}
