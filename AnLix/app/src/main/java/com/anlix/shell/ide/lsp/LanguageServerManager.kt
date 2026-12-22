package com.anlix.shell.ide.lsp

import android.content.Context
import android.util.Log
import com.anlix.shell.AnLixApp
import com.anlix.shell.ide.CodeRunner
import com.anlix.shell.runtime.UbuntuRuntime
import com.anlix.shell.util.StorageHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Owns the single language server the IDE may run (step 6).
 *
 * Rules enforced here:
 * - At most one server process at a time; switching language or project
 *   root stops the previous one first. The user's own backend/frontend
 *   servers in terminals are separate processes and are never touched.
 * - The server only runs while the IDE is in front with a supported file
 *   open: the activity calls [suspend] on pause and [shutdown] on destroy.
 * - Nothing is bundled: if the Libraries package is not installed, the
 *   manager reports [Event.ServerMissing] and the editor keeps its
 *   keyword/local autocomplete.
 * - Crash restart is capped; a server that keeps dying stays off for the
 *   rest of the IDE session instead of looping.
 * - Only the active document is synced (didOpen/didChange/didSave/
 *   didClose), always with the unsaved editor text.
 */
class LanguageServerManager(
    context: Context,
    private val codeRunner: CodeRunner,
    private val onEvent: (Event) -> Unit
) {
    sealed class Event {
        /** Diagnostics for [hostPath] (editor-ready items). */
        data class Diagnostics(val hostPath: String, val items: List<Map<String, Any?>>) : Event()

        /** Supported file, but the Libraries server package is absent. */
        data class ServerMissing(val spec: LanguageServerSpec) : Event()

        /** Server started (or restarted) and the document is synced. */
        data class ServerReady(val spec: LanguageServerSpec) : Event()

        /** Server died and will not be restarted again this session. */
        data class ServerFailed(val spec: LanguageServerSpec) : Event()
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    @Volatile
    private var client: LspClient? = null

    @Volatile
    private var runningSpec: LanguageServerSpec? = null

    @Volatile
    private var runningRootGuest: String? = null

    @Volatile
    private var ready: Boolean = false

    // The document the IDE wants served right now (active tab), kept so a
    // resume/restart can re-sync without the activity re-reading the file.
    @Volatile
    private var desiredFile: File? = null

    @Volatile
    private var desiredRoot: File? = null

    @Volatile
    private var desiredContent: String? = null

    @Volatile
    private var openUri: String? = null

    @Volatile
    private var openLanguageId: String? = null

    @Volatile
    private var documentVersion: Int = 0

    @Volatile
    private var lastSyncedContent: String? = null

    @Volatile
    private var suspended: Boolean = false

    @Volatile
    private var shutDown: Boolean = false

    private var restartAttempts: Int = 0
    private var restartJob: Job? = null
    private val missingNotified = mutableSetOf<String>()
    private val failedNotified = mutableSetOf<String>()

    /** True while a server process is up and initialized. */
    fun isRunning(): Boolean = ready && client?.isAlive == true

    fun runningSpec(): LanguageServerSpec? = if (isRunning()) runningSpec else null

    fun isEnabled(): Boolean {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val choice = if (prefs.contains(KEY_ENABLED)) {
            prefs.getBoolean(KEY_ENABLED, true)
        } else {
            null
        }
        return LspEnablePolicy.isEnabled(
            choice, AnLixApp.totalRamMb, AnLixApp.isLowRamDevice
        )
    }

    fun setEnabled(enabled: Boolean) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        if (!enabled) {
            scope.launch { mutex.withLock { stopLocked() } }
        } else {
            // Fresh chance after the user explicitly turns it on.
            restartAttempts = 0
            missingNotified.clear()
            failedNotified.clear()
            reevaluate()
        }
    }

    /** Host-side proof of install: the guest binary exists in the rootfs. */
    fun installedBinary(spec: LanguageServerSpec): String? {
        val rootfs = UbuntuRuntime.getInstance(appContext).rootfsDir
        for (candidate in spec.binaryCandidates) {
            val hostFile = File(rootfs, candidate.removePrefix("/"))
            // exists() follows symlinks: a dangling npm bin link (the
            // PRoot .l2s breakage) correctly reads as not installed.
            if (hostFile.exists() && hostFile.canExecute()) return candidate
            if (hostFile.isFile && hostFile.length() > 0) return candidate
        }
        return null
    }

    fun isInstalled(spec: LanguageServerSpec): Boolean = installedBinary(spec) != null

    /**
     * The active editor file changed (opened, switched to, or reloaded).
     * [projectRoot] scopes the server; a file outside it is served from
     * its own folder so the server never indexes more than needed.
     */
    fun onActiveFile(file: File?, projectRoot: File?, content: String?) {
        if (shutDown) return
        desiredFile = file
        desiredRoot = projectRoot
        if (content != null) desiredContent = content
        if (file == null) {
            desiredContent = null
            scope.launch { mutex.withLock { stopLocked() } }
            return
        }
        reevaluate()
    }

    /**
     * Ordered sync for editor requests: ensures the right server is up
     * (starting it if needed) and the document text is current before the
     * caller sends completion/signature/definition, so a request can
     * never overtake its own didChange.
     */
    suspend fun syncNow(file: File, projectRoot: File?, content: String) {
        if (shutDown) return
        desiredFile = file
        desiredRoot = projectRoot
        desiredContent = content
        if (suspended) return
        mutex.withLock { ensureServerLocked() }
    }

    /** Editor text changed (unsaved included); syncs if the server is up. */
    fun onDocumentChanged(file: File, content: String) {
        if (desiredFile?.absolutePath != file.absolutePath) return
        desiredContent = content
        val uri = openUri ?: return
        if (!isRunning()) return
        if (content == lastSyncedContent) return
        documentVersion++
        lastSyncedContent = content
        client?.notify(
            "textDocument/didChange",
            LspMessages.didChangeParams(uri, documentVersion, content)
        )
    }

    fun onDocumentSaved(file: File, content: String) {
        if (desiredFile?.absolutePath != file.absolutePath) return
        desiredContent = content
        val uri = openUri ?: return
        if (!isRunning()) return
        if (content != lastSyncedContent) {
            documentVersion++
            lastSyncedContent = content
            client?.notify(
                "textDocument/didChange",
                LspMessages.didChangeParams(uri, documentVersion, content)
            )
        }
        client?.notify("textDocument/didSave", LspMessages.didSaveParams(uri, content))
    }

    /** IDE went to background: stop the process, remember what was open. */
    fun suspend() {
        suspended = true
        restartJob?.cancel()
        scope.launch { mutex.withLock { stopLocked() } }
    }

    /** IDE is in front again: restart for the still-open file, if any. */
    fun resume() {
        if (shutDown) return
        suspended = false
        reevaluate()
    }

    /** IDE closed: stop for good. */
    fun shutdown() {
        shutDown = true
        restartJob?.cancel()
        scope.launch { mutex.withLock { stopLocked() } }
    }

    private fun reevaluate() {
        if (shutDown || suspended) return
        scope.launch {
            mutex.withLock { ensureServerLocked() }
        }
    }

    private suspend fun ensureServerLocked() {
        if (shutDown || suspended) return
        val file = desiredFile ?: run {
            stopLocked()
            return
        }
        val specAndLanguage = LanguageServers.specFor(file.name)
        if (specAndLanguage == null || !isEnabled()) {
            // Unsupported language (or toggle off): previous server stops,
            // keyword autocomplete carries on alone.
            stopLocked()
            return
        }
        val (spec, languageId) = specAndLanguage
        val root = effectiveRoot(file, desiredRoot)
        val rootGuest = codeRunner.toLinuxPath(root)
        val uri = LspUri.guestPathToUri(codeRunner.toLinuxPath(file))

        if (isRunning() && runningSpec?.id == spec.id && runningRootGuest == rootGuest) {
            syncDocumentLocked(uri, languageId)
            return
        }

        stopLocked()
        val binary = installedBinary(spec)
        if (binary == null) {
            if (missingNotified.add(spec.id)) {
                withContext(Dispatchers.Main) { onEvent(Event.ServerMissing(spec)) }
            }
            return
        }
        startLocked(spec, languageId, root, rootGuest, uri, binary)
    }

    private fun effectiveRoot(file: File, projectRoot: File?): File {
        val parent = file.parentFile ?: file
        if (projectRoot == null) return parent
        return if (GuestPathMapper.isInside(file, projectRoot)) projectRoot else parent
    }

    private suspend fun startLocked(
        spec: LanguageServerSpec,
        languageId: String,
        root: File,
        rootGuest: String,
        uri: String,
        binary: String
    ) {
        val runtime = UbuntuRuntime.getInstance(appContext)
        if (!runtime.isReady()) return
        val process = try {
            runtime.createSessionProcess(
                sessionId = "lsp-${spec.id}",
                execCommand = spec.launchCommand(binary),
                initialWorkingDir = rootGuest,
                mergeStderr = false
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not start ${spec.id} language server: ${e.message}")
            notifyFailedOnce(spec)
            return
        }
        val newClient = LspClient(
            process = process,
            tag = spec.id,
            onNotification = { method, params -> handleNotification(method, params) },
            onExit = { handleExit(spec) }
        )
        client = newClient
        runningSpec = spec
        runningRootGuest = rootGuest
        ready = false
        newClient.start()
        try {
            newClient.request(
                "initialize",
                LspMessages.initializeParams(
                    rootUri = LspUri.guestPathToUri(rootGuest),
                    spec = spec,
                    processId = android.os.Process.myPid(),
                    initializationOptions = initializationOptionsFor(spec)
                ),
                INITIALIZE_TIMEOUT_MS
            )
            newClient.notify("initialized", emptyMap<String, Any?>())
            spec.configurationSettings?.let { settings ->
                newClient.notify(
                    "workspace/didChangeConfiguration",
                    mapOf("settings" to settings)
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "${spec.id} language server initialize failed: ${e.message}")
            stopLocked()
            scheduleRestartOrFail(spec)
            return
        }
        if (shutDown || suspended || desiredFile == null) {
            stopLocked()
            return
        }
        ready = true
        syncDocumentLocked(uri, languageId)
        withContext(Dispatchers.Main) { onEvent(Event.ServerReady(spec)) }
    }

    /**
     * Spec initialization options, plus tsserver.path for TypeScript:
     * the server only searches the workspace for a TypeScript install,
     * so a Libraries/global install must be pointed out explicitly
     * (verified against typescript-language-server 6.1.0; without it
     * initialize fails). TypeScript 7 has no tsserver.js, hence the
     * dedicated typescript@5 in the Libraries prefix.
     */
    private fun initializationOptionsFor(
        spec: LanguageServerSpec
    ): Map<String, Any?>? {
        if (spec.tsserverCandidates.isEmpty()) return spec.initializationOptions
        val rootfs = UbuntuRuntime.getInstance(appContext).rootfsDir
        val tsserver = spec.tsserverCandidates.firstOrNull { candidate ->
            File(rootfs, candidate.removePrefix("/")).isFile
        } ?: return spec.initializationOptions
        val merged = LinkedHashMap<String, Any?>(
            spec.initializationOptions ?: emptyMap()
        )
        merged["tsserver"] = mapOf("path" to tsserver)
        return merged
    }

    /** didOpen for a new document, didClose+didOpen when switching files. */
    private fun syncDocumentLocked(uri: String, languageId: String) {
        val activeClient = client ?: return
        if (!ready) return
        val content = desiredContent ?: return
        if (openUri == uri) {
            if (content != lastSyncedContent) {
                documentVersion++
                lastSyncedContent = content
                activeClient.notify(
                    "textDocument/didChange",
                    LspMessages.didChangeParams(uri, documentVersion, content)
                )
            }
            return
        }
        openUri?.let { previous ->
            activeClient.notify("textDocument/didClose", LspMessages.didCloseParams(previous))
        }
        documentVersion = 1
        openUri = uri
        openLanguageId = languageId
        lastSyncedContent = content
        activeClient.notify(
            "textDocument/didOpen",
            LspMessages.didOpenParams(uri, languageId, documentVersion, content)
        )
    }

    private suspend fun stopLocked() {
        val activeClient = client
        client = null
        runningSpec = null
        runningRootGuest = null
        ready = false
        openUri = null
        openLanguageId = null
        lastSyncedContent = null
        documentVersion = 0
        activeClient?.stop()
    }

    private fun handleNotification(method: String, params: Any?) {
        if (method != "textDocument/publishDiagnostics") return
        val diagnostics = LspResults.diagnostics(params) ?: return
        if (diagnostics.uri != openUri) return
        val file = desiredFile ?: return
        scope.launch(Dispatchers.Main) {
            onEvent(Event.Diagnostics(file.absolutePath, diagnostics.items))
        }
    }

    private fun handleExit(spec: LanguageServerSpec) {
        scope.launch {
            mutex.withLock {
                if (client == null || runningSpec?.id != spec.id) return@withLock
                // Intentional stops clear client/runningSpec first, so
                // reaching here means the server died on its own.
                client = null
                runningSpec = null
                runningRootGuest = null
                ready = false
                openUri = null
                lastSyncedContent = null
                if (!shutDown && !suspended && desiredFile != null && isEnabled()) {
                    scheduleRestartOrFailLocked(spec)
                }
            }
        }
    }

    private fun scheduleRestartOrFail(spec: LanguageServerSpec) {
        scope.launch { mutex.withLock { scheduleRestartOrFailLocked(spec) } }
    }

    private suspend fun scheduleRestartOrFailLocked(spec: LanguageServerSpec) {
        if (restartAttempts >= MAX_RESTARTS) {
            notifyFailedOnce(spec)
            return
        }
        restartAttempts++
        val attempt = restartAttempts
        restartJob?.cancel()
        restartJob = scope.launch {
            delay(RESTART_DELAY_MS * attempt)
            mutex.withLock { ensureServerLocked() }
        }
    }

    private suspend fun notifyFailedOnce(spec: LanguageServerSpec) {
        if (failedNotified.add(spec.id)) {
            withContext(Dispatchers.Main) { onEvent(Event.ServerFailed(spec)) }
        }
    }

    // ------------------------------------------------------------------
    // Requests from the editor. Each returns null when no server is up,
    // so the caller falls back to keyword autocomplete / a hint toast.
    // ------------------------------------------------------------------

    suspend fun completion(
        file: File,
        line: Int,
        character: Int,
        triggerCharacter: String?
    ): List<Map<String, Any?>>? {
        val uri = openUriFor(file) ?: return null
        val result = requestOrNull(
            "textDocument/completion",
            LspMessages.completionParams(uri, line, character, triggerCharacter),
            COMPLETION_TIMEOUT_MS
        ) ?: return null
        return LspResults.completionItems(result)
    }

    suspend fun signatureHelp(
        file: File,
        line: Int,
        character: Int
    ): Map<String, Any?>? {
        val uri = openUriFor(file) ?: return null
        val result = requestOrNull(
            "textDocument/signatureHelp",
            LspMessages.positionParams(uri, line, character),
            SIGNATURE_TIMEOUT_MS
        ) ?: return null
        return LspResults.signature(result)
    }

    suspend fun definition(
        file: File,
        line: Int,
        character: Int
    ): LspResults.DefinitionTarget? {
        val uri = openUriFor(file) ?: return null
        val result = requestOrNull(
            "textDocument/definition",
            LspMessages.positionParams(uri, line, character),
            DEFINITION_TIMEOUT_MS
        ) ?: return null
        return LspResults.definitionTarget(result)
    }

    private fun openUriFor(file: File): String? {
        if (!isRunning()) return null
        if (desiredFile?.absolutePath != file.absolutePath) return null
        return openUri
    }

    private suspend fun requestOrNull(
        method: String,
        params: Any?,
        timeoutMs: Long
    ): Any? {
        val activeClient = client ?: return null
        return try {
            activeClient.request(method, params, timeoutMs)
        } catch (e: Exception) {
            Log.w(TAG, "$method failed: ${e.message}")
            null
        }
    }

    /** Guest URI -> host file, for definition targets. */
    fun hostFileForUri(uri: String): File? {
        val guestPath = LspUri.uriToGuestPath(uri) ?: return null
        val runtime = UbuntuRuntime.getInstance(appContext)
        val mappings = listOf(
            "/sdcard/AnLix" to StorageHelper.getWorkspaceDir(appContext),
            "/sdcard" to StorageHelper.getSdcardMountDir(appContext),
            com.anlix.shell.runtime.ParityEnv.GUEST_MOUNT_ROOT to runtime.externalVolumesDir(),
            "/storage" to File("/storage")
        )
        return GuestPathMapper.toHostFile(guestPath, mappings, runtime.rootfsDir)
    }

    /** The folder the running/desired server is scoped to. */
    fun effectiveRootFor(file: File, projectRoot: File?): File =
        effectiveRoot(file, projectRoot)

    companion object {
        private const val TAG = "LanguageServerManager"
        private const val PREFS_NAME = "ide_prefs"
        private const val KEY_ENABLED = "lsp_intellisense_enabled"
        private const val INITIALIZE_TIMEOUT_MS = 20_000L
        private const val COMPLETION_TIMEOUT_MS = 4_000L
        private const val SIGNATURE_TIMEOUT_MS = 3_000L
        private const val DEFINITION_TIMEOUT_MS = 4_000L
        private const val MAX_RESTARTS = 2
        private const val RESTART_DELAY_MS = 1_500L
    }
}
