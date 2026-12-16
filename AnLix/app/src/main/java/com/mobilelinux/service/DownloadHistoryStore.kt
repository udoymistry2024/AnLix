package com.mobilelinux.service

import android.content.Context
import com.mobilelinux.service.PackageInstallationManager.InstallOperation
import com.mobilelinux.service.PackageInstallationManager.InstallPhase
import com.mobilelinux.service.PackageInstallationManager.QueueEntry
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps the Downloads screen's Installed and Error tabs alive across process death.
 * Bounded and JSON-backed (SharedPreferences) so no persistence dependency enters
 * the service layer.
 *
 * Only terminal outcomes are stored. The pending install queue is deliberately left
 * out: after a force-stop there is no guarantee the PRoot service is alive to serve
 * it, and silently resurrecting installs the user effectively aborted risks a wall
 * of failures in the Error tab and a wedged apt/dpkg state.
 */
object DownloadHistoryStore {

    private const val PREFS_NAME = "downloads_state"
    private const val KEY_HISTORY = "history"
    private const val KEY_PROVENANCE = "provenance"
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
                    put("log", entry.errorLog?.take(MAX_LOG_CHARS) ?: "")
                })
            }
            prefs(context).edit().putString(KEY_HISTORY, array.toString()).apply()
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
            prefs(context).edit().putString(KEY_PROVENANCE, array.toString()).apply()
        } catch (ignored: Exception) {
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
