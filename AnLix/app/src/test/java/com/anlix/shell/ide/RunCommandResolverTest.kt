package com.anlix.shell.ide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunCommandResolverTest {

    private fun run(path: String, firstLine: String = "", exec: Boolean = false) =
        RunCommandResolver.planFor(path, firstLine, exec)

    @Test
    fun pythonFileRunsThroughPython3() {
        val p = run("/sdcard/AnLix/proj/main.py")
        assertEquals(RunKind.RUN, p.kind)
        assertEquals("python3 'main.py'", p.command)
        assertEquals("python3", p.tool)
        assertTrue(p.wrappedCommand(), p.wrappedCommand().contains("command -v python3"))
    }

    @Test
    fun browserFilesAreNotRunInTerminal() {
        assertEquals(RunKind.OPEN_BROWSER, run("/proj/index.html").kind)
        assertEquals(RunKind.OPEN_BROWSER, run("/proj/PAGE.HTM").kind)
        assertEquals(RunKind.OPEN_BROWSER, run("/proj/logo.svg").kind)
    }

    @Test
    fun dataAndDocumentFilesAreNeverFedToBash() {
        val files = listOf(
            "README.md", "notes.txt", "data.json", "config.yaml", "app.toml", "style.css",
            "util.h", "photo.png", "song.mp3", "archive.zip", "app.exe", "lib.so",
            "creds.pem", "snap.db", "table.csv", "page.xhtml.bak", ".env", "MAIN.PY.txt"
        )
        for (name in files) {
            val p = run("/proj/$name")
            assertEquals("$name -> NOT_RUNNABLE", RunKind.NOT_RUNNABLE, p.kind)
            assertTrue("$name has a reason", p.reason.isNotBlank())
            assertFalse("$name is not run", p.command.isNotBlank())
        }
    }

    @Test
    fun notRunnableReasonIsEchoedInsteadOfRun() {
        val echoed = RunCommandResolver.commandFor("/proj/notes.md", "", false)
        assertTrue(echoed, echoed.startsWith("echo "))
        assertTrue(echoed, echoed.contains("Markdown"))
    }

    @Test
    fun shebangTakesPriorityOverExtension() {
        // Audit C8: run through the interpreter (preserving shebang args)
        // instead of chmod +x, which mutated the file mode and dropped args.
        val p = run("/proj/tool.py", "#!/usr/bin/env python3")
        assertEquals(RunKind.RUN, p.kind)
        assertEquals("'python3' 'tool.py'", p.command)
        assertEquals("python3", p.tool)
        assertEquals(
            "'python3' '-u' 'tool.py'",
            run("/proj/tool.py", "#!/usr/bin/env -S python3 -u").command
        )

        assertEquals("sh", run("/proj/run.sh", "#!/bin/sh").tool)
    }

    @Test
    fun shebangToolIsParsedConservatively() {
        assertNull(RunCommandResolver.shebangTool("#!/bin/sh; rm -rf /"))
        assertEquals("sh", RunCommandResolver.shebangTool("#!/bin/sh"))
        assertEquals("python3.11", RunCommandResolver.shebangTool("#!/usr/bin/python3.11 -u"))
        assertEquals("bash", RunCommandResolver.shebangTool("#!/usr/bin/env  bash  -e"))
        assertNull(RunCommandResolver.shebangTool("echo hi"))
    }

    @Test
    fun buildFilesUseTheirOwnTool() {
        assertEquals("make", run("/proj/Makefile").command)
        assertEquals("cargo", run("/proj/Cargo.toml").tool)
        assertTrue(run("/proj/package.json").command.startsWith("npm start"))
        assertTrue(run("/proj/CMakeLists.txt").command.contains("cmake .."))
        assertEquals("go run .", run("/proj/go.mod").command)
        assertEquals(RunKind.NOT_RUNNABLE, run("/proj/Dockerfile").kind)
        assertEquals(RunKind.NOT_RUNNABLE, run("/proj/requirements.txt").kind)
    }

    @Test
    fun compiledLanguagesBuildThenRunTheBinary() {
        // Output goes to .anlix-build/ (never overwrites a user file) and is
        // run via an explicit ./ path because "." is not on PATH.
        // Audit C8: output name carries the source extension so a.c and
        // a.cpp in one folder never overwrite each other's binary.
        assertEquals(
            "mkdir -p '.anlix-build' && gcc 'a.c' -o '.anlix-build/a-c.out' && './.anlix-build/a-c.out'",
            run("/proj/a.c").command
        )
        assertTrue(run("/proj/a.cpp").command.contains("'.anlix-build/a-cpp.out'"))
        assertTrue(run("/proj/a.cpp").command.contains("-std=c++17"))
        assertEquals("rustc", run("/proj/a.rs").tool)
        assertFalse(run("/proj/a.rs").command.contains("cargo"))
        assertTrue(run("/proj/a.f90").command.contains("gfortran"))
    }

    @Test
    fun adaUsesGnatmake() {
        val p = run("/proj/main.adb")
        assertEquals("gnatmake", p.tool)
        assertTrue(p.command, p.command.contains("gnatmake 'main.adb'"))
    }

    @Test
    fun cmakeRunsInSubshell() {
        val command = run("/proj/CMakeLists.txt").command
        assertEquals("(mkdir -p build && cd build && cmake .. && cmake --build .)", command)
        assertFalse(command.contains("cd -"))
    }

    @Test
    fun envDashSShebangResolvesRealTool() {
        assertEquals("python3", RunCommandResolver.shebangTool("#!/usr/bin/env -S python3 -u"))
        assertEquals("python3", RunCommandResolver.shebangTool("#!/usr/bin/env FOO=1 python3"))
        assertEquals("bash", RunCommandResolver.shebangTool("#!/usr/bin/env -i bash"))
        assertNull(RunCommandResolver.shebangTool("#!/usr/bin/env -S"))
    }

    @Test
    fun sqlScriptIsFedToSqliteOnStdin() {
        assertEquals("sqlite3 :memory: < 'q.sql'", run("/proj/q.sql").command)
    }

    @Test
    fun typescriptDoesNotAutoDownload() {
        val command = run("/proj/app.ts").command
        assertTrue(command, command.contains("npx --no-install tsx"))
        assertFalse(command.contains("--yes"))
    }

    @Test
    fun packageJsonDoesNotFallBackToTests() {
        assertEquals("npm start", run("/proj/package.json").command)
    }

    @Test
    fun broadLanguageCoverageIsRunnable() {
        val runnable = listOf(
            "app.js", "app.mjs", "app.cjs", "index.ts", "view.jsx", "main.go", "Main.java",
            "Hello.class", "app.jar", "App.kt", "build.kts", "a.sh", "a.bash", "a.zsh", "a.fish",
            "a.ksh", "a.lua", "a.rb", "Rakefile.rb", "a.php", "a.pl", "a.pm", "a.r", "a.jl",
            "a.dart", "a.swift", "a.hs", "a.ml", "a.exs", "a.cr", "a.nim", "a.zig", "a.v", "a.d",
            "a.clj", "a.scala", "a.groovy", "a.f90", "a.pas", "a.cob", "a.lisp", "a.scm", "a.rkt",
            "a.tcl", "a.awk", "a.sql", "a.psql", "a.ps1", "a.cs", "a.wasm", "a.bats", "a.cmake",
            "a.m", "a.mm", "a.adb", "a.coffee", "a.t", "a.sed", "a.bzl", "a.p8", "a.rs", "a.c"
        )
        for (name in runnable) {
            assertEquals("$name -> RUN", RunKind.RUN, run("/proj/$name").kind)
        }
        assertEquals(RunKind.RUN, run("/proj/Rakefile").kind)
    }

    @Test
    fun extensionlessFilesFallBackToExecBit() {
        assertEquals("'./program'", run("/proj/program", "", exec = true).command)
        assertNull(run("/proj/program", "", exec = true).tool)
        assertEquals("bash 'script'", run("/proj/script", "", exec = false).command)
        assertEquals(RunKind.NOT_RUNNABLE, run("/proj/README").kind)
        assertEquals(RunKind.NOT_RUNNABLE, run("/proj/LICENSE").kind)
    }

    @Test
    fun prebuiltBinariesAreExecutedDirectly() {
        assertEquals("'./hello.out'", run("/proj/hello.out").command)
        assertEquals("'./tool.bin'", run("/proj/tool.bin").command)
        assertTrue(run("/proj/app.jar").command.startsWith("java -jar"))
    }

    @Test
    fun namesWithShellMetacharactersStaySingleQuoted() {
        val p = run("/proj/ev'il \"\$(id).py")
        assertEquals("python3 'ev'\\''il \"\$(id).py'", p.command)

        assertTrue(run("/proj/my script.py").command.contains("'my script.py'"))
    }

    @Test
    fun missingToolHintIsActionableAndNeverKillsTheShell() {
        val wrapped = run("/proj/main.py").wrappedCommand()
        assertTrue(wrapped, wrapped.contains("python3 $HINT"))
        assertFalse(wrapped, wrapped.contains("exit"))
        assertTrue(wrapped, wrapped.endsWith("; fi"))
    }

    @Test
    fun wrappedCommandLeavesRawExecutablesAlone() {
        assertEquals("'./hello'", run("/proj/hello", "", exec = true).wrappedCommand())
    }

    @Test
    fun directoriesAndRootPathsResolveToTheirName() {
        assertEquals("python3 'main.py'", run("/sdcard/AnLix/work/main.py").command)
        assertEquals("python3 'main.py'", run("main.py").command)
        assertEquals("python3 'MAIN.PY'", run("/proj/MAIN.PY").command)
    }

    private companion object {
        const val HINT = "is not installed - open the Libraries tab to install it"
    }
}
