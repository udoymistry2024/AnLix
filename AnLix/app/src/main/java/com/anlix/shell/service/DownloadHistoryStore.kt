package com.anlix.shell.service

import android.content.Context
import com.anlix.shell.service.PackageInstallationManager.InstallOperation
import com.anlix.shell.service.PackageInstallationManager.InstallPhase
import com.anlix.shell.service.PackageInstallationManager.QueueEntry
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps the Downloads screen's Installed and Error tabs alive across process death.
 * Bounded and JSON-backed (SharedPreferences) so no persistence dependency enters
 * the service layer.
 *
 * Terminal outcomes, provenance and the pending install queue are stored.
 * The queue is persisted so an LMK/phantom-process kill mid-install does not
 * silently lose work the user queued: on the next launch the interrupted
 * package is recorded as failed and the still-queued packages resume one at
 * a time (each install's preflight repairs dpkg state first).
 */
object DownloadHistoryStore {

    private const val PREFS_NAME = "downloads_state"
    private const val KEY_HISTORY = "history"
    private const val KEY_PROVENANCE = "provenance"
    private const val KEY_PENDING_QUEUE = "pending_queue"
    private const val KEY_ATTEMPT_LEDGER = "attempt_ledger"
    private const val KEY_QUEUE_PAUSE = "queue_pause"
    private const val MAX_LEDGER_ENTRIES = 60
    private const val MAX_ENTRIES = 30
    private const val MAX_PROVENANCE = 400
    private const val MAX_LOG_CHARS = 3000

    @Synchronized
    fun loadHistory(context: Context): List<QueueEntry> {
        val raw = prefs(context).getString(KEY_HISTORY, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    val name = obj.optString("name")
                    val phase = runCatching { InstallPhase.valueOf(obj.optString("phase")) }.getOrNull()
                    val operation =
                        runCatching { InstallOperation.valueOf(obj.optString("op")) }.getOrNull()
                    if (id.isBlank() || name.isBlank() || phase == null || operation == null) continue
                    add(
                        QueueEntry(
                            packageId = id,
                            name = name,
                            phase = phase,
                            percent = obj.optInt("percent", -1),
                            stage = obj.optString("stage"),
                            queuePosition = 0,
                            startedAt = obj.optLong("started", 0L),
                            finishedAt = obj.optLong("at", 0L),
                            errorLog = obj.optString("log").takeIf { it.isNotBlank() },
                            operation = operation
                        )
                    )
                }
            }.takeLast(MAX_ENTRIES)
        } catch (ignored: Exception) {
            emptyList()
        }
    }

    /**
     * Persisted history as plain text, oldest first, for the one-time
     * migration into the guest-visible install log (~/anlix-logs/install.log).
     * Before that mirror existed these error logs lived only here, capped at
     * [MAX_LOG_CHARS] each, reachable solely through Share logs. Redaction
     * and size capping are the mirror's job; this only renders the record.
     */
    @Synchronized
    fun legacyInstallLogText(context: Context): String {
        val entries = loadHistory(context)
            .sortedBy { it.finishedAt ?: it.startedAt }
        if (entries.isEmpty()) return ""
        val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
        return buildString {
            for (entry in entries) {
                append("\n--- ")
                append(entry.operation.name.lowercase()).append(' ')
                append(entry.name).append(" (").append(entry.packageId).append(") ")
                append(entry.phase.name.lowercase())
                (entry.finishedAt ?: entry.startedAt).takeIf { it > 0L }?.let {
                    append(" · ").append(format.format(java.util.Date(it)))
                }
                append(" ---\n")
                if (entry.stage.isNotBlank()) append(entry.stage).append('\n')
                entry.errorLog?.takeIf { it.isNotBlank() }?.let {
                    append(it.trimEnd('\n')).append('\n')
                }
            }
        }
    }

    @Synchronized
    fun saveHistory(context: Context, entries: List<QueueEntry>) {
        try {
            val array = JSONArray()
            entries.take(MAX_ENTRIES).forEach { entry ->
                array.put(JSONObject().apply {
                    put("id", entry.packageId)
                    put("name", entry.name)
                    put("op", entry.operation.name)
                    put("phase", entry.phase.name)
                    put("stage", entry.stage)
                    put("percent", entry.percent)
                    put("started", entry.startedAt)
                    put("at", entry.finishedAt ?: 0L)
                    put("log", entry.errorLog?.let {
                        com.anlix.shell.util.InstallLogFormat.preview(it, MAX_LOG_CHARS)
                    } ?: "")
                })
            }
            prefs(context).edit().putString(KEY_HISTORY, array.toString()).commit()
        } catch (ignored: Exception) {
        }
    }

    /**
     * Package id -> when AnLix installed it. An id with no entry here was already
     * present in the Ubuntu rootfs, which is what the Installed tab labels as
     * "already in Ubuntu".
     */
    @Synchronized
    fun loadProvenance(context: Context): Map<String, Long> {
        val raw = prefs(context).getString(KEY_PROVENANCE, null) ?: return emptyMap()
        return try {
            val array = JSONArray(raw)
            buildMap {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    if (id.isBlank()) continue
                    put(id, obj.optLong("at", 0L))
                }
            }
        } catch (ignored: Exception) {
            emptyMap()
        }
    }

    @Synchronized
    fun saveProvenance(context: Context, stamps: Map<String, Long>) {
        try {
            val array = JSONArray()
            stamps.entries.sortedByDescending { it.value }.take(MAX_PROVENANCE).forEach { (id, at) ->
                array.put(JSONObject().apply {
                    put("id", id)
                    put("at", at)
                })
            }
            prefs(context).edit().putString(KEY_PROVENANCE, array.toString()).commit()
        } catch (ignored: Exception) {
        }
    }

    /**
     * Snapshot of install work that was running/queued/paused when last
     * persisted. The heartbeat fields describe the running install at the
     * last watchdog sample, so a crash report can show how far it got and
     * how much memory was free when the process died.
     */
    data class PendingQueue(
        val runningId: String?,
        val runningStartedAt: Long,
        val queuedIds: List<String>,
        val savedAt: Long,
        val pausedIds: List<String> = emptyList(),
        val runningPercent: Int = -1,
        val runningStage: String = "",
        val childCount: Int = -1,
        val availMemMb: Long = -1L,
        val heartbeatAt: Long = 0L
    )

    @Synchronized
    fun savePendingQueue(
        context: Context,
        runningId: String?,
        runningStartedAt: Long,
        queuedIds: List<String>,
        pausedIds: List<String> = emptyList()
    ) {
        try {
            // Keep the last heartbeat for the same running package; a queue
            // mutation must not erase the crash evidence it carries.
            val heartbeat = loadPendingQueue(context)?.takeIf {
                it.runningId == runningId && runningId != null
            }
            val obj = JSONObject().apply {
                put("running", runningId ?: "")
                put("runningStartedAt", runningStartedAt)
                put("queued", JSONArray(queuedIds))
                put("paused", JSONArray(pausedIds))
                put("savedAt", System.currentTimeMillis())
                if (heartbeat != null) {
                    put("runningPercent", heartbeat.runningPercent)
                    put("runningStage", heartbeat.runningStage)
                    put("childCount", heartbeat.childCount)
                    put("availMemMb", heartbeat.availMemMb)
                    put("heartbeatAt", heartbeat.heartbeatAt)
                }
            }
            // commit(), not apply(): this record exists precisely for the
            // process being killed without warning, and an async apply()
            // may never reach disk before that kill.
            prefs(context).edit().putString(KEY_PENDING_QUEUE, obj.toString()).commit()
        } catch (ignored: Exception) {
        }
    }

    /**
     * Watchdog heartbeat for the running install. Throttled to
     * [InstallQueueOps.HEARTBEAT_MIN_INTERVAL_MS] and commit()ed: the last
     * sample before an LMK kill is exactly the one that must survive.
     * Returns true when a sample was persisted.
     */
    @Synchronized
    fun updatePendingHeartbeat(
        context: Context,
        runningId: String,
        percent: Int,
        stage: String,
        childCount: Int,
        availMemMb: Long,
        now: Long = System.currentTimeMillis()
    ): Boolean {
        return try {
            val raw = prefs(context).getString(KEY_PENDING_QUEUE, null) ?: return false
            val obj = JSONObject(raw)
            if (obj.optString("running") != runningId) return false
            if (!InstallQueueOps.shouldPersistHeartbeat(obj.optLong("heartbeatAt", 0L), now)) {
                return false
            }
            obj.put("runningPercent", percent)
            obj.put("runningStage", stage.take(200))
            obj.put("childCount", childCount)
            obj.put("availMemMb", availMemMb)
            obj.put("heartbeatAt", now)
            prefs(context).edit().putString(KEY_PENDING_QUEUE, obj.toString()).commit()
            true
        } catch (ignored: Exception) {
            false
        }
    }

    @Synchronized
    fun loadPendingQueue(context: Context): PendingQueue? {
        val raw = prefs(context).getString(KEY_PENDING_QUEUE, null) ?: return null
        return try {
            val obj = JSONObject(raw)
            fun ids(key: String): List<String> {
                val array = obj.optJSONArray(key) ?: JSONArray()
                return buildList {
                    for (i in 0 until array.length()) {
                        array.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }.distinct()
            }
            val queued = ids("queued")
            val paused = ids("paused")
            val running = obj.optString("running").takeIf { it.isNotBlank() }
            if (running == null && queued.isEmpty() && paused.isEmpty()) null else PendingQueue(
                runningId = running,
                runningStartedAt = obj.optLong("runningStartedAt", 0L),
                queuedIds = queued.filter { it != running },
                savedAt = obj.optLong("savedAt", 0L),
                pausedIds = paused.filter { it != running },
                runningPercent = obj.optInt("runningPercent", -1),
                runningStage = obj.optString("runningStage"),
                childCount = obj.optInt("childCount", -1),
                availMemMb = obj.optLong("availMemMb", -1L),
                heartbeatAt = obj.optLong("heartbeatAt", 0L)
            )
        } catch (ignored: Exception) {
            null
        }
    }

    @Synchronized
    fun clearPendingQueue(context: Context) {
        try {
            prefs(context).edit().remove(KEY_PENDING_QUEUE).commit()
        } catch (ignored: Exception) {
        }
    }

    // --- Crash-loop guard state --------------------------------------------
    // The attempt ledger and the queue pause must survive the very kill
    // they describe, so every write here is commit()ed.

    @Synchronized
    fun loadAttemptLedger(context: Context): Map<String, InstallQueueOps.AttemptRecord> {
        val raw = prefs(context).getString(KEY_ATTEMPT_LEDGER, null) ?: return emptyMap()
        return try {
            val array = JSONArray(raw)
            buildMap {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    if (id.isBlank()) continue
                    put(
                        id,
                        InstallQueueOps.AttemptRecord(
                            packageId = id,
                            interruptCount = obj.optInt("count", 0),
                            lastInterruptedAt = obj.optLong("last", 0L)
                        )
                    )
                }
            }
        } catch (ignored: Exception) {
            emptyMap()
        }
    }

    @Synchronized
    fun saveAttemptLedger(
        context: Context,
        ledger: Map<String, InstallQueueOps.AttemptRecord>
    ) {
        try {
            val array = JSONArray()
            ledger.values
                .sortedByDescending { it.lastInterruptedAt }
                .take(MAX_LEDGER_ENTRIES)
                .forEach { record ->
                    array.put(JSONObject().apply {
                        put("id", record.packageId)
                        put("count", record.interruptCount)
                        put("last", record.lastInterruptedAt)
                    })
                }
            prefs(context).edit().putString(KEY_ATTEMPT_LEDGER, array.toString()).commit()
        } catch (ignored: Exception) {
        }
    }

    /** Manual retry / success / discard: forget one package's interruptions. */
    @Synchronized
    fun clearAttempt(context: Context, packageId: String) {
        val ledger = loadAttemptLedger(context)
        if (packageId in ledger) {
            saveAttemptLedger(context, InstallQueueOps.ledgerAfterManualRetry(ledger, packageId))
        }
    }

    /** Global queue pause: held work waits for an explicit user Resume. */
    data class QueuePauseState(
        val paused: Boolean,
        val reason: String?,
        val pausedAt: Long,
        val pausedIds: List<String>
    )

    @Synchronized
    fun loadQueuePause(context: Context): QueuePauseState? {
        val raw = prefs(context).getString(KEY_QUEUE_PAUSE, null) ?: return null
        return try {
            val obj = JSONObject(raw)
            val array = obj.optJSONArray("pausedIds") ?: JSONArray()
            QueuePauseState(
                paused = obj.optBoolean("paused", false),
                reason = obj.optString("reason").takeIf { it.isNotBlank() },
                pausedAt = obj.optLong("pausedAt", 0L),
                pausedIds = buildList {
                    for (i in 0 until array.length()) {
                        array.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }.distinct()
            )
        } catch (ignored: Exception) {
            null
        }
    }

    @Synchronized
    fun saveQueuePause(context: Context, state: QueuePauseState) {
        try {
            if (!state.paused && state.pausedIds.isEmpty()) {
                prefs(context).edit().remove(KEY_QUEUE_PAUSE).commit()
                return
            }
            val obj = JSONObject().apply {
                put("paused", state.paused)
                put("reason", state.reason ?: "")
                put("pausedAt", state.pausedAt)
                put("pausedIds", JSONArray(state.pausedIds))
            }
            prefs(context).edit().putString(KEY_QUEUE_PAUSE, obj.toString()).commit()
        } catch (ignored: Exception) {
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
