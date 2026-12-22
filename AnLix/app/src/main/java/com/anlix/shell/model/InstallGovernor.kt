package com.anlix.shell.model

/**
 * Heavy-package install governor (crash round 2).
 *
 * Pure and Android-free so the queue/install layer and the runtime can share
 * one classification. The Motorola G96 crash during queued data-science
 * installs (Matplotlib/Seaborn/OpenCV/Scikit-Image/JupyterLab/Miniconda/
 * NumPy/Torch) came from several small things multiplying: pip re-downloading
 * into every conda env with `--no-cache-dir`, BLAS/OpenMP spawning a thread
 * per core during import checks, sdist fallbacks starting compilers, and
 * heavy packages running back-to-back with no cooldown. This object only
 * *decides*; callers enforce (serialize, wait for memory/free space, apply
 * [GovernorPlan.env], sleep [GovernorPlan.cooldownMs] between packages).
 */
enum class HeavyClass { LIGHT, HEAVY, MEGA }

data class GovernorPlan(
    val heavyClass: HeavyClass,
    val env: Map<String, String>,
    val estimatedMb: Int,
    val cooldownMs: Long,
    val minFreeBytes: Long,
    val minAvailMemMb: Long
)

object InstallGovernor {

    /** One pip cache for every env: wheels are downloaded once, not per env. */
    const val SHARED_PIP_CACHE_DIR = "/home/ubuntu/.cache/pip"

    // Curated ids are the real catalog ids from PackageRepository
    // (e.g. "faiss-cpu", "tflite-runtime", "opencv-python"); common pip-name
    // aliases are included so classify() also works on a bare install command.
    private val MEGA_IDS = setOf(
        "torch", "torchvision", "torchaudio",
        "opencv-python", "opencv-python-headless", "opencv-contrib-python",
        "miniconda", "miniforge", "anaconda",
        "jupyterlab", "notebook",
        "transformers", "sentence-transformers",
        "whisper", "openai-whisper", "faster-whisper",
        "chromadb", "faiss", "faiss-cpu", "faiss-gpu",
        "spacy", "onnxruntime", "onnxruntime-gpu",
        "xgboost", "lightgbm", "catboost",
        "tensorflow", "tensorflow-gpu",
        // Desktop / toolchain entries whose apt transaction is desktop-sized.
        "xfce4-desktop", "libreoffice-suite", "vscode-gui", "gimp-gui",
        "build-essential",
        // ESP32 Arduino core: core + Xtensa/RISC-V toolchains + libs,
        // roughly 2 GB installed; a LIGHT classification would start it
        // next to a desktop with no memory gate.
        "esp32-arduino-core"
    )

    private val HEAVY_IDS = setOf(
        "numpy", "pandas", "scipy",
        "scikit-learn", "sklearn", "scikit-image", "skimage",
        "matplotlib", "seaborn", "plotly", "bokeh",
        "dask", "pyarrow", "polars", "numba",
        "librosa", "statsmodels", "streamlit", "gradio",
        "langchain", "datasets",
        "tensorflow-lite", "tflite", "tflite-runtime", "ai-edge-litert",
        "h5py", "gensim", "tokenizers", "nltk",
        // Large toolchains / runtimes (apt, but hundreds of MB + triggers).
        "gcc", "gplusplus", "g++", "clang", "llvm", "rust", "cargo",
        "golang", "openjdk-11", "openjdk-17", "openjdk-21",
        "kotlin-comp", "scala", "ghc", "erlang", "elixir",
        "ffmpeg", "vlc-gui", "firefox-gui", "r-base", "julia",
        "google-cloud-sdk", "postgresql", "mariadb-server",
        // Agent CLIs: native binary / large pip trees; LIGHT let them start
        // with no memory gate or cooldown and the app died mid-install.
        "claude-code", "opencode", "open-interpreter", "deepseek-harness",
        "deepseek-harness-sdk", "aider-chat",
        // Embedded toolchains: hundreds of MB of compiler downloads.
        "esp8266-arduino-core", "arduino-avr-core", "platformio"
    )

