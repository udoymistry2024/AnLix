package com.mobilelinux.ide

/** What the IDE should do when the user taps Run. */
enum class RunKind { RUN, OPEN_BROWSER, NOT_RUNNABLE }

/**
 * @param command shell snippet for [RunKind.RUN], relative to the file's directory and free of any
 *                availability probe, so it stays readable in the custom-run dialog
 * @param tool    interpreter/compiler that must exist for [command] to work, if any
 * @param reason  human-readable explanation for [RunKind.NOT_RUNNABLE]
 */
data class RunPlan(
    val kind: RunKind,
    val command: String = "",
    val tool: String? = null,
    val reason: String = ""
) {
    /** [command] with a `command -v` probe that prints an install hint instead of "command not found". */
    fun wrappedCommand(): String = RunCommandResolver.wrapWithAvailabilityCheck(this)
}

/**
 * Decides how to execute any file the IDE can open, from its path, first line and exec bit.
 * Pure Kotlin (no Android, no IO) so every mapping is unit-testable.
 */
object RunCommandResolver {

    private const val HINT = "is not installed - open the Libraries tab to install it"

    private val BROWSER_EXTS = setOf("html", "htm", "xhtml", "html5", "shtml", "svg")

    private val NOT_RUNNABLE = mapOf(
        "md" to "Markdown is markup, not a program.",
        "markdown" to "Markdown is markup, not a program.",
        "rst" to "reStructuredText is markup, not a program.",
        "adoc" to "AsciiDoc is markup, not a program.",
        "txt" to "Plain text is not a program.",
        "text" to "Plain text is not a program.",
        "log" to "Log files are output, not a program.",
        "rtf" to "Rich Text documents are not a program.",
        "pdf" to "PDF documents are not a program.",
        "doc" to "Word documents are not a program.",
        "docx" to "Word documents are not a program.",
        "xls" to "Spreadsheets are not a program.",
        "xlsx" to "Spreadsheets are not a program.",
        "ppt" to "Slides are not a program.",
        "pptx" to "Slides are not a program.",
        "odt" to "OpenDocument files are not a program.",
        "ods" to "OpenDocument files are not a program.",
        "csv" to "CSV is tabular data, not a program.",
        "tsv" to "TSV is tabular data, not a program.",
        "parquet" to "Parquet is tabular data, not a program.",
        "json" to "JSON is data. Run the script that reads it.",
        "jsonc" to "JSON is data. Run the script that reads it.",
        "json5" to "JSON is data. Run the script that reads it.",
        "yaml" to "YAML is data. Run the program that reads it.",
        "yml" to "YAML is data. Run the program that reads it.",
        "toml" to "TOML is data. Run the program that reads it.",
        "ini" to "INI is a settings file, not a program.",
        "cfg" to "This is a settings file, not a program.",
        "conf" to "This is a settings file, not a program.",
        "config" to "This is a settings file, not a program.",
        "properties" to "This is a settings file, not a program.",
        "env" to "Environment files are loaded with: source filename",
        "editorconfig" to "This is an editor settings file, not a program.",
        "gitignore" to "This is a git settings file, not a program.",
        "xml" to "XML is data. Run the program that reads it.",
        "xsd" to "XML schemas are data, not a program.",
        "plist" to "Property lists are data, not a program.",
        "proto" to ".proto files are compiled by protoc, not run directly.",
        "graphql" to "GraphQL schemas are data, not a program.",
        "gql" to "GraphQL schemas are data, not a program.",
        "tf" to "Terraform files are applied with terraform plan/apply, not run.",
        "patch" to "Patches are applied with patch, not run.",
        "diff" to "Patches are applied with patch, not run.",
        "css" to "Stylesheets are loaded by a page; open the HTML file instead.",
        "scss" to "Stylesheets are compiled by sass, not run.",
        "sass" to "Stylesheets are compiled by sass, not run.",
        "less" to "Stylesheets are compiled by lessc, not run.",
        "styl" to "Stylesheets are compiled by stylus, not run.",
        "h" to "Header files are included by a source file, not run alone.",
        "hpp" to "Header files are included by a source file, not run alone.",
        "hxx" to "Header files are included by a source file, not run alone.",
        "hh" to "Header files are included by a source file, not run alone.",
        "inl" to "Inline files are included by a source file, not run alone.",
        "def" to "Definition files are not run alone.",
        "png" to "Images are not a program.",
        "jpg" to "Images are not a program.",
        "jpeg" to "Images are not a program.",
        "gif" to "Images are not a program.",
        "bmp" to "Images are not a program.",
        "webp" to "Images are not a program.",
        "ico" to "Icons are not a program.",
        "tiff" to "Images are not a program.",
        "psd" to "Design files are not a program.",
        "mp3" to "Audio files are not a program.",
        "wav" to "Audio files are not a program.",
        "flac" to "Audio files are not a program.",
        "mp4" to "Video files are not a program.",
        "mkv" to "Video files are not a program.",
        "avi" to "Video files are not a program.",
        "mov" to "Video files are not a program.",
        "webm" to "Video files are not a program.",
        "ttf" to "Fonts are not a program.",
        "otf" to "Fonts are not a program.",
        "woff" to "Fonts are not a program.",
        "zip" to "Archives are extracted, not run.",
        "tar" to "Archives are extracted, not run.",
        "gz" to "Archives are extracted, not run.",
        "tgz" to "Archives are extracted, not run.",
        "bz2" to "Archives are extracted, not run.",
        "xz" to "Archives are extracted, not run.",
        "7z" to "Archives are extracted, not run.",
        "rar" to "Archives are extracted, not run.",
        "apk" to "Android packages are installed, not run here.",
        "aab" to "Android packages are installed, not run here.",
        "aar" to "Android libraries are linked, not run.",
        "deb" to "Debian packages are installed with apt, not run.",
        "iso" to "Disk images are not a program.",
        "img" to "Disk images are not a program.",
        "so" to "Shared libraries are linked, not run.",
        "a" to "Static libraries are linked, not run.",
        "o" to "Object files are linked, not run.",
        "obj" to "Object files are linked, not run.",
        "dll" to "Libraries are linked, not run.",
        "exe" to "Windows binaries cannot run inside the Linux engine.",
        "pyc" to "Compiled Python is imported, not run.",
        "pyo" to "Compiled Python is imported, not run.",
        "dex" to "Dalvik classes are not run here.",
        "pem" to "Key material is not a program.",
        "key" to "Key material is not a program.",
        "crt" to "Certificates are not a program.",
        "cer" to "Certificates are not a program.",
        "p12" to "Key material is not a program.",
        "pfx" to "Key material is not a program.",
        "lock" to "Lock files are generated, not run.",
        "sum" to "Checksum files are generated, not run.",
        "map" to "Source maps are generated, not run.",
        "swp" to "Editor swap files are not a program.",
        "bak" to "Backups are not a program.",
        "tmp" to "Temporary files are not a program.",
        "temp" to "Temporary files are not a program.",
        "cache" to "Cache files are generated, not run.",
        "sqlite" to "Databases are queried with sqlite3, not run.",
        "db" to "Databases are queried with sqlite3, not run.",
        "db3" to "Databases are queried with sqlite3, not run."
    )

