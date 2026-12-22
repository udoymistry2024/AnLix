package com.anlix.shell.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallGovernorTest {

    private fun classify(id: String, category: String? = null, cmd: String? = null) =
        InstallGovernor.classify(id, id, category, cmd)

    // The exact queue that crashed the Motorola G96 (round 2).
    @Test
    fun crashQueuePackagesAreGoverned() {
        assertEquals(HeavyClass.MEGA, classify("torch"))
        assertEquals(HeavyClass.MEGA, classify("opencv-python"))
        assertEquals(HeavyClass.MEGA, classify("miniconda"))
        assertEquals(HeavyClass.MEGA, classify("jupyterlab"))
        assertEquals(HeavyClass.HEAVY, classify("matplotlib"))
        assertEquals(HeavyClass.HEAVY, classify("seaborn"))
        assertEquals(HeavyClass.HEAVY, classify("scikit-image"))
        assertEquals(HeavyClass.HEAVY, classify("numpy"))
    }

    @Test
    fun curatedMegaAndHeavyIdsUseRealCatalogIds() {
        for (id in listOf(
            "torchvision", "torchaudio", "transformers", "whisper",
            "sentence-transformers", "chromadb", "faiss-cpu", "spacy",
            "onnxruntime", "xgboost", "lightgbm", "catboost",
            "xfce4-desktop", "libreoffice-suite", "build-essential"
        )) {
            assertEquals(id, HeavyClass.MEGA, classify(id))
        }
        for (id in listOf(
            "pandas", "scipy", "scikit-learn", "plotly", "dask", "pyarrow",
            "polars", "numba", "librosa", "statsmodels", "streamlit",
            "gradio", "langchain", "datasets", "tflite-runtime"
        )) {
            assertEquals(id, HeavyClass.HEAVY, classify(id))
        }
        // Embedded toolchains: ESP32 core is desktop-sized, the rest heavy.
        assertEquals(HeavyClass.MEGA, classify("esp32-arduino-core"))
        assertEquals(HeavyClass.HEAVY, classify("esp8266-arduino-core"))
        assertEquals(HeavyClass.HEAVY, classify("arduino-avr-core"))
        assertEquals(HeavyClass.HEAVY, classify("platformio"))
        assertEquals(HeavyClass.LIGHT, classify("esptool"))
        assertEquals(HeavyClass.LIGHT, classify("curl"))
        assertEquals(HeavyClass.LIGHT, classify("requests"))
        assertEquals(HeavyClass.LIGHT, classify("jq"))
    }

    @Test
    fun classifyRecoversTargetFromInstallCommand() {
        // Runtime path: bare command, no catalog id.
        assertEquals(
            HeavyClass.MEGA,
            InstallGovernor.classify(
                "", "", null,
                "/usr/local/bin/pkg-install-python torch - torch"
            )
        )
        assertEquals(
            HeavyClass.MEGA,
            InstallGovernor.classify(
                "", "", null,
                "/usr/local/bin/pkg-install-python opencv-python-headless python3-opencv cv2"
            )
        )
        assertEquals(
            HeavyClass.HEAVY,
            InstallGovernor.classify("", "", null, "pip3 install --break-system-packages numpy")
        )
        assertEquals(
            HeavyClass.MEGA,
            InstallGovernor.classify("", "", null, "/usr/local/bin/install-conda")
        )
        assertEquals(
            HeavyClass.MEGA,
            InstallGovernor.classify("", "", null, "/usr/local/bin/install-jupyter")
        )
    }

    @Test
    fun unknownPipPackageFallback() {
        // Data-science category + pip install => HEAVY, even if unknown.
        assertEquals(
            HeavyClass.HEAVY,
            classify(
                "some-new-ml-lib", category = "DATA_SCIENCE",
                cmd = "/usr/local/bin/pkg-install-python some-new-ml-lib - some_new_ml_lib"
            )
        )
        assertEquals(
            HeavyClass.HEAVY,
            classify(
                "vision-toolkit", category = "AI & Data Science",
                cmd = "pip install vision-toolkit"
            )
        )
        // Unknown pip package outside data science stays LIGHT.
        assertEquals(
            HeavyClass.LIGHT,
            classify("tiny-cli", category = "UTILITIES", cmd = "pip install tiny-cli")
        )
        // Desktop category is MEGA; toolchain-looking apt is HEAVY.
        assertEquals(HeavyClass.MEGA, classify("some-gui", category = "DESKTOP_APPS"))
        assertEquals(
            HeavyClass.HEAVY,
            classify("gcc-13", cmd = "sudo apt-get install -y gcc-13")
        )
    }

    @Test
    fun megaPlanCapsThreadsAndForcesSingleEnv() {
        val plan = InstallGovernor.plan(
            "torch", "PyTorch", "DATA_SCIENCE", null,
            cores = 8, availMemMb = 4096, freeBytes = 20L * 1024 * 1024 * 1024
        )
        assertEquals(HeavyClass.MEGA, plan.heavyClass)
        assertEquals("1", plan.env["ANLIX_GOV_HEAVY"])
        assertEquals("1", plan.env["ANLIX_GOV_SINGLE_ENV"])
        assertEquals(InstallGovernor.SHARED_PIP_CACHE_DIR, plan.env["PIP_CACHE_DIR"])
        assertEquals("2", plan.env["MALLOC_ARENA_MAX"])
        assertEquals("false", plan.env["TOKENIZERS_PARALLELISM"])
        for (key in listOf(
            "OMP_NUM_THREADS", "OPENBLAS_NUM_THREADS",
            "MKL_NUM_THREADS", "NUMEXPR_NUM_THREADS"
        )) {
            val threads = plan.env[key]!!.toInt()
            assertTrue("$key=$threads", threads in 1..2)
        }
        assertTrue(plan.estimatedMb >= 2000)
        assertTrue(plan.cooldownMs >= 15_000L)
        assertTrue(plan.minFreeBytes > plan.estimatedMb * 1024L * 1024L)
        assertTrue(plan.minAvailMemMb >= 1000L)
    }

    @Test
    fun lowMemoryTightensPlan() {
        val plan = InstallGovernor.plan(
            "numpy", "NumPy", "DATA_SCIENCE", null,
            cores = 8, availMemMb = 800, freeBytes = 0
        )
        assertEquals(HeavyClass.HEAVY, plan.heavyClass)
        // HEAVY always forces single-env (audit B9), tight memory or not.
        assertEquals("1", plan.env["ANLIX_GOV_SINGLE_ENV"])
        assertEquals("1", plan.env["OMP_NUM_THREADS"])
        assertEquals("-j2", plan.env["MAKEFLAGS"])

        val megaLow = InstallGovernor.plan(
            "torch", "PyTorch", null, null, cores = 4, availMemMb = 900, freeBytes = 0
        )
        assertEquals("1", megaLow.env["OMP_NUM_THREADS"])
        assertEquals("-j1", megaLow.env["MAKEFLAGS"])
        assertEquals("1", megaLow.env["CMAKE_BUILD_PARALLEL_LEVEL"])
        assertEquals("1", megaLow.env["CARGO_BUILD_JOBS"])
        assertTrue(megaLow.cooldownMs > 15_000L)
    }

    @Test
    fun heavyPlanWithAmpleMemoryStillSingleEnv() {
        // Audit B9: HEAVY/MEGA always sync into ONE env — multi-env sync
        // re-ran pip per env, doubling install time and memory pressure.
        val plan = InstallGovernor.plan(
            "pandas", "Pandas", "DATA_SCIENCE", null,
            cores = 8, availMemMb = 4096, freeBytes = 0
        )
        assertEquals(HeavyClass.HEAVY, plan.heavyClass)
        assertEquals("1", plan.env["ANLIX_GOV_SINGLE_ENV"])
        assertEquals("2", plan.env["OMP_NUM_THREADS"])
        assertEquals(5_000L, plan.cooldownMs)
    }

    @Test
    fun lightPlanHasNoThreadCapsOrCooldown() {
        val plan = InstallGovernor.plan(
            "curl", "cURL", "UTILITIES", "sudo apt-get install -y curl",
            cores = 8, availMemMb = 4096, freeBytes = 0
        )
        assertEquals(HeavyClass.LIGHT, plan.heavyClass)
        assertFalse(plan.env.containsKey("OMP_NUM_THREADS"))
        assertFalse(plan.env.containsKey("ANLIX_GOV_HEAVY"))
        assertEquals(0L, plan.cooldownMs)
        // Shared pip cache applies to everything.
        assertEquals(InstallGovernor.SHARED_PIP_CACHE_DIR, plan.env["PIP_CACHE_DIR"])
    }

    @Test
    fun dependenciesAreAcyclicAndTargetRealIds() {
        val known = setOf(
            "numpy", "pandas", "scipy", "matplotlib", "seaborn",
            "scikit-learn", "scikit-image", "torch", "torchvision",
            "torchaudio", "whisper", "transformers", "sentence-transformers",
            "chromadb", "onnxruntime", "jupyterlab", "miniconda", "ffmpeg",
            "dask", "librosa", "statsmodels", "streamlit", "datasets",
            "pyarrow", "numba", "xgboost", "lightgbm", "catboost", "tokenizers"
        )
        for (id in known) {
            val deps = InstallGovernor.dependenciesOf(id)
            assertFalse("$id depends on itself", id in deps)
            for (dep in deps) {
                assertTrue("$id -> $dep is not a known id", dep in known)
            }
        }
        // Acyclic: ordering the whole known set must respect every edge.
        val ordered = InstallGovernor.orderQueue(known.toList())
        assertEquals(known.size, ordered.size)
        val position = ordered.withIndex().associate { (i, id) -> id to i }
        for (id in known) {
            for (dep in InstallGovernor.dependenciesOf(id)) {
                assertTrue("$dep must precede $id", position[dep]!! < position[id]!!)
            }
        }
    }

    @Test
    fun orderQueuePutsDependenciesAndMinicondaFirst() {
        val ordered = InstallGovernor.orderQueue(
            listOf("seaborn", "torchvision", "numpy", "torch", "miniconda", "pandas", "matplotlib")
        )
        assertEquals("miniconda", ordered.first())
        fun before(a: String, b: String) =
            assertTrue("$a before $b in $ordered", ordered.indexOf(a) < ordered.indexOf(b))
        before("numpy", "pandas")
        before("numpy", "seaborn")
        before("pandas", "seaborn")
        before("matplotlib", "seaborn")
        before("torch", "torchvision")
        before("miniconda", "numpy")
    }

    @Test
    fun orderQueueIsStableAndDedupes() {
        // No dependencies among these: original order preserved.
        assertEquals(
            listOf("curl", "jq", "htop"),
            InstallGovernor.orderQueue(listOf("curl", "jq", "htop"))
        )
        assertEquals(
            listOf("numpy", "curl"),
            InstallGovernor.orderQueue(listOf("numpy", "numpy", "curl"))
        )
        assertEquals(emptyList<String>(), InstallGovernor.orderQueue(emptyList()))
        // scipy before sklearn/skimage.
        val ordered = InstallGovernor.orderQueue(
            listOf("scikit-learn", "scikit-image", "scipy", "numpy")
        )
        assertTrue(ordered.indexOf("numpy") < ordered.indexOf("scipy"))
        assertTrue(ordered.indexOf("scipy") < ordered.indexOf("scikit-learn"))
        assertTrue(ordered.indexOf("scipy") < ordered.indexOf("scikit-image"))
    }
}
