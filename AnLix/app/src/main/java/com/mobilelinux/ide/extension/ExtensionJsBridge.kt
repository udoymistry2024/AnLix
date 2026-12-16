package com.mobilelinux.ide.extension

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import com.mobilelinux.runtime.UbuntuRuntime
import com.mobilelinux.util.StorageHelper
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
 * Every privileged call must name the calling extension and is denied unless
 * that extension's manifest requested the matching permission. File access is
 * restricted to the workspace and the Linux home directories.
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

    private val validToken = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val validKey = Regex("^[A-Za-z0-9._-]{1,128}$")

    fun destroy() {
        scope.cancel()
    }

    @JavascriptInterface
    fun showToast(extensionId: String?, message: String?) {
        if (!isInstalled(extensionId) || message.isNullOrBlank()) return
        mainHandler.post {
            Toast.makeText(context, message.take(300), Toast.LENGTH_SHORT).show()
        }
    }

    @JavascriptInterface
    fun executeLinuxCommand(extensionId: String?, command: String?, callbackId: String?) {
        if (command.isNullOrBlank() || !isValidToken(callbackId)) return
        val extId = extensionId ?: return
        permissionError(extId, ExtensionPermissions.EXEC_LINUX)?.let { deny(callbackId!!, it); return }

        scope.launch {
            try {
                val runtime = UbuntuRuntime.getInstance(context)
                val stdoutBuilder = StringBuilder()

                val result = runtime.runCommand(command, timeoutSeconds = 60L) { line ->
                    stdoutBuilder.append(line).append("\n")
                }

                val exitCode = result.first
                val stdout = stdoutBuilder.toString().trimEnd()
                val stderr = if (exitCode != 0 && stdout.isEmpty()) "Process exited with code $exitCode" else ""

                deliverCallback(callbackId!!, exitCode, stdout, stderr)
            } catch (e: Exception) {
                deliverCallback(callbackId!!, -1, "", e.message ?: "Unknown execution error")
            }
        }
    }

    @JavascriptInterface
    fun sendToTerminal(extensionId: String?, command: String?) {
        if (command.isNullOrBlank()) return
        val extId = extensionId ?: return
        if (permissionError(extId, ExtensionPermissions.TERMINAL_SEND) != null) return
        mainHandler.post {
            onSendToTerminal(command)
        }
    }

    @JavascriptInterface
    fun saveSetting(extensionId: String?, key: String?, value: String?) {
        if (!isInstalled(extensionId) || key == null || value == null || !validKey.matches(key)) return
        prefs.edit().putString("ext_${extensionId}_$key", value).apply()
    }

    @JavascriptInterface
    fun getSetting(extensionId: String?, key: String?): String {
        if (!isInstalled(extensionId) || key == null || !validKey.matches(key)) return ""
        return prefs.getString("ext_${extensionId}_$key", "") ?: ""
    }

    @JavascriptInterface
    fun getExtensionDir(extensionId: String?): String {
        val extId = extensionId ?: return ""
        if (!isInstalled(extId)) return ""
        return manager.getExtensionDir(extId)?.absolutePath ?: ""
    }

    @JavascriptInterface
    fun startKernelSession(extensionId: String?, sessionId: String?, callbackId: String?) {
        if (!isValidToken(sessionId) || !isValidToken(callbackId)) return
        val extId = extensionId ?: return
        permissionError(extId, ExtensionPermissions.EXEC_LINUX)?.let { deny(callbackId!!, it); return }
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
        sessionId: String?,
        code: String?,
        reqId: String?,
        callbackId: String?
    ) {
        if (!isValidToken(sessionId) || !isValidToken(reqId) || !isValidToken(callbackId)) return
        val extId = extensionId ?: return
        permissionError(extId, ExtensionPermissions.EXEC_LINUX)?.let { deny(callbackId!!, it); return }
        val scopedId = "ext_${extId}_$sessionId"
        KernelSessionManager.getInstance(context).execute(scopedId, code ?: "", reqId!!) { result ->
            mainHandler.post {
                val js = "window.__extensionKernelCallback && window.__extensionKernelCallback(${JSONObject.quote(callbackId)}, ${result.toString()});"
                webView.evaluateJavascript(js, null)
            }
        }
    }

    @JavascriptInterface
    fun restartKernelSession(extensionId: String?, sessionId: String?, callbackId: String?) {
        if (!isValidToken(sessionId) || !isValidToken(callbackId)) return
        val extId = extensionId ?: return
        permissionError(extId, ExtensionPermissions.EXEC_LINUX)?.let { deny(callbackId!!, it); return }
        val scopedId = "ext_${extId}_$sessionId"
        KernelSessionManager.getInstance(context).restart(scopedId, "restart_${System.currentTimeMillis()}") { result ->
            mainHandler.post {
                val js = "window.__extensionKernelCallback && window.__extensionKernelCallback(${JSONObject.quote(callbackId)}, ${result.toString()});"
                webView.evaluateJavascript(js, null)
            }
        }
    }

    @JavascriptInterface
    fun stopKernelSession(extensionId: String?, sessionId: String?) {
        if (!isValidToken(sessionId)) return
        val extId = extensionId ?: return
        if (permissionError(extId, ExtensionPermissions.EXEC_LINUX) != null) return
        KernelSessionManager.getInstance(context).stop("ext_${extId}_$sessionId")
    }

    // =========================================================================
    // Universal process subsystem
    // =========================================================================

    @JavascriptInterface
    fun spawnProcess(extensionId: String?, processId: String?, command: String?, workingDir: String?) {
        if (!isValidToken(processId) || command.isNullOrBlank()) return
        val extId = extensionId ?: return
        if (permissionError(extId, ExtensionPermissions.EXEC_LINUX) != null) return
        val scopedId = "ext_${extId}_$processId"
        val manager = KernelSessionManager.getInstance(context)
        manager.spawnProcess(scopedId, command, workingDir) { _, event, data ->
            mainHandler.post {
                val safeData = JSONObject.quote(data)
                val js = "window.__extensionProcessCallback && window.__extensionProcessCallback(${JSONObject.quote(scopedId)}, ${JSONObject.quote(event)}, $safeData);"
                webView.evaluateJavascript(js, null)
            }
        }
    }

    @JavascriptInterface
    fun writeProcessStdin(extensionId: String?, processId: String?, data: String?): Boolean {
        if (!isValidToken(processId) || data == null) return false
        val extId = extensionId ?: return false
        if (permissionError(extId, ExtensionPermissions.EXEC_LINUX) != null) return false
        return KernelSessionManager.getInstance(context).writeProcessStdin("ext_${extId}_$processId", data)
    }

    @JavascriptInterface
    fun killProcess(extensionId: String?, processId: String?): Boolean {
        if (!isValidToken(processId)) return false
        val extId = extensionId ?: return false
        if (permissionError(extId, ExtensionPermissions.EXEC_LINUX) != null) return false
        return KernelSessionManager.getInstance(context).killProcess("ext_${extId}_$processId")
    }

    // =========================================================================
    // Restricted filesystem API
    // =========================================================================

    @JavascriptInterface
    fun readFile(extensionId: String?, path: String?): String {
        if (path.isNullOrBlank()) return ""
        val extId = extensionId ?: return ""
        if (permissionError(extId, ExtensionPermissions.FS_READ_WORKSPACE) != null) return ""
        val file = resolveAllowedPath(extId, path) ?: return ""
        return try {
            file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            ""
        }
    }

    @JavascriptInterface
    fun writeFile(extensionId: String?, path: String?, content: String?): Boolean {
        if (path.isNullOrBlank() || content == null) return false
        val extId = extensionId ?: return false
        if (permissionError(extId, ExtensionPermissions.FS_WRITE_WORKSPACE) != null) return false
        val file = resolveAllowedPath(extId, path) ?: return false
        return try {
            file.parentFile?.mkdirs()
            file.writeText(content, Charsets.UTF_8)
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

    private fun resolveAllowedPath(extensionId: String, path: String): File? {
        val file = try {
            File(path).canonicalFile
        } catch (e: Exception) {
            return null
        }
        val runtime = UbuntuRuntime.getInstance(context)
        val roots = listOfNotNull(
            StorageHelper.getWorkspaceDir(context),
            File(runtime.rootfsDir, "home/ubuntu"),
            File(runtime.rootfsDir, "root"),
            manager.getExtensionDir(extensionId)
        )
        val allowed = roots.any { root ->
            val rootPath = try { root.canonicalPath } catch (e: Exception) { root.absolutePath }
            file.path == rootPath || file.path.startsWith(rootPath + File.separator)
        }
        return file.takeIf { allowed }
    }

    private fun deny(callbackId: String, reason: String) {
        mainHandler.post {
            val safeReason = JSONObject.quote(reason)
            val js = "window.__extensionCallback && window.__extensionCallback(${JSONObject.quote(callbackId)}, -1, '', $safeReason);"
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
}
