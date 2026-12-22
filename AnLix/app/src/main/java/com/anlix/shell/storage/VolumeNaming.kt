package com.anlix.shell.storage

import com.anlix.shell.runtime.ParityEnv

/**
 * Naming and serialisation for storage volumes. Pure, because the rules that decide
 * what a USB stick is called inside Ubuntu ("/mnt/ Kingston_FDT → kingston") are
 * exactly the rules that must not silently collide between two devices.
 */
object VolumeNaming {

    const val MAX_LABEL_LENGTH = 24

    /** Android descriptions are free text ("SDI 1", "My Passport"); a path segment is not. */
    fun normalize(raw: String?, fallback: String): String {
        val cleaned = sanitise(raw)
        if (cleaned.isNotEmpty()) return cleaned.take(MAX_LABEL_LENGTH).trimEnd('_')
        val fromFallback = sanitise(fallback)
        return if (fromFallback.isEmpty()) "volume" else fromFallback
    }

    private fun sanitise(value: String?): String {
        val out = StringBuilder()
        var pendingSeparator = false
        for (ch in (value ?: "").trim()) {
            val lower = ch.lowercaseChar()
            when {
                lower in 'a'..'z' || lower in '0'..'9' -> {
                    if (out.isNotEmpty() && pendingSeparator) out.append('_')
                    out.append(lower)
                    pendingSeparator = false
                }
                lower == '_' || lower == ' ' || lower == '-' -> pendingSeparator = out.isNotEmpty()
            }
        }
        return out.toString()
    }

    /** Two identical pendrives must not both claim /mnt/kingston. */
    fun dedupe(labels: List<String>): List<String> {
        val seen = HashMap<String, Int>()
        return labels.map { raw ->
            val count = seen.merge(raw, 1, Int::plus)!!
            // Underscore, not hyphen: normalize() turns '-' into '_', so a
            // hyphenated suffix would not match its imported /mnt path.
            if (count == 1) raw else "${raw}_${count}"
        }
    }

    /** Primary first, then removable, then the rest, each alphabetically. */
    fun order(volumes: List<VolumeDescriptor>): List<VolumeDescriptor> =
        volumes.sortedWith(
            compareBy({ !it.primary }, { !it.removable }, { it.label.lowercase() })
        )

    fun guestPathFor(uuid: String): String? {
        val segment = uuid.trim()
        if (segment.isEmpty()) return null
        return "/storage/$segment"
    }

    fun importedPathFor(label: String): String =
        "${ParityEnv.GUEST_MOUNT_ROOT}/${normalize(label, label)}"

    fun escape(value: String): String = buildString {
        for (ch in value) {
            when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch == '\n' -> append("\\n")
                ch == '\r' -> append("\\r")
                ch == '\t' -> append("\\t")
                ch.code < 0x20 -> Unit // control characters cannot survive a JSON string
                else -> append(ch)
            }
        }
    }

    fun volumesJson(volumes: List<VolumeDescriptor>): String {
        val body = volumes.joinToString(",\n    ") { volume ->
            buildString {
                append("{\n")
                append("      \"label\": \"").append(escape(volume.label)).append("\",\n")
                append("      \"uuid\": \"").append(escape(volume.uuid)).append("\",\n")
                append("      \"state\": \"").append(escape(volume.state)).append("\",\n")
                append("      \"primary\": ").append(volume.primary).append(",\n")
                append("      \"removable\": ").append(volume.removable).append(",\n")
                append("      \"read_only\": ").append(volume.readOnly).append(",\n")
                append("      \"total_bytes\": ").append(volume.totalBytes.coerceAtLeast(0L)).append(",\n")
                append("      \"free_bytes\": ").append(volume.freeBytes.coerceAtLeast(0L)).append(",\n")
                append("      \"access\": \"").append(escape(volume.accessMode.name.lowercase())).append("\",\n")
                append("      \"guest_path\": ").append(volume.guestPath?.let { "\"${escape(it)}\"" } ?: "null").append(",\n")
                append("      \"imported_path\": ").append(volume.importedPath?.let { "\"${escape(it)}\"" } ?: "null").append("\n")
                append("    }")
            }
        }
        return if (body.isEmpty()) "[]\n" else "[\n    $body\n  ]\n"
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        val kb = safe / 1024L
        val mb = kb / 1024L
        val gb = mb / 1024L
        return when {
            gb > 0 -> "${gb}.${(mb % 1024L) * 10 / 1024L} GB"
            mb > 0 -> "${mb}.${(kb % 1024L) * 10 / 1024L} MB"
            kb > 0 -> "${kb} KB"
            else -> "$safe B"
        }
    }
}