    private val SAFE_TOOL = Regex("[A-Za-z0-9._+-]{1,64}")

    /** POSIX single-quote escaping — safe for names containing spaces, quotes or shell metachars. */
    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** Shebang `#!/usr/bin/env bash -e` -> `bash`; `#!/bin/sh` -> `sh`; anything odd -> null. */
    fun shebangTool(firstLine: String): String? {
        val trimmed = firstLine.trim()
        if (!trimmed.startsWith("#!")) return null
        val parts = trimmed.removePrefix("#!").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val head = parts[0].substringAfterLast('/')
        val tool = if (head == "env" && parts.size > 1) parts[1].substringAfterLast('/') else head
        return tool.takeIf { SAFE_TOOL.matches(it) }
    }

    fun wrapWithAvailabilityCheck(plan: RunPlan): String {
        val tool = plan.tool
        if (plan.kind != RunKind.RUN) return "echo ${shellQuote(plan.reason)}"
        if (tool == null || !SAFE_TOOL.matches(tool)) return plan.command
        return "if command -v $tool >/dev/null 2>&1; then ${plan.command}; " +
            "else echo \"[AnLix] $tool $HINT\"; fi"
    }

    private fun run(command: String, tool: String? = null) = RunPlan(RunKind.RUN, command, tool)

