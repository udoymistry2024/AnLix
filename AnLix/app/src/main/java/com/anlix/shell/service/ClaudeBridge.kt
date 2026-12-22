package com.anlix.shell.service

import android.content.Context
import android.util.Log
import androidx.preference.PreferenceManager
import com.anlix.shell.model.PackageRepository
import com.anlix.shell.runtime.UbuntuRuntime
import com.anlix.shell.util.AnLixLog
import com.anlix.shell.util.ProcessTree
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket

/**
 * Muse Bridge: an OpenSSH server inside the Ubuntu guest so the user's
 * own Muse (on the user's tailnet) can connect with a key whenever AnLix
 * is running.
 *
 * Universal by design: the app ships NO embedded key. Every user asks
 * their own Muse for its SSH public key and pastes it in Settings; only
 * keys the user added themselves are authorized. Shipping one person's
 * key would give that one Muse access to every install.
 *
 * Security posture:
 * - Key authentication only; password and keyboard-interactive are off.
 * - Root login off; only the `ubuntu` user may log in.
 * - No X11/agent/TCP forwarding.
 * - Binds to the Tailscale interface address (100.64.0.0/10) when one is
 *   present, so the port is not exposed on the local Wi-Fi/LAN. Without a
 *   Tailscale address it binds all interfaces and the UI warns loudly —
 *   key-only auth is then the only barrier.
 * - The toggle is the kill switch: off means the process is killed and
 *   nothing restarts it until the user turns it back on.
 */
object ClaudeBridgeConfig {
    const val PREF_ENABLED = "pref_claude_bridge"
    const val DEFAULT_PORT = 2222
    const val MAX_PORT_TRIES = 8
    const val GUEST_CONFIG_PATH = "/etc/anlix/claude-bridge-sshd_config"
    const val GUEST_USER = "ubuntu"

    val SUPPORTED_KEY_TYPES = setOf(
        "ssh-ed25519", "ssh-rsa", "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384",
        "ecdsa-sha2-nistp521", "sk-ssh-ed25519@openssh.com",
        "sk-ecdsa-sha2-nistp256@openssh.com"
    )

    const val PAIRING_GUIDE =
        "1. Install Tailscale on this phone, sign in with the same account " +
            "your Muse uses, and turn the VPN on.\n" +
            "2. Ask your Muse: \"Give me your SSH public key to paste into AnLix.\"\n" +
            "3. Paste that key below with \"Add a public key\".\n" +
            "4. Turn the Muse Bridge toggle on.\n" +
            "5. Give your Muse the address shown in Bridge status " +
            "(ssh ubuntu@100.x.x.x -p 2222)."

    const val SAFETY_WARNING =
        "Only add your own Muse's public key. Anyone whose key is listed " +
            "here gets full access to the Ubuntu system inside AnLix on " +
            "this phone. Never paste a private key, and never add a key " +
            "from someone you do not trust."

