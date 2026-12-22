package com.anlix.shell.terminal

import android.content.Context
import android.util.Log
import com.anlix.shell.AnLixApp
import com.anlix.shell.runtime.UbuntuRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Manages all active terminal sessions.
 * Acts as the single source of truth for session state.
 */
sealed interface CreateSessionResult {
    data class Created(val session: TerminalSession) : CreateSessionResult
    data class CapReached(val existing: TerminalSession, val cap: Int) : CreateSessionResult
    data class Failed(val session: TerminalSession) : CreateSessionResult
}

class TerminalManager(private val context: Context) {

    @Volatile private var lastInputDropToastAt: Long = 0L
    private val TAG = "TerminalManager"
    private val runtime = UbuntuRuntime.getInstance(context)

    private val _sessions = MutableStateFlow<List<TerminalSession>>(emptyList())
    val sessions: StateFlow<List<TerminalSession>> = _sessions.asStateFlow()

    private val _activeSessionId = MutableStateFlow<String?>(null)
    val activeSessionId: StateFlow<String?> = _activeSessionId.asStateFlow()

    private val _sessionReadyFlow = MutableSharedFlow<String>(replay = 1, extraBufferCapacity = 16)
    val sessionReadyFlow: SharedFlow<String> = _sessionReadyFlow.asSharedFlow()

    // Map of session ID -> active process. Mutated from main, IO and reader
    // threads, so it must be concurrent.
    private val sessionProcesses = java.util.concurrent.ConcurrentHashMap<String, SessionProcess>()

    /** Serializes _sessions list mutations (read-modify-write). */
    private val sessionsLock = Any()

    /**
     * Serializes session creation against stale-artifact cleanup: cleanup
     * scheduled when the last session closes must not delete files of a
     * session created immediately afterwards.
     */
    private val lifecycleLock = Any()

    private fun updateSessions(transform: (List<TerminalSession>) -> List<TerminalSession>): List<TerminalSession> {
        synchronized(sessionsLock) {
            val updated = transform(_sessions.value)
            _sessions.value = updated
            return updated
        }
    }

    private fun scheduleCleanupIfEmpty() {
        CoroutineScope(Dispatchers.IO).launch {
            synchronized(lifecycleLock) {
                if (_sessions.value.isEmpty() && sessionProcesses.isEmpty()) {
                    runtime.cleanupStaleProotArtifacts()
                }
            }
        }
    }

    /**
     * Fired whenever a session does real work (creation, I/O, resize, close).
     * The foreground service uses this to hold a partial wake lock only while
     * the Linux environment is actually busy, instead of permanently.
     */
    @Volatile
    var onSessionActivity: (() -> Unit)? = null

    @Volatile
    var isRestoringSessions: Boolean = false
        private set

    /**
     * Set only while rebuilding sessions that already exist (storage-change
     * restart): those must come back even if their count is above the
     * current RAM-tier cap. Fresh creation and cold-start restore enforce
     * the cap.
     */
    @Volatile
    private var bypassSessionCap: Boolean = false

    private fun notifyActivity() {
        try {
            onSessionActivity?.invoke()
        } catch (ignored: Exception) {
        }
    }

