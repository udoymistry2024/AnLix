package com.mobilelinux.service

import com.mobilelinux.model.LinuxPackage
import java.util.ArrayDeque

/**
 * Pure install-queue surgery. Deliberately free of Android types so the queue
 * behaviour stays unit-testable with plain JUnit.
 */
object InstallQueueOps {

    /** Unpacking past this point has already written files into the rootfs. */
    const val MUTATION_START_PERCENT = 65

    const val CANCELLED_STATUS = "Cancelled"
    const val REVERTED_STATUS = "Ready to install"

    private val MUTATING_PHASES = listOf(
        "Unpacking",
        "Setting up",
        "Configuring",
        "Processing triggers",
        "Finalizing",
        "Building"
    )

    fun queuedStatus(position: Int): String = "Queued (Pending #$position in line)"

    fun isQueued(statusText: String): Boolean =
        statusText.contains("Queue", ignoreCase = true) ||
            statusText.contains("Pending", ignoreCase = true)

    fun isCancelled(statusText: String): Boolean =
        statusText.equals(CANCELLED_STATUS, ignoreCase = true)

    /**
     * True once the installer is mutating dpkg state, which is when cancelling
     * needs an explicit warning instead of a plain "remove from queue".
     */
    fun isMutatingDpkg(statusText: String, percent: Int): Boolean =
        percent >= MUTATION_START_PERCENT ||
            MUTATING_PHASES.any { statusText.contains(it, ignoreCase = true) }

    fun remove(queue: ArrayDeque<LinuxPackage>, packageId: String): Boolean =
        queue.removeAll { it.id == packageId }

    /**
     * Re-labels every remaining entry after a removal so the "#N in line"
     * numbering stays contiguous. Returns the queue in its new order.
     */
    fun renumber(queue: ArrayDeque<LinuxPackage>): List<LinuxPackage> {
        val remaining = queue.toList()
        remaining.forEachIndexed { index, pkg -> pkg.statusText = queuedStatus(index + 1) }
        return remaining
    }
}