    /**
     * Specific, user-facing reason a pasted line is not a usable public
     * key, or null when it is valid. Beyond the text shape this decodes
     * the base64 blob and checks the SSH wire-format type field matches
     * the stated type, which catches truncated or garbled pastes.
     */
    fun keyValidationError(line: String): String? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return "Paste a public key first."
        if (trimmed.contains("PRIVATE KEY")) {
            return "That is a private key — never paste it anywhere. " +
                "Ask your Muse for its public key instead."
        }
        val parts = trimmed.split(Regex("\\s+"), limit = 3)
        if (parts.size < 2) {
            return "A public key is one line: type, then the key, e.g. " +
                "\"ssh-ed25519 AAAA…\". Paste the whole line."
        }
        if (parts[0] !in SUPPORTED_KEY_TYPES) {
            return "Unsupported key type \"${parts[0]}\". Expected one of: " +
                SUPPORTED_KEY_TYPES.joinToString(", ") + "."
        }
        val blob = try {
            java.util.Base64.getDecoder().decode(parts[1])
        } catch (e: IllegalArgumentException) {
            return "The key text is damaged (not valid base64). " +
                "Copy the whole line again."
        }
        if (blob.size < 4) return "That key is too short — it looks truncated."
        val typeLen = ((blob[0].toInt() and 0xff) shl 24) or
            ((blob[1].toInt() and 0xff) shl 16) or
            ((blob[2].toInt() and 0xff) shl 8) or (blob[3].toInt() and 0xff)
        if (typeLen <= 0 || 4 + typeLen > blob.size) {
            return "That key is damaged or truncated. Copy the whole line again."
        }
        val embeddedType = String(blob, 4, typeLen, Charsets.UTF_8)
        if (embeddedType != parts[0]) {
            return "Key type mismatch: the line says ${parts[0]} but the key " +
                "itself is $embeddedType. Copy the whole line again."
        }
        return null
    }

    fun isValidPublicKey(line: String): Boolean = keyValidationError(line) == null

    /** OpenSSH-style fingerprint: SHA256:<base64 of the key blob hash>. */
    fun keyFingerprint(line: String): String? {
        val body = line.trim().split(Regex("\\s+")).getOrNull(1) ?: return null
        val blob = try {
            java.util.Base64.getDecoder().decode(body)
        } catch (e: IllegalArgumentException) {
            return null
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(blob)
        return "SHA256:" + java.util.Base64.getEncoder()
            .withoutPadding().encodeToString(digest)
    }

    /** Short human label: type · comment · fingerprint head. */
    fun keyLabel(line: String): String {
        val parts = line.trim().split(Regex("\\s+"), limit = 3)
        if (parts.size < 2) return line.trim().take(40)
        val comment = parts.getOrNull(2)?.trim().orEmpty()
        val name = comment.ifEmpty { "…" + parts[1].takeLast(8) }
        val fp = keyFingerprint(line)?.take(23) // "SHA256:" + 16 chars
        return if (fp != null) "${parts[0]} · $name · $fp…"
        else "${parts[0]} · $name"
    }

    /**
     * Returns authorized_keys content with [key] present exactly once.
     * Existing unrelated lines (including comments/options) are preserved.
     */
    fun ensureKey(existing: String, key: String): String {
        val keyBody = key.trim().split(Regex("\\s+")).getOrNull(1) ?: return existing
        val lines = existing.lines().filter { it.isNotBlank() }
        if (lines.any { it.trim().split(Regex("\\s+")).getOrNull(1) == keyBody }) {
            return lines.joinToString("\n", postfix = "\n")
        }
        return (lines + key.trim()).joinToString("\n", postfix = "\n")
    }

    /** Returns authorized_keys content with the key matching [keyBody] removed. */
    fun removeKey(existing: String, keyBody: String): String =
        existing.lines()
            .filter { it.isNotBlank() }
            .filterNot { it.trim().split(Regex("\\s+")).getOrNull(1) == keyBody }
            .joinToString("\n", postfix = "\n")

    fun parseKeys(existing: String): List<String> =
        existing.lines().map { it.trim() }.filter { isValidPublicKey(it) }

    /** Tailscale assigns addresses from the CGNAT range 100.64.0.0/10. */
    fun isTailscaleAddress(ip: String): Boolean {
        val parts = ip.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        return parts[0] == 100 && parts[1] in 64..127
    }

    /**
     * Chooses the bind address: the Tailscale address when present
     * (tailnet-only exposure), otherwise all interfaces with a warning.
     */
    fun chooseBindAddress(addresses: List<String>): Pair<String, Boolean> {
        val tailnet = addresses.firstOrNull { isTailscaleAddress(it) }
        return if (tailnet != null) tailnet to true else "0.0.0.0" to false
    }

    /** First free port at/after [start], probing with a real bind. */
    fun pickPort(start: Int = DEFAULT_PORT, isFree: (Int) -> Boolean): Int? {
        for (port in start until start + MAX_PORT_TRIES) {
            if (isFree(port)) return port
        }
        return null
    }

    fun sshdConfig(port: Int, bindAddress: String): String = """
        # AnLix Muse Bridge — generated; edits are overwritten on start.
        Port $port
        ListenAddress $bindAddress
        Protocol 2
        HostKey /etc/ssh/ssh_host_ed25519_key
        HostKey /etc/ssh/ssh_host_rsa_key
        HostKey /etc/ssh/ssh_host_ecdsa_key
        PermitRootLogin no
        AllowUsers $GUEST_USER
        PubkeyAuthentication yes
        PasswordAuthentication no
        KbdInteractiveAuthentication no
        ChallengeResponseAuthentication no
        AuthenticationMethods publickey
        AuthorizedKeysFile .ssh/authorized_keys
        StrictModes yes
        X11Forwarding no
        AllowAgentForwarding no
        AllowTcpForwarding no
        GatewayPorts no
        PermitTunnel no
        MaxAuthTries 3
        LoginGraceTime 30
        ClientAliveInterval 60
        ClientAliveCountMax 3
        PidFile /run/sshd/claude-bridge.pid
        Subsystem sftp /usr/lib/openssh/sftp-server
        """.trimIndent() + "\n"

    /** The command the user gives their Muse once the bridge runs. */
    fun connectCommand(status: BridgeStatus): String =
        "ssh $GUEST_USER@${status.bindAddress} -p ${status.port}"

    fun statusSummary(status: BridgeStatus): String = when (status.state) {
        BridgeState.STOPPED -> "Stopped"
        BridgeState.WAITING_FOR_KEY ->
            "On, but no key yet — ask your Muse for its SSH public key " +
                "and add it below. Nobody can connect until then."
        BridgeState.INSTALLING -> "Installing OpenSSH server…"
        BridgeState.STARTING -> "Starting…"
        BridgeState.RUNNING ->
            if (status.tailnetOnly) {
                "Running — ${connectCommand(status)} (Tailscale only, " +
                    "${status.authorizedKeyCount} authorized key(s))"
            } else {
                "Running — port ${status.port} on ALL networks. " +
                    "Join Tailscale on this phone to restrict it to your tailnet."
            }
        BridgeState.ERROR -> "Error: ${status.message ?: "unknown"}"
    }
}

