package com.anlix.shell.service

import com.anlix.shell.model.LinuxPackage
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

    // --- Crash-loop guard tuning -------------------------------------------
    // A heavy queue that gets the process LMK-killed must not burn one
    // package per crash: the first interruption resumes only after a delay
    // (session restore is also competing for RAM right after relaunch) and
    // only with enough free memory; a repeat interruption pauses work until
    // the user explicitly resumes it.
    const val MAX_INTERRUPTS_PER_PACKAGE = 2
    const val MAX_INTERRUPTS_IN_WINDOW = 2
    const val INTERRUPT_WINDOW_MS = 24L * 60 * 60 * 1000
    const val RESTORE_RESUME_DELAY_MS = 25_000L
    const val RESTORE_MIN_AVAIL_MEM_MB = 900L
    const val HEARTBEAT_MIN_INTERVAL_MS = 10_000L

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

    /**
     * Plans queue restoration after process death: the interrupted running
     * package is reported (never silently retried, so a crashing package
     * cannot loop), queued ids resume in order with duplicates and the
     * interrupted id removed, unknown ids dropped.
     */
    fun planRestore(
        runningId: String?,
        queuedIds: List<String>,
        knownIds: Set<String>
    ): Pair<String?, List<String>> {
        val interrupted = runningId?.takeIf { it in knownIds }
        val resume = queuedIds
            .filter { it in knownIds && it != interrupted }
            .distinct()
        return interrupted to resume
    }

    /** Per-package interruption ledger entry, persisted across process death. */
    data class AttemptRecord(
        val packageId: String,
        val interruptCount: Int,
        val lastInterruptedAt: Long
    )

    /**
     * What queue restoration should do, decided purely from persisted state.
     * [resumeIds] may auto-resume (after [resumeDelayMs], and only while at
     * least [minAvailMemMb] is free); [pausedIds] are held until the user
     * resumes or discards them; [queuePaused] blocks the whole queue.
     * [updatedLedger] already includes this interruption, if any.
     */
    data class RestoreDecision(
        val interruptedId: String?,
        val resumeIds: List<String>,
        val pausedIds: List<String>,
        val queuePaused: Boolean,
        val pausedReason: String?,
        val resumeDelayMs: Long,
        val minAvailMemMb: Long,
        val updatedLedger: Map<String, AttemptRecord>
    )

    /** Records one more interruption of [packageId] at [now]. */
    fun recordInterruption(
        ledger: Map<String, AttemptRecord>,
        packageId: String,
        now: Long
    ): Map<String, AttemptRecord> {
        val previous = ledger[packageId]
        // Ledger expiry (B5): an interruption older than the window does
        // not stack onto today's count forever.
        val previousCount = if (previous != null &&
            previous.lastInterruptedAt > 0L &&
            now - previous.lastInterruptedAt < INTERRUPT_WINDOW_MS
        ) previous.interruptCount else 0
        val pruned = ledger.filterValues {
            it.lastInterruptedAt > 0L && now - it.lastInterruptedAt < INTERRUPT_WINDOW_MS
        }
        return pruned + (packageId to AttemptRecord(
            packageId = packageId,
            interruptCount = previousCount + 1,
            lastInterruptedAt = now
        ))
    }

    /**
     * A manual enqueue/retry is the user saying "try again anyway", so it
     * resets that package's interruption count. Without this a package the
     * guard paused could never be retried cleanly.
     */
    fun ledgerAfterManualRetry(
        ledger: Map<String, AttemptRecord>,
        packageId: String
    ): Map<String, AttemptRecord> = ledger - packageId

    /** A verified success clears the package's interruption history. */
    fun ledgerAfterSuccess(
        ledger: Map<String, AttemptRecord>,
        packageId: String
    ): Map<String, AttemptRecord> = ledger - packageId

    /**
     * Interruptions inside the trailing window. The ledger keeps only a
     * count and the last time per package, so a package whose last
     * interruption is inside the window contributes its whole count — an
     * over-estimate that errs toward pausing, which is the safe side.
     */
    fun recentInterruptions(
        ledger: Map<String, AttemptRecord>,
        now: Long,
        windowMs: Long = INTERRUPT_WINDOW_MS
    ): Int = ledger.values
        .filter { it.lastInterruptedAt > 0L && now - it.lastInterruptedAt < windowMs }
        .sumOf { it.interruptCount }

    /**
     * Crash-loop guard for queue restoration after process death.
     *
     * Rules:
     * - The interrupted package is never auto-retried; it is reported so the
     *   caller can record it as failed.
     * - Same package interrupted [MAX_INTERRUPTS_PER_PACKAGE]+ times: that
     *   package is held paused (user resumes/discards it explicitly).
     * - [MAX_INTERRUPTS_IN_WINDOW]+ interruptions within 24h across any
     *   packages: the whole queue is paused with a reason.
     * - Packages paused before this restart stay paused.
     * - First interruption (or a plain queue restore): the queue resumes
     *   only after [RESTORE_RESUME_DELAY_MS] so it does not pile onto
     *   session-restore memory pressure, and only while free memory is at
     *   least [RESTORE_MIN_AVAIL_MEM_MB]; below that the queue pauses
     *   instead of warn-and-continue.
     */
    fun decideRestore(
        runningId: String?,
        queuedIds: List<String>,
        knownIds: Set<String>,
        ledger: Map<String, AttemptRecord>,
        now: Long,
        availMemMb: Long? = null,
        exitReason: String? = null,
        previouslyPaused: Boolean = false,
        previouslyPausedReason: String? = null,
        previouslyPausedIds: Set<String> = emptySet()
    ): RestoreDecision {
        val (interrupted, queued) = planRestore(runningId, queuedIds, knownIds)
        val updatedLedger = interrupted?.let { recordInterruption(ledger, it, now) } ?: ledger

        val paused = LinkedHashSet<String>()
        // Held before this restart: still held, in original queue order
        // (B6) — queued order first, then any paused-only ids.
        paused += queued.filter { it in previouslyPausedIds }
        paused += previouslyPausedIds.filter {
            it in knownIds && it != interrupted && it !in queued
        }

        var queuePaused = previouslyPaused
        var reason: String? = previouslyPausedReason.takeIf { previouslyPaused }

        val interruptedCount = interrupted?.let { updatedLedger[it]?.interruptCount ?: 0 } ?: 0
        if (interrupted != null && interruptedCount >= MAX_INTERRUPTS_PER_PACKAGE) {
            paused += interrupted
            if (reason == null) {
                reason = "Installs were interrupted $interruptedCount times. " +
                    "The queue is paused so it does not keep crashing the app. " +
                    "Close other sessions, then tap Resume."
            }
        }

        if (recentInterruptions(updatedLedger, now) >= MAX_INTERRUPTS_IN_WINDOW) {
            queuePaused = true
            if (reason == null) {
                reason = "Installs were interrupted repeatedly" +
                    (exitReason?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "") +
                    ". The queue is paused so it does not keep crashing the app. " +
                    "Close other sessions, then tap Resume."
            }
        }

        var resume = queued.filter { it !in paused }
        if (queuePaused) {
            // Everything waiting is held, not dropped: Resume picks it up.
            paused += resume
            resume = emptyList()
        } else if (interrupted != null && resume.isNotEmpty() &&
            availMemMb != null && availMemMb < RESTORE_MIN_AVAIL_MEM_MB
        ) {
            queuePaused = true
            paused += resume
            resume = emptyList()
            reason = "Only $availMemMb MB memory is free after the app was closed " +
                "during an install. The queue is paused; close sessions or the " +
                "desktop, then tap Resume."
        }

        return RestoreDecision(
            interruptedId = interrupted,
            resumeIds = resume,
            pausedIds = paused.toList(),
            queuePaused = queuePaused,
            pausedReason = reason.takeIf { queuePaused || paused.isNotEmpty() },
            resumeDelayMs = if (resume.isNotEmpty()) RESTORE_RESUME_DELAY_MS else 0L,
            minAvailMemMb = RESTORE_MIN_AVAIL_MEM_MB,
            updatedLedger = updatedLedger
        )
    }

    private val IN_PROGRESS_STAGE_PREFIXES = listOf(
        "starting installation", "starting uninstallation", "installing",
        "downloading", "queued", "paused", "preparing", "fetching",
        "resolving", "building", "compiling"
    )

    private val SUCCESS_STAGE_PHRASES = listOf(
        "installation complete",
        "installed and ready",
        "active & ready",
        "uninstall complete",
        "uninstalled and cleaned"
    )

    /**
     * History stage text must match the outcome. A failed install whose
     * mutable status text still said "Installation complete" (or a success
     * phrase) is rewritten to the failure; blank stages get an outcome
     * label instead of an empty row.
     */
    fun sanitizedHistoryStage(phaseName: String, stage: String?, operationName: String): String {
        val cleaned = stage?.trim().orEmpty()
        val uninstall = operationName.equals("UNINSTALL", ignoreCase = true)
        val looksSuccessful = SUCCESS_STAGE_PHRASES.any {
            cleaned.contains(it, ignoreCase = true)
        } || IN_PROGRESS_STAGE_PREFIXES.any {
            cleaned.startsWith(it, ignoreCase = true)
        }
        return when (phaseName.uppercase()) {
            "FAILED" -> when {
                cleaned.isBlank() || looksSuccessful ->
                    if (uninstall) "Uninstall failed" else "Install failed"
                else -> cleaned
            }
            "DONE" -> cleaned.ifBlank {
                if (uninstall) "Uninstall complete" else "Installation complete"
            }
            "CANCELLED" -> when {
                cleaned.isBlank() || looksSuccessful -> CANCELLED_STATUS
                else -> cleaned
            }
            else -> cleaned
        }
    }

    /** Heartbeat persistence is throttled so it never becomes IO pressure. */
    fun shouldPersistHeartbeat(
        lastPersistedAt: Long,
        now: Long,
        minIntervalMs: Long = HEARTBEAT_MIN_INTERVAL_MS
    ): Boolean = lastPersistedAt <= 0L || now - lastPersistedAt >= minIntervalMs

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