    private fun compileAndRun(tool: String, source: String, out: String, flags: String): RunPlan =
        run("$tool $flags$source -o $out && $out", tool)

    /**
     * @param linuxPath  path as seen inside the Ubuntu engine
     * @param firstLine  first line of the file (empty when unreadable)
     * @param canExecute host-side exec bit, used for extension-less files
     */
    fun planFor(linuxPath: String, firstLine: String, canExecute: Boolean): RunPlan {
        val file = linuxPath.trimEnd('/').substringAfterLast('/')
        val lowerName = file.lowercase()
        val ext = if (lowerName.contains('.')) lowerName.substringAfterLast('.') else ""
        val q = shellQuote(file)
        val rel = shellQuote("./$file")
        val base = if (ext.isEmpty()) lowerName else lowerName.removeSuffix(".$ext")

        if (BROWSER_EXTS.contains(ext)) return RunPlan(RunKind.OPEN_BROWSER)

        val shebang = shebangTool(firstLine)
        if (shebang != null) return run("chmod +x $q && $rel", shebang)

        // Project entry points resolve through their own build tool, not by extension.
        when (lowerName) {
            "makefile", "gnumakefile", "bsdmakefile" -> return run("make", "make")
            "cmakelists.txt" ->
                return run("mkdir -p build && cd build && cmake .. && cmake --build . ; cd - >/dev/null 2>&1", "cmake")
            "cargo.toml" -> return run("cargo run", "cargo")
            "go.mod" -> return run("go run .", "go")
            "package.json" ->
                return run("npm start 2>/dev/null || npm test 2>/dev/null || npm run dev", "npm")
            "pom.xml" -> return run("mvn -q compile exec:java", "mvn")
            "build.gradle", "build.gradle.kts" -> return run("./gradlew run 2>/dev/null || gradle run", "java")
            "dockerfile", "docker-compose.yml", "compose.yaml", "gemfile", "requirements.txt",
            "environment.yml", "podfile" ->
                return RunPlan(
                    RunKind.NOT_RUNNABLE,
                    reason = "$file describes how a project is built or installed, not a program to run."
                )
        }

        NOT_RUNNABLE[ext]?.let { return RunPlan(RunKind.NOT_RUNNABLE, reason = it) }

        val out = shellQuote("$base.out")
        return when (ext) {
            "py", "pyw", "pyz" -> run("python3 $q", "python3")
            "ipynb" -> RunPlan(
                RunKind.NOT_RUNNABLE,
                reason = "Notebooks run in Jupyter; start it from the Desktop tab."
            )
            "js", "cjs", "mjs", "flow" -> run("node $q", "node")
            "jsx", "tsx", "ts", "mts", "cts" -> run("npx --yes tsx $q", "npx")
            "coffee" -> run("coffee $q", "coffee")
            "c" -> compileAndRun("gcc", q, out, "")
            "cpp", "cc", "cxx", "cp", "c++" -> compileAndRun("g++", q, out, "-std=c++17 ")
            "m", "mm" -> compileAndRun("gcc", q, out, "-x objective-c -lobjc ")
            "f", "for", "f90", "f95", "f03", "f08", "f18" -> compileAndRun("gfortran", q, out, "")
            "pas", "pp", "dpr", "pascal" -> compileAndRun("fpc", q, out, "")
            "adb", "ads" -> compileAndRun("gnat", q, out, "")
            "cob", "cbl" -> compileAndRun("cobc", q, out, "-x ")
            "rs" -> compileAndRun("rustc", q, out, "")
            "zig" -> run("zig run $q", "zig")
            "go" -> run("go run $q", "go")
            "dart" -> run("dart run $q", "dart")
            "java" -> run("java $q", "java")
            "class" -> run(
                "java -cp . ${shellQuote(file.removeSuffix(".class").replace(Regex("[^A-Za-z0-9_$]"), "_"))}",
                "java"
            )
            "jar", "war" -> run("java -jar $q", "java")
            "groovy", "gvy" -> run("groovy $q", "groovy")
            "scala" -> run("scala $q", "scala")
            "kts" -> run("kotlinc -script $q", "kotlinc")
            "kt" -> {
                val jar = shellQuote("$base.jar")
                run("kotlinc $q -include-runtime -d $jar && java -jar $jar", "kotlinc")
            }
            "clj", "cljs" -> run("clojure $q", "clojure")
            "rb" -> run("ruby $q", "ruby")
            "rake" -> run("rake", "rake")
            "gemspec" -> RunPlan(RunKind.NOT_RUNNABLE, reason = "Gemspecs describe a package, not a program.")
            "php", "phtml" -> run("php $q", "php")
            "pl", "pm", "t" -> run("perl $q", "perl")
            "lua" -> run("lua $q", "lua")
            "r", "rd" -> run("Rscript $q", "Rscript")
            "jl" -> run("julia $q", "julia")
            "swift" -> run("swift $q", "swift")
            "hs", "lhs" -> run("runghc $q", "runghc")
            "ml", "mli" -> run("ocaml $q", "ocaml")
            "ex", "exs" -> run("elixir $q", "elixir")
            "erl", "escript" -> run("escript $q", "escript")
            "cr" -> run("crystal run $q", "crystal")
            "nim" -> run("nim --hints=off --run $q", "nim")
            "v" -> run("v run $q", "v")
            "d" -> run("rdmd $q", "rdmd")
            "wasm" -> run("wasmtime $q", "wasmtime")
            "lisp", "lsp" -> run("sbcl --script $q", "sbcl")
            "scm", "ss", "sps" -> run("guile $q", "guile")
            "rkt" -> run("racket $q", "racket")
            "tcl" -> run("tclsh $q", "tclsh")
            "awk" -> run("awk -f $q", "awk")
            "sed" -> run("sed -n -f $q", "sed")
            "ps1", "psm1", "psd1" -> run("pwsh -File $q", "pwsh")
            "cs" -> run("mcs $q -out:${shellQuote("$base.exe")} && mono ${shellQuote("$base.exe")}", "mcs")
            "bat", "cmd" -> RunPlan(
                RunKind.NOT_RUNNABLE,
                reason = "Windows batch files cannot run inside the Linux engine."
            )
            "sh", "bash" -> run("bash $q", "bash")
            "zsh" -> run("zsh $q", "zsh")
            "fish" -> run("fish $q", "fish")
            "ksh" -> run("ksh $q", "ksh")
            "csh", "tcsh" -> run("tcsh $q", "tcsh")
            "sql" -> run("sqlite3 $q", "sqlite3")
            "mysql" -> run("mysql -t < $q", "mysql")
            "psql" -> run("psql -f $q", "psql")
            "cmake" -> run("cmake -P $q", "cmake")
            "bzl", "star" -> run("starlark exec $q", "starlark")
            "bats" -> run("bats $q", "bats")
            "p8" -> run("pic8 $q", "pic8")
            "out", "bin", "elf" -> run(rel)
            "" -> when {
                lowerName.startsWith("readme") ->
                    RunPlan(RunKind.NOT_RUNNABLE, reason = "Readme files are documentation, not a program.")
                lowerName.startsWith("license") ->
                    RunPlan(RunKind.NOT_RUNNABLE, reason = "License files are documentation, not a program.")
                canExecute -> run(rel)
                else -> run("bash $q", "bash")
            }
            else -> RunPlan(
                RunKind.NOT_RUNNABLE,
                reason = "\".$ext\" files aren't recognised as programs by AnLix."
            )
        }
    }

    /** Convenience for callers that only need a ready-to-type shell snippet. */
    fun commandFor(linuxPath: String, firstLine: String, canExecute: Boolean): String =
        wrapWithAvailabilityCheck(planFor(linuxPath, firstLine, canExecute))
}
