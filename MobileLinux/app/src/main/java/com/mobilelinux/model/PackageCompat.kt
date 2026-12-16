package com.mobilelinux.model

/**
 * Shared package-store rules used by the catalog, shell wrappers, manager and UI.
 */
object PackageCompat {

    val MODULE_ALIASES: Map<String, String> = mapOf(
        "opencv-python" to "cv2",
        "opencv-contrib-python" to "cv2",
        "opencv-python-headless" to "cv2",
        "scikit-learn" to "sklearn",
        "scikit-image" to "skimage",
        "Pillow" to "PIL",
        "pillow" to "PIL",
        "beautifulsoup4" to "bs4",
        "PyYAML" to "yaml",
        "pyyaml" to "yaml",
        "sherlock-project" to "sherlock_project",
        "hashID" to "hashid",
        "hashid" to "hashid",
        "speedtest-cli" to "speedtest",
        "openai-whisper" to "whisper",
        "faiss-cpu" to "faiss",
        "Cython" to "Cython",
        "cython" to "Cython",
        "ai-edge-litert" to "ai_edge_litert",
        "yt-dlp" to "yt_dlp"
    )

    val PROTECTED_IDS: Set<String> = setOf(
        "python3-full",
        "perl",
        "curl",
        "wget",
        "iproute2",
        "ethtool",
        "tar",
        "gzip",
        "xz-utils",
        "sed",
        "grep",
        "diffutils",
        "which",
        "ca-certificates",
        "openssl",
        "ssh",
        "tzdata",
        "locales"
    )

    data class PyInvocation(
        val pipPackage: String,
        val aptPackage: String?,
        val moduleName: String
    )

    fun moduleFor(pipPackage: String): String =
        MODULE_ALIASES[pipPackage] ?: pipPackage.replace('-', '_')

    fun isProtected(id: String): Boolean = id in PROTECTED_IDS

    fun parsePkgInstallPythonInvocations(command: String): List<PyInvocation> {
        val invocationRegex = Regex("""/usr/local/bin/pkg-install-python\s+([^;|&]+)""")
        return invocationRegex.findAll(command).mapNotNull { match ->
            val tokens = match.groupValues[1]
                .trim()
                .split(Regex("""\s+"""))
                .filter { it.isNotEmpty() }

            val pipPackage = tokens.firstOrNull()
                ?.takeUnless { it == "]" || it.startsWith("-") }
                ?: return@mapNotNull null
            val aptPackage = tokens.getOrNull(1)
                ?.takeUnless { it == "-" || it.startsWith("-") }
            val moduleName = tokens.getOrNull(2)
                ?.takeUnless { it == "-" || it.startsWith("-") }
                ?: moduleFor(pipPackage)

            PyInvocation(pipPackage, aptPackage, moduleName)
        }.distinct().toList()
    }

    /**
     * Returns the apt target list only for the exact two-attempt command shape, so
     * packages with a third fallback (nuclei, awscli) keep their fallback intact.
     */
    fun normalizeSimpleApt(command: String): String? {
        val trimmed = command.trim()
        val match = SIMPLE_APT_REGEX.matchEntire(trimmed) ?: return null
        return match.groupValues[1].trim()
    }

    fun parseNpmGlobalPackages(command: String): List<String> {
        val raw = command
            .substringAfter("npm install -g", "")
            .substringBefore(";")
            .substringBefore("&&")
            .substringBefore("||")
            .trim()
        if (raw.isEmpty()) return emptyList()
        return raw.split(Regex("""\s+"""))
            .map { it.trim().trimEnd(';', ')', '&', '|') }
            .filter { it.isNotEmpty() && !it.startsWith("-") && it != "sudo" }
    }

    fun parseGemName(command: String): String? {
        val raw = command.substringAfter("gem install", "").trim()
        if (raw.isEmpty()) return null
        return raw.split(Regex("""\s+"""))
            .map { it.trim().trimEnd(';', ')', '&', '|') }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("-") && it !in setOf("&&", "||", ";") }
    }

    /**
     * Extracts apt install targets from any command shape (simple two-attempt,
     * wrapper prelude, ensure-node fallback, multi-package lines).
     */
    fun parseAptInstallTargets(command: String): List<String> {
        val keyword = Regex("""apt-get\s+install\s+(?:-[^\s]+\s+)*""")
        val targets = linkedSetOf<String>()
        for (match in keyword.findAll(command)) {
            val rest = command.substring(match.range.last + 1)
            for (rawToken in rest.split(Regex("""\s+"""))) {
                val token = rawToken.trim()
                if (token.isEmpty()) continue
                val clean = token.trimEnd(';', ')', '&', '|')
                val targetLike = clean.isNotEmpty() &&
                    !clean.startsWith("-") &&
                    !clean.startsWith("$") &&
                    clean.all { it.isLetterOrDigit() || it in "-.+:_" }
                if (targetLike) {
                    targets.add(clean)
                }
                if (!targetLike || clean != token) break
            }
        }
        return targets.toList()
    }

    private val SIMPLE_APT_REGEX = Regex(
        """^sudo apt-get install -y\s+(.+?)\s*\|\|\s*\(\(sudo apt-get update\s*\|\|\s*true\)\s*&&\s*sudo apt-get install -y\s+\1\)\s*$"""
    )
}