enum class BridgeState { STOPPED, WAITING_FOR_KEY, INSTALLING, STARTING, RUNNING, ERROR }

data class BridgeStatus(
    val state: BridgeState = BridgeState.STOPPED,
    val port: Int = ClaudeBridgeConfig.DEFAULT_PORT,
    val bindAddress: String = "0.0.0.0",
    val tailnetOnly: Boolean = false,
    val message: String? = null,
    val authorizedKeyCount: Int = 0
)

object ClaudeBridgeManager {
    private const val TAG = "ClaudeBridge"
    private const val MAX_RESTARTS = 3
    private const val INSTALL_POLL_MS = 5_000L
    private const val INSTALL_WAIT_MS = 15 * 60 * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow(BridgeStatus())
    val status: StateFlow<BridgeStatus> = _status

    @Volatile private var process: Process? = null
    @Volatile private var stopping = false
    @Volatile private var startJob: Job? = null
    @Volatile private var restarts = 0

    fun isEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(ClaudeBridgeConfig.PREF_ENABLED, false)

    fun isRunning(): Boolean = process?.isAlive == true

    /** Starts the bridge if the toggle is on. Safe to call repeatedly. */
    fun maybeStart(context: Context) {
        if (!isEnabled(context)) return
        start(context.applicationContext)
    }

    fun start(context: Context) {
        if (isRunning() || startJob?.isActive == true) return
        stopping = false
        restarts = 0
        startJob = scope.launch { runBridge(context) }
    }

    fun stop() {
        stopping = true
        startJob?.cancel()
        startJob = null
        val p = process
        process = null
        if (p != null) {
            scope.launch { ProcessTree.killTree(p) }
        }
        _status.value = BridgeStatus(state = BridgeState.STOPPED)
    }

