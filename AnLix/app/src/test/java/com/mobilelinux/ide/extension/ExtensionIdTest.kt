package com.mobilelinux.ide.extension

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionIdTest {

    @Test
    fun `valid identifiers are accepted`() {
        assertTrue(ExtensionId.isValid("my.extension"))
        assertTrue(ExtensionId.isValid("ext-123"))
        assertTrue(ExtensionId.isValid("A_b.c-d"))
    }

    @Test
    fun `path traversal and separators are rejected`() {
        assertFalse(ExtensionId.isValid(".."))
        assertFalse(ExtensionId.isValid("a..b"))
        assertFalse(ExtensionId.isValid("../evil"))
        assertFalse(ExtensionId.isValid("a/b"))
        assertFalse(ExtensionId.isValid("a\\b"))
        assertFalse(ExtensionId.isValid("/abs"))
        assertFalse(ExtensionId.isValid(".hidden"))
        assertFalse(ExtensionId.isValid(""))
    }

    @Test
    fun `identifier length is bounded`() {
        assertTrue(ExtensionId.isValid("a".repeat(64)))
        assertFalse(ExtensionId.isValid("a".repeat(65)))
    }

    @Test
    fun `safe archive entries are accepted`() {
        assertTrue(ExtensionId.isSafeArchiveEntry("manifest.json"))
        assertTrue(ExtensionId.isSafeArchiveEntry("src/main.js"))
        assertTrue(ExtensionId.isSafeArchiveEntry("./src/main.js"))
    }

    @Test
    fun `directory traversal entries are rejected`() {
        assertFalse(ExtensionId.isSafeArchiveEntry("../evil.txt"))
        assertFalse(ExtensionId.isSafeArchiveEntry("src/../../evil.txt"))
        assertFalse(ExtensionId.isSafeArchiveEntry("..\\evil.txt"))
        assertFalse(ExtensionId.isSafeArchiveEntry("/etc/passwd"))
        assertFalse(ExtensionId.isSafeArchiveEntry("C:\\Windows\\evil.dll"))
        assertFalse(ExtensionId.isSafeArchiveEntry(""))
    }
}
