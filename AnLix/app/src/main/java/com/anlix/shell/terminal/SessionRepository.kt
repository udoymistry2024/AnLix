package com.anlix.shell.terminal

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight persisted description of a terminal session.
 *
 * A PRoot PTY cannot survive process death, so only the shell's identity and
 * starting directory are restored; shell history itself lives in the guest
 * rootfs (`.bash_history`) and therefore persists independently.
 */
data class SessionSpec(
    val id: String,
    val name: String,
    val workingDir: String?,
    val createdAt: Long
)

/**
 * Stores the last known session list so sessions can be recreated after the
 * app process is killed. Bounded and JSON-backed (SharedPreferences) to avoid
 * pulling a DataStore dependency into the terminal layer.
 */
object SessionRepository {

    private const val PREFS_NAME = "session_store"
    private const val KEY_SESSIONS = "sessions"
    private const val MAX_SESSIONS = 32

    @Synchronized
    fun load(context: Context): List<SessionSpec> {
        val raw = prefs(context).getString(KEY_SESSIONS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    val name = obj.optString("name")
                    if (id.isBlank() || name.isBlank()) continue
                    add(
                        SessionSpec(
                            id = id,
                            name = name,
                            workingDir = obj.optString("cwd").takeIf { it.isNotBlank() },
                            createdAt = obj.optLong("createdAt", 0L)
                        )
                    )
                }
            }.distinctBy { it.id }.takeLast(MAX_SESSIONS)
        } catch (ignored: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun save(context: Context, specs: List<SessionSpec>) {
        try {
            val array = JSONArray()
            specs.filter { it.id.isNotBlank() && it.name.isNotBlank() }
                .distinctBy { it.id }
                .takeLast(MAX_SESSIONS).forEach { spec ->
                array.put(JSONObject().apply {
                    put("id", spec.id)
                    put("name", spec.name)
                    put("cwd", spec.workingDir ?: "")
                    put("createdAt", spec.createdAt)
                })
            }
            // commit(), not apply(): a process kill right after creating a
            // session must not lose the restore entry.
            prefs(context).edit().putString(KEY_SESSIONS, array.toString()).commit()
        } catch (ignored: Exception) {
        }
    }

    @Synchronized
    fun add(context: Context, spec: SessionSpec) {
        if (spec.id.isBlank() || spec.name.isBlank()) return
        val updated = load(context).filterNot { it.id == spec.id } + spec
        save(context, updated)
    }

    @Synchronized
    fun remove(context: Context, sessionId: String) {
        save(context, load(context).filterNot { it.id == sessionId })
    }

    @Synchronized
    fun rename(context: Context, sessionId: String, newName: String) {
        // A blank name would make load() drop the session on next launch.
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        save(context, load(context).map { if (it.id == sessionId) it.copy(name = trimmed) else it })
    }

    @Synchronized
    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_SESSIONS).commit()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