    /** Rough download+installed headroom per package, MB. Estimates, not quotas. */
    private val ESTIMATED_MB = mapOf(
        "torch" to 3000, "torchvision" to 1200, "torchaudio" to 900,
        "opencv-python" to 700, "opencv-python-headless" to 700,
        "miniconda" to 1500, "jupyterlab" to 900,
        "transformers" to 1200, "sentence-transformers" to 2200,
        "whisper" to 1800, "openai-whisper" to 1800,
        "chromadb" to 1200, "faiss-cpu" to 600, "faiss" to 600,
        "spacy" to 800, "onnxruntime" to 500,
        "xgboost" to 600, "lightgbm" to 400, "catboost" to 600,
        "tensorflow" to 2500,
        "xfce4-desktop" to 1500, "libreoffice-suite" to 1800,
        "vscode-gui" to 900, "gimp-gui" to 900, "build-essential" to 900,
        "numpy" to 250, "pandas" to 400, "scipy" to 500,
        "scikit-learn" to 600, "scikit-image" to 700,
        "matplotlib" to 350, "seaborn" to 400, "plotly" to 300,
        "dask" to 400, "pyarrow" to 400, "polars" to 350, "numba" to 600,
        "librosa" to 500, "statsmodels" to 400, "streamlit" to 500,
        "gradio" to 600, "langchain" to 500, "datasets" to 500,
        "tflite-runtime" to 300, "ai-edge-litert" to 300,
        "claude-code" to 600, "opencode" to 300, "open-interpreter" to 500,
        "deepseek-harness" to 400, "deepseek-harness-sdk" to 400,
        "ffmpeg" to 600, "rust" to 1200, "gcc" to 700, "clang" to 900,
        "r-base" to 800, "julia" to 900,
        "esp32-arduino-core" to 2200, "esp8266-arduino-core" to 700,
        "arduino-avr-core" to 400, "platformio" to 500, "arduino-cli" to 120
    )

    /**
     * Ordering hints ONLY: "install these first *if they are also queued*".
     * This is deliberately not an auto-install list — pip/apt resolve real
     * dependencies themselves; pulling e.g. miniconda in for every Python
     * package would be wrong. [orderQueue] additionally puts a queued
     * miniconda first so later Python packages land in the conda env
     * instead of being synced into a conda created afterwards.
     */
    private val DEPENDENCIES: Map<String, Set<String>> = mapOf(
        "pandas" to setOf("numpy"),
        "matplotlib" to setOf("numpy"),
        "scipy" to setOf("numpy"),
        "seaborn" to setOf("numpy", "pandas", "matplotlib", "scipy"),
        "scikit-learn" to setOf("numpy", "scipy"),
        "scikit-image" to setOf("numpy", "scipy"),
        "numba" to setOf("numpy"),
        "pyarrow" to setOf("numpy"),
        "dask" to setOf("numpy", "pandas"),
        "librosa" to setOf("numpy", "scipy"),
        "statsmodels" to setOf("numpy", "scipy", "pandas"),
        "streamlit" to setOf("pandas"),
        "datasets" to setOf("pyarrow"),
        "xgboost" to setOf("numpy", "scipy"),
        "lightgbm" to setOf("numpy", "scipy", "scikit-learn"),
        "catboost" to setOf("numpy", "pandas", "matplotlib"),
        "torchvision" to setOf("torch"),
        "torchaudio" to setOf("torch"),
        "whisper" to setOf("torch", "ffmpeg"),
        "openai-whisper" to setOf("torch", "ffmpeg"),
        // tokenizers first when both are queued: the catalog pins the
        // 0.23 line transformers requires (1.x breaks its import).
        "transformers" to setOf("torch", "tokenizers"),
        "sentence-transformers" to setOf("torch", "transformers"),
        "chromadb" to setOf("onnxruntime"),
        "jupyterlab" to setOf("miniconda"),
        // Cores bootstrap arduino-cli themselves, but when both are
        // queued the CLI entry should land first.
        "esp32-arduino-core" to setOf("arduino-cli"),
        "esp8266-arduino-core" to setOf("arduino-cli"),
        "arduino-avr-core" to setOf("arduino-cli")
    )

