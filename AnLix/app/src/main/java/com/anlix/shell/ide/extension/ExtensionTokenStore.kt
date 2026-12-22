package com.anlix.shell.ide.extension

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-extension capability tokens for the JS bridge.
 *
 * All extensions share one WebView realm, so a self-asserted extensionId is
 * not proof of identity: any extension could name another extension and
 * inherit its permissions. Instead the host issues a random token when an
 * extension is loaded and hands it only to that extension's API closure;
 * every bridge call must present the matching token. Tokens are never
 * persisted and are revoked when the extension is unloaded.
 */
class ExtensionTokenStore {

    private val tokens = ConcurrentHashMap<String, String>()
    private val random = SecureRandom()

    /** Issues (or rotates) the token for [extensionId] and returns it. */
    fun issue(extensionId: String): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        tokens[extensionId] = token
        return token
    }

    fun authenticate(extensionId: String?, token: String?): Boolean {
        if (extensionId.isNullOrEmpty() || token.isNullOrEmpty()) return false
        val expected = tokens[extensionId] ?: return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            token.toByteArray(Charsets.UTF_8)
        )
    }

    fun revoke(extensionId: String) {
        tokens.remove(extensionId)
    }

    fun clear() {
        tokens.clear()
    }
}
