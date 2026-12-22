package com.anlix.shell.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VolumeNamingTest {

    private fun volume(
        label: String,
        uuid: String = label,
        primary: Boolean = false,
        removable: Boolean = true,
        access: AccessMode = AccessMode.ALL_FILES_BIND,
        total: Long = 0L,
        free: Long = 0L,
        readOnly: Boolean = false,
        guestPath: String? = "/storage/$uuid",
        importedPath: String? = null
    ) = VolumeDescriptor(
        uuid = uuid,
        label = VolumeNaming.normalize(label, uuid),
        state = "mounted",
        primary = primary,
        removable = removable,
        totalBytes = total,
        freeBytes = free,
        guestPath = guestPath,
        accessMode = access,
        readOnly = readOnly,
        importedPath = importedPath
    )

    @Test
    fun freeTextAndroidDescriptionsBecomeSingleSafeSegments() {
        assertEquals("kingston_fdt", VolumeNaming.normalize("Kingston FDT", "x"))
        assertEquals("my_passport", VolumeNaming.normalize("My  Passport  ", "x"))
        assertEquals("etcpasswd", VolumeNaming.normalize("../../etc/passwd", "x"))
        assertEquals("sandisk", VolumeNaming.normalize("SanDisk®", "x"))
    }

    @Test
    fun unnameableVolumesStillGetAPlaceholder() {
        assertEquals("volume", VolumeNaming.normalize(null, "!!!"))
        assertEquals("volume", VolumeNaming.normalize("", ""))
    }

    @Test
    fun labelsAreTruncatedWithoutTrailingSeparators() {
        val long = VolumeNaming.normalize("a-very-long-descriptor-for-a-usb-stick", "x")
        assertTrue(long, long.length <= VolumeNaming.MAX_LABEL_LENGTH)
        assertFalse(long, long.endsWith("_"))
    }

    @Test
    fun duplicateLabelsAreSuffixedNotOverwritten() {
        assertEquals(
            listOf("kingston", "kingston_2", "kingston_3"),
            VolumeNaming.dedupe(listOf("kingston", "kingston", "kingston"))
        )
    }

    @Test
    fun dedupedLabelMatchesItsImportedPath() {
        val labels = VolumeNaming.dedupe(listOf("kingston", "kingston"))
        assertEquals("/mnt/kingston_2", VolumeNaming.importedPathFor(labels[1]))
    }

    @Test
    fun primaryPrecedesRemovableAndBothPrecedeRest() {
        val ordered = VolumeNaming.order(
            listOf(
                volume("SanDisk", removable = false),
                volume("Kingston"),
                volume("Internal", primary = true, removable = false)
            )
        )
        assertEquals(listOf("internal", "kingston", "sandisk"), ordered.map { it.label })
    }

    @Test
    fun guestPathNeedsAUuid() {
        assertEquals("/storage/1234-5678", VolumeNaming.guestPathFor("1234-5678"))
        assertNull(VolumeNaming.guestPathFor("   "))
    }

    @Test
    fun importedPathLandsUnderMnt() {
        assertEquals("/mnt/kingston", VolumeNaming.importedPathFor("Kingston"))
    }

    @Test
    fun usedPercentIsUnknownRatherThanZeroForEmptySizes() {
        assertEquals(-1, volume("Kingston").usedPercent)
        assertEquals(50, volume("Kingston", total = 100, free = 50).usedPercent)
    }

    @Test
    fun quotesAndBackslashesAreEscapedForJson() {
        assertEquals("a\\\"b", VolumeNaming.escape("a\"b"))
        assertEquals("c\\\\d", VolumeNaming.escape("c\\d"))
        assertEquals("e\\nf", VolumeNaming.escape("e\nf"))
        assertEquals("tab", VolumeNaming.escape("t\u0000ab"))
    }

    @Test
    fun jsonCarriesTheFieldsTheGuestCliReads() {
        val json = VolumeNaming.volumesJson(
            listOf(volume("Kingston", uuid = "1234-5678", total = 64, free = 16))
        )
        listOf(
            "\"label\": \"kingston\"",
            "\"uuid\": \"1234-5678\"",
            "\"state\": \"mounted\"",
            "\"primary\": false",
            "\"removable\": true",
            "\"read_only\": false",
            "\"total_bytes\": 64",
            "\"free_bytes\": 16",
            "\"access\": \"all_files_bind\"",
            "\"guest_path\": \"/storage/1234-5678\"",
            "\"imported_path\": null"
        ).forEach { assertTrue("missing $it in\n$json", json.contains(it)) }
    }

    @Test
    fun emptyScanSerialisesAsAnEmptyArray() {
        assertEquals("[]\n", VolumeNaming.volumesJson(emptyList()))
    }

    @Test
    fun byteFormattingDistinguishesSizes() {
        assertEquals("512 B", VolumeNaming.formatBytes(512))
        assertEquals("4 KB", VolumeNaming.formatBytes(4096))
        assertEquals("1.5 MB", VolumeNaming.formatBytes(1536 * 1024))
        assertEquals("2.0 GB", VolumeNaming.formatBytes(2L * 1024 * 1024 * 1024))
        assertEquals("0 B", VolumeNaming.formatBytes(-10))
    }
}
