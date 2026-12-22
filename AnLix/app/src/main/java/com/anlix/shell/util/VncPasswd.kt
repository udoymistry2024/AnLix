package com.anlix.shell.util

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Builds the TigerVNC password file (`~/.vnc/passwd`) on the host.
 *
 * The guest cannot be relied on for this: `vncpasswd` lives in
 * tigervnc-tools (not always installed) and Ubuntu's OpenSSL 3 refuses
 * DES-ECB without the legacy provider, so the old guest-side fallback
 * failed on a stock rootfs and the desktop never started.
 *
 * Format (vncpasswd obfuscation): the password truncated/padded to
 * 8 bytes, DES-ECB encrypted with the fixed bit-reversed VNC key.
 */
object VncPasswd {

    private val KEY = byteArrayOf(
        0xe8.toByte(), 0x4a, 0xd6.toByte(), 0x60,
        0xc4.toByte(), 0x72, 0x1a, 0xe0.toByte()
    )

    private val ANSI_ESCAPE = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")

    /** 8-byte obfuscated password file content for [password]. */
    fun encode(password: String): ByteArray {
        val plain = ByteArray(8)
        val bytes = password.toByteArray(Charsets.UTF_8)
        System.arraycopy(bytes, 0, plain, 0, minOf(bytes.size, 8))
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(KEY, "DES"))
        return cipher.doFinal(plain)
    }

    /** Removes ANSI colour/control sequences from guest log text. */
    fun stripAnsi(text: String): String =
        ANSI_ESCAPE.replace(text, "").replace("\r", "").trim()
}
