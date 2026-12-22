package com.anlix.shell.ide.extension

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import com.anlix.shell.runtime.UbuntuRuntime
import com.anlix.shell.util.StorageHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/**
 * JavaScript interface exposed to extension scripts as `window.ExtensionBridge`.
 *
 * Identity: extensions share one WebView realm, so naming an extensionId is
 * not proof of identity. Every call must also present the per-extension
 * capability token the host issued at load time (see [ExtensionTokenStore]);
 * the token lives only in that extension's API closure. Privileged calls are
 * then denied unless the user approved the matching permission at install
 * time. File access is restricted to the workspace and Linux home (the
 * roots the fs permission promises), never to extension install
 * directories, shell startup files, credential stores (.ssh/.gnupg/.aws)
 * or the app's IPC trigger files; reads, writes and exec output are
 * size-capped (see [ExtensionFsGuard]).
 */
class ExtensionJsBridge(
    private val context: Context,
    private val webView: WebView,
    private val onSendToTerminal: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val manager by lazy { ExtensionManager.getInstance(context) }
    private val prefs by lazy {
        context.getSharedPreferences("ide_extension_settings", Context.MODE_PRIVATE)
    }
    private val tokenStore = ExtensionTokenStore()

    private val validToken = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val validKey = Regex("^[A-Za-z0-9._-]{1,128}$")

    /** Issues the capability token handed to a freshly loaded extension. */
    fun issueToken(extensionId: String): String = tokenStore.issue(extensionId)

    /** Revokes an extension's token when it is unloaded/disabled. */
    fun revokeToken(extensionId: String) = tokenStore.revoke(extensionId)

    fun destroy() {
        tokenStore.clear()
        scope.cancel()
    }

    /** True only when [token] matches the one issued to [extensionId]. */
    private fun authenticated(extensionId: String?, token: String?): Boolean =
        tokenStore.authenticate(extensionId, token) && isInstalled(extensionId)

    @JavascriptInterface
    fun showToast(extensionId: String?, token: String?, message: String?) {
        if (!authenticated(extensionId, token) || message.isNullOrBlank()) return
        mainHandler.post {
            Toast.makeText(context, message.take(300), Toast.LENGTH_SHORT).show()
        }
    }

    @JavascriptInterface
    fun executeLinuxCommand(extensionId: String?, token: String?, command: String?, callbackId: String?) {
        if (command.isNullOrBlank() || !isValidToken(callbackId)) return
        val extId = extensionId ?: return
        if (!authenticated(extId, token)) {
            deny(callbackId!!, "Extension identity verification failed")
            return
        }
        permissionError(extId, ExtensionPermissions.EXEC_LINUX)?.let { deny(callbackId!!, it); return }

        scope.launch {
            try {
                val runtime = UbuntuRuntime.getInstance(context)
                val stdoutBuilder = StringBuilder()
                var outputCapped = false

                val result = runtime.runCommand(command, timeoutSeconds = 60L) { line ->
                    if (!outputCapped &&
                        !ExtensionFsGuard.appendCapped(stdoutBuilder, line)
                    ) {
                        outputCapped = true
                    }
                }

                val exitCode = result.first
                val stdout = ExtensionFsGuard.capOutput(
                    stdoutBuilder.toString().trimEnd() +
                        if (outputCapped) "\n[AnLix: output truncated]" else ""
                )
                val stderr = if (exitCode != 0 && stdout.isEmpty()) "Process exited with code $exitCode" else ""

                deliverCallback(callbackId!!, exitCode, stdout, stderr)
            } catch (e: Exception) {
                deliverCallback(callbackId!!, -1, "", e.message ?: "Unknown execution error")
            }
        }
    }

    @JavascriptInterface
    fun sendToTerminal(extensionId: String?, token: String?, command: String?) {
        if (command.isNullOrBlank()) return
        val extId = extensionId ?: return
        if (!authenticated(extId, token)) return
        if (permissionError(extId, ExtensionPermissions.TERMINAL_SEND) != null) return
        mainHandler.post {
            onSendToTerminal(command)
        }
    }

    @JavascriptInterface
    fun saveSetting(extensionId: String?, token: String?, key: String?, value: String?) {
        if (!authenticated(extensionId, token) || key == null || value == null || !validKey.matches(key)) return
        if (value.length > 64 * 1024) return
        prefs.edit().putString("ext_${extensionId}_$key", value).apply()
    }

    @JavascriptInterface
    fun getSetting(extensionId: String?, token: String?, key: String?): String {
        if (!authenticated(extensionId, token) || key == null || !validKey.matches(key)) return ""
        return prefs.getString("ext_${extensionId}_$key", "") ?: ""
    }

    @JavascriptInterface
    fun getExtensionDir(extensionId: String?, token: String?): String {
        val extId = extensionId ?: return ""
        if (!authenticated(extId, token)) return ""
        return manager.getExtensionDir(extId)?.absolutePath ?: ""
    }

    @JavascriptInterface
    fun startKernelSession(extensionId: String?, token: String?, sessionId: String?, callbackId: String?) {
        if (!isValidToken(sessionId) || !isValidToken(callbackId)) return
        val extId = extensionId ?: return
        if (!authenticated(extId, token)) {
            denyKernel(callbackId!!, "Extension identity verification failed")
            return
        }
        permissionError(extId, ExtensionPermissions.EXEC_LINUX)?.let { denyKernel(callbackId!!, it); return }
        val scopedId = "ext_${extId}_$sessionId"
        val kernelManager = KernelSessionManager.getInstance(context)
        kernelManager.startSession(scopedId) { ok, msg ->
            mainHandler.post {
                val safeMsg = JSONObject.quote(msg)
                val js = "window.__extensionKernelCallback && window.__extensionKernelCallback(${JSONObject.quote(callbackId)}, { ok: $ok, message: $safeMsg });"
                webView.evaluateJavascript(js, null)
            }
        }
    }

    @JavascriptInterface
    fun executeInKernel(
        extensionId: String?,
        token: String?,
        sessionId: String?,
        code: String?,
        reqId: String?,
        callbackId: String?
    ) {
        if (!isValidToken(sessionId) || !isValidToken(reqId) || !isValidToken(callbackId)) return
        val extId = extensionId ?: return
        if (!authenticated(extId, token)) {
            denyKernel(callbackId!!, "Extension identity verification failed")
            return
        }
        permissionError(extId, ExtensionPermissions.EXEC_LINUX)?.let { denyKernel(callbackId!!, it); return }
        val scopedId = "ext_${extId}_$sessionId"
        KernelSessionManager.getInstance(context).execute(scopedId, code ?: "", reqId!!) { result ->
            mainHandler.post {
                val payload = if (result.toString().length > ExtensionFsGuard.MAX_EVENT_CHARS) {
                    "{ ok: false, status: 'error', error: 'Kernel output too large (truncated by AnLix)' }"
                } else {
                    result.toString()
                }
                val js = "window.__extensionKernelCallback && window.__extensionKernelCallback(${JSONObject.quote(callbackId)}, $payload);"
                webView.evaluateJavascript(js, null)
            }
        }
    }

    @JavascriptInterface
    fun restartKernelSession(extensionId: String?, token: String?, sessionId: String?, callbackId: String?) {
        if (!isValidToken(sessionId) || !isValidToken(callbackId)) return
        val extId = extensionId ?: return
        if (!authenticated(extId, token)) {
            denyKernel(callbackId!!, "Extension identity verification failed")
            return
        }
        permissionError(extId, ExtensionPermissions.EXEC_LINUX)?.let { denyKernel(callbackId!!, it); return }
        val scopedId = "ext_${extId}_$sessionId"
        KernelSessionManager.getInstance(context).restart(scopedId, "restart_${System.currentTimeMillis()}") { result ->
            mainHandler.post {
                val js = "window.__extensionKernelCallback && window.__extensionKernelCallback(${JSONObject.quote(callbackId)}, ${result.toString()});"
                webView.evaluateJavascript(js, null)
            }
        }
    }

    @JavascriptInterface
    fun stopKernelSession(extensionId: String?, token: String?, sessionId: String?) {
        if (!isValidToken(sessionId)) return
        val extId = extensionId ?: return
        if (!authenticated(extId, token)) return
        if (permissionError(extId, ExtensionPermissions.EXEC_LINUX) != null) return
        KernelSessionManager.getInstance(context).stop("ext_${extId}_$sessionId")
    }

    // =========================================================================
    // Universal process subsystem
    // =========================================================================

    @JavascriptInterface
    fun spawnProcess(extensionId: String?, token: String?, processId: String?, command: String?, workingDir: String?) {
        if (!isValidToken(processId) || command.isNullOrBlank()) return
        val extId = extensionId ?: return
        val scopedId = "ext_${extId}_$processId"
        if (!authenticated(extId, token)) {
            deliverProcessEvent(scopedId, "error", "Extension identity verification failed")
            return
        }
        permissionError(extId, ExtensionPermissions.EXEC_LINUX)?.let {
            deliverProcessEvent(scopedId, "error", it)
            return
        }
        val manager = KernelSessionManager.getInstance(context)
        manager.spawnProcess(scopedId, command, workingDir) { _, event, data ->
            deliverProcessEvent(scopedId, event, data)
        }
    }

    @JavascriptInterface
    fun writeProcessStdin(extensionId: String?, token: String?, processId: String?, data: String?): Boolean {
        if (!isValidToken(processId) || data == null) return false
        val extId = extensionId ?: return false
        if (!authenticated(extId, token)) return false
        if (permissionError(extId, ExtensionPermissions.EXEC_LINUX) != null) return false
        return KernelSessionManager.getInstance(context).writeProcessStdin("ext_${extId}_$processId", data)
    }

    @JavascriptInterface
    fun killProcess(extensionId: String?, token: String?, processId: String?): Boolean {
        if (!isValidToken(processId)) return false
        val extId = extensionId ?: return false
        if (!authenticated(extId, token)) return false
        if (permissionError(extId, ExtensionPermissions.EXEC_LINUX) != null) return false
        return KernelSessionManager.getInstance(context).killProcess("ext_${extId}_$processId")
    }

    // =========================================================================
    // Restricted filesystem API
    // =========================================================================

    @JavascriptInterface
    fun readFile(extensionId: String?, token: String?, path: String?): String {
        if (path.isNullOrBlank()) return ""
        val extId = extensionId ?: return ""
        if (!authenticated(extId, token)) return ""
        if (permissionError(extId, ExtensionPermissions.FS_READ_WORKSPACE) != null) return ""
        val file = resolveAllowedPath(path, forWrite = false) ?: return ""
        return try {
            if (!file.isFile || file.length() > ExtensionFsGuard.MAX_READ_BYTES) return ""
            file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            ""
        }
    }

    @JavascriptInterface
    fun writeFile(extensionId: String?, token: String?, path: String?, content: String?): Boolean {
        if (path.isNullOrBlank() || content == null) return false
        val extId = extensionId ?: return false
        if (!authenticated(extId, token)) return false
        if (permissionError(extId, ExtensionPermissions.FS_WRITE_WORKSPACE) != null) return false
        if (content.toByteArray(Charsets.UTF_8).size > ExtensionFsGuard.MAX_WRITE_BYTES) {
            return false
        }
        val file = resolveAllowedPath(path, forWrite = true) ?: return false
        return try {
            file.parentFile?.mkdirs()
            // Atomic tmp+rename: a crash mid-write must not truncate the
            // user's file.
            val tmp = File(file.parentFile, ".anlix-tmp-${file.name}-${System.nanoTime()}")
            try {
                tmp.writeText(content, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(content, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun isInstalled(extensionId: String?): Boolean {
        if (extensionId == null) return false
        return manager.getInstalledExtensions().any { it.id == extensionId && it.isEnabled }
    }

    private fun isValidToken(value: String?): Boolean = value != null && validToken.matches(value)

    private fun permissionError(extensionId: String, permission: String): String? =
        manager.permissionError(extensionId, permission)

    /**
     * Workspace / Linux-home paths only. Extension install directories are
     * deliberately NOT allowed roots: writing there would let an extension
     * rewrite its own manifest.json and escalate its permissions. Shell
     * startup files are write-blocked so a write-permission extension cannot
     * plant code that runs in the user's next terminal session.
     */
    private fun resolveAllowedPath(path: String, forWrite: Boolean): File? {
        val file = try {
            File(path).canonicalFile
        } catch (e: Exception) {
            return null
        }
        val extensionsRoot = try {
            manager.extensionsDir.canonicalPath
        } catch (e: Exception) {
            manager.extensionsDir.absolutePath
        }
        if (file.path == extensionsRoot || file.path.startsWith(extensionsRoot + File.separator)) {
            return null
        }
        if (forWrite && file.name.lowercase() in SHELL_STARTUP_FILES) return null
        // Credential stores and app IPC files in the home are never
        // extension-readable/writable, even with the fs permission.
        if (ExtensionFsGuard.isDeniedPath(file)) return null
        val runtime = UbuntuRuntime.getInstance(context)
        val roots = listOf(
            StorageHelper.getWorkspaceDir(context),
            File(runtime.rootfsDir, "home/ubuntu"),
            File(runtime.rootfsDir, "root")
        )
        val allowed = roots.any { root ->
            val rootPath = try { root.canonicalPath } catch (e: Exception) { root.absolutePath }
            file.path == rootPath || file.path.startsWith(rootPath + File.separator)
        }
        return file.takeIf { allowed }
    }

    /** Denial for terminal.exec callbacks (`__extensionCallback` registry). */
    private fun deny(callbackId: String, reason: String) {
        mainHandler.post {
            val safeReason = JSONObject.quote(reason)
            val js = "window.__extensionCallback && window.__extensionCallback(${JSONObject.quote(callbackId)}, -1, '', $safeReason);"
            webView.evaluateJavascript(js, null)
        }
    }

    /** Denial for kernel callbacks (`__extensionKernelCallback` registry). */
    private fun denyKernel(callbackId: String, reason: String) {
        mainHandler.post {
            val safeReason = JSONObject.quote(reason)
            val js = "window.__extensionKernelCallback && window.__extensionKernelCallback(" +
                "${JSONObject.quote(callbackId)}, { ok: false, status: 'error', error: $safeReason, message: $safeReason });"
            webView.evaluateJavascript(js, null)
        }
    }

    private fun deliverProcessEvent(scopedId: String, event: String, data: String) {
        mainHandler.post {
            val safeData = JSONObject.quote(
                ExtensionFsGuard.capOutput(data, ExtensionFsGuard.MAX_EVENT_CHARS)
            )
            val js = "window.__extensionProcessCallback && window.__extensionProcessCallback(${JSONObject.quote(scopedId)}, ${JSONObject.quote(event)}, $safeData);"
            webView.evaluateJavascript(js, null)
        }
    }

    private fun deliverCallback(callbackId: String, exitCode: Int, stdout: String, stderr: String) {
        mainHandler.post {
            val safeStdout = JSONObject.quote(stdout)
            val safeStderr = JSONObject.quote(stderr)
            val js = "window.__extensionCallback && window.__extensionCallback(${JSONObject.quote(callbackId)}, $exitCode, $safeStdout, $safeStderr);"
            webView.evaluateJavascript(js, null)
        }
    }

    private companion object {
        val SHELL_STARTUP_FILES = setOf(
            ".bashrc", ".bash_profile", ".bash_login", ".bash_logout",
            ".profile", ".zshrc", ".zprofile", ".zshenv", ".zlogin", ".zlogout"
        )
    }
}