    private suspend fun runBridge(context: Context) {
        try {
            val runtime = UbuntuRuntime.getInstance(context)
            if (!runtime.isReady()) {
                _status.value = BridgeStatus(
                    BridgeState.ERROR,
                    message = "Ubuntu setup is not complete yet"
                )
                return
            }
            // No user-added key means nobody may log in; say so plainly
            // instead of silently sitting at Stopped.
            val keyCount = authorizedKeyCount(runtime)
            if (keyCount == 0) {
                _status.value = BridgeStatus(state = BridgeState.WAITING_FOR_KEY)
                return
            }
            if (!ensureSshdInstalled(context, runtime)) return
            if (stopping || !isEnabled(context)) return

            prepareGuestFiles(context, runtime)

            while (!stopping && isEnabled(context)) {
                val addresses = localIpv4Addresses()
                val (bind, tailnetOnly) = ClaudeBridgeConfig.chooseBindAddress(addresses)
                val port = ClaudeBridgeConfig.pickPort { candidate ->
                    runCatching { ServerSocket(candidate).use { true } }
                        .getOrDefault(false)
                }
                if (port == null) {
                    _status.value = BridgeStatus(
                        BridgeState.ERROR,
                        message = "Ports ${ClaudeBridgeConfig.DEFAULT_PORT}–" +
                            "${ClaudeBridgeConfig.DEFAULT_PORT + ClaudeBridgeConfig.MAX_PORT_TRIES - 1} are all busy"
                    )
                    return
                }
                writeGuestConfig(runtime, port, bind)
                _status.value = BridgeStatus(BridgeState.STARTING, port, bind, tailnetOnly, authorizedKeyCount = keyCount)

                val startedAt = System.currentTimeMillis()
                val proc = runtime.createSessionProcess(
                    sessionId = "claude-bridge",
                    execCommand = "mkdir -p /run/sshd && chmod 755 /run/sshd; " +
                        "exec /usr/sbin/sshd -D -e -f ${ClaudeBridgeConfig.GUEST_CONFIG_PATH}"
                )
                process = proc
                drainOutput(context, proc)
                _status.value = BridgeStatus(BridgeState.RUNNING, port, bind, tailnetOnly, authorizedKeyCount = keyCount)
                AnLixLog.write(
                    context, "bridge", "INFO",
                    "Muse Bridge sshd on $bind:$port tailnetOnly=$tailnetOnly"
                )
                LinuxService.refreshNotification()

                val exit = proc.waitFor()
                process = null
                LinuxService.refreshNotification()
                if (stopping || !isEnabled(context)) break
                val ranMs = System.currentTimeMillis() - startedAt
                Log.w(TAG, "sshd exited code=$exit after ${ranMs}ms")
                AnLixLog.write(context, "bridge", "WARN", "sshd exited code=$exit after ${ranMs}ms")
                if (ranMs > 60_000) restarts = 0
                if (++restarts > MAX_RESTARTS) {
                    _status.value = BridgeStatus(
                        BridgeState.ERROR, port, bind, tailnetOnly, authorizedKeyCount = keyCount,
                        message = "sshd keeps exiting (code $exit). See Share logs."
                    )
                    return
                }
                _status.value = BridgeStatus(BridgeState.STARTING, port, bind, tailnetOnly, authorizedKeyCount = keyCount)
                delay(2_000L * restarts)
            }
            if (_status.value.state != BridgeState.ERROR) {
                _status.value = BridgeStatus(state = BridgeState.STOPPED)
            }
        } catch (e: Exception) {
            if (!stopping) {
                Log.w(TAG, "Bridge failed: ${e.message}")
                AnLixLog.write(context, "bridge", "ERROR", "start failed: ${e.message}")
                _status.value = BridgeStatus(
                    BridgeState.ERROR, message = e.message ?: "failed to start"
                )
            }
        }
    }

