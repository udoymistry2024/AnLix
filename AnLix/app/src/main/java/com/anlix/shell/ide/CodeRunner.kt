package com.anlix.shell.ide

import android.content.Context
import com.anlix.shell.runtime.UbuntuRuntime
import com.anlix.shell.util.StorageHelper
import java.io.File

/**
 * Pure host-path -> guest-path mapping. A path only maps through a root when it
 * is the root itself or sits below it at a `/` boundary, so a sibling such as
 * `/sdcard/AnLix_extra` never matches the `/sdcard/AnLix` workspace root.
 * Callers pass canonical paths; the longest matching root wins.
 */
internal object LinuxPathMapper {

    fun map(path: String, mappings: List<Pair<String, String>>): String {
        val normalized = path.trimEnd('/').ifEmpty { "/" }
        val match = mappings
            .map { (root, guest) -> root.trimEnd('/').ifEmpty { "/" } to guest.trimEnd('/') }
            .filter { (root, _) -> normalized == root || normalized.startsWith("$root/") }
            .maxByOrNull { it.first.length }
            ?: return path
        val rel = normalized.removePrefix(match.first)
        return (match.second + rel).ifEmpty { "/" }
    }
}

/**
 * Translates Android host paths into Ubuntu paths and resolves how an opened file should run.
 * Execution always happens in the IDE's integrated terminal, so the user sees the shell echo,
 * can interrupt with Ctrl-C and can keep typing into the program's stdin.
 */
class CodeRunner(private val context: Context) {

    /** Translates an Android host File path to its path inside the Ubuntu container. */
    fun toLinuxPath(file: File): String {
        val runtime = UbuntuRuntime.getInstance(context)
        val mappings = listOf(
            canonical(runtime.rootfsDir) to "",
            // Shared /sdcard path (app-scoped external storage)
            canonical(StorageHelper.getWorkspaceDir(context)) to "/sdcard/AnLix",
            canonical(StorageHelper.getSdcardMountDir(context)) to "/sdcard",
            // Imported external volumes are mirrored into the container as /mnt
            canonical(runtime.externalVolumesDir()) to
                com.anlix.shell.runtime.ParityEnv.GUEST_MOUNT_ROOT
        )
        return LinuxPathMapper.map(canonical(file), mappings)
    }

    private fun canonical(file: File): String = try {
        file.canonicalPath
    } catch (e: Exception) {
        file.absolutePath
    }

    /**
     * Run decision for a host file. Delegates every classification to [RunCommandResolver], which
     * covers Python, JS/TS, C/C++/Objective-C, Rust, Go, Java, Kotlin, Swift, Dart, Ruby, PHP, Perl,
     * Lua, R, Julia, Haskell, OCaml, Elixir, Zig/Nim/Crystal/D/V, shell families, SQL, PowerShell,
     * C#, Makefile, CMake, npm, Cargo, Gradle, Maven and prebuilt binaries, and refuses to "run"
     * data or document files.
     */
    fun planForFile(file: File): RunPlan =
        RunCommandResolver.planFor(toLinuxPath(file), readFirstLine(file), file.canExecute())

    /** Directory, as seen inside Ubuntu, that a file should be executed from. */
    fun linuxDirOf(file: File): String = File(toLinuxPath(file)).parent ?: "/home/ubuntu"

    private fun readFirstLine(file: File?): String = try {
        file?.bufferedReader()?.use { it.readLine() }?.trim() ?: ""
    } catch (e: Exception) {
        ""
    }
}