    /** Normalises a catalog id or pip name: case, `_`→`-`, strips extras/pins. */
    internal fun normalizeId(raw: String?): String =
        raw.orEmpty().trim().lowercase()
            .substringBefore('[').substringBefore('<').substringBefore('>')
            .substringBefore('=').substringBefore('~').substringBefore('!')
            .substringBefore(';').substringBefore(' ')
            .replace('_', '-')
            .trim('-', '.', ',')

    /**
     * Classifies one package. [category] may be an enum name
     * ("DATA_SCIENCE") or a display name ("AI & Data Science").
     *
     * Fallback for unknown ids, kept deliberately simple:
     *  - a pip-only install in a data-science category, or whose id/name
     *    looks data-science-ish, is HEAVY (unknown wheel size + native deps
     *    are exactly what crashed the phone);
     *  - desktop-category entries are MEGA, toolchain-looking apt entries
     *    are HEAVY;
     *  - everything else is LIGHT.
     * When [packageId] is unknown/blank, the pip target is recovered from
     * [installCommand] (`pkg-install-python <name> …` / `pip install <name>`)
     * so the runtime can govern a bare command string.
     */
    fun classify(
        packageId: String,
        name: String,
        category: String?,
        installCommand: String?
    ): HeavyClass {
        val id = normalizeId(packageId)
        if (id in MEGA_IDS) return HeavyClass.MEGA
        if (id in HEAVY_IDS) return HeavyClass.HEAVY

        // Recover the real target from the command when the id is not curated.
        val cmd = installCommand.orEmpty()
        val pipTarget = pipTargetOf(cmd)
        if (pipTarget != null && pipTarget != id) {
            if (pipTarget in MEGA_IDS) return HeavyClass.MEGA
            if (pipTarget in HEAVY_IDS) return HeavyClass.HEAVY
        }
        if (cmd.contains("install-conda") || cmd.contains("install-jupyter")) {
            return HeavyClass.MEGA
        }

        val cat = category.orEmpty().lowercase()
        val haystack = "$id ${name.lowercase()} ${cmd.lowercase()}"
        if (cat.contains("desktop") ||
            DESKTOP_PATTERN.containsMatchIn(haystack)
        ) {
            return HeavyClass.MEGA
        }
        if (TOOLCHAIN_PATTERN.containsMatchIn(haystack)) return HeavyClass.HEAVY

        val dataScienceCategory =
            cat.contains("data") || cat.contains("science") || cat == "ai"
        val pipOnly = pipTarget != null || cmd.contains("pkg-install-python")
        if (pipOnly && (dataScienceCategory || DATA_SCIENCE_PATTERN.containsMatchIn(haystack))) {
            return HeavyClass.HEAVY
        }
        if (dataScienceCategory && pipTarget == null && cmd.isBlank()) {
            // No command to inspect: a data-science catalog entry is
            // assumed native/wheel-heavy rather than risking another crash.
            return HeavyClass.HEAVY
        }
        return HeavyClass.LIGHT
    }

