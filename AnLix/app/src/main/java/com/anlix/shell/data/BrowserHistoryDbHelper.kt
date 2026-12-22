package com.anlix.shell.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class BrowserHistoryItem(
    val id: Long,
    val title: String,
    val url: String,
    val timestamp: Long
)

/**
 * Local SQLite storage for AnLix Dev Browser history.
 * Zero-cloud, strictly private on-device browsing record with manual cleanup.
 */
class BrowserHistoryDbHelper(context: Context) : SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                url TEXT NOT NULL,
                visited_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_history_visited_at ON history(visited_at DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Non-destructive: history is user data. Ensure the schema exists
        // and scrub credential-bearing query params stored by older builds.
        onCreate(db)
        if (oldVersion < 2) {
            runCatching {
                db.query("history", arrayOf("id", "url"), null, null, null, null, null).use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val url = c.getString(1) ?: continue
                        val clean = sanitizeUrl(url)
                        if (clean != url) {
                            val values = ContentValues().apply { put("url", clean) }
                            db.update("history", values, "id = ?", arrayOf(id.toString()))
                        }
                    }
                }
            }
        }
    }

    fun addHistory(title: String, rawUrl: String) {
        if (rawUrl.isBlank() || rawUrl == "about:blank" || rawUrl.startsWith("data:")) return
        // Never persist credentials embedded in the URL (Jupyter ?token=…).
        val url = sanitizeUrl(rawUrl)

        try {
            val displayTitle = if (title.isBlank() || title.startsWith("http://") || title.startsWith("https://")) {
                url
            } else {
                title
            }
            val now = System.currentTimeMillis()
            val db = writableDatabase

            // If identical URL visited, remove old row to bump to top
            db.delete("history", "url = ?", arrayOf(url))

            val values = ContentValues().apply {
                put("title", displayTitle)
                put("url", url)
                put("visited_at", now)
            }
            db.insert("history", null, values)

            // Keep table capped at max 1000 items to avoid storage growth
            db.execSQL("DELETE FROM history WHERE id NOT IN (SELECT id FROM history ORDER BY visited_at DESC LIMIT 1000)")
        } catch (ignored: Exception) {}
    }

    fun getHistory(query: String? = null): List<BrowserHistoryItem> {
        val list = mutableListOf<BrowserHistoryItem>()
        try {
            val db = readableDatabase
            val cursor = if (query.isNullOrBlank()) {
                db.query(
                    "history",
                    arrayOf("id", "title", "url", "visited_at"),
                    null,
                    null,
                    null,
                    null,
                    "visited_at DESC",
                    "300"
                )
            } else {
                // Escape LIKE wildcards so a search for "100%" or "a_b"
                // matches literally instead of matching everything.
                val escaped = query.trim()
                    .replace("\\", "\\\\")
                    .replace("%", "\\%")
                    .replace("_", "\\_")
                val q = "%$escaped%"
                db.query(
                    "history",
                    arrayOf("id", "title", "url", "visited_at"),
                    "title LIKE ? ESCAPE '\\' OR url LIKE ? ESCAPE '\\'",
                    arrayOf(q, q),
                    null,
                    null,
                    "visited_at DESC",
                    "300"
                )
            }

            cursor.use { c ->
                val idCol = c.getColumnIndexOrThrow("id")
                val titleCol = c.getColumnIndexOrThrow("title")
                val urlCol = c.getColumnIndexOrThrow("url")
                val timeCol = c.getColumnIndexOrThrow("visited_at")

                while (c.moveToNext()) {
                    list.add(
                        BrowserHistoryItem(
                            id = c.getLong(idCol),
                            title = c.getString(titleCol),
                            url = c.getString(urlCol),
                            timestamp = c.getLong(timeCol)
                        )
                    )
                }
            }
        } catch (ignored: Exception) {}
        return list
    }

    fun deleteItem(id: Long): Boolean {
        return try {
            writableDatabase.delete("history", "id = ?", arrayOf(id.toString())) > 0
        } catch (e: Exception) {
            false
        }
    }

    fun clearAllHistory(): Boolean {
        return try {
            writableDatabase.delete("history", null, null) >= 0
        } catch (e: Exception) {
            false
        }
    }

    companion object {
        private const val DATABASE_NAME = "dev_browser_history.db"
        private const val DATABASE_VERSION = 2

        private val SENSITIVE_PARAMS = setOf(
            "token", "access_token", "refresh_token", "id_token", "api_key",
            "apikey", "password", "passwd", "secret", "auth", "session",
            "sessionid", "key", "code", "signature", "sig", "token_type"
        )

        /**
         * Strips credential-bearing query/fragment parameters from a URL
         * before it is stored. Pure string work so it is unit-testable.
         */
        internal fun sanitizeUrl(url: String): String {
            val hashIndex = url.indexOf('#')
            val beforeHash = if (hashIndex >= 0) url.substring(0, hashIndex) else url
            val fragment = if (hashIndex >= 0) url.substring(hashIndex + 1) else null
            val queryIndex = beforeHash.indexOf('?')
            val base = if (queryIndex >= 0) beforeHash.substring(0, queryIndex) else beforeHash
            val query = if (queryIndex >= 0) beforeHash.substring(queryIndex + 1) else null

            fun cleanParams(params: String?): String? {
                if (params.isNullOrEmpty()) return null
                val kept = params.split('&').filter { part ->
                    val name = part.substringBefore('=').lowercase()
                    name.isNotEmpty() && name !in SENSITIVE_PARAMS
                }
                return kept.takeIf { it.isNotEmpty() }?.joinToString("&")
            }

            val cleanQuery = cleanParams(query)
            // Fragments that look like params (OAuth implicit flow) get the
            // same treatment; plain anchors are kept.
            val cleanFragment = if (fragment != null && fragment.contains('=')) {
                cleanParams(fragment)
            } else {
                fragment
            }
            return buildString {
                append(base)
                if (cleanQuery != null) append('?').append(cleanQuery)
                if (!cleanFragment.isNullOrEmpty()) append('#').append(cleanFragment)
            }
        }

        @Volatile
        private var instance: BrowserHistoryDbHelper? = null

        fun getInstance(context: Context): BrowserHistoryDbHelper {
            return instance ?: synchronized(this) {
                instance ?: BrowserHistoryDbHelper(context.applicationContext).also { instance = it }
            }
        }
    }
}
