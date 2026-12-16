package com.mobilelinux.runtime

import kotlin.math.ceil

/**
 * Free-space policy for extracting the bundled Ubuntu rootfs.
 *
 * Measured against the shipped tarball: 164,766,524 compressed bytes expand to
 * 817,820,834 bytes of file content across 32,779 entries — a ratio of about 4.96.
 * Most members are small, so a 4 KiB block filesystem wastes space on nearly every
 * one of them, which is what [BLOCK_OVERHEAD] covers.
 */
object SpacePolicy {
    const val COMPRESSED_TO_CONTENT_RATIO = 5.0
    const val BLOCK_OVERHEAD = 1.18
    const val HEADROOM_BYTES = 150L * 1024L * 1024L
    private const val BYTES_PER_GB = 1024L * 1024L * 1024L

    fun estimateContentBytes(compressedBytes: Long): Long =
        if (compressedBytes <= 0L) 0L
        else ceil(compressedBytes * COMPRESSED_TO_CONTENT_RATIO).toLong()

    /** Space the extracted tree actually occupies on the device. */
    fun rootfsFootprintBytes(compressedBytes: Long): Long =
        ceil(estimateContentBytes(compressedBytes) * BLOCK_OVERHEAD).toLong()

    /**
     * A re-extraction lands in the staging dir while the previous tree is renamed to
     * the backup slot, so both copies live on the same volume at once.
     */
    fun requiredBytes(compressedBytes: Long, backupExists: Boolean): Long {
        val footprint = rootfsFootprintBytes(compressedBytes)
        return footprint * (if (backupExists) 2L else 1L) + HEADROOM_BYTES
    }

    fun isSufficient(availableBytes: Long, compressedBytes: Long, backupExists: Boolean): Boolean =
        availableBytes >= requiredBytes(compressedBytes, backupExists)

    /** Locale-safe size rendering; String.format would trip lint's DefaultLocale. */
    fun formatSize(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        val whole = safe / BYTES_PER_GB
        val tenth = ((safe % BYTES_PER_GB) * 10 / BYTES_PER_GB).toInt()
        return "$whole.$tenth GB"
    }

    fun insufficientMessage(availableBytes: Long, compressedBytes: Long, backupExists: Boolean): String =
        "Not enough free space for Ubuntu. AnLix needs about " +
            formatSize(requiredBytes(compressedBytes, backupExists)) +
            " of free internal storage and found " + formatSize(availableBytes) +
            ". Free up space and retry — extraction was stopped before it could " +
            "leave a half-written rootfs behind."
}
