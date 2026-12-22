package com.anlix.shell.ide.extension

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionTokenStoreTest {

    @Test
    fun `issued token authenticates only its own extension`() {
        val store = ExtensionTokenStore()
        val tokenA = store.issue("ext.a")
        val tokenB = store.issue("ext.b")
        assertTrue(store.authenticate("ext.a", tokenA))
        assertTrue(store.authenticate("ext.b", tokenB))
        // Identity spoofing: naming another extension with your own token fails.
        assertFalse(store.authenticate("ext.b", tokenA))
        assertFalse(store.authenticate("ext.a", tokenB))
    }

    @Test
    fun `missing or wrong tokens are rejected`() {
        val store = ExtensionTokenStore()
        store.issue("ext.a")
        assertFalse(store.authenticate("ext.a", null))
        assertFalse(store.authenticate("ext.a", ""))
        assertFalse(store.authenticate("ext.a", "0".repeat(64)))
        assertFalse(store.authenticate(null, "whatever"))
        assertFalse(store.authenticate("ext.unknown", "whatever"))
    }

    @Test
    fun `reissuing rotates and revoking invalidates`() {
        val store = ExtensionTokenStore()
        val first = store.issue("ext.a")
        val second = store.issue("ext.a")
        assertNotEquals(first, second)
        assertFalse(store.authenticate("ext.a", first))
        assertTrue(store.authenticate("ext.a", second))
        store.revoke("ext.a")
        assertFalse(store.authenticate("ext.a", second))
    }

    @Test
    fun `tokens are long random hex`() {
        val store = ExtensionTokenStore()
        val token = store.issue("ext.a")
        assertEquals(64, token.length)
        assertTrue(token.all { it in '0'..'9' || it in 'a'..'f' })
        assertNotEquals(token, store.issue("ext.b"))
    }
}