    /**
     * Estimates dynamic terminal dimensions based on the physical device screen and font size.
     * Prevents processes from starting in legacy 80x24 mode on mobile portrait viewports.
     */
    fun calculateDefaultDimensions(): Pair<Int, Int> {
        return try {
            val dm = context.resources.displayMetrics
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
            val fontSizeSp = prefs.getInt("pref_font_size", 14).toFloat().coerceIn(8f, 32f)

            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                try {
                    typeface = android.graphics.Typeface.createFromAsset(context.assets, "fonts/JetBrainsMono-Regular.ttf")
                } catch (e: Exception) {
                    typeface = android.graphics.Typeface.MONOSPACE
                }
                textSize = fontSizeSp * dm.scaledDensity
                isSubpixelText = true
            }
            val fm = paint.fontMetrics
            val charHeight = fm.descent - fm.ascent
            val charWidth = paint.measureText("M")

            val widthPx = dm.widthPixels
            // Reserved UI height: toolbar (~56dp) + extra keys bar (~88dp) + system bars (~48dp)
            val density = dm.density
            val reservedHeightPx = (56f + 88f + 48f) * density
            val availableHeightPx = (dm.heightPixels - reservedHeightPx).coerceAtLeast(200f)

            val cols = if (charWidth > 0) (widthPx / charWidth).toInt().coerceIn(20, 200) else 46
            val rows = if (charHeight > 0) (availableHeightPx / charHeight).toInt().coerceIn(10, 100) else 42
            Pair(cols, rows)
        } catch (e: Exception) {
            Pair(46, 42)
        }
    }

    /**
     * Creates a new terminal session and starts the Ubuntu process.
     */
    fun createSession(
        name: String? = null,
        cols: Int? = null,
        rows: Int? = null,
        initialDir: String? = null
    ): TerminalSession = synchronized(lifecycleLock) {
        // RAM-tier session cap: each session is a PRoot process tree plus a
        // scrollback buffer. At the cap, hand back the active session with
        // an explanation instead of spawning another process (or crashing).
        val cap = AnLixApp.maxTerminalSessions
        if (!bypassSessionCap && _sessions.value.size >= cap) {
            val existing = _sessions.value.firstOrNull { it.id == _activeSessionId.value }
                ?: _sessions.value.last()
            _activeSessionId.value = existing.id
            Log.w(TAG, "Session cap reached ($cap); refusing new session")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(
                    context,
                    "Session limit reached ($cap for this device's RAM). " +
                        "Close a session to open a new one.",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
            return@synchronized existing
        }
        val (defCols, defRows) = calculateDefaultDimensions()
        val effectiveCols = cols?.takeIf { it > 0 } ?: defCols
        val effectiveRows = rows?.takeIf { it > 0 } ?: defRows

        val sessionNumber = _sessions.value.size + 1
        val session = TerminalSession.createNamed(
            name?.trim()?.takeIf { it.isNotEmpty() } ?: "Session $sessionNumber"
        )
        session.workingDir = initialDir?.takeIf { it.isNotBlank() }

        try {
            val process = runtime.createSessionProcess(
                sessionId = session.id,
                cols = effectiveCols,
                rows = effectiveRows,
                initialWorkingDir = initialDir
            )
            val sessionProcess = SessionProcess(session, process)
            sessionProcess.terminalBuffer.resize(effectiveCols, effectiveRows)
            sessionProcesses[session.id] = sessionProcess
            session.isAlive = true

            // Start background I/O reader for this session immediately
            startSessionReader(sessionProcess)

            Log.d(TAG, "Created session: ${session.id} (${session.name}) in ${initialDir ?: "default"} with size ${effectiveCols}x$effectiveRows")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create session process: ${e.message}", e)
            session.isAlive = false
            session.errorMessage = e.message ?: "Process creation failed"
        }

        updateSessions { it + session }

        // A session whose process failed to spawn must not be persisted:
        // it would be "restored" as a dead entry on every launch.
        if (session.isAlive) {
            SessionRepository.add(
                context,
                SessionSpec(
                    id = session.id,
                    name = session.name,
                    workingDir = session.workingDir,
                    createdAt = session.createdAt
                )
            )
        }
        notifyActivity()

        // Always activate newly created session so UI immediately switches to it
        _activeSessionId.value = session.id

        session
    }

    /**
     * Recreates the persisted session list after a process restart.
     * PTYs cannot be resumed, so each entry becomes a fresh shell with the
     * same name and starting directory.
     */
    suspend fun restoreSessionsAsync(specs: List<SessionSpec>): Int {
        if (specs.isEmpty() || _sessions.value.isNotEmpty()) return 0
        isRestoringSessions = true
        try {
            // Do not clear the persisted list up front: if the process is
            // killed mid-restore, the not-yet-restored entries must survive.
            // Each old entry is removed only after its replacement is live
            // (createSession persists the new entry itself).
            var restored = 0
            for (spec in specs) {
                // Respect the RAM-tier cap on restore too; entries beyond
                // the cap stay persisted instead of being dropped.
                if (_sessions.value.size >= AnLixApp.maxTerminalSessions) {
                    Log.w(
                        TAG,
                        "Session cap reached during restore; " +
                            "${specs.size - restored} persisted session(s) left for later"
                    )
                    break
                }
                try {
                    val session = createSessionAsync(name = spec.name, initialDir = spec.workingDir)
                    if (session.isAlive) {
                        SessionRepository.remove(context, spec.id)
                        restored++
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to restore session '${spec.name}': ${e.message}")
                }
            }
            Log.d(TAG, "Restored $restored/${specs.size} persisted session(s)")
            return restored
        } finally {
            isRestoringSessions = false
        }
    }

    /**
     * Rebuilds every open session so each new PRoot process re-binds /sdcard
     * with the storage access that was just granted. Existing PTYs keep the
     * mount they started with, so a restart is the only way to apply it live.
     */
    suspend fun restartSessionsForStorageChange(): Int = withContext(Dispatchers.IO) {
        val specs = _sessions.value.map {
            SessionSpec(
                id = it.id,
                name = it.name,
                workingDir = it.workingDir,
                createdAt = it.createdAt
            )
        }
        if (specs.isEmpty()) return@withContext 0

        isRestoringSessions = true
        bypassSessionCap = true
        try {
            sessionProcesses.values.forEach { it.kill() }
            sessionProcesses.clear()
            updateSessions { emptyList() }
            _activeSessionId.value = null
            // Persisted entries are removed one by one as replacements come
            // up, so a kill mid-restart does not lose the remaining sessions.

            var restarted = 0
            for (spec in specs) {
                try {
                    val session = createSession(name = spec.name, initialDir = spec.workingDir)
                    if (session.isAlive) {
                        SessionRepository.remove(context, spec.id)
                        restarted++
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to restart session '${spec.name}': ${e.message}")
                }
            }
            Log.d(TAG, "Restarted $restarted/${specs.size} session(s) for storage change")
            restarted
        } finally {
            bypassSessionCap = false
            isRestoringSessions = false
        }
    }

    /**
     * Asynchronously creates a session on Dispatchers.IO to prevent freezing the UI thread / splash screen.
     */
    /** Typed variant: callers can tell cap/failure from a real new session. */
    fun createSessionResult(
        name: String? = null,
        cols: Int? = null,
        rows: Int? = null,
        initialDir: String? = null
    ): CreateSessionResult {
        val before = _sessions.value.map { it.id }.toSet()
        val session = createSession(name, cols, rows, initialDir)
        return when {
            session.id in before ->
                CreateSessionResult.CapReached(session, AnLixApp.maxTerminalSessions)
            !session.isAlive -> CreateSessionResult.Failed(session)
            else -> CreateSessionResult.Created(session)
        }
    }

    suspend fun createSessionAsync(
        name: String? = null,
        cols: Int? = null,
        rows: Int? = null,
        initialDir: String? = null
    ): TerminalSession =
        withContext(Dispatchers.IO) {
            createSession(name, cols, rows, initialDir)
        }

    private fun startSessionReader(sessionProcess: SessionProcess) {
        // Wire terminal emulator response (e.g. cursor position report) to session stdin
        sessionProcess.terminalBuffer.onResponse = { data ->
            sendInput(sessionProcess.session.id, data)
        }

        sessionProcess.terminalBuffer.onOutputReceived = { hasPrompt ->
            if (hasPrompt) {
                _sessionReadyFlow.tryEmit(sessionProcess.session.id)
            }
        }

        sessionProcess.writerJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                for (chunk in sessionProcess.inputQueue) {
                    try {
                        sessionProcess.outputStream.write(chunk)
                        sessionProcess.outputStream.flush()
                        notifyActivity()
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to write input to session ${sessionProcess.session.id}: ${e.message}")
                        break
                    }
                }
            } catch (ignored: Exception) {
                // Queue closed on kill.
            }
        }

        sessionProcess.readerJob = CoroutineScope(Dispatchers.IO).launch {
            val buffer = ByteArray(4096)
            val inputStream = sessionProcess.inputStream
            try {
                while (isActive) {
                    val bytesRead = inputStream.read(buffer)
                    if (bytesRead == -1) break
                    if (bytesRead > 0) {
                        notifyActivity()
                        val data = buffer.copyOf(bytesRead)
                        sessionProcess.terminalBuffer.processOutput(data)
                        if (sessionProcess.terminalBuffer.hasAnyVisibleContent()) {
                            _sessionReadyFlow.tryEmit(sessionProcess.session.id)
                        }
                    }
                }
            } catch (e: Exception) {
                // Stream closed
            }

            // Shell process terminated (e.g. exit command or EOF). Remove the
            // session here so persisted state stays correct even when no UI is
            // attached, then let the UI react (e.g. stop the service when none remain).
            val wasKilled = sessionProcess.isKilled
            withContext(Dispatchers.Main) {
                if (!wasKilled) {
                    closeSession(sessionProcess.session.id, autoCreateFallback = false)
                    sessionProcess.onProcessExited?.invoke()
                }
            }
        }
    }

    /**
     * Returns the [SessionProcess] for a given session ID.
     */
    fun getSessionProcess(sessionId: String): SessionProcess? {
        return sessionProcesses[sessionId]
    }

    /**
     * Switches the active session.
     */
    fun setActiveSession(sessionId: String) {
        if (_sessions.value.any { it.id == sessionId }) {
            _activeSessionId.value = sessionId
            Log.d(TAG, "Active session: $sessionId")
        }
    }

    /**
     * Renames a session.
     */
    fun renameSession(sessionId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        updateSessions { current ->
            current.map { session ->
                if (session.id == sessionId) session.copy(name = trimmed) else session
            }
        }
        SessionRepository.rename(context, sessionId, trimmed)
    }

    /**
     * Closes and removes a session.
     * @param sessionId The ID of the session to close
     * @param autoCreateFallback If true, creates a new session when none remain. Default is false (allows session count to reach 0).
     * @return Number of remaining sessions.
     */
    fun closeSession(sessionId: String, autoCreateFallback: Boolean = false): Int {
        sessionProcesses[sessionId]?.kill()
        sessionProcesses.remove(sessionId)
        SessionRepository.remove(context, sessionId)

        val updated = updateSessions { current -> current.filter { it.id != sessionId } }

        // Switch to another session if the active one was closed
        if (_activeSessionId.value == sessionId) {
            _activeSessionId.value = updated.lastOrNull()?.id
        }

        // When all sessions have closed, clean up stale sockets and locks.
        // Guarded so a session created right after is not cleaned up under.
        if (updated.isEmpty()) {
            scheduleCleanupIfEmpty()
        }

        // Keep at least one session alive only if explicitly requested
        if (autoCreateFallback && updated.isEmpty()) {
            createSession("Main")
            return _sessions.value.size
        }

        Log.d(TAG, "Closed session: $sessionId, remaining: ${updated.size}")
        return updated.size
    }

    /**
     * Sends input (text/keypress) to the active session.
     */
    /** Returns false when input was dropped (dead session / full queue). */
    fun sendInput(sessionId: String, input: ByteArray): Boolean {
        // Enqueue only: the actual PTY write happens on the session's writer
        // coroutine and can block on a full PTY buffer, which must never
        // stall the main thread or the output reader (chain9).
        val sessionProcess = sessionProcesses[sessionId] ?: return false
        if (sessionProcess.isKilled) return false
        val sent = sessionProcess.inputQueue.trySend(input.copyOf()).isSuccess
        if (!sent) {
            // Never drop silently: a lost paste/keypress looks like a hang.
            Log.w(TAG, "Input dropped for session $sessionId (queue full)")
            val now = System.currentTimeMillis()
            if (now - lastInputDropToastAt > 5_000L) {
                lastInputDropToastAt = now
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(
                        context,
                        "Terminal input dropped — the session is not reading. Try again.",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        return sent
    }

    /**
     * Sends a special key sequence to the active session.
     */
    fun sendKey(sessionId: String, key: SpecialKey) {
        sendInput(sessionId, key.bytes)
    }

    /**
     * Updates terminal dimensions when screen size changes.
     */
    fun resizeSession(sessionId: String, cols: Int, rows: Int) {
        if (cols <= 0 || rows <= 0) return
        val sessionProcess = sessionProcesses[sessionId] ?: return
        sessionProcess.terminalBuffer.resize(cols, rows)
        // Send dynamic resize control sequence to PTY bridge (\x00\x1B[9999;rows;colsR\x00)
        val resizeBytes = byteArrayOf(0, 27) + "[9999;${rows};${cols}R".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0)
        sendInput(sessionId, resizeBytes)
        Log.d(TAG, "Resized session $sessionId to ${cols}x$rows")
    }

    /**
     * Kills all sessions (called on service stop).
     *
     * @param clearPersisted When true the persisted restore list is wiped too —
     * used when the user explicitly stops the environment. A plain process
     * death keeps the list so sessions can be restored on next launch.
     */
    fun killAllSessions(clearPersisted: Boolean = true) {
        sessionProcesses.values.forEach { it.kill() }
        sessionProcesses.clear()
        updateSessions { emptyList() }
        _activeSessionId.value = null
        if (clearPersisted) {
            SessionRepository.clear(context)
        }
        scheduleCleanupIfEmpty()
        Log.d(TAG, "All sessions killed and proot artifacts cleaned")
    }

    /**
     * Trims scrollback history across all active and background sessions during memory pressure.
     */
    fun trimAllSessionsMemory(maxLines: Int) {
        sessionProcesses.values.forEach { sp ->
            sp.terminalBuffer.trimHistory(maxLines)
        }
        Log.d(TAG, "Trimmed scrollback across all ${sessionProcesses.size} sessions to $maxLines lines")
    }

    /**
     * Returns count of alive sessions.
     */
    fun getAliveSessionCount(): Int {
        return sessionProcesses.values.count { it.isAlive }
    }

    companion object {
        @Volatile
        private var instance: TerminalManager? = null

        fun getInstance(context: Context): TerminalManager {
            return instance ?: synchronized(this) {
                instance ?: TerminalManager(context.applicationContext).also { instance = it }
            }
        }
    }
}

/**
 * Special terminal key sequences.
 */
enum class SpecialKey(val bytes: ByteArray) {
    CTRL_C(byteArrayOf(3)),
    CTRL_D(byteArrayOf(4)),
    CTRL_L(byteArrayOf(12)),
    CTRL_Z(byteArrayOf(26)),
    TAB(byteArrayOf(9)),
    ESC(byteArrayOf(27)),
    ENTER(byteArrayOf(13)),
    BACKSPACE(byteArrayOf(127)),
    ARROW_UP(byteArrayOf(27, 91, 65)),
    ARROW_DOWN(byteArrayOf(27, 91, 66)),
    ARROW_RIGHT(byteArrayOf(27, 91, 67)),
    ARROW_LEFT(byteArrayOf(27, 91, 68)),
    PAGE_UP(byteArrayOf(27, 91, 53, 126)),
    PAGE_DOWN(byteArrayOf(27, 91, 54, 126)),
    HOME(byteArrayOf(27, 91, 72)),
    END(byteArrayOf(27, 91, 70)),
    DELETE(byteArrayOf(27, 91, 51, 126));

    companion object {
        fun ctrl(char: Char): ByteArray {
            val code = char.code and 0x1F
            return byteArrayOf(code.toByte())
        }
    }
}