    /**
     * Builds the enforcement plan for one package on this device.
     * [availMemMb]/[freeBytes] may be 0/negative when unknown; unknown
     * memory is treated as low (caps tighten, never loosen).
     */
    fun plan(
        packageId: String,
        name: String,
        category: String?,
        installCommand: String?,
        cores: Int,
        availMemMb: Long,
        freeBytes: Long
    ): GovernorPlan {
        val heavyClass = classify(packageId, name, category, installCommand)
        val id = normalizeId(packageId).ifEmpty { pipTargetOf(installCommand.orEmpty()).orEmpty() }
        // Manager passes catalog id, runtime passes bare command: both must
        // land on the same estimate, so check the pip target as well (B8).
        val pipId = pipTargetOf(installCommand.orEmpty()).orEmpty()
        val estimatedMb = ESTIMATED_MB[id] ?: ESTIMATED_MB[pipId] ?: when (heavyClass) {
            HeavyClass.LIGHT -> 80
            HeavyClass.HEAVY -> 600
            HeavyClass.MEGA -> 1800
        }
        val lowMem = availMemMb in 1..1499 || availMemMb <= 0L
        val env = LinkedHashMap<String, String>()
        env["PIP_CACHE_DIR"] = SHARED_PIP_CACHE_DIR
        env["PIP_DISABLE_PIP_VERSION_CHECK"] = "1"
        env["MALLOC_ARENA_MAX"] = "2"
        env["ANLIX_GOV_CLASS"] = heavyClass.name
        if (heavyClass != HeavyClass.LIGHT) {
            // 1–2 threads: enough for wheel unpack/BLAS probes, never a
            // per-core thread storm on a phone that is also running the UI.
            val threads = when {
                cores <= 2 || lowMem -> 1
                heavyClass == HeavyClass.MEGA && availMemMb < 2500 -> 1
                else -> 2
            }
            val t = threads.toString()
            env["OMP_NUM_THREADS"] = t
            env["OPENBLAS_NUM_THREADS"] = t
            env["MKL_NUM_THREADS"] = t
            env["NUMEXPR_NUM_THREADS"] = t
            env["VECLIB_MAXIMUM_THREADS"] = t
            env["TOKENIZERS_PARALLELISM"] = "false"
            // If an sdist build is ever explicitly allowed, it must not
            // fan out into parallel compilers.
            val jobs = if (heavyClass == HeavyClass.MEGA && lowMem) "1" else "2"
            env["MAKEFLAGS"] = "-j$jobs"
            env["CMAKE_BUILD_PARALLEL_LEVEL"] = jobs
            env["CARGO_BUILD_JOBS"] = jobs
            env["ANLIX_GOV_HEAVY"] = "1"
            // HEAVY/MEGA sync into ONE env (B9): multi-env sync re-runs pip
            // (resolver + import checks) once per env for the same wheel,
            // doubling install time and memory pressure for no benefit.
            env["ANLIX_GOV_SINGLE_ENV"] = "1"
        }
        val cooldownMs = when (heavyClass) {
            HeavyClass.LIGHT -> 0L
            HeavyClass.HEAVY -> if (lowMem) 10_000L else 5_000L
            HeavyClass.MEGA -> if (lowMem) 30_000L else 15_000L
        }
        // Free-space floor: estimated footprint plus working margin for
        // the download cache and dpkg/pip temp copies.
        val minFreeBytes = when (heavyClass) {
            HeavyClass.LIGHT -> 256L * 1024 * 1024
            else -> (estimatedMb + 512L) * 1024 * 1024
        }
        val minAvailMemMb = when (heavyClass) {
            HeavyClass.LIGHT -> 256L
            HeavyClass.HEAVY -> 900L
            HeavyClass.MEGA -> 1400L
        }
        // freeBytes is part of the contract for callers comparing against
        // minFreeBytes; the plan itself does not loosen when space is ample.
        @Suppress("UNUSED_EXPRESSION") freeBytes
        return GovernorPlan(
            heavyClass = heavyClass,
            env = env,
            estimatedMb = estimatedMb,
            cooldownMs = cooldownMs,
            minFreeBytes = minFreeBytes,
            minAvailMemMb = minAvailMemMb
        )
    }

    /** Ordering hints for [packageId]; see [DEPENDENCIES]. Never self-referential. */
    fun dependenciesOf(packageId: String): Set<String> {
        val id = normalizeId(packageId)
        return DEPENDENCIES[id].orEmpty().filter { it != id }.toSet()
    }

