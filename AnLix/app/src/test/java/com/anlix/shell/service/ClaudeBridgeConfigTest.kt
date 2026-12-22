package com.anlix.shell.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeBridgeConfigTest {

    // Synthetic sample keys (not any real Muse's key): the app must ship
    // no embedded key, so tests use made-up ones like a user would paste.
    private val sampleEd25519 =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhscHR4f my-muse"
    private val sampleRsa =
        "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQC7 user@pc"

    @Test
    fun `sshd config is key only and locked down`() {
        val config = ClaudeBridgeConfig.sshdConfig(2222, "100.100.1.2")
        assertTrue(config.contains("Port 2222"))
        assertTrue(config.contains("ListenAddress 100.100.1.2"))
        assertTrue(config.contains("PasswordAuthentication no"))
        assertTrue(config.contains("KbdInteractiveAuthentication no"))
        assertTrue(config.contains("PermitRootLogin no"))
        assertTrue(config.contains("AllowUsers ubuntu"))
        assertTrue(config.contains("X11Forwarding no"))
        assertTrue(config.contains("AllowAgentForwarding no"))
        assertTrue(config.contains("AllowTcpForwarding no"))
        assertFalse(config.contains("PasswordAuthentication yes"))
    }

    @Test
    fun `pasted keys validate and fingerprint`() {
        assertTrue(ClaudeBridgeConfig.isValidPublicKey(sampleEd25519))
        assertNull(ClaudeBridgeConfig.keyValidationError(sampleEd25519))
        assertEquals(
            "SHA256:ZkAslGjFiUHdGf/WUL8rQvkib4PTvQatUV0OUQSncCA",
            ClaudeBridgeConfig.keyFingerprint(sampleEd25519)
        )
        val label = ClaudeBridgeConfig.keyLabel(sampleEd25519)
        assertTrue(label.contains("ssh-ed25519"))
        assertTrue(label.contains("my-muse"))
        assertTrue(label.contains("SHA256:ZkAslGjFiUHdGf/"))
    }

    @Test
    fun `validation errors are specific`() {
        assertNotNull(ClaudeBridgeConfig.keyValidationError(""))
        assertTrue(
            ClaudeBridgeConfig.keyValidationError(
                "-----BEGIN OPENSSH PRIVATE KEY-----"
            )!!.contains("private key")
        )
        assertTrue(
            ClaudeBridgeConfig.keyValidationError("not a key")!!
                .contains("Unsupported key type")
        )
        assertTrue(
            ClaudeBridgeConfig.keyValidationError("ssh-ed25519")!!
                .contains("whole line")
        )
        assertTrue(
            ClaudeBridgeConfig.keyValidationError("ssh-ed25519 !!!not-base64!!!")!!
                .contains("base64")
        )
        // Type stated in the line must match the type inside the blob.
        assertTrue(
            ClaudeBridgeConfig.keyValidationError(
                sampleEd25519.replaceFirst("ssh-ed25519", "ssh-rsa")
            )!!.contains("mismatch")
        )
        // Truncated blob.
        assertNotNull(
            ClaudeBridgeConfig.keyValidationError("ssh-ed25519 AAAAC3NzaC1l")
        )
        assertFalse(ClaudeBridgeConfig.isValidPublicKey("garbage"))
    }

    @Test
    fun `ensureKey adds once and preserves other lines`() {
        val once = ClaudeBridgeConfig.ensureKey(sampleRsa + "\n", sampleEd25519)
        val twice = ClaudeBridgeConfig.ensureKey(once, sampleEd25519)
        assertEquals(once, twice)
        assertEquals(2, ClaudeBridgeConfig.parseKeys(twice).size)
    }

    @Test
    fun `removeKey removes only the matching key`() {
        val both = ClaudeBridgeConfig.ensureKey(sampleRsa + "\n", sampleEd25519)
        val body = sampleEd25519.split(" ")[1]
        val remaining = ClaudeBridgeConfig.removeKey(both, body)
        assertEquals(listOf(sampleRsa), ClaudeBridgeConfig.parseKeys(remaining))
        // Removing the last key leaves nobody authorized.
        val empty = ClaudeBridgeConfig.removeKey(
            remaining, sampleRsa.split(" ")[1]
        )
        assertTrue(ClaudeBridgeConfig.parseKeys(empty).isEmpty())
    }

    @Test
    fun `tailscale address detection uses CGNAT range`() {
        assertTrue(ClaudeBridgeConfig.isTailscaleAddress("100.64.0.1"))
        assertTrue(ClaudeBridgeConfig.isTailscaleAddress("100.127.255.254"))
        assertFalse(ClaudeBridgeConfig.isTailscaleAddress("100.128.0.1"))
        assertFalse(ClaudeBridgeConfig.isTailscaleAddress("192.168.1.5"))
        assertFalse(ClaudeBridgeConfig.isTailscaleAddress("garbage"))
    }

    @Test
    fun `bind choice prefers tailnet and warns otherwise`() {
        val (bind, tailnetOnly) = ClaudeBridgeConfig.chooseBindAddress(
            listOf("192.168.1.5", "100.101.2.3")
        )
        assertEquals("100.101.2.3", bind)
        assertTrue(tailnetOnly)

        val (fallback, fallbackTailnet) = ClaudeBridgeConfig.chooseBindAddress(
            listOf("192.168.1.5")
        )
        assertEquals("0.0.0.0", fallback)
        assertFalse(fallbackTailnet)
    }

    @Test
    fun `port picker skips busy ports and gives up`() {
        assertEquals(2222, ClaudeBridgeConfig.pickPort { true })
        assertEquals(2224, ClaudeBridgeConfig.pickPort { it >= 2224 })
        assertNull(ClaudeBridgeConfig.pickPort { false })
    }

    @Test
    fun `status summary is truthful for every state`() {
        val tailnet = ClaudeBridgeConfig.statusSummary(
            BridgeStatus(
                BridgeState.RUNNING, 2222, "100.101.2.3",
                tailnetOnly = true, authorizedKeyCount = 1
            )
        )
        assertTrue(tailnet.contains("ssh ubuntu@100.101.2.3 -p 2222"))
        assertTrue(tailnet.contains("Tailscale only"))
        assertTrue(tailnet.contains("1 authorized"))
        val exposed = ClaudeBridgeConfig.statusSummary(
            BridgeStatus(BridgeState.RUNNING, 2223, "0.0.0.0", tailnetOnly = false)
        )
        assertTrue(exposed.contains("ALL networks"))
        assertEquals(
            "Stopped",
            ClaudeBridgeConfig.statusSummary(BridgeStatus(BridgeState.STOPPED))
        )
        val waiting = ClaudeBridgeConfig.statusSummary(
            BridgeStatus(BridgeState.WAITING_FOR_KEY)
        )
        assertTrue(waiting.contains("no key yet"))
        assertTrue(waiting.contains("your Muse"))
        assertTrue(
            ClaudeBridgeConfig.statusSummary(
                BridgeStatus(BridgeState.INSTALLING)
            ).contains("Installing OpenSSH")
        )
    }

    @Test
    fun `pairing guide covers tailscale key paste toggle and address`() {
        val guide = ClaudeBridgeConfig.PAIRING_GUIDE
        assertTrue(guide.contains("Tailscale"))
        assertTrue(guide.contains("same account"))
        assertTrue(guide.contains("SSH public key"))
        assertTrue(guide.contains("Add a public key"))
        assertTrue(guide.contains("toggle on"))
        assertTrue(guide.contains("ssh ubuntu@100."))
        assertTrue(
            ClaudeBridgeConfig.SAFETY_WARNING.contains("your own Muse")
        )
        assertTrue(
            ClaudeBridgeConfig.SAFETY_WARNING.contains("full access")
        )
    }
}
