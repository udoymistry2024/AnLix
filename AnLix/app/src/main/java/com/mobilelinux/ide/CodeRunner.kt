package com.mobilelinux.ide

import android.content.Context
import com.mobilelinux.runtime.UbuntuRuntime
import com.mobilelinux.util.StorageHelper
import java.io.File

/**
 * Translates Android host paths into Ubuntu paths and resolves how an opened file should run.
 * Execution always happens in the IDE's integrated terminal, so the user sees the shell echo,
 * can interrupt with Ctrl-C and can keep typing into the program's stdin.
 */
class CodeRunner(private val context: Context) {

    /** Translates an Android host File path to its path inside the Ubuntu container. */
    fun toLinuxPath(file: File): String {
        val rootfs = UbuntuRuntime.getInstance(context).rootfsDir.absolutePath
        val path = file.absolutePath

        if (path.startsWith(rootfs)) {
            var rel = path.removePrefix(rootfs)
            if (!rel.startsWith("/")) rel = "/$rel"
            return rel
        }

        // Shared /sdcard path (app-scoped external storage)
        val preferredShared = StorageHelper.getWorkspaceDir(context).absolutePath
        if (path.startsWith(preferredShared)) {
            val rel = path.removePrefix(preferredShared)
            return "/sdcard/AnLix$rel"
        }

        val sdcard = StorageHelper.getSdcardMountDir(context).absolutePath
        if (path.startsWith(sdcard)) {
            val rel = path.removePrefix(sdcard)
            return "/sdcard$rel"
        }

        // Imported external volumes are mirrored into the container as /mnt
        val volumes = UbuntuRuntime.getInstance(context).externalVolumesDir().absolutePath
        if (path.startsWith(volumes)) {
            val rel = path.removePrefix(volumes)
            return "${com.mobilelinux.runtime.ParityEnv.GUEST_MOUNT_ROOT}$rel"
        }

        return path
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