    /**
     * Stable topological order for a queued set of ids: dependencies that
     * are also queued come first, miniconda (when queued) precedes Python
     * packages, and otherwise the user's original order is preserved.
     * Duplicates are dropped (first occurrence wins). The curated graph is
     * acyclic; if a future edit introduces a cycle, the remaining ids are
     * appended in original order rather than dropped.
     */
    fun orderQueue(packageIds: List<String>): List<String> {
        val ids = packageIds.map { normalizeId(it) }.filter { it.isNotEmpty() }.distinct()
        if (ids.size < 2) return ids
        val queued = ids.toSet()
        val deps: Map<String, Set<String>> = ids.associateWith { id ->
            val base = dependenciesOf(id).filter { it in queued && it != id }.toMutableSet()
            // Conda first: Python packages installed before conda exists
            // land in system Python and then get re-synced (or missed).
            if ("miniconda" in queued && id != "miniconda" && isPythonPackage(id)) {
                base.add("miniconda")
            }
            base
        }
        val result = mutableListOf<String>()
        val done = mutableSetOf<String>()
        val remaining = ids.toMutableList()
        while (remaining.isNotEmpty()) {
            // Earliest original index whose queued dependencies are all done.
            val next = remaining.firstOrNull { id -> deps[id].orEmpty().all { it in done } }
                ?: break // cycle: fall through and append the rest in order
            result.add(next)
            done.add(next)
            remaining.remove(next)
        }
        result.addAll(remaining)
        return result
    }

    /** Curated ids that are apt/desktop/toolchain, not Python-env packages. */
    private val NON_PYTHON_IDS = setOf(
        "xfce4-desktop", "libreoffice-suite", "vscode-gui", "gimp-gui",
        "build-essential", "gcc", "gplusplus", "g++", "clang", "llvm",
        "rust", "cargo", "golang", "openjdk-11", "openjdk-17", "openjdk-21",
        "kotlin-comp", "scala", "ghc", "erlang", "elixir", "ffmpeg",
        "vlc-gui", "firefox-gui", "r-base", "julia", "google-cloud-sdk",
        "postgresql", "mariadb-server", "miniconda"
    )

    /** Ids known (or reasonably assumed) to install into a Python env. */
    private fun isPythonPackage(id: String): Boolean =
        id !in NON_PYTHON_IDS &&
            (id in MEGA_IDS || id in HEAVY_IDS || id in DEPENDENCIES ||
                DEPENDENCIES.values.any { id in it })

    /** First pip target named by a `pkg-install-python`/`pip install` command. */
    internal fun pipTargetOf(command: String): String? {
        val lower = command.lowercase()
        PKG_INSTALL_PYTHON.find(lower)?.let { return normalizeId(it.groupValues[1]) }
        PIP_INSTALL.find(lower)?.let { match ->
            // Skip flags (and flag values we cannot parse reliably) until
            // the first bare package token.
            val rest = lower.substring(match.range.last + 1)
            for (token in rest.split(Regex("[\\s;|&]+"))) {
                val t = token.trim('\'', '"', '(', ')')
                if (t.isEmpty() || t.startsWith("-") || t.contains("://") ||
                    t in PIP_FLAG_VALUES
                ) {
                    continue
                }
                return normalizeId(t)
            }
        }
        return null
    }

    private val PKG_INSTALL_PYTHON =
        Regex("""pkg-install-python\s+([a-z0-9][a-z0-9_.\-]*)""")
    private val PIP_INSTALL =
        Regex("""\bpip3?\s+install\b|\bpython3?\s+-m\s+pip\s+install\b""")
    private val PIP_FLAG_VALUES = setOf("all:", ":all:")

    private val DESKTOP_PATTERN = Regex(
        """\b(xfce4?|kde|gnome|lxqt|mate-desktop|libreoffice|gimp|inkscape|blender)\b"""
    )
    private val TOOLCHAIN_PATTERN = Regex(
        """\b(build-essential|gcc|g\+\+|clang|llvm|rustc|cargo|openjdk|golang|ffmpeg)\b"""
    )
    private val DATA_SCIENCE_PATTERN = Regex(
        """(machine-learning|deep-learning|neural|tensor|vision|nlp|dataset|""" +
            """dataframe|statistics|stats|plot|chart|audio|speech|embedding|""" +
            """transformer|diffusion|opencv|sklearn|scikit|pandas|numpy)"""
    )
}