    /**
     * Ensures openssh-server exists in the guest. Missing server goes
     * through the normal install queue (writer lock, persistence, history)
     * and we poll for the binary; the queue may be busy with user installs,
     * which is fine — the bridge simply waits its turn.
     */
    private suspend fun ensureSshdInstalled(
        context: Context,
        runtime: UbuntuRuntime
    ): Boolean {
        val sshd = File(runtime.rootfsDir, "usr/sbin/sshd")
        if (sshd.exists()) return true
        _status.value = BridgeStatus(state = BridgeState.INSTALLING)
        val pkg = PackageRepository.getCuratedPackages()
            .firstOrNull { it.id == "openssh-server" }
        if (pkg == null) {
            _status.value = BridgeStatus(
                BridgeState.ERROR, message = "openssh-server missing from catalog"
            )
            return false
        }
        PackageInstallationManager.getInstance(context).enqueueInstall(pkg)
        val deadline = System.currentTimeMillis() + INSTALL_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (stopping || !isEnabled(context)) return false
            if (sshd.exists()) return true
            delay(INSTALL_POLL_MS)
        }
        _status.value = BridgeStatus(
            BridgeState.ERROR,
            message = "OpenSSH server install did not finish. Check Downloads, then toggle again."
        )
        return false
    }

    /** Host keys and .ssh directory — host-side file work. */
    private fun prepareGuestFiles(context: Context, runtime: UbuntuRuntime) {
        val rootfs = runtime.rootfsDir
        // Host keys: generate in the guest if absent (ssh-keygen -A).
        val hostKey = File(rootfs, "etc/ssh/ssh_host_ed25519_key")
        if (!hostKey.exists()) {
            val proc = runtime.createSessionProcess(
                sessionId = "claude-bridge-keygen",
                execCommand = "mkdir -p /etc/ssh /run/sshd && ssh-keygen -A"
            )
            drainOutput(context, proc)
            proc.waitFor()
        }
        File(rootfs, "run/sshd").mkdirs()

        val sshDir = File(rootfs, "home/ubuntu/.ssh")
        sshDir.mkdirs()
        setOwnerOnly(sshDir, directory = true)
        val authKeys = File(sshDir, "authorized_keys")
        // Authorized keys come only from keys the user added in Settings.
        // The app ships no key of its own and never adds one; existing
        // user keys are preserved exactly as they are.
        if (!authKeys.exists()) authKeys.writeText("")
        setOwnerOnly(authKeys, directory = false)
    }

    private fun writeGuestConfig(runtime: UbuntuRuntime, port: Int, bind: String) {
        val dir = File(runtime.rootfsDir, "etc/anlix")
        dir.mkdirs()
        File(dir, "claude-bridge-sshd_config")
            .writeText(ClaudeBridgeConfig.sshdConfig(port, bind))
    }

    private fun setOwnerOnly(file: File, directory: Boolean) {
        runCatching {
            file.setReadable(false, false); file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true); file.setWritable(true, true)
            if (directory) file.setExecutable(true, true)
        }
    }

    /** sshd -e logs to stderr; drain it so the pipe never blocks sshd. */
    private fun drainOutput(context: Context, proc: Process) {
        scope.launch {
            runCatching {
                val logFile = File(context.filesDir, "claude-bridge.log")
                proc.inputStream.bufferedReader().forEachLine { line ->
                    runCatching {
                        if (logFile.length() > 256 * 1024) logFile.writeText("")
                        logFile.appendText(line + "\n")
                    }
                }
            }
        }
    }

    fun authorizedKeysFile(runtime: UbuntuRuntime): File =
        File(runtime.rootfsDir, "home/ubuntu/.ssh/authorized_keys")

    fun authorizedKeyCount(runtime: UbuntuRuntime): Int {
        val file = authorizedKeysFile(runtime)
        if (!file.exists()) return 0
        return ClaudeBridgeConfig.parseKeys(file.readText()).size
    }

    fun localIpv4Addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())
}
