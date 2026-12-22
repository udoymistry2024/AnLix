package com.anlix.shell.model

/**
 * Curated Repository of 370+ pre-configured libraries, developer tools,
 * cybersecurity utilities, data science engines, languages, and system tools
 * tested and optimized for ARM64 Ubuntu environment.
 *
 * Maintenance notes (audit D4):
 * - Install recipes and download URLs are hardcoded in the catalog; there is
 *   no remote index, so pinned versions/URLs rot until an app update. Every
 *   fetched URL is pinned in PackageRepositoryTest.VERIFIED_FETCH_SOURCES —
 *   changing a source means re-probing it first.
 * - A few entries use the vendor's official HTTPS installer script
 *   (Bun, rustup, Helm, gcloud, SurrealDB, Meilisearch). Those
 *   upstreams publish no checksum for the script itself, so `curl | sh`
 *   cannot be hash-verified; the URLs are at least HTTPS-only and pinned.
 * - No recipe may fetch over plain HTTP.
 */
object PackageRepository {

    fun getCuratedPackages(): List<LinuxPackage> {
        return desktopPackages +
               cyberSecurityPackages +
               dataSciencePackages +
               runtimesPackages +
               devToolsPackages +
               embeddedPackages +
               databasesPackages +
               utilitiesPackages
    }

    fun getEffectiveInstallCommand(pkg: LinuxPackage): String {
        val aptTargets = PackageCompat.normalizeSimpleApt(pkg.installCommand)
        val command = if (aptTargets != null) {
            "if [ -x /usr/local/bin/pkg-install ]; then /usr/local/bin/pkg-install $aptTargets; else ${pkg.installCommand}; fi"
        } else {
            pkg.installCommand
        }
        // Safety net: every apt path waits on the dpkg lock instead of
        // failing (or worse, deleting lock files) when apt is busy.
        return PackageCompat.withAptLockTimeout(command, 60)
    }

    fun getManualInstallCommand(pkg: LinuxPackage): String {
        val steps = mutableListOf(
            "export DEBIAN_FRONTEND=noninteractive",
            // Never delete apt/dpkg lock files: if a lock is held, another
            // package operation is running and removing its lock corrupts dpkg.
            "printf '%s\\n' '#!/bin/sh' 'exit 101' | sudo tee /usr/sbin/policy-rc.d >/dev/null 2>&1 || true",
            "sudo chmod +x /usr/sbin/policy-rc.d 2>/dev/null || true",
            "sudo dpkg --configure -a 2>/dev/null || true"
        )
        if (pkg.installCommand.contains("git clone")) {
            steps.add("if ! command -v git >/dev/null 2>&1; then if [ -x /usr/local/bin/pkg-install ]; then /usr/local/bin/pkg-install git; else sudo apt-get -o DPkg::Lock::Timeout=60 install -y git; fi; fi")
        }
        if (pkg.installCommand.contains("pip3 install") && !pkg.installCommand.contains("pkg-install-python")) {
            steps.add("if ! command -v pip3 >/dev/null 2>&1; then if [ -x /usr/local/bin/pkg-install ]; then /usr/local/bin/pkg-install python3-pip; else sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-pip; fi; fi")
        }
        steps.add(getEffectiveInstallCommand(pkg))
        return steps.joinToString("; ")
    }

    private const val ENSURE_NODE_OR_FAIL =
        "(if [ -x /usr/local/bin/ensure-node ]; then /usr/local/bin/ensure-node; " +
            "else echo '[AnLix] ensure-node is missing; reopen Libraries once to repair the wrappers, then retry.' >&2; exit 1; fi)"

    /**
     * Install command for npm packages whose real executable is a native
     * ARM64 binary shipped in a platform optional-dependency
     * (Claude Code, OpenCode, pnpm, TypeScript 7).
     *
     * 2026-12-21 phone finding: both Claude Code and OpenCode ended up as
     * dangling symlinks. Their postinstall scripts hardlink the platform
     * binary into the main package (bin/claude.exe, bin/opencode.exe);
     * under PRoot --link2symlink a hardlink becomes a symlink to a
     * `.l2s.*` backing file, and that backing file was gone afterwards,
     * so `claude`/`opencode` crashed while a symlink still existed.
     *
     * The fix never lets the postinstall run and never trusts a symlink:
     * 1. `--ignore-scripts`, so no hardlink (hence no `.l2s` symlink) is
     *    ever created and the platform binary stays a real extracted file.
     * 2. The platform package is then installed explicitly at the exact
     *    version the main package declares, so an `omit=optional` npm
     *    config or a failed platform/libc detection cannot skip it.
     * 3. The platform binary is copied (`cp -L`, dereferencing) over the
     *    main package's placeholder as a real file; if the extracted
     *    platform binary is missing/dangling, the official registry
     *    tarball is fetched with `npm pack`, verified against the
     *    registry `dist.integrity` sha512, and the binary is streamed
     *    out of it with `tar -O` (no hardlink/symlink entries applied).
     * 4. Success requires running `<bin> --version`; on failure the bin
     *    symlinks created here are removed and the install exits 1, so a
     *    broken symlink is never left behind as a "successful" install.
     * A previously broken install (package dir present but --version
     * fails) is removed first, because npm would otherwise see the same
     * version already present and skip re-extracting the broken files.
     *
     * [materialize] is false for TypeScript, whose bin/tsc is a JS shim
     * that must stay in place and resolves the platform package itself;
     * there the explicit platform install plus `tsc --version` is the fix.
     */
    private fun npmNativeBinaryInstallCommand(
        binName: String,
        mainPackage: String,
        platformPackage: String,
        mainBinaryRel: String,
        platformBinaryRel: String,
        userPrefix: Boolean,
        extraMainPackages: List<String> = emptyList(),
        materialize: Boolean = true,
        staleInterpreterLink: Boolean = false
    ): String {
        val mainSpecs = (listOf(mainPackage) + extraMainPackages)
            .joinToString(" ") { "$it@latest" }
        val steps = mutableListOf<String>()
        steps += "export PATH=\"\$HOME/.local/bin:/usr/local/bin:/usr/bin:/bin:\$PATH\""
        steps += ENSURE_NODE_OR_FAIL
        steps += "export NODE_OPTIONS=--max-old-space-size=512"
        if (staleInterpreterLink) {
            // Old wrong catalog entry symlinked Open Interpreter as
            // opencode. Remove /usr/local/bin/opencode only when it still
            // points at the interpreter; a real opencode link is kept.
            steps += "if [ -L /usr/local/bin/$binName ] && { [ \"\$(readlink /usr/local/bin/$binName)\" = \"interpreter\" ] || " +
                "[ \"\$(readlink /usr/local/bin/$binName)\" = \"/usr/local/bin/interpreter\" ] || " +
                "test /usr/local/bin/$binName -ef /usr/local/bin/interpreter; }; then " +
                "echo '[AnLix] Removing stale /usr/local/bin/$binName -> interpreter symlink'; sudo rm -f /usr/local/bin/$binName; fi"
        }
        if (userPrefix) {
            steps += "export npm_config_prefix=\$HOME/.local"
            steps += "ANLIX_NPM_SUDO=\"\""
            steps += "ANLIX_NPM_ROOT=\"\$HOME/.local/lib/node_modules\""
        } else {
            steps += "ANLIX_NPM_SUDO=\"sudo\""
            steps += "ANLIX_NPM_ROOT=\"\$(sudo npm root -g 2>/dev/null)\""
            steps += "if [ -z \"\$ANLIX_NPM_ROOT\" ]; then echo '[AnLix] ✗ could not resolve the global npm root' >&2; exit 1; fi"
        }
        steps += "ANLIX_MAIN_DIR=\"\$ANLIX_NPM_ROOT/$mainPackage\""
        steps += "ANLIX_PLATFORM_DIR=\"\$ANLIX_NPM_ROOT/$platformPackage\""
        steps += "ANLIX_BIN_DIR=\"\$(dirname \"\$(dirname \"\$ANLIX_NPM_ROOT\")\")/bin\""
        steps += "ANLIX_DST=\"\$ANLIX_MAIN_DIR/$mainBinaryRel\""
        // On any failure after npm may have created bin symlinks, remove
        // the links this install owns so PATH never resolves to a broken
        // binary. Only symlinks are removed, never a real file.
        val cleanupBinLinks =
            "if [ -L \"\$ANLIX_BIN_DIR/$binName\" ]; then \$ANLIX_NPM_SUDO rm -f \"\$ANLIX_BIN_DIR/$binName\"; fi; " +
                "if [ -L /usr/local/bin/$binName ] && [ \"\$(readlink /usr/local/bin/$binName)\" = \"\$HOME/.local/bin/$binName\" ]; then sudo rm -f /usr/local/bin/$binName; fi"
        steps += "if [ -d \"\$ANLIX_MAIN_DIR\" ] && ! timeout 15 \"\$ANLIX_BIN_DIR/$binName\" --version >/dev/null 2>&1; then " +
            "echo '[AnLix] Existing $binName is broken; reinstalling clean...'; " +
            "\$ANLIX_NPM_SUDO rm -rf \"\$ANLIX_MAIN_DIR\" \"\$ANLIX_PLATFORM_DIR\"; " +
            "if [ -L \"\$ANLIX_BIN_DIR/$binName\" ]; then \$ANLIX_NPM_SUDO rm -f \"\$ANLIX_BIN_DIR/$binName\"; fi; fi"
        steps += "\$ANLIX_NPM_SUDO npm install -g --ignore-scripts --no-audit --no-fund --loglevel=error $mainSpecs || " +
            "{ echo '[AnLix] ✗ npm install failed for $mainPackage' >&2; exit 1; }"
        steps += "ANLIX_PLATFORM_VERSION=\"\$(node -p \"try{require('\$ANLIX_MAIN_DIR/package.json').optionalDependencies['$platformPackage']}catch(e){''}\" 2>/dev/null)\""
        steps += "if [ -z \"\$ANLIX_PLATFORM_VERSION\" ]; then " +
            "ANLIX_PLATFORM_VERSION=\"\$(node -p \"require('\$ANLIX_MAIN_DIR/package.json').version\" 2>/dev/null)\"; fi"
        steps += "if [ -z \"\$ANLIX_PLATFORM_VERSION\" ]; then echo '[AnLix] ✗ $mainPackage did not install (no package.json version)' >&2; $cleanupBinLinks; exit 1; fi"
        // --force: an explicit platform install must not die on npm's
        // os/cpu/libc detection inside PRoot; the --version gate below is
        // the real proof the binary runs on this device.
        steps += "\$ANLIX_NPM_SUDO npm install -g --ignore-scripts --force --no-audit --no-fund --loglevel=error $platformPackage@\$ANLIX_PLATFORM_VERSION"
        if (materialize) {
            steps += "ANLIX_SRC=\"\$ANLIX_PLATFORM_DIR/$platformBinaryRel\""
            steps += "ANLIX_MATERIALIZED=0"
            steps += "if [ -f \"\$ANLIX_SRC\" ]; then \$ANLIX_NPM_SUDO rm -f \"\$ANLIX_DST\"; " +
                "if \$ANLIX_NPM_SUDO cp -L \"\$ANLIX_SRC\" \"\$ANLIX_DST\" && \$ANLIX_NPM_SUDO chmod 755 \"\$ANLIX_DST\"; then ANLIX_MATERIALIZED=1; fi; fi"
            steps += "if [ \"\$ANLIX_MATERIALIZED\" != \"1\" ]; then " +
                "echo '[AnLix] Platform binary missing after npm install; fetching the official $platformPackage tarball...'; " +
                "ANLIX_TMP=\"\$(mktemp -d)\"; " +
                "if (cd \"\$ANLIX_TMP\" && npm pack --ignore-scripts --cache \"\$ANLIX_TMP/npm-cache\" --loglevel=error $platformPackage@\$ANLIX_PLATFORM_VERSION >/dev/null); then " +
                "ANLIX_TGZ=\"\$(ls \"\$ANLIX_TMP\"/*.tgz 2>/dev/null | head -n 1)\"; " +
                "ANLIX_EXPECTED=\"\$(npm view --cache \"\$ANLIX_TMP/npm-cache\" $platformPackage@\$ANLIX_PLATFORM_VERSION dist.integrity 2>/dev/null)\"; " +
                "ANLIX_ACTUAL=\"sha512-\$(openssl dgst -sha512 -binary \"\$ANLIX_TGZ\" 2>/dev/null | base64 | tr -d '\\n')\"; " +
                "if [ -n \"\$ANLIX_TGZ\" ] && [ -n \"\$ANLIX_EXPECTED\" ] && [ \"\$ANLIX_ACTUAL\" = \"\$ANLIX_EXPECTED\" ]; then " +
                "\$ANLIX_NPM_SUDO rm -f \"\$ANLIX_DST\"; " +
                "if tar -xzf \"\$ANLIX_TGZ\" -O \"package/$platformBinaryRel\" | \$ANLIX_NPM_SUDO tee \"\$ANLIX_DST\" >/dev/null && \$ANLIX_NPM_SUDO chmod 755 \"\$ANLIX_DST\"; then ANLIX_MATERIALIZED=1; fi; " +
                "else echo '[AnLix] ✗ $platformPackage tarball integrity check failed' >&2; fi; fi; " +
                "rm -rf \"\$ANLIX_TMP\"; fi"
            steps += "if [ \"\$ANLIX_MATERIALIZED\" != \"1\" ] || [ -L \"\$ANLIX_DST\" ] || [ ! -x \"\$ANLIX_DST\" ] || " +
                "[ \"\$(head -c 4 \"\$ANLIX_DST\" 2>/dev/null | od -An -tx1 | tr -d ' \\n')\" != \"7f454c46\" ]; then " +
                "echo '[AnLix] ✗ Could not materialize a real ARM64 $binName binary' >&2; $cleanupBinLinks; exit 1; fi"
        } else {
            steps += "if [ ! -f \"\$ANLIX_PLATFORM_DIR/$platformBinaryRel\" ]; then " +
                "echo '[AnLix] ✗ $platformPackage binary is missing after install' >&2; $cleanupBinLinks; exit 1; fi"
        }
        // npm only (re)creates the bin symlink when it re-extracts; a
        // same-version no-op over a deleted/dangling link would leave the
        // command missing, so recreate the link ourselves when needed.
        steps += "if [ ! -x \"\$ANLIX_BIN_DIR/$binName\" ]; then " +
            "if [ -L \"\$ANLIX_BIN_DIR/$binName\" ]; then \$ANLIX_NPM_SUDO rm -f \"\$ANLIX_BIN_DIR/$binName\"; fi; " +
            "\$ANLIX_NPM_SUDO ln -sf \"\$ANLIX_DST\" \"\$ANLIX_BIN_DIR/$binName\"; fi"
        if (userPrefix) {
            steps += "sudo ln -sf \"\$HOME/.local/bin/$binName\" /usr/local/bin/$binName"
        }
        steps += "if ANLIX_VERSION_OUT=\"\$(timeout 30 \"\$ANLIX_BIN_DIR/$binName\" --version 2>&1)\" && [ -n \"\$ANLIX_VERSION_OUT\" ]; then " +
            "echo \"[AnLix] ✓ $binName \$ANLIX_VERSION_OUT\"; " +
            "else echo \"[AnLix] ✗ $binName installed but --version failed: \$ANLIX_VERSION_OUT\" >&2; " +
            "$cleanupBinLinks; exit 1; fi"
        return steps.joinToString("; ")
    }

    /**
     * Fast batch check script that verifies every package inside a single shell round-trip.
     * Python modules are probed once per interpreter with importlib.util.find_spec, so the
     * script never imports heavyweight libraries and matches module names exactly.
     */
    fun getFastBatchCheckScript(): String {
        val importRegex = Regex("""\bimport\s+([A-Za-z_][A-Za-z0-9_]*)""")
        val modules = linkedSetOf("notebook", "jupyterlab")
        val entries = StringBuilder()
        for (pkg in getCuratedPackages()) {
            val pkgModules = importRegex.findAll(pkg.checkInstalledCommand)
                .map { it.groupValues[1] }.distinct().toList()
            modules.addAll(pkgModules)
            val cleanCmd = PackageCompat.realCommandCheck(
                pkg.checkInstalledCommand.replace('\n', ' ').trim()
            )
            entries.append(pkg.id).append(':')
                .append(batchCheckCommand(cleanCmd, pkgModules)).append('\n')
        }
        modules.addAll(PackageCompat.MODULE_ALIASES.values)
        val moduleList = modules.joinToString(", ") { "'$it'" }

        val template = """
export PATH="/home/ubuntu/.local/bin:/root/.local/bin:/home/ubuntu/go/bin:/root/go/bin:/home/ubuntu/.cargo/bin:/root/.cargo/bin:/home/ubuntu/miniforge3/bin:/home/ubuntu/miniforge3/condabin:/home/ubuntu/miniconda3/bin:/root/miniforge3/bin:/root/miniconda3/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:¤PATH"
cat > /tmp/.anlix_py_check.py <<'PYCHECK_EOF'
import importlib.util
modules = [@MODULES@]
for m in modules:
    try:
        if importlib.util.find_spec(m) is not None:
            print('PY:' + m)
    except Exception:
        pass
PYCHECK_EOF
ALL_PY=""
for py_bin in /usr/bin/python3 /usr/local/bin/python3 \
    /home/ubuntu/miniforge3/bin/python /home/ubuntu/miniconda3/bin/python /home/ubuntu/anaconda3/bin/python \
    /root/miniforge3/bin/python /root/miniconda3/bin/python /root/anaconda3/bin/python /opt/conda/bin/python \
    /home/ubuntu/miniforge3/envs/*/bin/python /home/ubuntu/miniconda3/envs/*/bin/python /home/ubuntu/anaconda3/envs/*/bin/python \
    /root/miniforge3/envs/*/bin/python /root/miniconda3/envs/*/bin/python /root/anaconda3/envs/*/bin/python \
    /opt/conda/envs/*/bin/python /home/ubuntu/.conda/envs/*/bin/python /root/.conda/envs/*/bin/python; do
    if [ -x "¤py_bin" ]; then
        ALL_PY="¤ALL_PY¤(printf '\n')¤("¤py_bin" /tmp/.anlix_py_check.py 2>/dev/null)"
    fi
done
if [ -n "¤CONDA_PREFIX" ] && [ -x "¤CONDA_PREFIX/bin/python" ]; then
    ALL_PY="¤ALL_PY¤(printf '\n')¤("¤CONDA_PREFIX/bin/python" /tmp/.anlix_py_check.py 2>/dev/null)"
fi
anlix_real_cmd() {
    local p
    p=¤(type -P "¤1" 2>/dev/null)
    [ -n "¤p" ] && [ -x "¤p" ] || return 1
    if [ "¤p" = "/usr/local/bin/¤1" ] && grep -qsE 'anlix-smart-wrapper:|is not installed yet. Installing' "¤p"; then
        [ -x "/usr/bin/¤1" ] || [ -x "/usr/bin/¤1.tiny" ] || [ -x "/bin/¤1" ] || [ -x "/usr/sbin/¤1" ] || [ -x "/sbin/¤1" ]
    else
        return 0
    fi
}
fast_check() {
    local id="¤1"
    local cmd="¤2"
    if [ "¤id" = "miniconda" ]; then
        if [ -x /home/ubuntu/miniforge3/bin/conda ] || [ -x /home/ubuntu/miniconda3/bin/conda ] || [ -x /home/ubuntu/anaconda3/bin/conda ] || [ -x /root/miniconda3/bin/conda ] || [ -x /root/miniforge3/bin/conda ] || [ -x /root/anaconda3/bin/conda ] || [ -x /opt/conda/bin/conda ]; then
            return 0
        else
            return 1
        fi
    fi
    if [ "¤id" = "jupyterlab" ]; then
        if printf '%s\n' "¤ALL_PY" | grep -Fxq "PY:notebook" || printf '%s\n' "¤ALL_PY" | grep -Fxq "PY:jupyterlab"; then
            return 0
        else
            return 1
        fi
    fi
    if [ "¤id" = "python3-full" ]; then
        dpkg-query -W -f='¤{Status}' python3-full 2>/dev/null | grep -q 'install ok installed'
        return
    fi
    if [[ "¤cmd" == *"import "* ]]; then
        local mods
        mods=¤(printf '%s\n' "¤cmd" | grep -oE 'import [A-Za-z_][A-Za-z0-9_]*' | awk '{print ¤2}' | sort -u)
        if [ -z "¤mods" ]; then
            return 1
        fi
        local mod
        local all_found=1
        for mod in ¤mods; do
            if ! printf '%s\n' "¤ALL_PY" | grep -Fxq "PY:¤mod"; then
                all_found=0
                break
            fi
        done
        if [ "¤all_found" = "1" ]; then
            return 0
        fi
        # ALL_PY (find_spec, no imports executed) is the final word on
        # Python modules: never fall through to evaluating a real
        # `python3 -c 'import torch'`, which is slow and can hang the scan.
        # Entries whose check also has a non-import alternative carry it
        # before the ": import ..." marker; only that part is evaluated.
        case "¤cmd" in
            ": import "*) return 1 ;;
            *" || : import "*) cmd="¤{cmd%% || : import *}" ;;
        esac
    fi
    eval "¤cmd" >/dev/null 2>&1
}
while IFS=: read -r id cmd; do
    if [ -n "¤id" ] && fast_check "¤id" "¤cmd"; then
        echo "INSTALLED:¤id"
    fi
done << 'BATCH_EOF'
@ENTRIES@
BATCH_EOF
exit 0
""".trimIndent()

        return template
            .replace("@MODULES@", moduleList)
            .replace("@ENTRIES@", entries.toString().trimEnd())
            .replace('¤', '$')
    }

    /**
     * Rewrites a check command for the batch script so no alternative ever
     * executes a Python import: import alternatives collapse into a trailing
     * `: import <modules>` marker that fast_check answers from ALL_PY alone,
     * while non-import alternatives (binary probes) stay evaluable.
     */
    internal fun batchCheckCommand(cleanCmd: String, modules: List<String>): String {
        if (modules.isEmpty()) return cleanCmd
        val kept = splitTopLevelOr(cleanCmd).filterNot { it.contains("import ") }
        val marker = ": import " + modules.joinToString(" ")
        return if (kept.isEmpty()) marker else kept.joinToString(" || ") + " || " + marker
    }

    /** Splits on `||` that is not nested in parentheses or quotes. */
    private fun splitTopLevelOr(command: String): List<String> {
        val parts = mutableListOf<String>()
        var depth = 0
        var quote: Char? = null
        var start = 0
        var i = 0
        while (i < command.length) {
            val c = command[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '\'' || c == '"' -> quote = c
                c == '(' -> depth++
                c == ')' -> depth--
                depth == 0 && c == '|' && i + 1 < command.length && command[i + 1] == '|' -> {
                    parts += command.substring(start, i).trim()
                    i++
                    start = i + 1
                }
            }
            i++
        }
        parts += command.substring(start).trim()
        return parts.filter { it.isNotEmpty() }
    }

    /**
     * Generates a thorough, clean, and permanent uninstall command for a package.
     * Purges APT packages, uninstalls pip/conda modules across all environments,
     * removes NPM global binaries, and deletes leftover directories and caches.
     */
    fun getUninstallCommand(pkg: LinuxPackage): String =
        PackageCompat.withAptLockTimeout(uninstallCommandInternal(pkg), 30)

    private fun uninstallCommandInternal(pkg: LinuxPackage): String {
        // Post-check ending shared by the special cases: success is only
        // reported when the package check no longer finds the package.
        val postCheck = "if (${PackageCompat.wrapCheckCommand(pkg.checkInstalledCommand)}) >/dev/null 2>&1; " +
            "then echo '[AnLix] ✗ ${pkg.id} still present after uninstall'; exit 1; " +
            "else echo '[AnLix] ✓ ${pkg.id} uninstalled'; exit 0; fi"
        // 1. If an explicit uninstall command is provided, use it
        if (!pkg.uninstallCommand.isNullOrBlank()) {
            return pkg.uninstallCommand
        }

        // 2. Specialized packages handling
        when (pkg.id) {
            "miniconda" -> {
                return "echo '[AnLix] [ 20%] Deactivating and removing Conda...'; " +
                        "conda deactivate 2>/dev/null || true; " +
                        "echo '[AnLix] [ 50%] Removing Conda directories...'; " +
                        "rm -rf /home/ubuntu/miniforge3 /home/ubuntu/miniconda3 /home/ubuntu/anaconda3 /root/miniconda3 /root/miniforge3 /root/anaconda3 /opt/conda /opt/anaconda3 /home/ubuntu/.conda /root/.conda /home/ubuntu/.miniforge.sh /home/ubuntu/.miniforge_installer.sh /root/.miniforge.sh /root/.miniforge_installer.sh /tmp/miniforge.sh /tmp/Miniforge3-Linux-aarch64.sh 2>/dev/null || true; " +
                        "echo '[AnLix] [ 75%] Cleaning shell configuration...'; " +
                        "sed -i '/# >>> conda initialize >>>/,/# <<< conda initialize <<</d' /home/ubuntu/.bashrc /root/.bashrc /etc/bash.bashrc 2>/dev/null || true; " +
                        "sed -i '/# >>> AnLix: Auto-activate Conda environment >>>/,/# <<< AnLix: Auto-activate Conda environment <<</d' /home/ubuntu/.bashrc /root/.bashrc /etc/bash.bashrc 2>/dev/null || true; " +
                        "sed -i '/# AnLix: Auto-activate Conda environment/,/fi/d' /home/ubuntu/.bashrc /root/.bashrc /etc/bash.bashrc 2>/dev/null || true; " +
                        // Remove only conda's own lines, never a shared
                        // `export PATH=...miniforge3...` line: deleting that
                        // destroys the whole shell PATH (chain4).
                        "sed -i '/conda initialize/d; /Auto-activate Conda/d' /home/ubuntu/.bashrc /root/.bashrc /etc/bash.bashrc 2>/dev/null || true; " +
                        "rm -f /home/ubuntu/.local/bin/conda /root/.local/bin/conda /home/ubuntu/.local/bin/mamba /root/.local/bin/mamba 2>/dev/null || true; " +
                        "if [ -x /home/ubuntu/miniforge3/bin/conda ] || [ -x /root/miniconda3/bin/conda ] || [ -x /opt/conda/bin/conda ]; then echo '[AnLix] ✗ Conda still present'; exit 1; else echo '[AnLix] [100%] ✓ Conda permanently uninstalled and cleaned!'; exit 0; fi"
            }
            "jupyterlab" -> {
                return "echo '[AnLix] Purging JupyterLab & Notebook...'; " +
                        "pip3 uninstall -y --break-system-packages --no-input jupyterlab notebook jupyter-core ipykernel nbclassic jupyter-server 2>&1 || true; " +
                        "pip uninstall -y --break-system-packages --no-input jupyterlab notebook jupyter-core ipykernel nbclassic jupyter-server 2>&1 || true; " +
                        "for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" uninstall -y --no-input jupyterlab notebook jupyter-core ipykernel nbclassic jupyter-server 2>&1 || true; done; " +
                        "rm -rf /usr/local/lib/python3*/dist-packages/notebook* /usr/local/lib/python3*/dist-packages/jupyter* /usr/local/lib/python3*/dist-packages/nb* 2>/dev/null || true; " +
                        "rm -rf /usr/local/share/jupyter /home/ubuntu/.local/share/jupyter /root/.local/share/jupyter /etc/jupyter 2>/dev/null || true; " +
                        "rm -rf /home/ubuntu/miniforge3/lib/python*/site-packages/notebook* /home/ubuntu/miniforge3/lib/python*/site-packages/jupyter* 2>/dev/null || true; " +
                        "for ed in /home/ubuntu/miniforge3/envs/* /root/miniconda3/envs/*; do rm -rf \"\$ed\"/lib/python*/site-packages/notebook* \"\$ed\"/lib/python*/site-packages/jupyter* 2>/dev/null || true; done; " +
                        "rm -f /usr/local/bin/jupyter-lab /usr/local/bin/jupyter-notebook /home/ubuntu/.local/bin/jupyter* /root/.local/bin/jupyter* 2>/dev/null || true; " +
                        "if python3 -c 'import notebook' 2>/dev/null || python3 -c 'import jupyterlab' 2>/dev/null; then echo '[AnLix] ✗ Jupyter still found'; exit 1; else echo '[AnLix] ✓ JupyterLab successfully uninstalled!'; exit 0; fi"
            }
            "antigravity-cli" -> {
                return "echo '[AnLix] Removing Antigravity CLI...'; " +
                        "rm -f /home/ubuntu/.local/bin/agy /root/.local/bin/agy /usr/local/bin/agy 2>/dev/null || true; " +
                        postCheck
            }
            "gemini-cli" -> {
                return "echo '[AnLix] Removing Gemini CLI...'; " +
                        "sudo npm uninstall -g @google/gemini-cli gemini-cli 2>&1 || ANLIX_PURGE_RC=$?; " +
                        "pip3 uninstall -y --break-system-packages gemini-cli 2>&1 || true; " +
                        "/home/ubuntu/miniforge3/bin/pip uninstall -y gemini-cli 2>&1 || true; " +
                        "rm -f /usr/local/bin/gemini /home/ubuntu/.local/bin/gemini /root/.local/bin/gemini 2>/dev/null || true; " +
                        "if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ]; then echo '[AnLix] ✗ npm uninstall failed'; exit 1; fi; " +
                        postCheck
            }
            "claude-code" -> {
                // Catalog installs into ~/.local (user prefix), so the
                // uninstall must target that prefix and also drop the
                // platform package; the sudo line only cleans a legacy
                // system-prefix install. Bin links are removed only when
                // they are symlinks, never a user's real binary.
                return "echo '[AnLix] Removing Claude Code...'; " +
                        "export npm_config_prefix=\$HOME/.local; npm uninstall -g @anthropic-ai/claude-code @anthropic-ai/claude-code-linux-arm64 2>&1 || true; " +
                        "sudo npm uninstall -g @anthropic-ai/claude-code @anthropic-ai/claude-code-linux-arm64 2>&1 || true; " +
                        "if [ -L /usr/local/bin/claude ]; then sudo rm -f /usr/local/bin/claude; fi; " +
                        "if [ -L /home/ubuntu/.local/bin/claude ]; then rm -f /home/ubuntu/.local/bin/claude; fi; " +
                        postCheck
            }
            "google-cloud-sdk" -> {
                return "echo '[AnLix] Removing Google Cloud SDK...'; " +
                        "sudo apt-get -o DPkg::Lock::Timeout=30 purge -y google-cloud-cli 2>&1 || ANLIX_PURGE_RC=$?; " +
                        "rm -rf /home/ubuntu/google-cloud-sdk /root/google-cloud-sdk 2>/dev/null || true; " +
                        "rm -f /etc/apt/sources.list.d/google-cloud-sdk.list /usr/local/bin/gcloud 2>/dev/null || true; " +
                        "if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' google-cloud-cli 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] ✗ purge failed and google-cloud-cli is still installed'; exit 1; fi; " +
                        postCheck
            }
            "aider-chat" -> {
                return "echo '[AnLix] Removing Aider...'; " +
                        "pip3 uninstall -y --break-system-packages aider-chat 2>&1 || true; " +
                        "/home/ubuntu/miniforge3/bin/pip uninstall -y aider-chat 2>&1 || true; " +
                        "rm -f /home/ubuntu/.local/bin/aider /home/ubuntu/miniforge3/bin/aider /root/.local/bin/aider /usr/local/bin/aider 2>/dev/null || true; " +
                        postCheck
            }
            "chatdev" -> {
                return "echo '[AnLix] Removing ChatDev...'; " +
                        "pip3 uninstall -y --break-system-packages chatdev 2>&1 || true; " +
                        "/home/ubuntu/miniforge3/bin/pip uninstall -y chatdev 2>&1 || true; " +
                        "rm -f /home/ubuntu/.local/bin/chatdev /root/.local/bin/chatdev 2>/dev/null || true; " +
                        postCheck
            }
            "qwen-agent" -> {
                return "echo '[AnLix] Removing Qwen Agent...'; " +
                        "pip3 uninstall -y --break-system-packages qwen-agent 2>&1 || true; " +
                        "/home/ubuntu/miniforge3/bin/pip uninstall -y qwen-agent 2>&1 || true; " +
                        postCheck
            }
            "nuclei" -> {
                return "echo '[AnLix] Removing Nuclei...'; " +
                        "sudo apt-get -o DPkg::Lock::Timeout=30 purge -y nuclei 2>&1 || ANLIX_PURGE_RC=$?; " +
                        "rm -f /home/ubuntu/go/bin/nuclei /root/go/bin/nuclei /usr/local/bin/nuclei 2>/dev/null || true; " +
                        "if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' nuclei 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] ✗ purge failed and nuclei is still installed'; exit 1; fi; " +
                        postCheck
            }
            "bun" -> {
                return "echo '[AnLix] Removing Bun...'; " +
                        "rm -rf /home/ubuntu/.bun /root/.bun 2>/dev/null || true; " +
                        "rm -f /usr/local/bin/bun /home/ubuntu/.local/bin/bun /root/.local/bin/bun 2>/dev/null || true; " +
                        "if which bun >/dev/null 2>&1 || [ -x /home/ubuntu/.bun/bin/bun ] || [ -x /root/.bun/bin/bun ]; then exit 1; else echo '[AnLix] Bun successfully removed!'; exit 0; fi"
            }
            // Rust and Cargo are separate entries sharing ~/.cargo: removing
            // one removes only its own binaries, never the other's.
            "rust" -> {
                return "echo '[AnLix] Removing Rust compiler (keeping Cargo)...'; " +
                        "sudo apt-get -o DPkg::Lock::Timeout=30 purge -y rustc 2>&1 || ANLIX_PURGE_RC=$?; " +
                        "rm -f /usr/local/bin/rustc /home/ubuntu/.cargo/bin/rustc /root/.cargo/bin/rustc /home/ubuntu/.rustup/toolchains/*/bin/rustc /root/.rustup/toolchains/*/bin/rustc 2>/dev/null || true; " +
                        "if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' rustc 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] ✗ purge failed and rustc is still installed'; exit 1; fi; " +
                        postCheck
            }
            "cargo" -> {
                return "echo '[AnLix] Removing Cargo (keeping Rust)...'; " +
                        "sudo apt-get -o DPkg::Lock::Timeout=30 purge -y cargo 2>&1 || ANLIX_PURGE_RC=$?; " +
                        "rm -f /usr/local/bin/cargo /home/ubuntu/.cargo/bin/cargo /root/.cargo/bin/cargo /home/ubuntu/.rustup/toolchains/*/bin/cargo /root/.rustup/toolchains/*/bin/cargo 2>/dev/null || true; " +
                        "if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' cargo 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] ✗ purge failed and cargo is still installed'; exit 1; fi; " +
                        postCheck
            }
            // npm alone: never purge nodejs with it (yarn/pnpm/typescript and
            // every npm-global tool depend on the runtime).
            "npm" -> {
                return "echo '[AnLix] Removing NPM (keeping Node.js)...'; " +
                        "sudo apt-get -o DPkg::Lock::Timeout=30 purge -y npm 2>&1 || ANLIX_PURGE_RC=$?; " +
                        "if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' npm 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] ✗ purge failed and npm is still installed'; exit 1; fi; " +
                        postCheck
            }
            "surrealdb" -> {
                return "echo '[AnLix] Removing SurrealDB...'; " +
                        "rm -rf /home/ubuntu/.surrealdb /root/.surrealdb 2>/dev/null || true; " +
                        "rm -f /usr/local/bin/surreal /home/ubuntu/.local/bin/surreal 2>/dev/null || true; " +
                        "if (${PackageCompat.wrapCheckCommand(pkg.checkInstalledCommand)}) >/dev/null 2>&1; then exit 1; else echo '[AnLix] SurrealDB successfully removed!'; exit 0; fi"
            }
            "meilisearch" -> {
                return "echo '[AnLix] Removing Meilisearch...'; " +
                        "rm -f /usr/local/bin/meilisearch /home/ubuntu/.local/bin/meilisearch 2>/dev/null || true; " +
                        "if (${PackageCompat.wrapCheckCommand(pkg.checkInstalledCommand)}) >/dev/null 2>&1; then exit 1; else echo '[AnLix] Meilisearch successfully removed!'; exit 0; fi"
            }
            "cockroachdb" -> {
                return "echo '[AnLix] Removing CockroachDB...'; " +
                        "rm -f /usr/local/bin/cockroach /home/ubuntu/.local/bin/cockroach 2>/dev/null || true; " +
                        "if (${PackageCompat.wrapCheckCommand(pkg.checkInstalledCommand)}) >/dev/null 2>&1; then exit 1; else echo '[AnLix] CockroachDB successfully removed!'; exit 0; fi"
            }
        }

        // 3. Python modules with pkg-install-python
        if (pkg.installCommand.contains("pkg-install-python")) {
            val invocations = PackageCompat.parsePkgInstallPythonInvocations(pkg.installCommand)
            if (invocations.isNotEmpty()) {
                val managed = invocations.joinToString("; ") { inv ->
                    "/usr/local/bin/pkg-uninstall-python ${inv.pipPackage} ${inv.aptPackage ?: "-"} ${inv.moduleName} || ANLIX_PURGE_RC=$?"
                }
                val fallbackCleanup = invocations.joinToString("; ") { inv ->
                    val aptTargets = buildString {
                        if (inv.aptPackage != null) append("${inv.aptPackage} ")
                        append("python3-${inv.pipPackage}")
                    }
                    "echo '[AnLix] Purging ${inv.pipPackage}...'; " +
                            "for t in $aptTargets; do if dpkg-query -W -f='\${Status}' \"\$t\" 2>/dev/null | grep -q 'install ok installed'; then sudo apt-get -o DPkg::Lock::Timeout=30 purge -y \"\$t\" 2>&1 || ANLIX_PURGE_RC=$?; fi; done; " +
                            "for t in $aptTargets; do if dpkg-query -W -f='\${Status}' \"\$t\" 2>/dev/null | grep -q 'install ok installed'; then echo \"[AnLix] ✗ apt purge failed for \$t; refusing to delete dpkg-owned files by hand\"; exit 1; fi; done; " +
                            "pip3 uninstall -y --break-system-packages ${inv.pipPackage} 2>&1 || true; " +
                            "/home/ubuntu/miniforge3/bin/pip uninstall -y ${inv.pipPackage} 2>&1 || true; " +
                            "rm -rf /home/ubuntu/.local/lib/python*/site-packages/${inv.pipPackage}* /home/ubuntu/.local/lib/python*/site-packages/${inv.moduleName}* /home/ubuntu/miniforge3/lib/python*/site-packages/${inv.pipPackage}* /home/ubuntu/miniforge3/lib/python*/site-packages/${inv.moduleName}* 2>/dev/null || true; " +
                            "rm -f /usr/local/bin/${inv.pipPackage} /home/ubuntu/miniforge3/bin/${inv.pipPackage} /home/ubuntu/.local/bin/${inv.pipPackage} 2>/dev/null || true"
                }
                return "if [ -x /usr/local/bin/pkg-uninstall-python ]; then $managed; " +
                        "if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ]; then echo '[AnLix] ✗ pkg-uninstall-python failed'; exit 1; fi; " +
                        postCheck + "; else " +
                        "echo '[AnLix] pkg-uninstall-python missing; running fallback cleanup...'; $fallbackCleanup; " +
                        "if (${PackageCompat.wrapCheckCommand(pkg.checkInstalledCommand)}) >/dev/null 2>&1; then echo '[AnLix] ✗ ${pkg.id} still found'; exit 1; else echo '[AnLix] ✓ Successfully uninstalled ${pkg.id}!'; exit 0; fi; fi"
            }
        }

        // 4. Global NPM packages (checked before APT to prevent packages that install nodejs npm from purging nodejs)
        if (pkg.installCommand.contains("npm install -g")) {
            val npmPkgs = PackageCompat.parseNpmGlobalPackages(pkg.installCommand)
            val targets = if (npmPkgs.isNotEmpty()) npmPkgs.joinToString(" ") else pkg.id
            return "echo '[AnLix] Removing NPM package $targets...'; " +
                    "sudo npm uninstall -g $targets 2>&1 || ANLIX_PURGE_RC=$?; " +
                    "for p in $targets ${pkg.id}; do rm -f \"/usr/local/bin/\$p\" \"/home/ubuntu/.local/bin/\$p\" 2>/dev/null || true; done; " +
                    "if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ]; then echo '[AnLix] ✗ npm uninstall failed for $targets'; exit 1; fi; " +
                    postCheck
        }

        // 5. Ruby gems (checked before APT to prevent packages that install ruby-full from purging ruby)
        if (pkg.installCommand.contains("gem install")) {
            val targetGem = PackageCompat.parseGemName(pkg.installCommand) ?: pkg.id
            return "echo '[AnLix] Removing Ruby gem $targetGem...'; " +
                    "sudo gem uninstall -a -x $targetGem 2>&1 || ANLIX_PURGE_RC=$?; " +
                    "rm -f /usr/local/bin/$targetGem /home/ubuntu/.local/bin/$targetGem 2>/dev/null || true; " +
                    "if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ]; then echo '[AnLix] ✗ gem uninstall failed for $targetGem'; exit 1; fi; " +
                    postCheck
        }

        // 6. General pip packages
        if (pkg.installCommand.contains("pip install") || pkg.installCommand.contains("pip3 install")) {
            val moduleName = if (pkg.checkInstalledCommand.contains("import ")) {
                Regex("""import\s+([a-zA-Z0-9_]+)""").find(pkg.checkInstalledCommand)?.groupValues?.getOrNull(1) ?: pkg.id.replace('-', '_')
            } else {
                pkg.id.replace('-', '_')
            }
            return "if [ -x /usr/local/bin/pkg-uninstall-python ]; then /usr/local/bin/pkg-uninstall-python ${pkg.id} python3-${pkg.id} $moduleName; else " +
                    "echo '[AnLix] Purging Python package ${pkg.id}...'; " +
                    "if dpkg-query -W -f='\${Status}' python3-${pkg.id} 2>/dev/null | grep -q 'install ok installed'; then sudo apt-get -o DPkg::Lock::Timeout=30 purge -y python3-${pkg.id} 2>&1 || ANLIX_PURGE_RC=$?; fi; " +
                    "if dpkg-query -W -f='\${Status}' python3-${pkg.id} 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] ✗ apt purge failed for python3-${pkg.id}; refusing to delete dpkg-owned files by hand'; exit 1; fi; " +
                    "pip3 uninstall -y --break-system-packages ${pkg.id} 2>&1 || true; " +
                    "/home/ubuntu/miniforge3/bin/pip uninstall -y ${pkg.id} 2>&1 || true; " +
                    "rm -rf /home/ubuntu/.local/lib/python*/site-packages/${pkg.id}* /home/ubuntu/.local/lib/python*/site-packages/$moduleName* 2>/dev/null || true; " +
                    "rm -f /home/ubuntu/.local/bin/${pkg.id} /usr/local/bin/${pkg.id} 2>/dev/null || true; " +
                    "if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' python3-${pkg.id} 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] ✗ purge failed and python3-${pkg.id} is still installed'; exit 1; fi; " +
                    "if (${PackageCompat.wrapCheckCommand(pkg.checkInstalledCommand)}) >/dev/null 2>&1; then echo '[AnLix] ✗ ${pkg.id} still found'; exit 1; else echo '[AnLix] ✓ Successfully uninstalled ${pkg.id}!'; exit 0; fi; fi"
        }

        // 7. Standard APT packages
        if (pkg.installCommand.contains("pkg-install ") ||
            (pkg.installCommand.contains("apt-get") && pkg.installCommand.contains("install"))
        ) {
            val parsedTargets = PackageCompat.parseAptInstallTargets(pkg.installCommand)
            // Never purge a shared toolchain target as a side effect of
            // removing this entry; it is only purged when it is the entry's
            // own (sole) target.
            val ownTargets = parsedTargets.filterNot {
                it in PackageCompat.SHARED_APT_TARGETS && parsedTargets.size > 1
            }
            val cleanTargets = when {
                ownTargets.isNotEmpty() -> ownTargets.joinToString(" ")
                parsedTargets.isNotEmpty() -> parsedTargets.joinToString(" ")
                else -> pkg.id
            }

            return "if [ -x /usr/local/bin/pkg-uninstall ]; then /usr/local/bin/pkg-uninstall $cleanTargets; else " +
                    "echo '[AnLix] Purging package $cleanTargets...'; " +
                    "sudo apt-get -o DPkg::Lock::Timeout=30 purge -y $cleanTargets 2>&1 || ANLIX_PURGE_RC=$?; " +
                    "sudo apt-get -o DPkg::Lock::Timeout=30 clean 2>/dev/null || true; " +
                    "if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' $cleanTargets 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] ✗ purge failed and $cleanTargets is still installed'; exit 1; fi; " +
                    postCheck + "; fi"
        }

        // Default fallback: direct purge by id
        return "echo '[AnLix] Purging ${pkg.id}...'; " +
                "sudo apt-get -o DPkg::Lock::Timeout=30 purge -y ${pkg.id} 2>&1 || ANLIX_PURGE_RC=$?; " +
                "if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' ${pkg.id} 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] ✗ purge failed and ${pkg.id} is still installed'; exit 1; fi; " +
                postCheck
    }

    private val cyberSecurityPackages: List<LinuxPackage> by lazy {
        listOf(
        LinuxPackage(
            id = "nmap",
            name = "Nmap Network Scanner",
            category = PackageCategory.CYBER_SECURITY,
            version = "7.9x",
            description = "Industry-standard network exploration tool and security/port scanner.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y nmap || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y nmap)",
            checkInstalledCommand = "which nmap",
            launchUrl = null
        ),
        LinuxPackage(
            id = "sqlmap",
            name = "SQLmap",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Automatic SQL injection and database takeover penetration testing tool.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y sqlmap || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y sqlmap)",
            checkInstalledCommand = "which sqlmap",
            launchUrl = null
        ),
        LinuxPackage(
            id = "hydra",
            name = "THC Hydra",
            category = PackageCategory.CYBER_SECURITY,
            version = "9.x",
            description = "Very fast network logon cracker supporting numerous protocols (SSH, FTP, HTTP, etc.).",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y hydra || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y hydra)",
            checkInstalledCommand = "which hydra",
            launchUrl = null
        ),
        LinuxPackage(
            id = "john",
            name = "John the Ripper",
            category = PackageCategory.CYBER_SECURITY,
            version = "Community",
            description = "Fast and flexible password security auditing and password recovery tool.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y john || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y john)",
            checkInstalledCommand = "which john",
            launchUrl = null
        ),
        LinuxPackage(
            id = "tshark",
            name = "TShark (Wireshark CLI)",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Powerful terminal-based network protocol analyzer and packet capture dump tool.",
            installCommand = "DEBIAN_FRONTEND=noninteractive sudo apt-get -o DPkg::Lock::Timeout=60 install -y tshark || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && DEBIAN_FRONTEND=noninteractive sudo apt-get -o DPkg::Lock::Timeout=60 install -y tshark)",
            checkInstalledCommand = "which tshark",
            launchUrl = null
        ),
        LinuxPackage(
            id = "tcpdump",
            name = "Tcpdump",
            category = PackageCategory.CYBER_SECURITY,
            version = "4.99+",
            description = "Command-line packet analyzer for network troubleshooting and security audit.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y tcpdump || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y tcpdump)",
            checkInstalledCommand = "which tcpdump",
            launchUrl = null
        ),
        LinuxPackage(
            id = "nikto",
            name = "Nikto Web Scanner",
            category = PackageCategory.CYBER_SECURITY,
            version = "2.1.6+",
            description = "Comprehensive web server scanner for dangerous files, outdated server software, and CGIs.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y nikto || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y nikto)",
            checkInstalledCommand = "which nikto",
            launchUrl = null
        ),
        LinuxPackage(
            id = "gobuster",
            name = "Gobuster",
            category = PackageCategory.CYBER_SECURITY,
            version = "3.x",
            description = "Fast directory/file, DNS, and VHost brute-forcing tool written in Go.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y gobuster || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y gobuster)",
            checkInstalledCommand = "which gobuster",
            launchUrl = null
        ),
        LinuxPackage(
            id = "dirb",
            name = "DIRB Web Content Scanner",
            category = PackageCategory.CYBER_SECURITY,
            version = "2.22",
            description = "Web content scanner that looks for existing (and/or hidden) Web Objects.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y dirb || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y dirb)",
            checkInstalledCommand = "which dirb",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ffuf",
            name = "FFUF (Fast Web Fuzzer)",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Extremely fast web fuzzer written in Go for discovering endpoints, parameters, and headers.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ffuf || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ffuf)",
            checkInstalledCommand = "which ffuf",
            launchUrl = null
        ),
        LinuxPackage(
            id = "wfuzz",
            name = "Wfuzz Web Application Fuzzer",
            category = PackageCategory.CYBER_SECURITY,
            version = "3.x",
            description = "Web application security fuzzer allowing complex injection and parameter fuzzing.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y wfuzz || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y wfuzz)",
            checkInstalledCommand = "which wfuzz",
            launchUrl = null
        ),
        LinuxPackage(
            id = "subfinder",
            name = "Subfinder",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Fast passive subdomain discovery tool that enumerates valid subdomains for websites.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y subfinder 2>/dev/null) || ((which go >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y golang-go git) && export PATH=\"/home/ubuntu/go/bin:/root/go/bin:\$PATH\" && GOTOOLCHAIN=local GOMAXPROCS=2 go install -v github.com/projectdiscovery/subfinder/v2/cmd/subfinder@latest && (sudo cp -f /home/ubuntu/go/bin/subfinder /usr/local/bin/subfinder 2>/dev/null || sudo cp -f /root/go/bin/subfinder /usr/local/bin/subfinder) && test -x /usr/local/bin/subfinder)",
            checkInstalledCommand = "which subfinder || test -x /home/ubuntu/go/bin/subfinder || test -x /usr/local/bin/subfinder",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Subfinder...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y subfinder 2>&1 || ANLIX_PURGE_RC=$?; rm -f /home/ubuntu/go/bin/subfinder /root/go/bin/subfinder /usr/local/bin/subfinder 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' subfinder 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which subfinder || test -x /home/ubuntu/go/bin/subfinder || test -x /usr/local/bin/subfinder) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] subfinder uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "httpx-pd",
            name = "HTTPx Toolkit",
            category = PackageCategory.CYBER_SECURITY,
            version = "1.13.1",
            description = "Fast and multi-purpose HTTP toolkit allowing multiple probes using retryablehttp library. Official prebuilt ARM64 binary (compiling with Go on-device crashes under PRoot when the module forces a newer Go toolchain).",
            installCommand = "((which curl >/dev/null 2>&1 && which unzip >/dev/null 2>&1) || sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends curl unzip ca-certificates || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends curl unzip ca-certificates)) && curl -fsSL https://github.com/projectdiscovery/httpx/releases/download/v1.13.1/httpx_1.13.1_linux_arm64.zip -o /tmp/httpx.zip && echo 'b31b6dab655705187cd739423125726f569286dbe11f320483e3352fa1a54e91  /tmp/httpx.zip' | sha256sum -c - && rm -rf /tmp/httpx-unzip && mkdir -p /tmp/httpx-unzip && unzip -q -o /tmp/httpx.zip -d /tmp/httpx-unzip && sudo install -m 0755 /tmp/httpx-unzip/httpx /usr/local/bin/httpx && rm -rf /tmp/httpx.zip /tmp/httpx-unzip && test -x /usr/local/bin/httpx",
            checkInstalledCommand = "which httpx || test -x /home/ubuntu/go/bin/httpx || test -x /usr/local/bin/httpx",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing HTTPx...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y httpx 2>&1 || ANLIX_PURGE_RC=$?; rm -f /home/ubuntu/go/bin/httpx /root/go/bin/httpx /usr/local/bin/httpx 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' httpx 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which httpx || test -x /home/ubuntu/go/bin/httpx || test -x /usr/local/bin/httpx) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] httpx-pd uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "nuclei",
            name = "Nuclei Vulnerability Scanner",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Fast, customizable vulnerability scanner based on simple YAML templates and automated reconnaissance.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y nuclei || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y nuclei) || ((sudo apt-get -o DPkg::Lock::Timeout=60 install -y golang-go || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y golang-go)) && export PATH=\"/home/ubuntu/go/bin:/root/go/bin:\$PATH\" && GOTOOLCHAIN=local GOMAXPROCS=2 go install -v github.com/projectdiscovery/nuclei/v3/cmd/nuclei@latest && ((test -x /home/ubuntu/go/bin/nuclei && sudo ln -sf /home/ubuntu/go/bin/nuclei /usr/local/bin/nuclei) || (test -x /root/go/bin/nuclei && sudo ln -sf /root/go/bin/nuclei /usr/local/bin/nuclei)) && test -x /usr/local/bin/nuclei)",
            checkInstalledCommand = "which nuclei || test -x /home/ubuntu/go/bin/nuclei || test -x /root/go/bin/nuclei || test -x /usr/local/bin/nuclei",
            launchUrl = null
        ),
        LinuxPackage(
            id = "amass",
            name = "OWASP Amass",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "In-depth attack surface mapping and external asset discovery using open source information.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y amass 2>/dev/null) || ((which go >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y golang-go git) && export PATH=\"/home/ubuntu/go/bin:/root/go/bin:\$PATH\" && GOTOOLCHAIN=local GOMAXPROCS=2 go install -v github.com/owasp-amass/amass/v4/...@master && (sudo cp -f /home/ubuntu/go/bin/amass /usr/local/bin/amass 2>/dev/null || sudo cp -f /root/go/bin/amass /usr/local/bin/amass) && test -x /usr/local/bin/amass)",
            checkInstalledCommand = "which amass || test -x /home/ubuntu/go/bin/amass || test -x /usr/local/bin/amass",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing OWASP Amass...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y amass 2>&1 || ANLIX_PURGE_RC=$?; rm -f /home/ubuntu/go/bin/amass /root/go/bin/amass /usr/local/bin/amass 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' amass 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which amass || test -x /home/ubuntu/go/bin/amass || test -x /usr/local/bin/amass) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] amass uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "wpscan",
            name = "WPScan WordPress Scanner",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Black box WordPress security scanner written in Ruby to find known plugin/theme vulnerabilities.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y wpscan 2>/dev/null) || ((sudo apt-get -o DPkg::Lock::Timeout=60 install -y ruby-full ruby-dev build-essential libcurl4-openssl-dev libxml2 libxml2-dev libxslt1-dev || true) && sudo gem install --no-document wpscan)",
            checkInstalledCommand = "which wpscan",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing WPScan...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y wpscan 2>&1 || ANLIX_PURGE_RC=$?; sudo gem uninstall -a -x wpscan 2>&1 || ANLIX_PURGE_RC=$?; rm -f /usr/local/bin/wpscan 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' wpscan 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which wpscan) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] wpscan uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "sherlock",
            name = "Sherlock OSINT",
            category = PackageCategory.CYBER_SECURITY,
            version = "Python 3",
            description = "Hunt down social media accounts by username across 300+ social networks.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python sherlock-project - sherlock_project; else pip3 install --break-system-packages --no-cache-dir sherlock-project; fi",
            checkInstalledCommand = "command -v sherlock-project || command -v sherlock || python3 -c 'import sherlock_project' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import sherlock_project' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "radare2",
            name = "Radare2 Reverse Engineering",
            category = PackageCategory.CYBER_SECURITY,
            version = "5.x",
            description = "Powerful Unix-like reverse engineering framework and command-line binary disassembler.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y radare2 || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y radare2)",
            checkInstalledCommand = "which r2 || which radare2",
            launchUrl = null
        ),
        LinuxPackage(
            id = "hashcat",
            name = "Hashcat Password Recovery",
            category = PackageCategory.CYBER_SECURITY,
            version = "6.x",
            description = "World's fastest and most advanced password recovery utility (CPU engine mode).",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y hashcat || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y hashcat)",
            checkInstalledCommand = "which hashcat",
            launchUrl = null
        ),
        LinuxPackage(
            id = "netcat",
            name = "Netcat (nc)",
            category = PackageCategory.CYBER_SECURITY,
            version = "OpenBSD",
            description = "The TCP/IP Swiss army knife for reading and writing network connections.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y netcat-openbsd || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y netcat-openbsd)",
            checkInstalledCommand = "which nc || which netcat",
            launchUrl = null
        ),
        LinuxPackage(
            id = "socat",
            name = "Socat Relay",
            category = PackageCategory.CYBER_SECURITY,
            version = "1.7+",
            description = "Multipurpose relay tool for bidirectional data transfers between two independent data channels.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y socat || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y socat)",
            checkInstalledCommand = "which socat",
            launchUrl = null
        ),
        LinuxPackage(
            id = "masscan",
            name = "Masscan",
            category = PackageCategory.CYBER_SECURITY,
            version = "1.3+",
            description = "TCP port scanner capable of scanning the entire Internet in under 6 minutes.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y masscan || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y masscan)",
            checkInstalledCommand = "which masscan",
            launchUrl = null
        ),
        LinuxPackage(
            id = "whatweb",
            name = "WhatWeb",
            category = PackageCategory.CYBER_SECURITY,
            version = "0.5.5+",
            description = "Next generation web scanner that recognizes technologies, CMS, blogging platforms, and scripts.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y whatweb || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y whatweb)",
            checkInstalledCommand = "which whatweb",
            launchUrl = null
        ),
        LinuxPackage(
            id = "commix",
            name = "Commix Command Injection",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Automated tool for detecting and exploiting command injection security vulnerabilities.",
            installCommand = "echo '[AnLix] Installing Commix from upstream master tarball...'; (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl tar || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl tar)) && (curl -fsSL https://codeload.github.com/commixproject/commix/tar.gz/refs/heads/master -o /tmp/commix.tar.gz || curl -fsSL https://codeload.github.com/commixproject/commix/tar.gz/master -o /tmp/commix.tar.gz) && sudo rm -rf /opt/commix && sudo mkdir -p /opt/commix && sudo tar -xzf /tmp/commix.tar.gz -C /opt/commix --strip-components=1 && sudo chmod +x /opt/commix/commix.py && sudo ln -sf /opt/commix/commix.py /usr/local/bin/commix && rm -f /tmp/commix.tar.gz",
            checkInstalledCommand = "which commix || test -f /opt/commix/commix.py",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Commix...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y commix 2>&1 || ANLIX_PURGE_RC=$?; pip3 uninstall -y --break-system-packages commix 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -rf /opt/commix /usr/local/bin/commix 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' commix 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which commix || test -f /opt/commix/commix.py) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] commix uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "binwalk",
            name = "Binwalk Firmware Analysis",
            category = PackageCategory.CYBER_SECURITY,
            version = "2.3+",
            description = "Fast, easy to use tool for analyzing, reverse engineering, and extracting firmware images.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y binwalk || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y binwalk)",
            checkInstalledCommand = "which binwalk",
            launchUrl = null
        ),
        LinuxPackage(
            id = "gdb",
            name = "GDB GNU Debugger",
            category = PackageCategory.CYBER_SECURITY,
            version = "GNU 14+",
            description = "The GNU Project Debugger for inspecting binary execution, memory, registers, and crashes.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y gdb || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y gdb)",
            checkInstalledCommand = "which gdb",
            launchUrl = null
        ),
        LinuxPackage(
            id = "strace",
            name = "Strace Syscall Monitor",
            category = PackageCategory.CYBER_SECURITY,
            version = "6.x",
            description = "Diagnostic, debugging and instructional userspace utility to trace system calls and signals.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y strace || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y strace)",
            checkInstalledCommand = "which strace",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ltrace",
            name = "Ltrace Library Call Tracer",
            category = PackageCategory.CYBER_SECURITY,
            version = "0.7+",
            description = "Tracks dynamic library calls in executed programs without source code recompilation.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ltrace || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ltrace)",
            checkInstalledCommand = "which ltrace",
            launchUrl = null
        ),
        LinuxPackage(
            id = "exiftool",
            name = "ExifTool",
            category = PackageCategory.CYBER_SECURITY,
            version = "12.x",
            description = "Read, write and manipulate image, audio, video and PDF metadata for digital forensics.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y libimage-exiftool-perl || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y libimage-exiftool-perl)",
            checkInstalledCommand = "which exiftool",
            launchUrl = null
        ),
        LinuxPackage(
            id = "steghide",
            name = "Steghide",
            category = PackageCategory.CYBER_SECURITY,
            version = "0.5+",
            description = "Steganography program that hides secret data in various kinds of image and audio files.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y steghide || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y steghide)",
            checkInstalledCommand = "which steghide",
            launchUrl = null
        ),
        LinuxPackage(
            id = "outguess",
            name = "Outguess Stego Tool",
            category = PackageCategory.CYBER_SECURITY,
            version = "0.2+",
            description = "Universal steganographic tool that allows the insertion of hidden information into redundant bits.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y outguess || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y outguess)",
            checkInstalledCommand = "which outguess",
            launchUrl = null
        ),
        LinuxPackage(
            id = "zsteg",
            name = "Zsteg PNG/BMP Steg Scanner",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Detect stegano-hidden data in PNG & BMP files automatically.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y ruby-full || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ruby-full)) && sudo gem install --no-document zsteg",
            checkInstalledCommand = "command -v zsteg || test -x /usr/local/bin/zsteg",
            launchUrl = null
        ),
        LinuxPackage(
            id = "foremost",
            name = "Foremost File Carver",
            category = PackageCategory.CYBER_SECURITY,
            version = "1.5.7",
            description = "Forensic data recovery program that carves files based on headers, footers, and data structures.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y foremost || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y foremost)",
            checkInstalledCommand = "which foremost",
            launchUrl = null
        ),
        LinuxPackage(
            id = "scalpel",
            name = "Scalpel File Carver",
            category = PackageCategory.CYBER_SECURITY,
            version = "1.60",
            description = "High performance file carver that reads a database of header and footer definitions.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y scalpel || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y scalpel)",
            checkInstalledCommand = "which scalpel",
            launchUrl = null
        ),
        LinuxPackage(
            id = "sleuthkit",
            name = "The Sleuth Kit (TSK)",
            category = PackageCategory.CYBER_SECURITY,
            version = "4.x",
            description = "Collection of command line tools that allow you to investigate disk images and file systems.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y sleuthkit || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y sleuthkit)",
            checkInstalledCommand = "which fls || which mmls",
            launchUrl = null
        ),
        LinuxPackage(
            id = "testdisk",
            name = "TestDisk & PhotoRec",
            category = PackageCategory.CYBER_SECURITY,
            version = "7.x",
            description = "Powerful data recovery utility designed to recover lost partitions and deleted photos/files.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y testdisk || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y testdisk)",
            checkInstalledCommand = "which testdisk || which photorec",
            launchUrl = null
        ),
        LinuxPackage(
            id = "macchanger",
            name = "MAC Changer",
            category = PackageCategory.CYBER_SECURITY,
            version = "1.7+",
            description = "Utility for viewing and manipulating MAC addresses of network network interfaces.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y macchanger || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y macchanger)",
            checkInstalledCommand = "which macchanger",
            launchUrl = null
        ),
        LinuxPackage(
            id = "arping",
            name = "Arping",
            category = PackageCategory.CYBER_SECURITY,
            version = "2.x",
            description = "Ping destination on device using ARP packets for local subnet discovery.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y arping || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y arping)",
            checkInstalledCommand = "which arping",
            launchUrl = null
        ),
        LinuxPackage(
            id = "fping",
            name = "Fping Multihost Ping",
            category = PackageCategory.CYBER_SECURITY,
            version = "5.x",
            description = "High performance ping program to send ICMP echo probes to any number of network hosts.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y fping || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y fping)",
            checkInstalledCommand = "which fping",
            launchUrl = null
        ),
        LinuxPackage(
            id = "hping3",
            name = "Hping3 Network Packet Crafter",
            category = PackageCategory.CYBER_SECURITY,
            version = "3.x",
            description = "Network tool able to send custom TCP/IP packets and display target replies for firewall testing.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y hping3 || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y hping3)",
            checkInstalledCommand = "which hping3",
            launchUrl = null
        ),
        LinuxPackage(
            id = "scapy",
            name = "Scapy Packet Crafting",
            category = PackageCategory.CYBER_SECURITY,
            version = "Python 3",
            description = "Powerful interactive packet manipulation library and tool to forge or decode network packets.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python scapy python3-scapy scapy; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-scapy || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-scapy)) || pip3 install --break-system-packages --no-cache-dir scapy; fi",
            checkInstalledCommand = "which scapy || python3 -c 'import scapy' 2>/dev/null",
            launchUrl = null
        ),
        LinuxPackage(
            id = "impacket",
            name = "Impacket Security Library",
            category = PackageCategory.CYBER_SECURITY,
            version = "Python 3",
            description = "Collection of Python classes for working with network protocols (SMB, MSRPC, Kerberos, etc.).",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python impacket python3-impacket impacket; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-impacket || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-impacket)) || pip3 install --break-system-packages --no-cache-dir impacket; fi",
            checkInstalledCommand = "python3 -c 'import impacket' 2>/dev/null",
            launchUrl = null
        ),
        LinuxPackage(
            id = "responder",
            name = "Responder LLMNR Poisoner",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "LLMNR, NBT-NS and MDNS poisoner with built-in rogue authentication servers.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y git python3-pip || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y git python3-pip); sudo rm -rf /opt/responder && sudo git clone --depth 1 https://github.com/lgandx/Responder.git /opt/responder && sudo ln -sf /opt/responder/Responder.py /usr/local/bin/responder && sudo chmod +x /usr/local/bin/responder",
            checkInstalledCommand = "which responder || test -f /opt/responder/Responder.py",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Responder...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y responder 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -rf /opt/responder /usr/local/bin/responder 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' responder 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which responder || test -f /opt/responder/Responder.py) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] responder uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "evil-winrm",
            name = "Evil-WinRM",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "The ultimate WinRM shell for hacking and pentesting Windows systems from Linux.",
            installCommand = "((which gem >/dev/null 2>&1) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y ruby-full || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ruby-full))) && sudo gem install --no-document evil-winrm",
            checkInstalledCommand = "command -v evil-winrm || test -x /usr/local/bin/evil-winrm",
            launchUrl = null
        ),
        LinuxPackage(
            id = "proxychains4",
            name = "Proxychains-NG",
            category = PackageCategory.CYBER_SECURITY,
            version = "4.x",
            description = "Hooks network-related libc functions in dynamically linked programs to redirect via SOCKS/HTTP proxies.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y proxychains4 || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y proxychains4)",
            checkInstalledCommand = "which proxychains4 || which proxychains",
            launchUrl = null
        ),
        LinuxPackage(
            id = "tor",
            name = "Tor Anonymity Daemon",
            category = PackageCategory.CYBER_SECURITY,
            version = "0.4.x+",
            description = "The onion routing anonymity network client for private web browsing and security research.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y tor torsocks || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y tor torsocks)",
            checkInstalledCommand = "which tor",
            launchUrl = null
        ),
        LinuxPackage(
            id = "dnsenum",
            name = "DNSenum Recon",
            category = PackageCategory.CYBER_SECURITY,
            version = "1.3+",
            description = "Multithreaded perl script to enumerate DNS information of a domain and discover non-contiguous ip blocks.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y dnsenum || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y dnsenum)",
            checkInstalledCommand = "which dnsenum",
            launchUrl = null
        ),
        LinuxPackage(
            id = "dnsrecon",
            name = "DNSrecon",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "DNS Reconnaissance tool supporting SRV records, zone transfers, and cache snooping.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y dnsrecon || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y dnsrecon)",
            checkInstalledCommand = "which dnsrecon",
            launchUrl = null
        ),
        LinuxPackage(
            id = "fierce",
            name = "Fierce Domain Scanner",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "DNS reconnaissance tool for locating non-contiguous IP space and hostnames across domains.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python fierce fierce fierce; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y fierce || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y fierce)) || pip3 install --break-system-packages --no-cache-dir fierce; fi",
            checkInstalledCommand = "which fierce",
            launchUrl = null
        ),
        LinuxPackage(
            id = "whois",
            name = "Whois Client",
            category = PackageCategory.CYBER_SECURITY,
            version = "5.5+",
            description = "Intelligent RFC-compliant WHOIS client to inspect domain and ASN registration records.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y whois || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y whois)",
            checkInstalledCommand = "which whois",
            launchUrl = null
        ),
        LinuxPackage(
            id = "traceroute",
            name = "Traceroute",
            category = PackageCategory.CYBER_SECURITY,
            version = "2.1+",
            description = "Tracks the route packets take from an IP network on their way to a given host.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y traceroute || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y traceroute)",
            checkInstalledCommand = "which traceroute",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ettercap",
            name = "Ettercap MITM Suite",
            category = PackageCategory.CYBER_SECURITY,
            version = "0.8+",
            description = "Comprehensive suite for man-in-the-middle attacks on LAN (text-only edition for terminal).",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ettercap-text-only || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ettercap-text-only)",
            checkInstalledCommand = "which ettercap",
            launchUrl = null
        ),
        LinuxPackage(
            id = "dsniff",
            name = "Dsniff Sniffing Suite",
            category = PackageCategory.CYBER_SECURITY,
            version = "2.4+",
            description = "Collection of tools for network auditing and password sniffing (arpspoof, dnsspoof, dsniff, macof).",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y dsniff || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y dsniff)",
            checkInstalledCommand = "which arpspoof || which dsniff",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ngrep",
            name = "Ngrep Network Grep",
            category = PackageCategory.CYBER_SECURITY,
            version = "1.47+",
            description = "Grep applied to the network layer to search for packet payload strings matching regular expressions.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ngrep || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ngrep)",
            checkInstalledCommand = "which ngrep",
            launchUrl = null
        ),
        LinuxPackage(
            id = "mitmproxy",
            name = "Mitmproxy SSL/TLS Interceptor",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Interactive, SSL/TLS-capable intercepting HTTP proxy for mobile and web app reverse engineering.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python mitmproxy mitmproxy mitmproxy; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y mitmproxy || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y mitmproxy)) || pip3 install --break-system-packages --no-cache-dir mitmproxy; fi",
            checkInstalledCommand = "which mitmproxy || which mitmdump",
            launchUrl = null
        ),
        LinuxPackage(
            id = "sslscan",
            name = "SSLscan",
            category = PackageCategory.CYBER_SECURITY,
            version = "2.x",
            description = "Tests SSL/TLS enabled services to discover supported cipher suites and SSL vulnerabilities.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y sslscan || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y sslscan)",
            checkInstalledCommand = "which sslscan",
            launchUrl = null
        ),
        LinuxPackage(
            id = "testssl",
            name = "TestSSL.sh",
            category = PackageCategory.CYBER_SECURITY,
            version = "3.x",
            description = "Command-line tool which checks a server's service on any port for the support of TLS/SSL ciphers.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y testssl.sh || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y testssl.sh)",
            checkInstalledCommand = "which testssl.sh || which testssl",
            launchUrl = null
        ),
        LinuxPackage(
            id = "smbclient",
            name = "Smbclient & Samba Utils",
            category = PackageCategory.CYBER_SECURITY,
            version = "4.x",
            description = "Command line SMB/CIFS client to audit Windows shares and Samba fileservers.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y smbclient || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y smbclient)",
            checkInstalledCommand = "which smbclient",
            launchUrl = null
        ),
        LinuxPackage(
            id = "snmp",
            name = "SNMP Utilities (snmpwalk)",
            category = PackageCategory.CYBER_SECURITY,
            version = "5.9+",
            description = "SNMP network management utilities including snmpwalk, snmpget, and snmpset for device recon.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y snmp || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y snmp)",
            checkInstalledCommand = "which snmpwalk",
            launchUrl = null
        ),
        LinuxPackage(
            id = "theharvester",
            name = "theHarvester OSINT",
            category = PackageCategory.CYBER_SECURITY,
            version = "4.11.1",
            description = "Gather emails, subdomains, hosts, employee names, open ports and banners from public sources.",
            installCommand = "echo '[AnLix] Installing theHarvester 4.11.1 from upstream tag...'; (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-pip python3-dev build-essential libssl-dev libffi-dev libxml2-dev libxslt1-dev || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-pip python3-dev build-essential libssl-dev libffi-dev libxml2-dev libxslt1-dev)) && pip3 install --break-system-packages --no-cache-dir 'https://github.com/laramies/theHarvester/archive/refs/tags/4.11.1.tar.gz'",
            checkInstalledCommand = "command -v theHarvester || test -x /usr/local/bin/theHarvester || test -x /home/ubuntu/.local/bin/theHarvester || python3 -c 'import theHarvester' 2>/dev/null",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing theHarvester...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y theharvester 2>&1 || ANLIX_PURGE_RC=$?; pip3 uninstall -y --break-system-packages theHarvester 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/theHarvester /usr/local/bin/restfulHarvest /home/ubuntu/.local/bin/theHarvester /home/ubuntu/.local/bin/restfulHarvest 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' theharvester 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (command -v theHarvester || test -x /usr/local/bin/theHarvester || test -x /home/ubuntu/.local/bin/theHarvester || python3 -c 'import theHarvester' 2>/dev/null) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] theharvester uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "crunch",
            name = "Crunch Wordlist Generator",
            category = PackageCategory.CYBER_SECURITY,
            version = "3.6+",
            description = "Wordlist generator where you can specify a standard character set or a character set you specify.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y crunch || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y crunch)",
            checkInstalledCommand = "which crunch",
            launchUrl = null
        ),
        LinuxPackage(
            id = "cewl",
            name = "CeWL Custom Wordlist",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Custom Word List generator that spiders a given URL to a specified depth to extract unique words.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y cewl || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y cewl)",
            checkInstalledCommand = "which cewl",
            launchUrl = null
        ),
        LinuxPackage(
            id = "hashid",
            name = "HashID",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Identify the different types of cryptographic hashes used to encrypt data and passwords.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python hashID - hashid; else pip3 install --break-system-packages --no-cache-dir hashID; fi",
            checkInstalledCommand = "command -v hashid || command -v hashID || python3 -c 'import hashid' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import hashid' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "apktool",
            name = "Apktool Android Reverse",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Tool for reverse engineering 3rd party, closed, binary Android apps (decodes resources, smali).",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y apktool || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y apktool)",
            checkInstalledCommand = "which apktool",
            launchUrl = null
        ),
        LinuxPackage(
            id = "dex2jar",
            name = "Dex2Jar",
            category = PackageCategory.CYBER_SECURITY,
            version = "2.x",
            description = "Tools to convert Android .dex files to Java .class files for code analysis.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y dex2jar 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y default-jre-headless unzip curl && curl -fsSL https://github.com/pxb1988/dex2jar/releases/download/v2.4/dex-tools-v2.4.zip -o /tmp/d2j.zip && sudo unzip -q -o /tmp/d2j.zip -d /opt/ && sudo chmod +x /opt/dex-tools-v2.4/*.sh && sudo ln -sf /opt/dex-tools-v2.4/d2j-dex2jar.sh /usr/local/bin/d2j-dex2jar && sudo ln -sf /opt/dex-tools-v2.4/d2j-dex2jar.sh /usr/local/bin/dex2jar && rm -f /tmp/d2j.zip)",
            checkInstalledCommand = "which d2j-dex2jar || which dex2jar || test -x /opt/dex-tools-v2.4/d2j-dex2jar.sh",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Dex2Jar...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y dex2jar 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -rf /opt/dex-tools* /usr/local/bin/d2j-dex2jar /usr/local/bin/dex2jar 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' dex2jar 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which d2j-dex2jar || which dex2jar || test -x /opt/dex-tools-v2.4/d2j-dex2jar.sh) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] dex2jar uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "jadx",
            name = "JADX Dex to Java Decompiler",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Command line and GUI tools for producing Java source code from Android Dex and Apk files.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y jadx 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y default-jre-headless unzip curl && curl -fsSL https://github.com/skylot/jadx/releases/download/v1.5.7/jadx-1.5.7.zip -o /tmp/jadx.zip && sudo mkdir -p /opt/jadx && sudo unzip -q -o /tmp/jadx.zip -d /opt/jadx && sudo chmod +x /opt/jadx/bin/jadx && sudo ln -sf /opt/jadx/bin/jadx /usr/local/bin/jadx && rm -f /tmp/jadx.zip)",
            checkInstalledCommand = "which jadx || test -x /opt/jadx/bin/jadx",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing JADX...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y jadx 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -rf /opt/jadx /usr/local/bin/jadx 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' jadx 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which jadx || test -x /opt/jadx/bin/jadx) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] jadx uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "yara",
            name = "YARA Malware Pattern Matcher",
            category = PackageCategory.CYBER_SECURITY,
            version = "4.x",
            description = "The pattern matching swiss knife for malware researchers to classify and detect threats.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y yara || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y yara)",
            checkInstalledCommand = "which yara",
            launchUrl = null
        ),
        LinuxPackage(
            id = "chkrootkit",
            name = "Chkrootkit Rootkit Detector",
            category = PackageCategory.CYBER_SECURITY,
            version = "0.5x",
            description = "Tool to locally check for signs of a rootkit on Unix-like operating systems.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y chkrootkit || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y chkrootkit)",
            checkInstalledCommand = "which chkrootkit",
            launchUrl = null
        ),
        LinuxPackage(
            id = "rkhunter",
            name = "Rootkit Hunter (rkhunter)",
            category = PackageCategory.CYBER_SECURITY,
            version = "1.4+",
            description = "Scans systems for rootkits, backdoors and local exploits by running tests on system files.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y rkhunter || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y rkhunter)",
            checkInstalledCommand = "which rkhunter",
            launchUrl = null
        ),
        LinuxPackage(
            id = "lynis",
            name = "Lynis Security Auditing",
            category = PackageCategory.CYBER_SECURITY,
            version = "3.x",
            description = "Battle-tested security auditing tool for systems based on Linux, macOS, or Unix-based OS.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y lynis || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y lynis)",
            checkInstalledCommand = "which lynis",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ncrack",
            name = "Ncrack Network Auth Cracker",
            category = PackageCategory.CYBER_SECURITY,
            version = "0.7+",
            description = "High-speed network authentication cracking tool designed to aid companies in network security audits.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ncrack || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ncrack)",
            checkInstalledCommand = "which ncrack",
            launchUrl = null
        ),
        LinuxPackage(
            id = "medusa",
            name = "Medusa Password Cracker",
            category = PackageCategory.CYBER_SECURITY,
            version = "2.2+",
            description = "Speedy, parallel, modular, login brute-forcer for network services.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y medusa || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y medusa)",
            checkInstalledCommand = "which medusa",
            launchUrl = null
        ),
        LinuxPackage(
            id = "fcrackzip",
            name = "Fcrackzip Zip Cracker",
            category = PackageCategory.CYBER_SECURITY,
            version = "1.0+",
            description = "Fast password cracker partly written in assembler for password-protected ZIP archives.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y fcrackzip || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y fcrackzip)",
            checkInstalledCommand = "which fcrackzip",
            launchUrl = null
        ),
        LinuxPackage(
            id = "pdfcrack",
            name = "PDFcrack",
            category = PackageCategory.CYBER_SECURITY,
            version = "0.2+",
            description = "Command-line password recovery tool for PDF documents.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y pdfcrack || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y pdfcrack)",
            checkInstalledCommand = "which pdfcrack",
            launchUrl = null
        ),
        LinuxPackage(
            id = "hashpump",
            name = "HashPump Hash Extender",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Tool to exploit Hash Length Extension attacks against various hash algorithms.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y g++ make libssl-dev git || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y g++ make libssl-dev git); sudo rm -rf /tmp/hashpump && sudo git clone --depth 1 https://github.com/madwind76/HashPump.git /tmp/hashpump && cd /tmp/hashpump && make && sudo make install && cd / && sudo rm -rf /tmp/hashpump",
            checkInstalledCommand = "which hashpump",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing HashPump...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y hashpump 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/hashpump 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' hashpump 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which hashpump) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] hashpump uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "snort",
            name = "Snort NIDS",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Open-source network intrusion detection system capable of real-time traffic analysis.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y snort || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y snort)",
            checkInstalledCommand = "which snort",
            launchUrl = null
        ),
        LinuxPackage(
            id = "suricata",
            name = "Suricata Threat Detection",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "High performance Network Threat Detection, IDS, IPS and Network Security Monitoring engine.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y suricata || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y suricata)",
            checkInstalledCommand = "which suricata",
            launchUrl = null
        ),
        LinuxPackage(
            id = "driftnet",
            name = "Driftnet Image Sniffer",
            category = PackageCategory.CYBER_SECURITY,
            version = "Latest",
            description = "Picks out images and MPEG audio streams from network traffic and displays them.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y driftnet || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y driftnet)",
            checkInstalledCommand = "which driftnet",
            launchUrl = null
        )
        )
    }

    private val dataSciencePackages: List<LinuxPackage> by lazy {
        listOf(
        LinuxPackage(
            id = "jupyterlab",
            name = "JupyterLab & Notebook",
            category = PackageCategory.DATA_SCIENCE,
            version = "Latest / Web IDE",
            description = "Interactive web-based notebooks, code cells, terminal, and visualization dashboard.",
            installCommand = "if [ -x /usr/local/bin/install-jupyter ]; then /usr/local/bin/install-jupyter; else " +
                    "echo '[AnLix] Installing JupyterLab & Notebook...'; " +
                    "" +
                    "export PYTHONUNBUFFERED=1; " +
                    "if ! command -v pip3 >/dev/null 2>&1 && ! command -v pip >/dev/null 2>&1 && ! python3 -m pip --version >/dev/null 2>&1; then (sudo apt-get -o DPkg::Lock::Timeout=60 -o Acquire::ForceIPv4=true install -y --no-install-recommends python3-pip 2>&1 || ((sudo apt-get -o DPkg::Lock::Timeout=60 -o Acquire::ForceIPv4=true update 2>&1 || true) && sudo apt-get -o DPkg::Lock::Timeout=60 -o Acquire::ForceIPv4=true install -y --no-install-recommends python3-pip 2>&1 || true)); fi; " +
                    "" +
                    "(pip3 install --break-system-packages --prefer-binary --no-compile notebook jupyterlab ipykernel 2>&1 || pip3 install --break-system-packages --ignore-installed --prefer-binary --no-compile notebook jupyterlab ipykernel 2>&1 || pip install --break-system-packages --ignore-installed --prefer-binary --no-compile notebook jupyterlab ipykernel 2>&1 || python3 -m pip install --break-system-packages --ignore-installed --prefer-binary --no-compile notebook jupyterlab ipykernel 2>&1); PIP_EXIT=\$?; " +
                    "if [ -x /home/ubuntu/miniforge3/bin/python ]; then /home/ubuntu/miniforge3/bin/python -m ipykernel install --user --name conda_base --display-name 'Python (Conda)' 2>/dev/null || true; fi; " +
                    "for env_dir in /home/ubuntu/miniforge3/envs/*; do if [ -x \"\$env_dir/bin/python\" ]; then env_name=\$(basename \"\$env_dir\"); \"\$env_dir/bin/python\" -m ipykernel install --user --name \"\$env_name\" --display-name \"Python (\$env_name)\" 2>/dev/null || true; fi; done; " +
                    "if [ -x /usr/local/bin/fix-jupyter-mobile ]; then /usr/local/bin/fix-jupyter-mobile >/dev/null 2>&1 || true; fi; " +
                    "if [ \$PIP_EXIT -eq 0 ] || python3 -c 'import notebook' 2>/dev/null || python3 -c 'import jupyterlab' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import notebook' 2>/dev/null) || ([ -x /root/miniconda3/bin/python ] && /root/miniconda3/bin/python -c 'import notebook' 2>/dev/null); then echo '[AnLix] ✓ JupyterLab & Notebook installed successfully!'; exit 0; else echo '[AnLix] ✗ Installation failed'; exit 1; fi; fi",
            checkInstalledCommand = "python3 -c 'import notebook' 2>/dev/null || python3 -c 'import jupyterlab' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import notebook' 2>/dev/null) || ([ -x /root/miniconda3/bin/python ] && /root/miniconda3/bin/python -c 'import notebook' 2>/dev/null) || (for p in /home/ubuntu/miniforge3/envs/*/bin/python /root/miniconda3/envs/*/bin/python /opt/conda/envs/*/bin/python; do if [ -x \"\$p\" ] && \"\$p\" -c 'import notebook' 2>/dev/null; then exit 0; fi; done; exit 1)",
            launchUrl = "http://127.0.0.1:8888/lab"
        ),
        LinuxPackage(
            id = "miniconda",
            name = "Miniconda3 / Conda",
            category = PackageCategory.DATA_SCIENCE,
            version = "ARM64",
            description = "Lightweight installer for Conda, Python package and virtual environment manager.",
            installCommand = "if [ -x /usr/local/bin/install-conda ]; then /usr/local/bin/install-conda; else " +
                    "(which curl >/dev/null 2>&1 || which wget >/dev/null 2>&1 || (sudo apt-get -o DPkg::Lock::Timeout=60 update -y && sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends curl ca-certificates)) && " +
                    "if which curl >/dev/null 2>&1; then (curl -fSL https://github.com/conda-forge/miniforge/releases/latest/download/Miniforge3-Linux-aarch64.sh -o /home/ubuntu/.miniforge.sh || curl -fSL https://repo.anaconda.com/miniconda/Miniconda3-latest-Linux-aarch64.sh -o /home/ubuntu/.miniforge.sh); else (wget -O /home/ubuntu/.miniforge.sh https://github.com/conda-forge/miniforge/releases/latest/download/Miniforge3-Linux-aarch64.sh || wget -O /home/ubuntu/.miniforge.sh https://repo.anaconda.com/miniconda/Miniconda3-latest-Linux-aarch64.sh); fi && " +
                    "bash /home/ubuntu/.miniforge.sh -b -p /home/ubuntu/miniforge3 -u && rm -f /home/ubuntu/.miniforge.sh && " +
                    "/home/ubuntu/miniforge3/bin/conda init bash && /home/ubuntu/miniforge3/bin/conda config --set always_copy true && /home/ubuntu/miniforge3/bin/conda config --set auto_activate_base true; fi",
            checkInstalledCommand = "[ -x /home/ubuntu/miniforge3/bin/conda ] || [ -x /home/ubuntu/miniconda3/bin/conda ] || [ -x /home/ubuntu/anaconda3/bin/conda ] || [ -x /root/miniconda3/bin/conda ] || [ -x /root/miniforge3/bin/conda ] || [ -x /root/anaconda3/bin/conda ] || [ -x /opt/conda/bin/conda ]",
            launchUrl = null
        ),
        LinuxPackage(
            id = "numpy",
            name = "NumPy",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "The fundamental package for high-performance scientific computing and N-dimensional arrays.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python numpy python3-numpy numpy; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-numpy || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-numpy)) || pip3 install --break-system-packages --no-cache-dir numpy; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir numpy 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir numpy 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir numpy 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import numpy' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import numpy' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "pandas",
            name = "Pandas",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Powerful, flexible data analysis and manipulation library for structured datasets.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python pandas python3-pandas pandas; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-pandas || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-pandas)) || pip3 install --break-system-packages --no-cache-dir pandas; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir pandas 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir pandas 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir pandas 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import pandas' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import pandas' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "scipy",
            name = "SciPy",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Fundamental algorithms for scientific computing including optimization, integration, and ODE solvers.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python scipy python3-scipy scipy; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-scipy || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-scipy)) || pip3 install --break-system-packages --no-cache-dir scipy; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir scipy 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir scipy 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir scipy 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import scipy' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import scipy' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "scikit-learn",
            name = "Scikit-Learn",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Simple and efficient tools for predictive data analysis, clustering, and machine learning.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python scikit-learn python3-sklearn sklearn; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-sklearn || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-sklearn)) || pip3 install --break-system-packages --no-cache-dir scikit-learn; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir scikit-learn 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir scikit-learn 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir scikit-learn 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import sklearn' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import sklearn' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "torch",
            name = "PyTorch (ARM64)",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Open source machine learning framework that accelerates the path from research to production.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python torch - torch; else pip3 install --break-system-packages --no-cache-dir torch; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir torch 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir torch 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir torch 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import torch' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import torch' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "torchvision",
            name = "TorchVision",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Datasets, transforms and popular model architectures for computer vision in PyTorch.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python torchvision - torchvision; else pip3 install --break-system-packages --no-cache-dir torchvision; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir torchvision 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir torchvision 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir torchvision 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import torchvision' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import torchvision' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "torchaudio",
            name = "TorchAudio",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Audio processing tools, I/O and pretrained models for PyTorch.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python torchaudio - torchaudio; else pip3 install --break-system-packages --no-cache-dir torchaudio; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir torchaudio 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir torchaudio 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir torchaudio 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import torchaudio' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import torchaudio' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "tflite-runtime",
            name = "TensorFlow Lite Runtime",
            category = PackageCategory.DATA_SCIENCE,
            version = "LiteRT 2.x",
            description = "Lightweight LiteRT (ai-edge-litert) runtime optimized for mobile and embedded devices.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python ai-edge-litert - ai_edge_litert; else pip3 install --break-system-packages --no-cache-dir ai-edge-litert; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir ai-edge-litert 2>/dev/null || true; done; fi",
            checkInstalledCommand = "python3 -c 'import ai_edge_litert' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import ai_edge_litert' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "onnxruntime",
            name = "ONNX Runtime",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "High-performance scoring engine for Open Neural Network Exchange (ONNX) models.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python onnxruntime - onnxruntime; else pip3 install --break-system-packages --no-cache-dir onnxruntime; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir onnxruntime 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir onnxruntime 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir onnxruntime 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import onnxruntime' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import onnxruntime' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "matplotlib",
            name = "Matplotlib",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Comprehensive library for creating static, animated, and interactive visualizations in Python.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python matplotlib python3-matplotlib matplotlib; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-matplotlib || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-matplotlib)) || pip3 install --break-system-packages --no-cache-dir matplotlib; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir matplotlib 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir matplotlib 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir matplotlib 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import matplotlib' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import matplotlib' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "seaborn",
            name = "Seaborn",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Statistical data visualization based on matplotlib with informative, beautiful themes.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python seaborn python3-seaborn seaborn; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-seaborn || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-seaborn)) || pip3 install --break-system-packages --no-cache-dir seaborn; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir seaborn 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir seaborn 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir seaborn 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import seaborn' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import seaborn' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "plotly",
            name = "Plotly Interactive Charts",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Interactive, publication-quality graphing library for web browsers and Jupyter notebooks.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python plotly - plotly; else pip3 install --break-system-packages --no-cache-dir plotly; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir plotly 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir plotly 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir plotly 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import plotly' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import plotly' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "bokeh",
            name = "Bokeh Visualization",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Interactive visualization library that targets modern web browsers for presentation.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python bokeh - bokeh; else pip3 install --break-system-packages --no-cache-dir bokeh; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir bokeh 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir bokeh 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir bokeh 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import bokeh' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import bokeh' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "altair",
            name = "Altair Statistical Charts",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Declarative statistical visualization library for Python based on Vega and Vega-Lite.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python altair - altair; else pip3 install --break-system-packages --no-cache-dir altair; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir altair 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir altair 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir altair 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import altair' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import altair' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "opencv-python",
            name = "OpenCV Computer Vision",
            category = PackageCategory.DATA_SCIENCE,
            version = "Headless",
            description = "Open Source Computer Vision Library with 2500+ optimized real-time vision algorithms.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python opencv-python-headless python3-opencv cv2; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-opencv || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-opencv)) || pip3 install --break-system-packages --no-cache-dir opencv-python-headless; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir opencv-python-headless 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir opencv-python-headless 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir opencv-python-headless 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import cv2' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import cv2' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "pillow",
            name = "Pillow (PIL Fork)",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "The friendly Python Imaging Library adds image processing capabilities to Python.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python pillow python3-pil PIL; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-pil || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-pil)) || pip3 install --break-system-packages --no-cache-dir pillow; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir pillow 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir pillow 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir pillow 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import PIL' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import PIL' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "scikit-image",
            name = "Scikit-Image",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Collection of algorithms for image processing and computer vision in Python.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python scikit-image python3-skimage skimage; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-skimage || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-skimage)) || pip3 install --break-system-packages --no-cache-dir scikit-image; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir scikit-image 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir scikit-image 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir scikit-image 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import skimage' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import skimage' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "nltk",
            name = "NLTK Natural Language",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Leading platform for building Python programs to work with human language data.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python nltk python3-nltk nltk; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-nltk || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-nltk)) || pip3 install --break-system-packages --no-cache-dir nltk; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir nltk 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir nltk 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir nltk 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import nltk' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import nltk' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "spacy",
            name = "spaCy Industrial NLP",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Industrial-strength Natural Language Processing in Python with fast Cython engine.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python spacy - spacy; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-spacy || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-spacy)) || pip3 install --break-system-packages --no-cache-dir spacy; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir spacy 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir spacy 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir spacy 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import spacy' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import spacy' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "transformers",
            name = "HuggingFace Transformers",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "State-of-the-art Machine Learning for PyTorch, TensorFlow, and JAX.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python transformers - transformers; else pip3 install --break-system-packages --no-cache-dir transformers; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir transformers 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir transformers 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir transformers 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import transformers' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import transformers' 2>/dev/null)",
            launchUrl = null
        ),
        // tokenizers 1.0 (2026-12-15) imports alone but breaks transformers
        // 5.x, which requires >=0.23.1,<0.24.0 and refuses to import against
        // 1.x. Pin the 0.23 line everywhere and make the check version-aware
        // so a stray 1.x counts as not installed and reinstall repairs it.
        // --only-binary: tokenizers is a Rust extension; never sdist-build it.
        LinuxPackage(
            id = "tokenizers",
            name = "HuggingFace Tokenizers",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Fast and versatile tokenization library written in Rust with Python bindings.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python 'tokenizers>=0.23.1,<0.24.0' - tokenizers; else (pip3 install --break-system-packages --no-cache-dir --only-binary=:all: 'tokenizers>=0.23.1,<0.24.0' || pip3 install --break-system-packages --ignore-installed --no-cache-dir --only-binary=:all: 'tokenizers>=0.23.1,<0.24.0'); for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir --only-binary=:all: 'tokenizers>=0.23.1,<0.24.0' 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir --only-binary=:all: 'tokenizers>=0.23.1,<0.24.0' 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir --only-binary=:all: 'tokenizers>=0.23.1,<0.24.0' 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import sys,tokenizers; v=tuple(int(x) for x in tokenizers.__version__.split(\".\")[:3]); v=(v+(0,0,0))[:3]; sys.exit(0 if (0,23,1)<=v<(0,24,0) else 1)' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import sys,tokenizers; v=tuple(int(x) for x in tokenizers.__version__.split(\".\")[:3]); v=(v+(0,0,0))[:3]; sys.exit(0 if (0,23,1)<=v<(0,24,0) else 1)' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "datasets",
            name = "HuggingFace Datasets",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Lightweight library for easily sharing and accessing datasets for Machine Learning.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python datasets - datasets; else pip3 install --break-system-packages --no-cache-dir datasets; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir datasets 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir datasets 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir datasets 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import datasets' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import datasets' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "gensim",
            name = "Gensim Topic Modeling",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Topic modelling, document indexing and similarity retrieval with large corpora.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python gensim python3-gensim gensim; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-gensim || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-gensim)) || pip3 install --break-system-packages --no-cache-dir gensim; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir gensim 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir gensim 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir gensim 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import gensim' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import gensim' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "networkx",
            name = "NetworkX Graph Analysis",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Creation, manipulation, and study of the structure, dynamics, and functions of complex networks.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python networkx python3-networkx networkx; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-networkx || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-networkx)) || pip3 install --break-system-packages --no-cache-dir networkx; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir networkx 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir networkx 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir networkx 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import networkx' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import networkx' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "sympy",
            name = "SymPy Symbolic Math",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Python library for symbolic mathematics aims to become a full-featured computer algebra system.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python sympy python3-sympy sympy; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-sympy || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-sympy)) || pip3 install --break-system-packages --no-cache-dir sympy; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir sympy 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir sympy 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir sympy 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import sympy' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import sympy' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "statsmodels",
            name = "Statsmodels",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Statistical modeling and econometrics in Python with descriptive statistics and estimation.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python statsmodels python3-statsmodels statsmodels; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-statsmodels || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-statsmodels)) || pip3 install --break-system-packages --no-cache-dir statsmodels; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir statsmodels 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir statsmodels 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir statsmodels 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import statsmodels' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import statsmodels' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "xgboost",
            name = "XGBoost Gradient Boosting",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Optimized distributed gradient boosting library designed to be highly efficient and flexible.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python xgboost - xgboost; else pip3 install --break-system-packages --no-cache-dir xgboost; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir xgboost 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir xgboost 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir xgboost 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import xgboost' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import xgboost' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "lightgbm",
            name = "LightGBM",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Fast, distributed, high performance gradient boosting framework based on decision tree algorithms.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python lightgbm - lightgbm; else pip3 install --break-system-packages --no-cache-dir lightgbm; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir lightgbm 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir lightgbm 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir lightgbm 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import lightgbm' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import lightgbm' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "catboost",
            name = "CatBoost",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Fast, scalable, high performance Gradient Boosting on Decision Trees library.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python catboost - catboost; else pip3 install --break-system-packages --no-cache-dir catboost; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir catboost 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir catboost 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir catboost 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import catboost' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import catboost' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "polars",
            name = "Polars Fast DataFrames",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Blazingly fast DataFrames library implemented in Rust with multi-threaded columnar engine.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python polars - polars; else pip3 install --break-system-packages --no-cache-dir polars; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir polars 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir polars 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir polars 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import polars' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import polars' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "dask",
            name = "Dask Parallel Computing",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Flexible library for parallel computing in Python that scales NumPy and Pandas workflows.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python dask python3-dask dask; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-dask || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-dask)) || pip3 install --break-system-packages --no-cache-dir dask; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir dask 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir dask 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir dask 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import dask' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import dask' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "pyarrow",
            name = "Apache Arrow PyArrow",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Python library for Apache Arrow development platform for in-memory columnar data.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python pyarrow - pyarrow; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-pyarrow || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-pyarrow)) || pip3 install --break-system-packages --no-cache-dir pyarrow; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir pyarrow 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir pyarrow 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir pyarrow 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import pyarrow' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import pyarrow' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "fastapi",
            name = "FastAPI Web Framework",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Modern, fast (high-performance) web framework for building APIs with Python 3.8+.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python fastapi - fastapi; /usr/local/bin/pkg-install-python uvicorn - uvicorn; else pip3 install --break-system-packages --no-cache-dir fastapi uvicorn; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir fastapi uvicorn 2>/dev/null || true; done; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir fastapi uvicorn 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import fastapi' 2>/dev/null && (python3 -c 'import uvicorn' 2>/dev/null || command -v uvicorn) || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import fastapi' 2>/dev/null && /home/ubuntu/miniforge3/bin/python -c 'import uvicorn' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "streamlit",
            name = "Streamlit App Builder",
            category = PackageCategory.DATA_SCIENCE,
            version = "Latest",
            description = "Turns data scripts into shareable web apps in minutes with pure Python.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python streamlit - streamlit; else pip3 install --break-system-packages --no-cache-dir streamlit; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir streamlit 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir streamlit 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir streamlit 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import streamlit' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import streamlit' 2>/dev/null)",
            launchUrl = "http://127.0.0.1:8501"
        ),
        LinuxPackage(
            id = "gradio",
            name = "Gradio ML Web UI",
            category = PackageCategory.DATA_SCIENCE,
            version = "Latest",
            description = "Create friendly web interfaces for your machine learning models in a few lines of code.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python gradio - gradio; else pip3 install --break-system-packages --no-cache-dir gradio; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir gradio 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir gradio 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir gradio 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import gradio' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import gradio' 2>/dev/null)",
            launchUrl = "http://127.0.0.1:7860"
        ),
        LinuxPackage(
            id = "tqdm",
            name = "TQDM Progress Bars",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Fast, extensible progress meter for Python loops and command-line scripts.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python tqdm python3-tqdm tqdm; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-tqdm || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-tqdm)) || pip3 install --break-system-packages --no-cache-dir tqdm; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir tqdm 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir tqdm 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir tqdm 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import tqdm' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import tqdm' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "joblib",
            name = "Joblib Pipeline Tools",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Set of tools to provide lightweight pipelining in Python with transparent disk-caching.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python joblib python3-joblib joblib; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-joblib || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-joblib)) || pip3 install --break-system-packages --no-cache-dir joblib; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir joblib 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir joblib 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir joblib 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import joblib' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import joblib' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "h5py",
            name = "H5py HDF5 Interface",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Pythonic interface to the HDF5 binary data format storing huge amounts of numerical data.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python h5py python3-h5py h5py; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-h5py || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-h5py)) || pip3 install --break-system-packages --no-cache-dir h5py; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir h5py 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir h5py 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir h5py 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import h5py' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import h5py' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "zarr",
            name = "Zarr Chunked Arrays",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Format for the storage of chunked, compressed, N-dimensional arrays.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python zarr - zarr; else pip3 install --break-system-packages --no-cache-dir zarr; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir zarr 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir zarr 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir zarr 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import zarr' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import zarr' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "librosa",
            name = "Librosa Audio Analysis",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Python package for music and audio analysis, feature extraction, and spectrograms.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python librosa - librosa; else pip3 install --break-system-packages --no-cache-dir librosa; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir librosa 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir librosa 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir librosa 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import librosa' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import librosa' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "soundfile",
            name = "SoundFile Audio I/O",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Audio library based on libsndfile, CFFI and NumPy for reading and writing sound files.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python soundfile python3-soundfile soundfile; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-soundfile || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-soundfile)) || pip3 install --break-system-packages --no-cache-dir soundfile; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir soundfile 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir soundfile 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir soundfile 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import soundfile' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import soundfile' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "pydub",
            name = "Pydub Audio Manipulation",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Manipulate audio with an easy high-level interface (slice, concatenate, apply effects).",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python pydub - pydub; else pip3 install --break-system-packages --no-cache-dir pydub; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir pydub 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir pydub 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir pydub 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import pydub' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import pydub' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "whisper",
            name = "OpenAI Whisper ASR",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Robust Speech Recognition via Large-Scale Weak Supervision from OpenAI.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python openai-whisper - whisper; else pip3 install --break-system-packages --no-cache-dir openai-whisper; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir openai-whisper 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir openai-whisper 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir openai-whisper 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import whisper' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import whisper' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "sentence-transformers",
            name = "Sentence Transformers",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Multilingual sentence, text, and image embeddings using BERT / RoBERTa.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python sentence-transformers - sentence_transformers; else pip3 install --break-system-packages --no-cache-dir sentence-transformers; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir sentence-transformers 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir sentence-transformers 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir sentence-transformers 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import sentence_transformers' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import sentence_transformers' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "langchain",
            name = "LangChain LLM Framework",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Framework for developing applications powered by large language models.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python langchain - langchain; else pip3 install --break-system-packages --no-cache-dir langchain; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir langchain 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir langchain 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir langchain 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import langchain' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import langchain' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "chromadb",
            name = "Chroma Vector Database",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "AI-native open-source embedding database for AI application development.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python chromadb - chromadb; else pip3 install --break-system-packages --no-cache-dir chromadb; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir chromadb 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir chromadb 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir chromadb 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import chromadb' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import chromadb' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "faiss-cpu",
            name = "FAISS Vector Search",
            category = PackageCategory.DATA_SCIENCE,
            version = "CPU Edition",
            description = "Library for efficient similarity search and clustering of dense vectors from Meta AI.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python faiss-cpu - faiss; else pip3 install --break-system-packages --no-cache-dir faiss-cpu; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir faiss-cpu 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir faiss-cpu 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir faiss-cpu 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import faiss' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import faiss' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "optuna",
            name = "Optuna Hyperparameter Tuner",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Hyperparameter optimization framework designed specifically for machine learning.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python optuna - optuna; else pip3 install --break-system-packages --no-cache-dir optuna; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir optuna 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir optuna 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir optuna 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import optuna' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import optuna' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "cython",
            name = "Cython C-Extensions",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Compiler that makes writing C extensions for Python as easy as Python itself.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python cython cython3 Cython; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y cython3 || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y cython3)) || pip3 install --break-system-packages --no-cache-dir cython; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir cython 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir cython 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir cython 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "which cython || python3 -c 'import Cython' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import Cython' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "numba",
            name = "Numba JIT Compiler",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "NumPy-aware optimizing compiler that turns Python functions into fast machine code.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python numba - numba; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-numba || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-numba)) || pip3 install --break-system-packages --no-cache-dir numba; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir numba 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir numba 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir numba 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import numba' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import numba' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "beautifulsoup4",
            name = "BeautifulSoup4 Web Scraper",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Python library for pulling data out of HTML and XML files with parse trees.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python beautifulsoup4 python3-bs4 bs4; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-bs4 || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-bs4)) || pip3 install --break-system-packages --no-cache-dir beautifulsoup4; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir beautifulsoup4 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir beautifulsoup4 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir beautifulsoup4 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import bs4' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import bs4' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "scrapy",
            name = "Scrapy Web Crawling Framework",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Fast high-level web crawling and scraping framework to crawl websites and extract structured data.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python scrapy python3-scrapy scrapy; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-scrapy || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-scrapy)) || pip3 install --break-system-packages --no-cache-dir scrapy; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir scrapy 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir scrapy 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir scrapy 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "which scrapy || python3 -c 'import scrapy' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import scrapy' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "requests",
            name = "Requests HTTP Library",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Elegant and simple HTTP library for Python, built for human beings.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python requests python3-requests requests; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-requests || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-requests)) || pip3 install --break-system-packages --no-cache-dir requests; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir requests 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir requests 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir requests 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import requests' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import requests' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "httpx-py",
            name = "HTTPX Python Client",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Next-generation HTTP client for Python 3 with HTTP/2 and async support.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python httpx python3-httpx httpx; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-httpx || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-httpx)) || pip3 install --break-system-packages --no-cache-dir httpx; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir httpx 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir httpx 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir httpx 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import httpx' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import httpx' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "aiohttp",
            name = "Aiohttp Async HTTP",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Asynchronous HTTP client/server framework for asyncio and Python.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python aiohttp python3-aiohttp aiohttp; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-aiohttp || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-aiohttp)) || pip3 install --break-system-packages --no-cache-dir aiohttp; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir aiohttp 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir aiohttp 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir aiohttp 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "python3 -c 'import aiohttp' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import aiohttp' 2>/dev/null)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "pytest",
            name = "Pytest Testing Framework",
            category = PackageCategory.DATA_SCIENCE,
            version = "Python 3",
            description = "Mature full-featured Python testing tool that helps you write better programs.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python pytest python3-pytest pytest; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-pytest || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-pytest)) || pip3 install --break-system-packages --no-cache-dir pytest; for p in /home/ubuntu/miniforge3/bin/pip /root/miniconda3/bin/pip /home/ubuntu/miniforge3/envs/*/bin/pip /root/miniconda3/envs/*/bin/pip /home/ubuntu/.conda/envs/*/bin/pip /root/.conda/envs/*/bin/pip; do [ -x \"\$p\" ] && \"\$p\" install --no-cache-dir pytest 2>/dev/null || true; done; if [ -f /home/ubuntu/.conda/environments.txt ]; then while IFS= read -r e; do [ -x \"\$e/bin/pip\" ] && \"\$e/bin/pip\" install --no-cache-dir pytest 2>/dev/null || true; done < /home/ubuntu/.conda/environments.txt; fi; if [ -n \"\$CONDA_PREFIX\" ] && [ -x \"\$CONDA_PREFIX/bin/pip\" ]; then \"\$CONDA_PREFIX/bin/pip\" install --no-cache-dir pytest 2>/dev/null || true; fi; fi",
            checkInstalledCommand = "which pytest || python3 -c 'import pytest' 2>/dev/null || ([ -x /home/ubuntu/miniforge3/bin/python ] && /home/ubuntu/miniforge3/bin/python -c 'import pytest' 2>/dev/null)",
            launchUrl = null
        )
        )
    }

    private val runtimesPackages: List<LinuxPackage> by lazy {
        listOf(
        LinuxPackage(
            id = "python3-full",
            name = "Python 3 Full Runtime",
            category = PackageCategory.RUNTIMES,
            version = "3.12+",
            description = "Interactive high-level object-oriented language with complete standard libraries.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-full python3-pip python3-dev || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-full python3-pip python3-dev)",
            checkInstalledCommand = "dpkg-query -W -f='\${Status}' python3-full 2>/dev/null | grep -q 'install ok installed'",
            launchUrl = null
        ),
        LinuxPackage(
            id = "python3-venv",
            name = "Python Virtual Environments",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Standard module for creating lightweight isolated Python virtual environments.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-venv || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-venv)",
            checkInstalledCommand = "python3 -m venv -h >/dev/null 2>&1",
            launchUrl = null
        ),
        LinuxPackage(
            id = "nodejs",
            name = "Node.js JavaScript Engine",
            category = PackageCategory.RUNTIMES,
            version = "v22 LTS",
            description = "Event-driven JavaScript runtime built on Chrome's V8 engine for server-side apps (Node.js 22 LTS).",
            installCommand = "(if [ -x /usr/local/bin/ensure-node ]; then /usr/local/bin/ensure-node; else echo '[AnLix] ensure-node is missing; reopen Libraries once to repair the wrappers, then retry.' >&2; exit 1; fi)",
            checkInstalledCommand = "node -e 'process.exit(parseInt(process.versions.node, 10) >= 22 ? 0 : 1)' 2>/dev/null",
            launchUrl = null
        ),
        LinuxPackage(
            id = "npm",
            name = "NPM Package Manager",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Default package manager for the JavaScript programming language runtime Node.js.",
            installCommand = "(if [ -x /usr/local/bin/ensure-node ]; then /usr/local/bin/ensure-node; else echo '[AnLix] ensure-node is missing; reopen Libraries once to repair the wrappers, then retry.' >&2; exit 1; fi) && (command -v npm >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y npm || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y npm))",
            checkInstalledCommand = "command -v npm",
            launchUrl = null
        ),
        LinuxPackage(
            id = "yarn",
            name = "Yarn Package Manager",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Ultra-fast, reliable, and secure dependency management for JavaScript and Node.",
            // Pure-JS package (no platform binary / postinstall hardlink),
            // so no materialization is needed; --ignore-scripts plus a
            // --version run still prove the installed command works.
            installCommand = "export PATH=\"/usr/local/bin:/usr/bin:\$PATH\"; $ENSURE_NODE_OR_FAIL && sudo npm install -g --ignore-scripts --no-audit --no-fund yarn && timeout 30 yarn --version",
            checkInstalledCommand = "command -v yarn || test -x /usr/local/bin/yarn || test -x /home/ubuntu/.local/bin/yarn",
            launchUrl = null
        ),
        LinuxPackage(
            id = "pnpm",
            name = "PNPM Fast Package Manager",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Fast, disk space efficient package manager using content-addressable storage. Installs the real ARM64 native binary (not a PRoot hardlink symlink).",
            // pnpm's postinstall hardlinks @pnpm/exe.linux-arm64 over the
            // JS shim: same .l2s dangling-symlink risk as Claude/OpenCode.
            installCommand = npmNativeBinaryInstallCommand(
                binName = "pnpm",
                mainPackage = "pnpm",
                platformPackage = "@pnpm/exe.linux-arm64",
                mainBinaryRel = "pnpm",
                platformBinaryRel = "pnpm",
                userPrefix = false
            ),
            checkInstalledCommand = "(command -v pnpm >/dev/null 2>&1 && timeout 15 pnpm --version >/dev/null 2>&1)",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing pnpm...'; sudo npm uninstall -g pnpm @pnpm/exe.linux-arm64 2>&1 || true; " +
                "for b in pnpm pn pnx pnpx; do if [ -L \"/usr/local/bin/\$b\" ]; then sudo rm -f \"/usr/local/bin/\$b\"; fi; done; " +
                "if (command -v pnpm >/dev/null 2>&1 && timeout 15 pnpm --version >/dev/null 2>&1); then echo '[AnLix] ✗ pnpm still present after uninstall'; exit 1; else echo '[AnLix] ✓ pnpm uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "bun",
            name = "Bun JavaScript Runtime",
            category = PackageCategory.RUNTIMES,
            version = "ARM64",
            description = "Incredibly fast all-in-one JavaScript runtime, bundler, test runner, and package manager.",
            installCommand = "(which curl >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends curl ca-certificates unzip) && (curl -fsSL https://bun.sh/install | bash)",
            checkInstalledCommand = "which bun || [ -x /home/ubuntu/.bun/bin/bun ] || [ -x /root/.bun/bin/bun ]",
            launchUrl = null
        ),
        LinuxPackage(
            id = "typescript",
            name = "TypeScript Compiler",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Strict syntactical superset of JavaScript that adds optional static typing. TypeScript 7 is a native ARM64 binary from a platform package; it is installed explicitly and verified with tsc --version.",
            // No postinstall hardlink here (bin/tsc is a JS shim resolving
            // @typescript/typescript-linux-arm64/lib/tsc), but if the
            // optional platform package is skipped the tsc symlink still
            // exists while every run fails — hence explicit platform
            // install + --version gate, without overwriting the shim.
            installCommand = npmNativeBinaryInstallCommand(
                binName = "tsc",
                mainPackage = "typescript",
                platformPackage = "@typescript/typescript-linux-arm64",
                mainBinaryRel = "bin/tsc",
                platformBinaryRel = "lib/tsc",
                userPrefix = false,
                extraMainPackages = listOf("ts-node"),
                materialize = false
            ),
            checkInstalledCommand = "(command -v tsc >/dev/null 2>&1 && timeout 15 tsc --version >/dev/null 2>&1)",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing TypeScript...'; sudo npm uninstall -g typescript ts-node @typescript/typescript-linux-arm64 2>&1 || true; " +
                "for b in tsc ts-node ts-script ts-node-cwd ts-node-esm ts-node-script ts-node-transpile-only; do if [ -L \"/usr/local/bin/\$b\" ]; then sudo rm -f \"/usr/local/bin/\$b\"; fi; done; " +
                "if (command -v tsc >/dev/null 2>&1 && timeout 15 tsc --version >/dev/null 2>&1); then echo '[AnLix] ✗ typescript still present after uninstall'; exit 1; else echo '[AnLix] ✓ typescript uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "openjdk-21",
            name = "OpenJDK 21 Java (LTS)",
            category = PackageCategory.RUNTIMES,
            version = "Java 21",
            description = "Open-source implementation of the Java Platform, Standard Edition (JDK 21 LTS).",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y openjdk-21-jdk || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y openjdk-21-jdk)",
            checkInstalledCommand = "(for j in /usr/lib/jvm/java-21-openjdk-*/bin/javac; do [ -x \"\$j\" ] && exit 0; done; exit 1)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "openjdk-17",
            name = "OpenJDK 17 Java (LTS)",
            category = PackageCategory.RUNTIMES,
            version = "Java 17",
            description = "Long Term Support (LTS) Java development environment and virtual machine.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y openjdk-17-jdk || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y openjdk-17-jdk)",
            checkInstalledCommand = "(for j in /usr/lib/jvm/java-17-openjdk-*/bin/javac; do [ -x \"\$j\" ] && exit 0; done; exit 1)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "openjdk-11",
            name = "OpenJDK 11 Java (LTS)",
            category = PackageCategory.RUNTIMES,
            version = "Java 11",
            description = "Legacy LTS release of the Java SE Platform for enterprise compatibility.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y openjdk-11-jdk || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y openjdk-11-jdk)",
            checkInstalledCommand = "(for j in /usr/lib/jvm/java-11-openjdk-*/bin/javac; do [ -x \"\$j\" ] && exit 0; done; exit 1)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "rust",
            name = "Rust Compiler & Cargo",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Language empowering everyone to build reliable and efficient software without garbage collector.",
            installCommand = "((which curl >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends curl ca-certificates) && (curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y)) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y rustc cargo)",
            checkInstalledCommand = "which rustc || [ -x /root/.cargo/bin/rustc ] || [ -x /home/ubuntu/.cargo/bin/rustc ]",
            launchUrl = null
        ),
        LinuxPackage(
            id = "cargo",
            name = "Cargo Package Manager",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "The official Rust package manager for downloading dependencies and building crates.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y cargo || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y cargo)) || ((which curl >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends curl ca-certificates) && (curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y))",
            checkInstalledCommand = "which cargo || [ -x /root/.cargo/bin/cargo ] || [ -x /home/ubuntu/.cargo/bin/cargo ]",
            launchUrl = null
        ),
        LinuxPackage(
            id = "golang",
            name = "Go Programming Language",
            category = PackageCategory.RUNTIMES,
            version = "1.22+",
            description = "Open-source programming language that makes it easy to build simple, fast, and reliable software.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y golang-go || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y golang-go)",
            checkInstalledCommand = "which go",
            launchUrl = null
        ),
        LinuxPackage(
            id = "gcc",
            name = "GCC GNU C Compiler",
            category = PackageCategory.RUNTIMES,
            version = "13+",
            description = "The GNU Compiler Collection - C language compiler for generating optimized native binaries.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y gcc || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y gcc)",
            checkInstalledCommand = "which gcc",
            launchUrl = null
        ),
        LinuxPackage(
            id = "gplusplus",
            name = "G++ GNU C++ Compiler",
            category = PackageCategory.RUNTIMES,
            version = "13+",
            description = "The GNU Compiler Collection - modern C++ compiler with full standard library support.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y g++ || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y g++)",
            checkInstalledCommand = "which g++",
            launchUrl = null
        ),
        LinuxPackage(
            id = "clang",
            name = "Clang C/C++ Frontend",
            category = PackageCategory.RUNTIMES,
            version = "LLVM",
            description = "C language family frontend for LLVM offering high performance and clean compiler diagnostics.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y clang || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y clang)",
            checkInstalledCommand = "which clang",
            launchUrl = null
        ),
        LinuxPackage(
            id = "llvm",
            name = "LLVM Infrastructure",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Collection of modular and reusable compiler and toolchain technologies.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y llvm || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y llvm)",
            checkInstalledCommand = "which llvm-config",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ruby",
            name = "Ruby Language",
            category = PackageCategory.RUNTIMES,
            version = "3.x",
            description = "Dynamic, open source programming language with a focus on simplicity and productivity.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ruby-full || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ruby-full)",
            checkInstalledCommand = "which ruby",
            launchUrl = null
        ),
        LinuxPackage(
            id = "gem",
            name = "RubyGems Package Manager",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Standard package manager for Ruby libraries and command-line programs.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ruby-rubygems || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ruby-rubygems)",
            checkInstalledCommand = "which gem",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing RubyGems...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y ruby-rubygems 2>&1 || ANLIX_PURGE_RC=$?; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' ruby-rubygems 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which gem) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] gem uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "php-cli",
            name = "PHP 8 Command Line",
            category = PackageCategory.RUNTIMES,
            version = "8.x",
            description = "General-purpose scripting language especially suited to web development and CLI scripts.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y php-cli php-curl php-json php-mbstring || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y php-cli php-curl php-json php-mbstring)",
            checkInstalledCommand = "which php",
            launchUrl = null
        ),
        LinuxPackage(
            id = "composer",
            name = "PHP Composer",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Dependency Manager for PHP projects and libraries.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y composer || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y composer)",
            checkInstalledCommand = "which composer",
            launchUrl = null
        ),
        LinuxPackage(
            id = "perl",
            name = "Perl Programming Language",
            category = PackageCategory.RUNTIMES,
            version = "5.x",
            description = "Highly capable, feature-rich programming language with over 30 years of development.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y perl || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y perl)",
            checkInstalledCommand = "which perl",
            launchUrl = null
        ),
        LinuxPackage(
            id = "lua",
            name = "Lua Scripting Language",
            category = PackageCategory.RUNTIMES,
            version = "5.4",
            description = "Powerful, efficient, lightweight, embeddable scripting language.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y lua5.4 || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y lua5.4)",
            checkInstalledCommand = "which lua5.4 || which lua",
            launchUrl = null
        ),
        LinuxPackage(
            id = "luarocks",
            name = "LuaRocks Package Manager",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "The package manager for Lua modules and libraries.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y luarocks || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y luarocks)",
            checkInstalledCommand = "which luarocks",
            launchUrl = null
        ),
        LinuxPackage(
            id = "luajit",
            name = "LuaJIT Just-In-Time",
            category = PackageCategory.RUNTIMES,
            version = "2.1+",
            description = "High-performance Just-In-Time Compiler for the Lua programming language.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y luajit || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y luajit)",
            checkInstalledCommand = "which luajit",
            launchUrl = null
        ),
        LinuxPackage(
            id = "r-base",
            name = "GNU R Statistical Language",
            category = PackageCategory.RUNTIMES,
            version = "4.x",
            description = "System for statistical computation and graphics widely used in data analysis.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y r-base || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y r-base)",
            checkInstalledCommand = "which R",
            launchUrl = null
        ),
        LinuxPackage(
            id = "julia",
            name = "Julia Scientific Language",
            category = PackageCategory.RUNTIMES,
            version = "1.x",
            description = "High-level, high-performance dynamic programming language for technical computing.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y julia 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl tar && curl -fsSL https://julialang-s3.julialang.org/bin/linux/aarch64/1.13/julia-1.13.5-linux-aarch64.tar.gz -o /tmp/julia.tar.gz && sudo tar -C /usr/local -xzf /tmp/julia.tar.gz --strip-components=1 && rm -f /tmp/julia.tar.gz)",
            checkInstalledCommand = "which julia",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Julia...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y julia 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -rf /usr/local/bin/julia /usr/local/lib/julia /usr/local/share/julia 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' julia 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which julia) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] julia uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "erlang",
            name = "Erlang OTP",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Programming language used to build massively scalable soft real-time systems.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y erlang || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y erlang)",
            checkInstalledCommand = "which erl",
            launchUrl = null
        ),
        LinuxPackage(
            id = "elixir",
            name = "Elixir Language",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Dynamic, functional language designed for building scalable and maintainable applications.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y elixir || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y elixir)",
            checkInstalledCommand = "which elixir",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ghc",
            name = "GHC Haskell Compiler",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "The Glasgow Haskell Compiler - state-of-the-art open source compiler for Haskell.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ghc || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ghc)",
            checkInstalledCommand = "which ghc",
            launchUrl = null
        ),
        LinuxPackage(
            id = "cabal",
            name = "Cabal Haskell Build Tool",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "System for building and packaging Haskell libraries and programs.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y cabal-install || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y cabal-install)",
            checkInstalledCommand = "which cabal",
            launchUrl = null
        ),
        LinuxPackage(
            id = "scala",
            name = "Scala Language",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Combines object-oriented and functional programming in one concise, high-level language.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y scala || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y scala)",
            checkInstalledCommand = "which scala",
            launchUrl = null
        ),
        LinuxPackage(
            id = "kotlin-comp",
            name = "Kotlin Native Compiler",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Modern multiplatform language by JetBrains that makes developers happier.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y kotlin || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y kotlin)",
            checkInstalledCommand = "which kotlinc",
            launchUrl = null
        ),
        LinuxPackage(
            id = "groovy",
            name = "Apache Groovy",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Powerful, optionally typed and dynamic language for the Java platform.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y groovy || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y groovy)",
            checkInstalledCommand = "which groovy",
            launchUrl = null
        ),
        LinuxPackage(
            id = "clojure",
            name = "Clojure Lisp on JVM",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Dynamic, general-purpose programming language combining functional programming with JVM.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y clojure || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y clojure)",
            checkInstalledCommand = "which clojure",
            launchUrl = null
        ),
        LinuxPackage(
            id = "swi-prolog",
            name = "SWI-Prolog",
            category = PackageCategory.RUNTIMES,
            version = "Latest",
            description = "Comprehensive Prolog environment for artificial intelligence and symbolic reasoning.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y swi-prolog || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y swi-prolog)",
            checkInstalledCommand = "which swipl",
            launchUrl = null
        ),
        LinuxPackage(
            id = "tcl",
            name = "Tcl (Tool Command Language)",
            category = PackageCategory.RUNTIMES,
            version = "8.6",
            description = "Very powerful yet easy to learn dynamic programming language.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y tcl || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y tcl)",
            checkInstalledCommand = "which tclsh",
            launchUrl = null
        ),
        LinuxPackage(
            id = "nasm",
            name = "NASM Netwide Assembler",
            category = PackageCategory.RUNTIMES,
            version = "2.16+",
            description = "An 80x86 and x86-64 assembler designed for portability and modularity.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y nasm || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y nasm)",
            checkInstalledCommand = "which nasm",
            launchUrl = null
        ),
        LinuxPackage(
            id = "yasm",
            name = "Yasm Modular Assembler",
            category = PackageCategory.RUNTIMES,
            version = "1.3+",
            description = "Complete rewrite of the NASM assembler under the 'new' BSD License.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y yasm || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y yasm)",
            checkInstalledCommand = "which yasm",
            launchUrl = null
        ),
        LinuxPackage(
            id = "dart",
            name = "Dart SDK",
            category = PackageCategory.RUNTIMES,
            version = "3.x",
            description = "Client-optimized language for fast apps on any platform by Google.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y dart 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl unzip && curl -fsSL https://storage.googleapis.com/dart-archive/channels/stable/release/latest/sdk/dartsdk-linux-arm64-release.zip -o /tmp/dart.zip && sudo unzip -q -o /tmp/dart.zip -d /opt/ && sudo ln -sf /opt/dart-sdk/bin/dart /usr/local/bin/dart && rm -f /tmp/dart.zip)",
            checkInstalledCommand = "which dart",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Dart SDK...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y dart 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -rf /opt/dart-sdk /usr/local/bin/dart 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' dart 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which dart) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] dart uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "zig",
            name = "Zig Programming Language",
            category = PackageCategory.RUNTIMES,
            version = "0.12+",
            description = "General-purpose programming language and toolchain for maintaining robust, optimal software.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y zig 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl xz-utils && curl -fsSL https://ziglang.org/download/0.17.1/zig-aarch64-linux-0.17.1.tar.xz -o /tmp/zig.tar.xz && sudo tar -C /opt -xf /tmp/zig.tar.xz && sudo ln -sf /opt/zig-aarch64-linux-0.17.1/zig /usr/local/bin/zig && rm -f /tmp/zig.tar.xz)",
            checkInstalledCommand = "which zig",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Zig...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y zig 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -rf /opt/zig-* /usr/local/bin/zig 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' zig 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which zig) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] zig uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "fortran",
            name = "GFortran Compiler",
            category = PackageCategory.RUNTIMES,
            version = "GNU 13+",
            description = "The GNU Fortran 95/2003/2008 compiler for scientific and numerical calculation.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y gfortran || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y gfortran)",
            checkInstalledCommand = "which gfortran",
            launchUrl = null
        ),
        LinuxPackage(
            id = "bison",
            name = "GNU Bison Parser Generator",
            category = PackageCategory.RUNTIMES,
            version = "3.8+",
            description = "General-purpose parser generator that converts an annotated context-free grammar.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y bison || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y bison)",
            checkInstalledCommand = "which bison",
            launchUrl = null
        ),
        LinuxPackage(
            id = "flex",
            name = "Flex Fast Lexical Analyzer",
            category = PackageCategory.RUNTIMES,
            version = "2.6+",
            description = "Tool for generating programs that perform pattern-matching on text.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y flex || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y flex)",
            checkInstalledCommand = "which flex",
            launchUrl = null
        ),
        LinuxPackage(
            id = "gperf",
            name = "GNU Gperf Perfect Hash",
            category = PackageCategory.RUNTIMES,
            version = "3.1+",
            description = "Perfect hash function generator from a key set.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y gperf || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y gperf)",
            checkInstalledCommand = "which gperf",
            launchUrl = null
        )
        )
    }

    val desktopPackages: List<LinuxPackage> by lazy {
        listOf(
            LinuxPackage(
                id = "xfce4-desktop",
                name = "XFCE4 Desktop & TigerVNC",
                category = PackageCategory.DESKTOP_APPS,
                version = "4.18",
                description = "Complete lightweight graphical Linux Desktop Environment with TigerVNC standalone server, window manager, and terminal. Optional download — install it to unlock Desktop Mode in the main menu.",
                installCommand = "export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 update && sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends xfce4 xfce4-terminal tigervnc-standalone-server tigervnc-common tigervnc-tools dbus-x11 2>&1 && (command -v startxfce4 || test -x /usr/bin/startxfce4) && echo '[AnLix] [100%] Desktop Mode installed successfully!'",
                checkInstalledCommand = "command -v startxfce4 && (command -v vncserver || command -v tigervncserver)",
                uninstallCommand = "echo '[AnLix] [ 20%] Stopping active desktop sessions...'; desktop-stop 2>/dev/null || true; vncserver -kill :1 2>/dev/null || true; pkill -9 -f xfce4 2>/dev/null || true; pkill -9 -f Xvnc 2>/dev/null || true; pkill -9 -f xfwm4 2>/dev/null || true; pkill -9 -f dbus-daemon 2>/dev/null || true; echo '[AnLix] [ 40%] Purging XFCE4 and TigerVNC packages...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y xfce4 xfce4-terminal tigervnc-standalone-server tigervnc-common dbus-x11 2>&1 || ANLIX_PURGE_RC=$?; sudo apt-get -o DPkg::Lock::Timeout=60 clean 2>/dev/null || true; echo '[AnLix] [ 90%] Cleaning desktop caches and configurations...'; rm -rf /tmp/.X11-unix /tmp/.X*-lock 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' xfce4 xfce4-terminal tigervnc-standalone-server tigervnc-common dbus-x11 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (command -v startxfce4 && (command -v vncserver || command -v tigervncserver)) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] xfce4-desktop uninstalled'; exit 0; fi"
            ),
            LinuxPackage(
                id = "firefox-gui",
                name = "Firefox Web Browser (GUI)",
                category = PackageCategory.DESKTOP_APPS,
                version = "Latest (Native DEB / Portable)",
                description = "Fast, open-source graphical web browser with tabs, extensions, and hardware rendering for the desktop environment.",
                installCommand = "echo '[AnLix] [ 10%] Preparing native Firefox installation...'; export DEBIAN_FRONTEND=noninteractive; sudo rm -f /etc/apt/sources.list.d/mozilla*.list /etc/apt/keyrings/packages.mozilla.org* /etc/apt/preferences.d/mozilla 2>/dev/null || true; if [ -f /usr/bin/firefox ] && [ ! -x /usr/lib/firefox/firefox ] && [ ! -x /opt/firefox/firefox ]; then sudo apt-get -o DPkg::Lock::Timeout=60 purge -y firefox 2>/dev/null || true; fi; sudo apt-get -o DPkg::Lock::Timeout=60 update 2>&1 && sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends ca-certificates wget curl gpg gnupg 2>&1 && sudo install -d -m 0755 /etc/apt/keyrings /etc/apt/preferences.d 2>/dev/null || true; echo '[AnLix] [ 25%] Configuring Mozilla Team PPA (ARM64 & x86_64)...' && (wget -q \"https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x0ab215679c571d1c8325275b9bdb3d89ce49ec21\" -O- 2>/dev/null | sudo gpg --dearmor --yes -o /etc/apt/keyrings/mozillateam.gpg 2>/dev/null || curl -fsSL \"https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x0ab215679c571d1c8325275b9bdb3d89ce49ec21\" 2>/dev/null | sudo gpg --dearmor --yes -o /etc/apt/keyrings/mozillateam.gpg 2>/dev/null || true) && echo 'deb [signed-by=/etc/apt/keyrings/mozillateam.gpg] https://ppa.launchpadcontent.net/mozillateam/ppa/ubuntu noble main' | sudo tee /etc/apt/sources.list.d/mozillateam.list >/dev/null && printf 'Package: *\\nPin: release o=LP-PPA-mozillateam\\nPin-Priority: 1001\\n\\nPackage: firefox*\\nPin: release o=Ubuntu\\nPin-Priority: -1\\n' | sudo tee /etc/apt/preferences.d/mozillateam-ppa >/dev/null && echo '[AnLix] [ 50%] Updating package lists for Mozilla Team PPA...' && (sudo apt-get -o DPkg::Lock::Timeout=60 update 2>&1 || true) && echo '[AnLix] [ 70%] Installing native Firefox browser...' && (sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends firefox 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends firefox-esr 2>&1 || true); if [ -x /usr/lib/firefox/firefox ] || [ -x /usr/bin/firefox-esr ] || ([ -x /usr/bin/firefox ] && [ \"\$(readlink -f /usr/bin/firefox 2>/dev/null)\" != \"/usr/local/bin/firefox\" ] && ! grep -qs 'snap' /usr/bin/firefox 2>/dev/null); then echo '[AnLix] [ 90%] Configuring desktop launcher and browser alternatives...'; sudo update-alternatives --set x-www-browser /usr/bin/firefox 2>/dev/null || true; else echo '[AnLix] [ 75%] Fetching official Mozilla Linux portable bundle...'; ARCH=\$(uname -m); if [ \"\$ARCH\" = \"aarch64\" ] || [ \"\$ARCH\" = \"arm64\" ]; then BUNDLE_URL=\"https://download.mozilla.org/?product=firefox-latest&os=linux64-aarch64&lang=en-US\"; else BUNDLE_URL=\"https://download.mozilla.org/?product=firefox-latest&os=linux64&lang=en-US\"; fi; (wget -q --show-progress \"\$BUNDLE_URL\" -O /tmp/firefox.tar.bz2 2>&1 || curl -L \"\$BUNDLE_URL\" -o /tmp/firefox.tar.bz2 2>&1) && sudo mkdir -p /opt && sudo tar -xjf /tmp/firefox.tar.bz2 -C /opt/ 2>&1 && sudo ln -sf /opt/firefox/firefox /usr/bin/firefox && rm -f /tmp/firefox.tar.bz2; fi; (test -x /usr/lib/firefox/firefox || test -x /opt/firefox/firefox || test -x /usr/bin/firefox-esr || ([ -x /usr/bin/firefox ] && [ \"\$(readlink -f /usr/bin/firefox 2>/dev/null)\" != \"/usr/local/bin/firefox\" ] && ! grep -qs 'snap' /usr/bin/firefox 2>/dev/null)) && echo '[AnLix] [100%] Firefox installed successfully!'",
                checkInstalledCommand = "test -x /usr/lib/firefox/firefox || test -x /opt/firefox/firefox || test -x /usr/bin/firefox-esr || ([ -x /usr/bin/firefox ] && [ \"\$(readlink -f /usr/bin/firefox 2>/dev/null)\" != \"/usr/local/bin/firefox\" ] && ! grep -qs 'snap' /usr/bin/firefox 2>/dev/null)",
                uninstallCommand = "echo '[AnLix] [ 20%] Purging native Firefox...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y firefox firefox-esr 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -rf /opt/firefox /usr/local/bin/firefox /etc/apt/preferences.d/mozillateam* /etc/apt/preferences.d/mozilla* /etc/apt/sources.list.d/mozillateam*.list /etc/apt/sources.list.d/mozilla*.list /etc/apt/keyrings/mozillateam* /etc/apt/keyrings/packages.mozilla.org* /usr/share/applications/firefox.desktop 2>/dev/null || true; sudo apt-get -o DPkg::Lock::Timeout=60 clean 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' firefox firefox-esr 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (test -x /usr/lib/firefox/firefox || test -x /opt/firefox/firefox || test -x /usr/bin/firefox-esr || ([ -x /usr/bin/firefox ] && [ \"\$(readlink -f /usr/bin/firefox 2>/dev/null)\" != \"/usr/local/bin/firefox\" ] && ! grep -qs 'snap' /usr/bin/firefox 2>/dev/null)) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] firefox-gui uninstalled'; exit 0; fi"
            ),
            LinuxPackage(
                id = "vscode-gui",
                name = "Visual Studio Code (GUI)",
                category = PackageCategory.DESKTOP_APPS,
                version = "Latest (Official DEB)",
                description = "Microsoft's full graphical code editor with extension marketplace, IntelliSense, Git integration, and multi-language debugging for the desktop environment.",
                installCommand = "echo '[AnLix] [ 10%] Preparing Microsoft Visual Studio Code repository...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 update 2>&1 && sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends wget curl gpg ca-certificates apt-transport-https 2>&1 && sudo install -d -m 0755 /etc/apt/keyrings 2>/dev/null || true; echo '[AnLix] [ 25%] Importing Microsoft GPG signing key...'; (wget -qO- https://packages.microsoft.com/keys/microsoft.asc 2>/dev/null | sudo gpg --dearmor --yes -o /etc/apt/keyrings/packages.microsoft.gpg 2>/dev/null || curl -fsSL https://packages.microsoft.com/keys/microsoft.asc 2>/dev/null | sudo gpg --dearmor --yes -o /etc/apt/keyrings/packages.microsoft.gpg 2>/dev/null || true); echo 'deb [arch=amd64,arm64,armhf signed-by=/etc/apt/keyrings/packages.microsoft.gpg] https://packages.microsoft.com/repos/code stable main' | sudo tee /etc/apt/sources.list.d/vscode.list >/dev/null; echo '[AnLix] [ 40%] Updating package index for VS Code...'; (sudo apt-get -o DPkg::Lock::Timeout=60 update 2>&1 || true); echo '[AnLix] [ 60%] Installing Visual Studio Code (GUI)...'; (sudo apt-get -o DPkg::Lock::Timeout=120 install -y --no-install-recommends code 2>&1 || true); if [ ! -f /usr/share/code/code ] && [ ! -x /usr/bin/code ]; then echo '[AnLix] [ 70%] Fetching direct Microsoft VS Code DEB package...'; ARCH=\$(uname -m); if [ \"\$ARCH\" = \"aarch64\" ] || [ \"\$ARCH\" = \"arm64\" ]; then DEB_URL=\"https://update.code.visualstudio.com/latest/linux-deb-arm64/stable\"; elif [ \"\$ARCH\" = \"x86_64\" ] || [ \"\$ARCH\" = \"amd64\" ]; then DEB_URL=\"https://update.code.visualstudio.com/latest/linux-deb-x64/stable\"; else DEB_URL=\"https://update.code.visualstudio.com/latest/linux-deb-armhf/stable\"; fi; (wget -q --show-progress \"\$DEB_URL\" -O /tmp/code.deb 2>&1 || curl -L \"\$DEB_URL\" -o /tmp/code.deb 2>&1) && (sudo dpkg -i /tmp/code.deb 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -f -y 2>&1) && rm -f /tmp/code.deb; fi; echo '[AnLix] [ 85%] Configuring PRoot compatibility wrapper & desktop integration...'; sudo bash -c 'cat << \"CODE_EOF\" > /usr/local/bin/code\n#!/bin/bash\nexport DISPLAY=\"\${DISPLAY:-:1}\"\nexport LIBGL_ALWAYS_SOFTWARE=1\nexport NO_AT_BRIDGE=1\nexport DONT_PROMPT_WSL_INSTALL=1\n\nREAL_CODE=\"/usr/share/code/code\"\n[ ! -x \"\$REAL_CODE\" ] && REAL_CODE=\"/usr/bin/code\"\n[ ! -x \"\$REAL_CODE\" ] && { echo 'VS Code binary not found.' >&2; exit 1; }\n\nEXTRA_FLAGS=(\"--no-sandbox\" \"--disable-gpu\" \"--disable-dev-shm-usage\")\n\nif [ \"\$(id -u)\" = \"0\" ]; then\n    mkdir -p /root/.config/Code /root/.vscode 2>/dev/null || true\n    EXTRA_FLAGS+=(\"--user-data-dir=/root/.config/Code\")\n    exec \"\$REAL_CODE\" \"\${EXTRA_FLAGS[@]}\" \"\$@\"\nelse\n    mkdir -p \"\$HOME/.config/Code\" \"\$HOME/.vscode\" 2>/dev/null || true\n    exec \"\$REAL_CODE\" \"\${EXTRA_FLAGS[@]}\" \"\$@\"\nfi\nCODE_EOF'; sudo chmod +x /usr/local/bin/code 2>/dev/null || true; if [ -f /usr/share/applications/code.desktop ]; then sudo sed -i 's|^Exec=/usr/share/code/code.*|Exec=/usr/local/bin/code %F|g' /usr/share/applications/code.desktop 2>/dev/null || true; sudo sed -i 's|^Exec=/usr/bin/code.*|Exec=/usr/local/bin/code %F|g' /usr/share/applications/code.desktop 2>/dev/null || true; fi; if [ -f /usr/share/applications/code-url-handler.desktop ]; then sudo sed -i 's|^Exec=/usr/share/code/code.*|Exec=/usr/local/bin/code %F|g' /usr/share/applications/code-url-handler.desktop 2>/dev/null || true; sudo sed -i 's|^Exec=/usr/bin/code.*|Exec=/usr/local/bin/code %F|g' /usr/share/applications/code-url-handler.desktop 2>/dev/null || true; fi; (test -x /usr/share/code/code && test -x /usr/share/code/bin/code) && echo '[AnLix] [100%] Visual Studio Code installed successfully!'",
                checkInstalledCommand = "test -x /usr/share/code/code && test -x /usr/share/code/bin/code",
                uninstallCommand = "echo '[AnLix] [ 20%] Purging Visual Studio Code...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y code 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/code /etc/apt/sources.list.d/vscode.list /etc/apt/keyrings/packages.microsoft.gpg /usr/share/applications/code*.desktop /tmp/code.deb 2>/dev/null || true; sudo apt-get -o DPkg::Lock::Timeout=60 clean 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' code 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (test -x /usr/share/code/code && test -x /usr/share/code/bin/code) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] vscode-gui uninstalled'; exit 0; fi"
            ),
            LinuxPackage(
                id = "webapp-manager",
                name = "WebApp Manager (Web to Desktop App)",
                category = PackageCategory.DESKTOP_APPS,
                version = "1.4.10",
                description = "Convert any website or web application into a standalone desktop application with its own launcher icon, isolated profile, and window.",
                installCommand = "echo '[AnLix] [ 20%] Preparing dependencies for WebApp Manager...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 update && sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends wget python3 python3-gi gir1.2-gtk-3.0 gir1.2-xapp-1.0 python3-bs4 python3-configobj python3-pil python3-setproctitle python3-tldextract xapps-common 2>&1 && echo '[AnLix] [ 50%] Downloading WebApp Manager v1.4.10...' && wget -q \"https://mirrors.edge.kernel.org/linuxmint-packages/pool/main/w/webapp-manager/webapp-manager_1.4.10_all.deb\" -O /tmp/webapp-manager.deb && echo '[AnLix] [ 75%] Installing WebApp Manager deb package...' && (sudo dpkg -i /tmp/webapp-manager.deb 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -f -y 2>&1) && rm -f /tmp/webapp-manager.deb && test -x /usr/bin/webapp-manager && echo '[AnLix] [100%] WebApp Manager installed successfully!'",
                checkInstalledCommand = "test -x /usr/bin/webapp-manager",
                uninstallCommand = "echo '[AnLix] [ 20%] Purging WebApp Manager...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y webapp-manager 2>&1 || ANLIX_PURGE_RC=$?; rm -f /tmp/webapp-manager.deb 2>/dev/null || true; sudo apt-get -o DPkg::Lock::Timeout=60 clean 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' webapp-manager 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (test -x /usr/bin/webapp-manager) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] webapp-manager uninstalled'; exit 0; fi"
            ),
            LinuxPackage(
                id = "libreoffice-suite",
                name = "LibreOffice Productivity Suite",
                category = PackageCategory.DESKTOP_APPS,
                version = "Latest",
                description = "Full-featured graphical office suite with Writer (word processor), Calc (spreadsheets), and Impress (presentations) for documents and office work.",
                installCommand = "echo '[AnLix] [ 20%] Installing LibreOffice Suite (Writer, Calc, Impress)...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 update && sudo apt-get -o DPkg::Lock::Timeout=60 install -y libreoffice-writer libreoffice-calc libreoffice-impress libreoffice-common libreoffice-gtk3 libreoffice-style-colibre fonts-dejavu-core 2>&1 && sudo mkdir -p /prod 2>/dev/null || true; sudo touch /prod/version 2>/dev/null || true; if [ -f /usr/lib/libreoffice/program/soffice.bin ]; then (if [ -f /usr/lib/libreoffice/program/oosplash ] && [ ! -f /usr/lib/libreoffice/program/oosplash.orig ]; then sudo mv /usr/lib/libreoffice/program/oosplash /usr/lib/libreoffice/program/oosplash.orig 2>/dev/null || true; fi; sudo bash -c 'cat << \"LO_EOF\" > /usr/lib/libreoffice/program/oosplash\n#!/bin/bash\nDIR=\"\$(dirname \"\$0\")\"\nmkdir -p /prod 2>/dev/null || true\n[ ! -f /prod/version ] && touch /prod/version 2>/dev/null || true\nrm -f /tmp/OSL_PIPE_* /tmp/.osl_* 2>/dev/null || true\nif [ -z \"\$SAL_USE_VCLPLUGIN\" ]; then\n    if [ -f \"\$DIR/libvclplug_gtk3lo.so\" ]; then\n        export SAL_USE_VCLPLUGIN=gtk3\n    else\n        export SAL_USE_VCLPLUGIN=gen\n    fi\nfi\nexec \"\$DIR/soffice.bin\" \"\$@\"\nLO_EOF'; sudo chmod +x /usr/lib/libreoffice/program/oosplash 2>/dev/null || true); fi; (test -x /usr/lib/libreoffice/program/soffice.bin && (test -x /usr/bin/libreoffice || test -x /usr/bin/soffice || test -x /usr/bin/lowriter)) && echo '[AnLix] [100%] LibreOffice installed successfully!'",
                checkInstalledCommand = "test -x /usr/lib/libreoffice/program/soffice.bin && (test -x /usr/bin/libreoffice || test -x /usr/bin/soffice || test -x /usr/bin/lowriter)",
                uninstallCommand = "echo '[AnLix] [ 20%] Purging LibreOffice Suite...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y \"libreoffice*\" 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/libreoffice /usr/local/bin/soffice /usr/local/bin/lowriter /usr/local/bin/localc /usr/local/bin/loimpress 2>/dev/null || true; sudo rm -rf /usr/lib/libreoffice 2>/dev/null || true; sudo apt-get -o DPkg::Lock::Timeout=60 clean 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' \"libreoffice*\" 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (test -x /usr/lib/libreoffice/program/soffice.bin && (test -x /usr/bin/libreoffice || test -x /usr/bin/soffice || test -x /usr/bin/lowriter)) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] libreoffice-suite uninstalled'; exit 0; fi"
            ),
            LinuxPackage(
                id = "gimp-gui",
                name = "GIMP Graphic & Image Editor",
                category = PackageCategory.DESKTOP_APPS,
                version = "Latest",
                description = "GNU Image Manipulation Program for photo editing, banner design, image composition, and creative graphic artwork.",
                installCommand = "echo '[AnLix] [ 20%] Installing GIMP Image Editor...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 update && sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends gimp 2>&1 && test -x /usr/bin/gimp && echo '[AnLix] [100%] GIMP installed successfully!'",
                checkInstalledCommand = "test -x /usr/bin/gimp",
                uninstallCommand = "echo '[AnLix] [ 20%] Purging GIMP Image Editor...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y gimp gimp-data 2>&1 || ANLIX_PURGE_RC=$?; sudo apt-get -o DPkg::Lock::Timeout=60 clean 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' gimp gimp-data 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (test -x /usr/bin/gimp) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] gimp-gui uninstalled'; exit 0; fi"
            ),
            LinuxPackage(
                id = "evince-gui",
                name = "Evince Document & PDF Viewer",
                category = PackageCategory.DESKTOP_APPS,
                version = "Latest",
                description = "Fast, lightweight document viewer supporting PDF, PostScript, and TIFF for reading bills, invoices, menus, and reports.",
                installCommand = "echo '[AnLix] [ 20%] Installing Evince Document & PDF Viewer...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 update && sudo apt-get -o DPkg::Lock::Timeout=60 install -y evince 2>&1 && test -x /usr/bin/evince && echo '[AnLix] [100%] Evince Document Viewer installed successfully!'",
                checkInstalledCommand = "test -x /usr/bin/evince",
                uninstallCommand = "echo '[AnLix] [ 20%] Purging Evince Document Viewer...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y evince evince-common 2>&1 || ANLIX_PURGE_RC=$?; sudo apt-get -o DPkg::Lock::Timeout=60 clean 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' evince evince-common 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (test -x /usr/bin/evince) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] evince-gui uninstalled'; exit 0; fi"
            ),
            LinuxPackage(
                id = "vlc-gui",
                name = "VLC Media Player (GUI)",
                category = PackageCategory.DESKTOP_APPS,
                version = "Latest",
                description = "Multi-platform media player and streaming server supporting audio playback, background video, and multimedia streams.",
                installCommand = "echo '[AnLix] [ 20%] Installing VLC Media Player & GUI dependencies...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 update && sudo apt-get -o DPkg::Lock::Timeout=60 install --reinstall -y vlc vlc-bin vlc-plugin-qt vlc-plugin-skins2 vlc-plugin-base libxcb-cursor0 libxcb-xinerama0 libqt5svg5 libqt5x11extras5 2>&1 && (if [ -f /usr/bin/vlc ] && head -c 4 /usr/bin/vlc 2>/dev/null | grep -q $'\\x7FELF'; then sudo cp -f /usr/bin/vlc /usr/bin/vlc.real 2>/dev/null || true; fi; if [ -f /usr/bin/vlc.real ]; then sudo sed -i 's/geteuid/getppid/g' /usr/bin/vlc.real 2>/dev/null || true; fi; for lib in /usr/lib/*-linux-gnu*/libvlccore*; do if [ -f \"\$lib\" ]; then sudo sed -i 's/geteuid/getppid/g' \"\$lib\" 2>/dev/null || true; fi; done; for p in /usr/lib/*-linux-gnu*/vlc; do if [ -x \"\$p/vlc-cache-gen\" ]; then sudo \"\$p/vlc-cache-gen\" \"\$p/plugins\" 2>/dev/null || true; fi; done; if [ -f /usr/share/applications/vlc.desktop ]; then sudo sed -i 's/^Exec=.*vlc.*$/Exec=\\/usr\\/bin\\/vlc %U/g' /usr/share/applications/vlc.desktop 2>/dev/null || true; fi; sudo bash -c 'cat << \"VLC_EOF\" > /usr/bin/vlc\n#!/bin/bash\nexport DISPLAY=\"\${DISPLAY:-:1}\"\nexport QT_X11_NO_MITSHM=1\nexport QT_QPA_PLATFORM=xcb\nexport LIBGL_ALWAYS_SOFTWARE=1\nexport XDG_RUNTIME_DIR=\"\${XDG_RUNTIME_DIR:-/tmp}\"\nexport NO_AT_BRIDGE=1\nunset GDK_SYNCHRONIZE\n\nREAL_VLC=\"/usr/bin/vlc.real\"\nif [ ! -f \"\$REAL_VLC\" ] || ! head -c 4 \"\$REAL_VLC\" 2>/dev/null | grep -q $\"\\x7FELF\"; then\n    REAL_VLC=\"/usr/bin/vlc\"\nfi\n\nVLC_ARGS=()\nhas_intf=0\nis_info=0\nfor arg in \"\$@\"; do\n    case \"\$arg\" in\n        -I|--intf|--extraintf) has_intf=1 ;;\n        -h|--help|--version|-v) is_info=1 ;;\n    esac\ndone\nif [ \$is_info -eq 0 ]; then\n    if [ \$has_intf -eq 0 ]; then\n        VLC_ARGS+=(\"-I\" \"qt\")\n    fi\n    VLC_ARGS+=(\"--no-dbus\" \"--avcodec-hw=none\" \"--vout=xcb_x11\")\nfi\n\nchmod 1777 /tmp/.X11-unix 2>/dev/null || true\nxhost +SI:localuser:ubuntu +SI:localuser:root >/dev/null 2>&1 || true\n\nif [ \"\$(id -u)\" = \"0\" ]; then\n    exec su - ubuntu -c \"export DISPLAY='\$DISPLAY'; export QT_X11_NO_MITSHM=1; export QT_QPA_PLATFORM=xcb; export XDG_RUNTIME_DIR=/tmp; export LIBGL_ALWAYS_SOFTWARE=1; export NO_AT_BRIDGE=1; unset GDK_SYNCHRONIZE; '\$REAL_VLC' \${VLC_ARGS[*]} \$(printf '%q ' \\\"\\$@\\\")\"\nelse\n    exec \"\$REAL_VLC\" \"\${VLC_ARGS[@]}\" \"\$@\"\nfi\nVLC_EOF'; sudo chmod +x /usr/bin/vlc 2>/dev/null || true; sudo cp -f /usr/bin/vlc /usr/local/bin/vlc 2>/dev/null || true) && (([ -x /usr/bin/vlc.real ] && head -c 4 /usr/bin/vlc.real 2>/dev/null | od -An -tx1 | grep -q '7f 45 4c 46') || ([ -x /usr/bin/vlc ] && head -c 4 /usr/bin/vlc 2>/dev/null | od -An -tx1 | grep -q '7f 45 4c 46')) && echo '[AnLix] [100%] VLC Media Player installed successfully!'",
                checkInstalledCommand = "([ -x /usr/bin/vlc.real ] && head -c 4 /usr/bin/vlc.real 2>/dev/null | od -An -tx1 | grep -q '7f 45 4c 46') || ([ -x /usr/bin/vlc ] && head -c 4 /usr/bin/vlc 2>/dev/null | od -An -tx1 | grep -q '7f 45 4c 46')",
                uninstallCommand = "echo '[AnLix] [ 20%] Purging VLC Media Player...'; export DEBIAN_FRONTEND=noninteractive; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y \"vlc*\" 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/vlc /usr/bin/vlc.real 2>/dev/null || true; sudo apt-get -o DPkg::Lock::Timeout=60 clean 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' \"vlc*\" 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (([ -x /usr/bin/vlc.real ] && head -c 4 /usr/bin/vlc.real 2>/dev/null | od -An -tx1 | grep -q '7f 45 4c 46') || ([ -x /usr/bin/vlc ] && head -c 4 /usr/bin/vlc 2>/dev/null | od -An -tx1 | grep -q '7f 45 4c 46')) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] vlc-gui uninstalled'; exit 0; fi"
            )
        )
    }

    private val devToolsPackages: List<LinuxPackage> by lazy {
        listOf(
        LinuxPackage(
            id = "antigravity-cli",
            name = "Google Anti-Gravity CLI (agy)",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Next-generation autonomous agentic AI pair programmer and CLI workspace manager by Google DeepMind.",
            installCommand = "(which curl >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends curl ca-certificates) && (curl -fsSL https://antigravity.google/cli/install.sh | bash) && export PATH=\"/home/ubuntu/.local/bin:\$PATH\"",
            checkInstalledCommand = "test -x /home/ubuntu/.local/bin/agy || test -x /usr/local/bin/agy || which agy",
            launchUrl = null
        ),
        LinuxPackage(
            id = "gemini-cli",
            name = "Google Gemini CLI",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Official command-line AI assistant powered by Google Gemini models for terminal code generation and chat.",
            // JS bundle, not a platform-binary package: no .l2s hardlink
            // risk. --ignore-scripts keeps the optional node-pty/keytar
            // native deps (no linux-arm64 prebuilds) from failing or
            // hanging the install; the bundle runs without them. Success
            // still requires actually running `gemini --version`.
            installCommand = "export PATH=\"\$HOME/.local/bin:/usr/local/bin:/usr/bin:\$PATH\"; $ENSURE_NODE_OR_FAIL && " +
                "sudo npm install -g --ignore-scripts --no-audit --no-fund @google/gemini-cli && " +
                "ANLIX_GEMINI_BIN=\"\$(command -v gemini 2>/dev/null || true)\" && " +
                "{ if [ -z \"\$ANLIX_GEMINI_BIN\" ] && [ -x \"\$(sudo npm config get prefix 2>/dev/null)/bin/gemini\" ]; then " +
                "sudo ln -sf \"\$(sudo npm config get prefix)/bin/gemini\" /usr/local/bin/gemini; ANLIX_GEMINI_BIN=/usr/local/bin/gemini; fi; } && " +
                "[ -n \"\$ANLIX_GEMINI_BIN\" ] && [ -x \"\$ANLIX_GEMINI_BIN\" ] && timeout 30 \"\$ANLIX_GEMINI_BIN\" --version",
            checkInstalledCommand = "which gemini || test -x /usr/local/bin/gemini || test -x /usr/bin/gemini || test -x /home/ubuntu/.local/bin/gemini || test -x /home/ubuntu/miniforge3/bin/gemini || test -x /root/.local/bin/gemini",
            launchUrl = null
        ),
        LinuxPackage(
            id = "google-cloud-sdk",
            name = "Google Cloud Code / SDK (gcloud)",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Official CLI for Google Cloud services, Cloud Code integrations, and compute clusters.",
            installCommand = "which gcloud >/dev/null 2>&1 || ((sudo apt-get -o DPkg::Lock::Timeout=60 install -y apt-transport-https ca-certificates gnupg curl || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y apt-transport-https ca-certificates gnupg curl)) && sudo mkdir -p /usr/share/keyrings && (curl -fsSL https://packages.cloud.google.com/apt/doc/apt-key.gpg | sudo gpg --dearmor --yes -o /usr/share/keyrings/cloud.google.gpg) && echo \"deb [signed-by=/usr/share/keyrings/cloud.google.gpg] https://packages.cloud.google.com/apt cloud-sdk main\" | sudo tee /etc/apt/sources.list.d/google-cloud-sdk.list && (sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y google-cloud-cli) || (curl -fsSL https://sdk.cloud.google.com | bash --disable-prompts --install-dir=/home/ubuntu && sudo ln -sf /home/ubuntu/google-cloud-sdk/bin/gcloud /usr/local/bin/gcloud)",
            checkInstalledCommand = "which gcloud || test -x /usr/local/bin/gcloud || test -x /usr/bin/gcloud || test -x /home/ubuntu/google-cloud-sdk/bin/gcloud",
            launchUrl = null
        ),
        LinuxPackage(
            id = "claude-code",
            name = "Claude Code CLI (Anthropic)",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Agentic terminal coding tool by Anthropic that deeply understands your codebase and performs complex refactoring. Installs the real ARM64 native binary (not a PRoot hardlink symlink) and verifies it with claude --version.",
            installCommand = npmNativeBinaryInstallCommand(
                binName = "claude",
                mainPackage = "@anthropic-ai/claude-code",
                platformPackage = "@anthropic-ai/claude-code-linux-arm64",
                mainBinaryRel = "bin/claude.exe",
                platformBinaryRel = "claude",
                userPrefix = true
            ),
            // A dangling .l2s symlink passes existence probes in some
            // paths but cannot run; only a real --version counts.
            checkInstalledCommand = "([ -x /home/ubuntu/.local/bin/claude ] && timeout 15 /home/ubuntu/.local/bin/claude --version >/dev/null 2>&1) || " +
                "([ -x /usr/local/bin/claude ] && timeout 15 /usr/local/bin/claude --version >/dev/null 2>&1)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "aider-chat",
            name = "Aider AI Pair Programmer",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Top-rated AI coding agent that pair-programs with you in terminal, edits files, and creates clean git commits.",
            installCommand = "export PATH=\"/home/ubuntu/miniforge3/bin:\$HOME/.local/bin:\$PATH\" && (pip install --break-system-packages aider-chat || pip install --break-system-packages --ignore-installed aider-chat || ([ -x /home/ubuntu/miniforge3/bin/pip ] && /home/ubuntu/miniforge3/bin/pip install aider-chat) || pip3 install --break-system-packages aider-chat)",
            checkInstalledCommand = "which aider || test -x /home/ubuntu/.local/bin/aider || test -x /home/ubuntu/miniforge3/bin/aider || test -x /root/.local/bin/aider",
            launchUrl = null
        ),
        LinuxPackage(
            id = "opencode",
            name = "OpenCode AI Coding Agent",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Open-source AI coding agent for the terminal (opencode-ai). Not Open Interpreter: installs the real ARM64 opencode binary (not a PRoot hardlink symlink) and verifies it with opencode --version.",
            installCommand = npmNativeBinaryInstallCommand(
                binName = "opencode",
                mainPackage = "opencode-ai",
                platformPackage = "opencode-linux-arm64",
                mainBinaryRel = "bin/opencode.exe",
                platformBinaryRel = "bin/opencode",
                userPrefix = true,
                staleInterpreterLink = true
            ),
            // Existence is not enough: a dangling .l2s symlink cannot run,
            // and the old wrong entry pointed opencode at the interpreter
            // (which would happily answer --version as the wrong tool).
            checkInstalledCommand = "([ -x /home/ubuntu/.local/bin/opencode ] && ! test /home/ubuntu/.local/bin/opencode -ef /usr/local/bin/interpreter && timeout 15 /home/ubuntu/.local/bin/opencode --version >/dev/null 2>&1) || " +
                "([ -x /usr/local/bin/opencode ] && ! test /usr/local/bin/opencode -ef /usr/local/bin/interpreter && timeout 15 /usr/local/bin/opencode --version >/dev/null 2>&1)",
            launchUrl = null,
            uninstallCommand = "export npm_config_prefix=\$HOME/.local; npm uninstall -g opencode-ai opencode-linux-arm64 2>/dev/null || true; " +
                "if [ -L /usr/local/bin/opencode ] && { [ \"\$(readlink /usr/local/bin/opencode)\" = \"\$HOME/.local/bin/opencode\" ] || [ \"\$(readlink /usr/local/bin/opencode)\" = \"interpreter\" ] || [ \"\$(readlink /usr/local/bin/opencode)\" = \"/usr/local/bin/interpreter\" ] || test /usr/local/bin/opencode -ef /usr/local/bin/interpreter; }; then sudo rm -f /usr/local/bin/opencode; fi; " +
                "if [ -L \$HOME/.local/bin/opencode ]; then rm -f \$HOME/.local/bin/opencode; fi; " +
                "if ([ -x /home/ubuntu/.local/bin/opencode ] && timeout 15 /home/ubuntu/.local/bin/opencode --version >/dev/null 2>&1) || ([ -x /usr/local/bin/opencode ] && ! test /usr/local/bin/opencode -ef /usr/local/bin/interpreter && timeout 15 /usr/local/bin/opencode --version >/dev/null 2>&1); then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] opencode uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "open-interpreter",
            name = "Open Interpreter",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Open-source natural language code execution agent that runs Python, Bash, and JavaScript locally.",
            installCommand = "((which gcc >/dev/null 2>&1 && python3 -c 'import psutil' >/dev/null 2>&1) || (sudo apt-get -o DPkg::Lock::Timeout=60 update || true; sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-psutil python3-dev build-essential)) && export PATH=\"/home/ubuntu/miniforge3/bin:\$HOME/.local/bin:\$PATH\" && (pip install --break-system-packages --prefer-binary open-interpreter || pip install --break-system-packages --ignore-installed --prefer-binary open-interpreter || ([ -x /home/ubuntu/miniforge3/bin/pip ] && /home/ubuntu/miniforge3/bin/pip install --prefer-binary open-interpreter)) && for d in \$HOME/.local/bin /home/ubuntu/miniforge3/bin /usr/local/bin; do if [ -x \$d/interpreter ]; then sudo ln -sf \$d/interpreter /usr/local/bin/interpreter; break; fi; done && test -x /usr/local/bin/interpreter",
            checkInstalledCommand = "which interpreter || test -x /home/ubuntu/.local/bin/interpreter || test -x /home/ubuntu/miniforge3/bin/interpreter || test -x /root/.local/bin/interpreter",
            launchUrl = null,
            uninstallCommand = "sudo rm -f /usr/local/bin/interpreter || true; ((python3 -m pip uninstall -y open-interpreter 2>/dev/null) || (/home/ubuntu/miniforge3/bin/pip uninstall -y open-interpreter 2>/dev/null) || (pip3 uninstall -y open-interpreter 2>/dev/null) || ANLIX_PURGE_RC=$?); sudo rm -rf /home/ubuntu/.local/lib/python*/site-packages/open_interpreter* /home/ubuntu/.local/lib/python*/dist-packages/open_interpreter*.egg-info /home/ubuntu/.local/lib/python*/site-packages/open_interpreter*.dist-info /home/ubuntu/miniforge3/pkgs/open-interpreter-* /root/.local/lib/python*/site-packages/open_interpreter* 2>/dev/null || true; if (which interpreter || test -x /home/ubuntu/.local/bin/interpreter || test -x /home/ubuntu/miniforge3/bin/interpreter || test -x /root/.local/bin/interpreter) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] open-interpreter uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "deepseek-harness",
            name = "DeepSeek HARNESS (dsh)",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Official DeepSeek Harness (by DeepSeek AI) – everything-is-a-plugin architecture for LLM agents; independent Python SDK for protocol-layer harnessing and verification.",
            installCommand = "export PATH=\"/home/ubuntu/miniforge3/bin:\$HOME/.local/bin:\$PATH\" && (pip install --break-system-packages --prefer-binary deepseek-harness-sdk || pip install --break-system-packages --ignore-installed --prefer-binary deepseek-harness-sdk || ([ -x /home/ubuntu/miniforge3/bin/pip ] && /home/ubuntu/miniforge3/bin/pip install --prefer-binary deepseek-harness-sdk)) && for d in \$HOME/.local/bin /home/ubuntu/miniforge3/bin /usr/local/bin; do if [ -x \$d/dsh ]; then sudo ln -sf \$d/dsh /usr/local/bin/dsh; break; fi; done && (python3 -c 'import deepseek_harness' 2>/dev/null || /home/ubuntu/miniforge3/bin/python -c 'import deepseek_harness' 2>/dev/null || test -x /usr/local/bin/dsh)",
            checkInstalledCommand = "python3 -c 'import deepseek_harness' 2>/dev/null || /home/ubuntu/miniforge3/bin/python -c 'import deepseek_harness' 2>/dev/null || test -x /usr/local/bin/dsh || test -x /home/ubuntu/.local/bin/dsh || test -x /home/ubuntu/miniforge3/bin/dsh",
            launchUrl = null,
            uninstallCommand = "sudo rm -f /usr/local/bin/dsh || true; ((python3 -m pip uninstall -y deepseek-harness deepseek-harness-sdk 2>/dev/null) || (/home/ubuntu/miniforge3/bin/pip uninstall -y deepseek-harness deepseek-harness-sdk 2>/dev/null) || (pip3 uninstall -y deepseek-harness deepseek-harness-sdk 2>/dev/null) || ANLIX_PURGE_RC=$?); sudo rm -rf /home/ubuntu/.local/lib/python*/site-packages/deepseek_harness* /home/ubuntu/.local/lib/python*/site-packages/deepseek_harness_sdk* /home/ubuntu/.local/lib/python*/dist-packages/deepseek_harness*.egg-info /home/ubuntu/miniforge3/pkgs/deepseek-harness-* /root/.local/lib/python*/site-packages/deepseek_harness* 2>/dev/null || true; if (python3 -c 'import deepseek_harness' 2>/dev/null || ([ -x /usr/local/bin/dsh ] && dsh --version 2>/dev/null) || test -x /home/ubuntu/.local/bin/dsh || test -x /home/ubuntu/miniforge3/bin/dsh) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] deepseek-harness uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "chatdev",
            name = "ChatDev Multi-Agent CLI",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Communicative agentic software development framework by OpenBMB & Tsinghua for multi-agent code generation.",
            installCommand = "export PATH=\"/home/ubuntu/miniforge3/bin:\$HOME/.local/bin:\$PATH\" && (pip install --break-system-packages chatdev || pip install --break-system-packages --ignore-installed chatdev || ([ -x /home/ubuntu/miniforge3/bin/pip ] && /home/ubuntu/miniforge3/bin/pip install chatdev) || pip3 install --break-system-packages chatdev)",
            checkInstalledCommand = "which chatdev || test -x /home/ubuntu/.local/bin/chatdev || test -x /home/ubuntu/miniforge3/bin/chatdev || python3 -c 'import chatdev'",
            launchUrl = null
        ),
        LinuxPackage(
            id = "qwen-agent",
            name = "Qwen-Agent Framework",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Alibaba Qwen LLM agent framework for tool calling, complex reasoning, and code automation in CLI.",
            installCommand = "export PATH=\"/home/ubuntu/miniforge3/bin:\$HOME/.local/bin:\$PATH\" && (pip install --break-system-packages qwen-agent || pip install --break-system-packages --ignore-installed qwen-agent || ([ -x /home/ubuntu/miniforge3/bin/pip ] && /home/ubuntu/miniforge3/bin/pip install qwen-agent) || pip3 install --break-system-packages qwen-agent)",
            checkInstalledCommand = "python3 -c 'import qwen_agent'",
            launchUrl = null
        ),
        LinuxPackage(
            id = "git",
            name = "Git Version Control",
            category = PackageCategory.DEV_TOOLS,
            version = "2.4x",
            description = "Fast, scalable, distributed revision control system with rich branching and staging.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y git || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y git)",
            checkInstalledCommand = "which git",
            launchUrl = null
        ),
        LinuxPackage(
            id = "git-lfs",
            name = "Git Large File Storage (LFS)",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Replaces large files such as audio, video and datasets with text pointers inside Git.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y git-lfs || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y git-lfs)",
            checkInstalledCommand = "which git-lfs",
            launchUrl = null
        ),
        LinuxPackage(
            id = "gh",
            name = "GitHub CLI (gh)",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Take GitHub to the command line with issues, pull requests, and repository management.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y gh || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y gh)",
            checkInstalledCommand = "which gh",
            launchUrl = null
        ),
        LinuxPackage(
            id = "build-essential",
            name = "Build Essential",
            category = PackageCategory.DEV_TOOLS,
            version = "Ubuntu Metapackage",
            description = "Meta-package including GCC, G++, Make, and libc dev headers required for compilation.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y build-essential || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y build-essential)",
            checkInstalledCommand = "dpkg-query -W -f='\${Status}' build-essential 2>/dev/null | grep -q 'install ok installed' && which make && which gcc",
            launchUrl = null
        ),
        LinuxPackage(
            id = "cmake",
            name = "CMake Build System",
            category = PackageCategory.DEV_TOOLS,
            version = "3.28+",
            description = "Cross-platform open-source meta-build system to generate native Makefiles and Ninja files.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y cmake || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y cmake)",
            checkInstalledCommand = "which cmake",
            launchUrl = null
        ),
        LinuxPackage(
            id = "make",
            name = "GNU Make",
            category = PackageCategory.DEV_TOOLS,
            version = "4.3+",
            description = "Directs compilation and generates executables from source code via Makefiles.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y make || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y make)",
            checkInstalledCommand = "which make",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ninja-build",
            name = "Ninja Build Accelerator",
            category = PackageCategory.DEV_TOOLS,
            version = "1.11+",
            description = "Small build system with a focus on speed, often used with CMake and Meson.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ninja-build || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ninja-build)",
            checkInstalledCommand = "which ninja",
            launchUrl = null
        ),
        LinuxPackage(
            id = "meson",
            name = "Meson Build System",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Open source build system meant to be both extremely fast and user friendly.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y meson || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y meson)",
            checkInstalledCommand = "which meson",
            launchUrl = null
        ),
        LinuxPackage(
            id = "autoconf",
            name = "GNU Autoconf",
            category = PackageCategory.DEV_TOOLS,
            version = "2.7x",
            description = "Extensible package of M4 macros that produce shell scripts to configure source packages.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y autoconf || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y autoconf)",
            checkInstalledCommand = "which autoconf",
            launchUrl = null
        ),
        LinuxPackage(
            id = "automake",
            name = "GNU Automake",
            category = PackageCategory.DEV_TOOLS,
            version = "1.16+",
            description = "Tool for creating GNU Standards-compliant Makefiles from template files.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y automake || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y automake)",
            checkInstalledCommand = "which automake",
            launchUrl = null
        ),
        LinuxPackage(
            id = "libtool",
            name = "GNU Libtool",
            category = PackageCategory.DEV_TOOLS,
            version = "2.4+",
            description = "Generic library support script that hides the complexity of using shared libraries.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y libtool || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y libtool)",
            checkInstalledCommand = "which libtool",
            launchUrl = null
        ),
        LinuxPackage(
            id = "pkg-config",
            name = "Pkg-Config",
            category = PackageCategory.DEV_TOOLS,
            version = "0.29+",
            description = "Helps configure compiler and linker flags for development libraries.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y pkg-config || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y pkg-config)",
            checkInstalledCommand = "which pkg-config",
            launchUrl = null
        ),
        LinuxPackage(
            id = "valgrind",
            name = "Valgrind Memory Debugger",
            category = PackageCategory.DEV_TOOLS,
            version = "3.22+",
            description = "Instrumentation framework for building dynamic analysis tools to detect memory leaks.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y valgrind || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y valgrind)",
            checkInstalledCommand = "which valgrind",
            launchUrl = null
        ),
        LinuxPackage(
            id = "cppcheck",
            name = "Cppcheck Static Analyzer",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Static analysis tool for C/C++ code that detects bugs and undefined behavior.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y cppcheck || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y cppcheck)",
            checkInstalledCommand = "which cppcheck",
            launchUrl = null
        ),
        LinuxPackage(
            id = "clang-format",
            name = "Clang Format",
            category = PackageCategory.DEV_TOOLS,
            version = "LLVM",
            description = "Tool to format C/C++/Java/JavaScript/JSON/Objective-C/Protobuf/C# code.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y clang-format || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y clang-format)",
            checkInstalledCommand = "which clang-format",
            launchUrl = null
        ),
        LinuxPackage(
            id = "clang-tidy",
            name = "Clang Tidy Linter",
            category = PackageCategory.DEV_TOOLS,
            version = "LLVM",
            description = "Clang-based C++ linter tool for detecting style violations and bugs.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y clang-tidy || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y clang-tidy)",
            checkInstalledCommand = "which clang-tidy",
            launchUrl = null
        ),
        LinuxPackage(
            id = "vim",
            name = "Vim Text Editor",
            category = PackageCategory.DEV_TOOLS,
            version = "9.x",
            description = "Vi IMproved - heavily configurable text editor built to make creating and changing text efficient.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y vim || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y vim)",
            checkInstalledCommand = "which vim",
            launchUrl = null
        ),
        LinuxPackage(
            id = "neovim",
            name = "Neovim (nvim)",
            category = PackageCategory.DEV_TOOLS,
            version = "0.9+",
            description = "Vim-fork focused on extensibility and usability with Lua configuration support.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y neovim || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y neovim)",
            checkInstalledCommand = "which nvim",
            launchUrl = null
        ),
        LinuxPackage(
            id = "emacs",
            name = "Emacs (Terminal)",
            category = PackageCategory.DEV_TOOLS,
            version = "29+",
            description = "The extensible, customizable, self-documenting real-time display editor (CLI mode).",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y emacs-nox || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y emacs-nox)",
            checkInstalledCommand = "which emacs",
            launchUrl = null
        ),
        LinuxPackage(
            id = "nano",
            name = "Nano Text Editor",
            category = PackageCategory.DEV_TOOLS,
            version = "7.x",
            description = "Small, friendly text editor inspired by Pico with syntax highlighting.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y nano || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y nano)",
            checkInstalledCommand = "which nano",
            launchUrl = null
        ),
        LinuxPackage(
            id = "micro",
            name = "Micro Terminal Editor",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Modern and intuitive terminal-based text editor with easy mouse support and keybindings.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y micro || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y micro)",
            checkInstalledCommand = "which micro",
            launchUrl = null
        ),
        LinuxPackage(
            id = "tmux",
            name = "Tmux Multiplexer",
            category = PackageCategory.DEV_TOOLS,
            version = "3.4+",
            description = "Terminal multiplexer to switch easily between several programs in one terminal.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y tmux || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y tmux)",
            checkInstalledCommand = "which tmux",
            launchUrl = null
        ),
        LinuxPackage(
            id = "screen",
            name = "GNU Screen",
            category = PackageCategory.DEV_TOOLS,
            version = "4.9+",
            description = "Full-screen window manager that multiplexes a physical terminal between several processes.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y screen || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y screen)",
            checkInstalledCommand = "which screen",
            launchUrl = null
        ),
        LinuxPackage(
            id = "zsh",
            name = "Zsh",
            category = PackageCategory.DEV_TOOLS,
            version = "5.9+",
            description = "Advanced command interpreter (shell) with rich tab completion and theme support.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y zsh || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y zsh)",
            checkInstalledCommand = "which zsh",
            launchUrl = null
        ),
        LinuxPackage(
            id = "fish",
            name = "Fish Friendly Interactive Shell",
            category = PackageCategory.DEV_TOOLS,
            version = "3.7+",
            description = "Smart and user-friendly command line shell with syntax highlighting and autosuggestions.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y fish || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y fish)",
            checkInstalledCommand = "which fish",
            launchUrl = null
        ),
        LinuxPackage(
            id = "bash-completion",
            name = "Bash Completion",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Programmable completion functions for bash to autocomplete commands and options.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y bash-completion || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y bash-completion)",
            checkInstalledCommand = "test -f /usr/share/bash-completion/bash_completion && test -d /usr/share/bash-completion/completions && dpkg-query -W -f='\${Status}' bash-completion 2>/dev/null | grep -q 'install ok installed'",
            launchUrl = null
        ),
        LinuxPackage(
            id = "fzf",
            name = "FZF Command-line Fuzzy Finder",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "General-purpose command-line fuzzy finder for files, history, and processes.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y fzf || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y fzf)",
            checkInstalledCommand = "which fzf",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ripgrep",
            name = "Ripgrep (rg)",
            category = PackageCategory.DEV_TOOLS,
            version = "14+",
            description = "Fast line-oriented search tool that recursively searches current directory for regex pattern.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ripgrep || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ripgrep)",
            checkInstalledCommand = "which rg",
            launchUrl = null
        ),
        LinuxPackage(
            id = "fd-find",
            name = "FD Fast Find",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Simple, fast and user-friendly alternative to find command written in Rust.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y fd-find || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y fd-find)",
            checkInstalledCommand = "which fdfind || which fd",
            launchUrl = null
        ),
        LinuxPackage(
            id = "bat",
            name = "Bat (Cat with Wings)",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Cat clone with syntax highlighting and Git integration for code inspection.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y bat || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y bat)",
            checkInstalledCommand = "which batcat || which bat",
            launchUrl = null
        ),
        LinuxPackage(
            id = "eza",
            name = "Eza Modern LS",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Modern, maintained replacement for ls with tree view, git status, and icons.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y eza || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y eza)",
            checkInstalledCommand = "which eza",
            launchUrl = null
        ),
        LinuxPackage(
            id = "delta",
            name = "Delta Diff Viewer",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Syntax-highlighting pager for git, diff, and grep output.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y git-delta || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y git-delta)",
            checkInstalledCommand = "which delta",
            launchUrl = null
        ),
        LinuxPackage(
            id = "lazygit",
            name = "Lazygit Terminal UI",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Simple terminal UI for git commands that makes branch management and commits effortless.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y lazygit 2>/dev/null) || ((which go >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y golang-go) && export PATH=\"/home/ubuntu/go/bin:\$PATH\" && GOTOOLCHAIN=local GOMAXPROCS=2 go install github.com/jesseduffield/lazygit@latest && (sudo cp -f /home/ubuntu/go/bin/lazygit /usr/local/bin/lazygit 2>/dev/null || sudo cp -f /root/go/bin/lazygit /usr/local/bin/lazygit) && test -x /usr/local/bin/lazygit)",
            checkInstalledCommand = "which lazygit || test -x /home/ubuntu/go/bin/lazygit",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Lazygit...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y lazygit 2>&1 || ANLIX_PURGE_RC=$?; rm -f /home/ubuntu/go/bin/lazygit /usr/local/bin/lazygit 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' lazygit 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which lazygit || test -x /home/ubuntu/go/bin/lazygit) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] lazygit uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "tig",
            name = "Tig Text-Mode Git",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Text-mode interface for Git that functions as a git repository browser.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y tig || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y tig)",
            checkInstalledCommand = "which tig",
            launchUrl = null
        ),
        LinuxPackage(
            id = "jq",
            name = "JQ JSON Processor",
            category = PackageCategory.DEV_TOOLS,
            version = "1.7+",
            description = "Lightweight and flexible command-line JSON processor for slicing, filtering, and mapping.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y jq || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y jq)",
            checkInstalledCommand = "which jq",
            launchUrl = null
        ),
        LinuxPackage(
            id = "yq",
            name = "YQ YAML/JSON/XML Processor",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Portable command-line YAML, JSON, XML, CSV and properties processor.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y yq || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y yq)",
            checkInstalledCommand = "which yq",
            launchUrl = null
        ),
        LinuxPackage(
            id = "fx",
            name = "Fx Terminal JSON Viewer",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Terminal JSON viewer & interactive processing tool.",
            // Pure-JS package (no platform binary / postinstall hardlink).
            // Run it on a sample document as the post-check instead of
            // --version, which fx does not document.
            installCommand = "export PATH=\"/usr/local/bin:/usr/bin:\$PATH\"; $ENSURE_NODE_OR_FAIL && sudo npm install -g --ignore-scripts --no-audit --no-fund fx && echo '{\"anlix\":1}' | timeout 30 fx . >/dev/null",
            checkInstalledCommand = "command -v fx || test -x /usr/local/bin/fx || test -x /home/ubuntu/.local/bin/fx",
            launchUrl = null
        ),
        LinuxPackage(
            id = "gron",
            name = "Gron JSON Grepper",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Transforms JSON into discrete assignments to make it easily greppable.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y gron || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y gron)",
            checkInstalledCommand = "which gron",
            launchUrl = null
        ),
        LinuxPackage(
            id = "httpie",
            name = "HTTPie API Client",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "User-friendly CLI HTTP client with JSON support, syntax highlighting, and persistent sessions.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y httpie || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y httpie)",
            checkInstalledCommand = "which http || which httpie",
            launchUrl = null
        ),
        LinuxPackage(
            id = "curlie",
            name = "Curlie Frontend",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "The power of curl with the ease of use of httpie.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y curlie 2>/dev/null) || ((which go >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y golang-go) && export PATH=\"/home/ubuntu/go/bin:\$PATH\" && GOTOOLCHAIN=local GOMAXPROCS=2 go install github.com/rs/curlie@latest && (sudo cp -f /home/ubuntu/go/bin/curlie /usr/local/bin/curlie 2>/dev/null || sudo cp -f /root/go/bin/curlie /usr/local/bin/curlie) && test -x /usr/local/bin/curlie)",
            checkInstalledCommand = "which curlie || test -x /home/ubuntu/go/bin/curlie",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Curlie...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y curlie 2>&1 || ANLIX_PURGE_RC=$?; rm -f /home/ubuntu/go/bin/curlie /usr/local/bin/curlie 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' curlie 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which curlie || test -x /home/ubuntu/go/bin/curlie) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] curlie uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "axel",
            name = "Axel Accelerator",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Light-weight download accelerator that opens multiple connections to retrieve a file.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y axel || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y axel)",
            checkInstalledCommand = "which axel",
            launchUrl = null
        ),
        LinuxPackage(
            id = "aria2",
            name = "Aria2 Multi-Source Downloader",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Ultra fast multi-protocol & multi-source, cross platform download utility (HTTP, FTP, BitTorrent).",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y aria2 || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y aria2)",
            checkInstalledCommand = "which aria2c",
            launchUrl = null
        ),
        LinuxPackage(
            id = "direnv",
            name = "Direnv Environment Switcher",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Unclutter your .profile and load environment variables depending on current directory.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y direnv || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y direnv)",
            checkInstalledCommand = "which direnv",
            launchUrl = null
        ),
        LinuxPackage(
            id = "shellcheck",
            name = "ShellCheck Linter",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Gives warnings and suggestions for bash/sh shell scripts to avoid common pitfalls.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y shellcheck || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y shellcheck)",
            checkInstalledCommand = "which shellcheck",
            launchUrl = null
        ),
        LinuxPackage(
            id = "shfmt",
            name = "Shfmt Shell Formatter",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Format shell programs according to standard style guidelines.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y shfmt || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y shfmt)",
            checkInstalledCommand = "which shfmt",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ansible",
            name = "Ansible Automation",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Radically simple IT automation system for configuration management and cloud provisioning.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ansible || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ansible)",
            checkInstalledCommand = "which ansible",
            launchUrl = null
        ),
        LinuxPackage(
            id = "terraform",
            name = "Terraform CLI",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Infrastructure as code tool to build, change, and version cloud infrastructure safely.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y terraform 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl unzip && curl -fsSL https://releases.hashicorp.com/terraform/1.17.3/terraform_1.17.3_linux_arm64.zip -o /tmp/tf.zip && sudo unzip -q -o /tmp/tf.zip -d /usr/local/bin/ && sudo chmod +x /usr/local/bin/terraform && rm -f /tmp/tf.zip)",
            checkInstalledCommand = "which terraform",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Terraform...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y terraform 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/terraform 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' terraform 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which terraform) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] terraform uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "packer",
            name = "Packer Machine Imaging",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Tool for creating identical machine images for multiple platforms from a single source.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y packer 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl unzip && curl -fsSL https://releases.hashicorp.com/packer/1.16.3/packer_1.16.3_linux_arm64.zip -o /tmp/packer.zip && sudo unzip -q -o /tmp/packer.zip -d /usr/local/bin/ && sudo chmod +x /usr/local/bin/packer && rm -f /tmp/packer.zip)",
            checkInstalledCommand = "which packer",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Packer...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y packer 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/packer 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' packer 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which packer) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] packer uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "kubectl",
            name = "Kubectl Kubernetes CLI",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Command line tool for controlling Kubernetes clusters and inspecting pods/services.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y kubectl 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl && curl -fsSL \"https://dl.k8s.io/release/\$(curl -L -s https://dl.k8s.io/release/stable.txt)/bin/linux/arm64/kubectl\" -o /tmp/kubectl && sudo install -o root -g root -m 0755 /tmp/kubectl /usr/local/bin/kubectl && rm -f /tmp/kubectl)",
            checkInstalledCommand = "which kubectl",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Kubectl...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y kubectl 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/kubectl 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' kubectl 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which kubectl) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] kubectl uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "helm",
            name = "Helm Kubernetes Package Manager",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "The package manager for Kubernetes to manage complex apps and charts.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y helm 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl && curl -fsSL https://raw.githubusercontent.com/helm/helm/main/scripts/get-helm-3 | bash)",
            checkInstalledCommand = "which helm",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Helm...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y helm 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/helm 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' helm 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which helm) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] helm uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "k9s",
            name = "K9s Terminal Kubernetes UI",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Kubernetes CLI To Manage Your Clusters In Style with curses-based real-time dashboard.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y k9s 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl tar && curl -fsSL https://github.com/derailed/k9s/releases/download/v0.60.0/k9s_Linux_arm64.tar.gz -o /tmp/k9s.tar.gz && sudo tar -C /usr/local/bin -xzf /tmp/k9s.tar.gz k9s && sudo chmod +x /usr/local/bin/k9s && rm -f /tmp/k9s.tar.gz)",
            checkInstalledCommand = "which k9s",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing K9s...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y k9s 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/k9s 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' k9s 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which k9s) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] k9s uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "docker-cli",
            name = "Docker CLI Tools",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Command-line interface to interact with remote and local Docker daemon engines.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y docker.io || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y docker.io)",
            checkInstalledCommand = "which docker",
            launchUrl = null
        ),
        LinuxPackage(
            id = "docker-compose",
            name = "Docker Compose",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Define and run multi-container Docker applications using YAML configuration files.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y docker-compose || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y docker-compose)",
            checkInstalledCommand = "which docker-compose",
            launchUrl = null
        ),
        LinuxPackage(
            id = "podman",
            name = "Podman Container Tool",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Daemonless tool for finding, running, building, sharing and deploying OCI Containers.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y podman || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y podman)",
            checkInstalledCommand = "which podman",
            launchUrl = null
        ),
        LinuxPackage(
            id = "skopeo",
            name = "Skopeo Container Inspector",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Work with remote images registries - retrieving information, images, signing content.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y skopeo || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y skopeo)",
            checkInstalledCommand = "which skopeo",
            launchUrl = null
        ),
        LinuxPackage(
            id = "rclone",
            name = "Rclone Cloud Sync",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Rsync for cloud storage - sync files and directories to and from 40+ cloud storage providers.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y rclone || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y rclone)",
            checkInstalledCommand = "which rclone",
            launchUrl = null
        ),
        LinuxPackage(
            id = "s3cmd",
            name = "S3cmd Amazon S3 Client",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Command line tool for managing Amazon S3 and other compatible cloud storage services.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y s3cmd || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y s3cmd)",
            checkInstalledCommand = "which s3cmd",
            launchUrl = null
        ),
        LinuxPackage(
            id = "awscli",
            name = "AWS Command Line Interface",
            category = PackageCategory.DEV_TOOLS,
            version = "v2",
            description = "Unified tool to manage your Amazon Web Services from the terminal.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y awscli || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y awscli) || ((pip3 --version >/dev/null 2>&1 || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-pip || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y python3-pip))) && pip3 install --break-system-packages --no-cache-dir awscli)",
            checkInstalledCommand = "command -v aws || test -x /usr/local/bin/aws || test -x /home/ubuntu/.local/bin/aws",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing AWS CLI...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y awscli 2>&1 || ANLIX_PURGE_RC=$?; pip3 uninstall -y --break-system-packages awscli 2>&1 || ANLIX_PURGE_RC=$?; rm -f /usr/local/bin/aws /home/ubuntu/.local/bin/aws 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' awscli 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (command -v aws || test -x /usr/local/bin/aws || test -x /home/ubuntu/.local/bin/aws) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] awscli uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "checkinstall",
            name = "CheckInstall Package Creator",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Track installations and create native Debian (.deb) packages automatically.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y checkinstall || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y checkinstall)",
            checkInstalledCommand = "which checkinstall",
            launchUrl = null
        ),
        LinuxPackage(
            id = "colordiff",
            name = "Colordiff",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Tool to colorize diff output for improved human readability.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y colordiff || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y colordiff)",
            checkInstalledCommand = "which colordiff",
            launchUrl = null
        ),
        LinuxPackage(
            id = "cloc",
            name = "Cloc Count Lines of Code",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Count lines of source code in many programming languages with comments and blanks breakdown.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y cloc || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y cloc)",
            checkInstalledCommand = "which cloc",
            launchUrl = null
        ),
        LinuxPackage(
            id = "scc",
            name = "Scc Fast Code Counter",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Sloc, Cloc and Code: very fast accurate code counter with complexity estimates.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y scc 2>/dev/null) || ((which go >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y golang-go) && export PATH=\"/home/ubuntu/go/bin:\$PATH\" && GOTOOLCHAIN=local GOMAXPROCS=2 go install github.com/boyter/scc/v3@latest && (sudo cp -f /home/ubuntu/go/bin/scc /usr/local/bin/scc 2>/dev/null || sudo cp -f /root/go/bin/scc /usr/local/bin/scc) && test -x /usr/local/bin/scc)",
            checkInstalledCommand = "which scc || test -x /home/ubuntu/go/bin/scc",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Scc...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y scc 2>&1 || ANLIX_PURGE_RC=$?; rm -f /home/ubuntu/go/bin/scc /usr/local/bin/scc 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' scc 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which scc || test -x /home/ubuntu/go/bin/scc) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] scc uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "hyperfine",
            name = "Hyperfine CLI Benchmark",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Command-line benchmarking tool in Rust with statistical analysis and multi-run benchmarks.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y hyperfine || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y hyperfine)",
            checkInstalledCommand = "which hyperfine",
            launchUrl = null
        ),
        LinuxPackage(
            id = "procs",
            name = "Procs Modern PS",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Modern replacement for ps written in Rust with color output and human-readable units.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y procs 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl unzip && curl -fsSL https://github.com/dalance/procs/releases/download/v0.14.12/procs-v0.14.12-aarch64-linux.zip -o /tmp/procs.zip && sudo unzip -q -o /tmp/procs.zip -d /usr/local/bin/ && sudo chmod +x /usr/local/bin/procs && rm -f /tmp/procs.zip)",
            checkInstalledCommand = "command -v procs || test -x /usr/local/bin/procs",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Procs...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y procs 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/procs 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' procs 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (command -v procs || test -x /usr/local/bin/procs) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] procs uninstalled'; exit 0; fi"
        ),
        // Language servers for the Code IDE (step 6). Deliberately NOT
        // bundled in the APK: installed separately from here, run only
        // while the IDE shows a file of that language, one at a time.
        LinuxPackage(
            id = "python-language-server",
            name = "Python Language Server",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Real Python IntelliSense for the AnLix Code IDE (pylsp + jedi + pyflakes): error underlines, completions from other files in your project, parameter hints and go-to-definition. Lightweight (about 50-100 MB RAM while editing Python); runs only while a Python file is open in the IDE.",
            // pip direct (apt target "-"): the [all] extra is what brings
            // jedi/pyflakes/rope, and an apt python3-pylsp split-package
            // install can land without the pyflakes diagnostics plugin.
            // Success requires the real import check below, not just pip
            // reporting success.
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python 'python-lsp-server[all]' - pylsp; else pip3 install --break-system-packages --no-cache-dir 'python-lsp-server[all]'; fi && " +
                "(python3 -c \"import pylsp, jedi, pyflakes\" || /home/ubuntu/miniforge3/bin/python -c \"import pylsp, jedi, pyflakes\") && " +
                "(test -x /usr/local/bin/pylsp || test -x /home/ubuntu/.local/bin/pylsp || test -x /usr/bin/pylsp || test -x /home/ubuntu/miniforge3/bin/pylsp)",
            checkInstalledCommand = "(python3 -c \"import pylsp, jedi, pyflakes\" || /home/ubuntu/miniforge3/bin/python -c \"import pylsp, jedi, pyflakes\") && " +
                "(test -x /usr/local/bin/pylsp || test -x /home/ubuntu/.local/bin/pylsp || test -x /usr/bin/pylsp || test -x /home/ubuntu/miniforge3/bin/pylsp)",
            launchUrl = null
        ),
        LinuxPackage(
            id = "typescript-language-server",
            name = "TypeScript/JavaScript Language Server",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Real TypeScript/JavaScript IntelliSense for the AnLix Code IDE: error underlines, completions from other files in your project, parameter hints and go-to-definition for .js/.jsx/.ts/.tsx. Runs only while a JS/TS file is open in the IDE, with its memory capped for budget phones.",
            // Dedicated prefix, NOT npm -g: the server needs a
            // typescript@5 tsserver.js beside it (TypeScript 7, the
            // native tsc from the TypeScript Compiler entry, ships no
            // tsserver.js, and the server only searches the workspace
            // for one). Installing into ~/.local/share/anlix keeps the
            // global tsc untouched; the IDE passes tsserver.path
            // explicitly. JS bundles, no native postinstall, so
            // --ignore-scripts is safe; success requires the binary to
            // answer --version and tsserver.js to exist.
            installCommand = "export PATH=\"/usr/local/bin:/usr/bin:\$PATH\"; $ENSURE_NODE_OR_FAIL && " +
                "mkdir -p \"\$HOME/.local/share/anlix\" && " +
                "npm install --prefix \"\$HOME/.local/share/anlix/typescript-language-server\" --ignore-scripts --no-audit --no-fund typescript-language-server typescript@5 && " +
                "test -x \"\$HOME/.local/share/anlix/typescript-language-server/node_modules/.bin/typescript-language-server\" && " +
                "test -f \"\$HOME/.local/share/anlix/typescript-language-server/node_modules/typescript/lib/tsserver.js\" && " +
                "timeout 30 \"\$HOME/.local/share/anlix/typescript-language-server/node_modules/.bin/typescript-language-server\" --version",
            checkInstalledCommand = "test -x /home/ubuntu/.local/share/anlix/typescript-language-server/node_modules/.bin/typescript-language-server && " +
                "test -f /home/ubuntu/.local/share/anlix/typescript-language-server/node_modules/typescript/lib/tsserver.js",
            launchUrl = null,
            // Only the dedicated prefix goes; the global TypeScript
            // Compiler entry is a separate install and must survive.
            uninstallCommand = "echo '[AnLix] Removing TypeScript/JavaScript Language Server...'; " +
                "rm -rf /home/ubuntu/.local/share/anlix/typescript-language-server 2>/dev/null || true; " +
                "if test -x /home/ubuntu/.local/share/anlix/typescript-language-server/node_modules/.bin/typescript-language-server >/dev/null 2>&1; then echo '[AnLix] ✗ typescript-language-server still present after uninstall'; exit 1; else echo '[AnLix] ✓ typescript-language-server uninstalled'; exit 0; fi"
        )
        )
    }

    /**
     * Arduino CLI bootstrap shared by the embedded entries: official
     * Linux ARM64 tarball into ~/.local/bin plus a /usr/local/bin symlink,
     * idempotent so core entries can depend on it without a queue order.
     * URL probed 2026-12-21 (see PackageRepositoryTest verified sources).
     */
    private val arduinoCliBootstrap: String =
        "export PATH=\"/home/ubuntu/.local/bin:\$PATH\"; " +
        "if [ ! -x /home/ubuntu/.local/bin/arduino-cli ]; then " +
        "(which curl >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends curl ca-certificates || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends curl ca-certificates)) && " +
        "mkdir -p /home/ubuntu/.local/bin /tmp/anlix-arduino-cli && " +
        "curl -fsSL https://downloads.arduino.cc/arduino-cli/arduino-cli_latest_Linux_ARM64.tar.gz -o /tmp/anlix-arduino-cli/arduino-cli.tar.gz && " +
        "tar -xzf /tmp/anlix-arduino-cli/arduino-cli.tar.gz -C /home/ubuntu/.local/bin arduino-cli && " +
        "chmod +x /home/ubuntu/.local/bin/arduino-cli && rm -rf /tmp/anlix-arduino-cli; fi && " +
        "test -x /home/ubuntu/.local/bin/arduino-cli && " +
        "sudo ln -sf /home/ubuntu/.local/bin/arduino-cli /usr/local/bin/arduino-cli"

    /**
     * Embedded / IoT board toolchains (build 8). Compile inside Ubuntu,
     * flash through the bridge (`anlix flash ...`) because the guest has
     * no /dev/ttyUSB — descriptions say so instead of promising a direct
     * `arduino-cli upload` / `pio upload` that cannot see the board.
     * ESP32 and ESP8266 cores both publish aarch64-linux toolchains in
     * their package indexes (verified 2026-12-21), so these really build
     * on the phone; sizes are large and InstallGovernor classes them
     * HEAVY/MEGA accordingly.
     */
    private val embeddedPackages: List<LinuxPackage> by lazy {
        listOf(
        LinuxPackage(
            id = "arduino-cli",
            name = "Arduino CLI",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Official Arduino command-line compiler (Linux ARM64). Compile sketches in Ubuntu, then flash with 'anlix flash' over OTG.",
            installCommand = "$arduinoCliBootstrap && arduino-cli version",
            checkInstalledCommand = "test -x /home/ubuntu/.local/bin/arduino-cli || which arduino-cli",
            launchUrl = null,
            uninstallCommand = "rm -f /home/ubuntu/.local/bin/arduino-cli; sudo rm -f /usr/local/bin/arduino-cli; if (test -x /home/ubuntu/.local/bin/arduino-cli) >/dev/null 2>&1; then echo '[AnLix] arduino-cli still present after uninstall'; exit 1; else echo '[AnLix] arduino-cli uninstalled (installed cores in ~/.arduino15 are kept)'; exit 0; fi"
        ),
        LinuxPackage(
            id = "esp32-arduino-core",
            name = "ESP32 Arduino Core (Espressif)",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Espressif ESP32 core + Xtensa/RISC-V compilers for ESP32/S2/S3/C3/C6/H2 (large, ~2 GB installed). Compile: arduino-cli compile --fqbn esp32:esp32:esp32 <sketch>; flash the .bin with 'anlix flash esp32'.",
            installCommand = "$arduinoCliBootstrap && (arduino-cli config init >/dev/null 2>&1 || true) && (arduino-cli config dump 2>/dev/null | grep -qF 'https://espressif.github.io/arduino-esp32/package_esp32_index.json' || arduino-cli config add board_manager.additional_urls https://espressif.github.io/arduino-esp32/package_esp32_index.json) && arduino-cli core update-index --additional-urls https://espressif.github.io/arduino-esp32/package_esp32_index.json && arduino-cli core install esp32:esp32 --additional-urls https://espressif.github.io/arduino-esp32/package_esp32_index.json && arduino-cli core list --additional-urls https://espressif.github.io/arduino-esp32/package_esp32_index.json | grep -q 'esp32:esp32'",
            checkInstalledCommand = "ls /home/ubuntu/.arduino15/packages/esp32/hardware/esp32/*/boards.txt >/dev/null 2>&1",
            launchUrl = null,
            uninstallCommand = "export PATH=\"/home/ubuntu/.local/bin:\$PATH\"; arduino-cli core uninstall esp32:esp32 2>/dev/null || true; rm -rf /home/ubuntu/.arduino15/packages/esp32; if (ls /home/ubuntu/.arduino15/packages/esp32/hardware/esp32/*/boards.txt) >/dev/null 2>&1; then echo '[AnLix] esp32-arduino-core still present after uninstall'; exit 1; else echo '[AnLix] esp32-arduino-core uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "esp8266-arduino-core",
            name = "ESP8266 Arduino Core",
            category = PackageCategory.DEV_TOOLS,
            version = "3.1.2",
            description = "ESP8266 community core + Xtensa compiler for NodeMCU/D1 mini/ESP-12 boards. Compile: arduino-cli compile --fqbn esp8266:esp8266:nodemcuv2 <sketch>; flash with 'anlix flash esp8266'.",
            installCommand = "$arduinoCliBootstrap && (arduino-cli config init >/dev/null 2>&1 || true) && (arduino-cli config dump 2>/dev/null | grep -qF 'https://arduino.esp8266.com/stable/package_esp8266com_index.json' || arduino-cli config add board_manager.additional_urls https://arduino.esp8266.com/stable/package_esp8266com_index.json) && arduino-cli core update-index --additional-urls https://arduino.esp8266.com/stable/package_esp8266com_index.json && arduino-cli core install esp8266:esp8266 --additional-urls https://arduino.esp8266.com/stable/package_esp8266com_index.json && arduino-cli core list --additional-urls https://arduino.esp8266.com/stable/package_esp8266com_index.json | grep -q 'esp8266:esp8266'",
            checkInstalledCommand = "ls /home/ubuntu/.arduino15/packages/esp8266/hardware/esp8266/*/boards.txt >/dev/null 2>&1",
            launchUrl = null,
            uninstallCommand = "export PATH=\"/home/ubuntu/.local/bin:\$PATH\"; arduino-cli core uninstall esp8266:esp8266 2>/dev/null || true; rm -rf /home/ubuntu/.arduino15/packages/esp8266; if (ls /home/ubuntu/.arduino15/packages/esp8266/hardware/esp8266/*/boards.txt) >/dev/null 2>&1; then echo '[AnLix] esp8266-arduino-core still present after uninstall'; exit 1; else echo '[AnLix] esp8266-arduino-core uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "arduino-avr-core",
            name = "Arduino AVR Core (Uno/Nano)",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Arduino AVR core + avr-gcc for Uno/Nano/Pro Mini. Compile: arduino-cli compile --fqbn arduino:avr:uno <sketch>; flash the .hex with 'anlix flash arduino'.",
            installCommand = "$arduinoCliBootstrap && arduino-cli core update-index && arduino-cli core install arduino:avr && arduino-cli core list | grep -q 'arduino:avr'",
            checkInstalledCommand = "ls /home/ubuntu/.arduino15/packages/arduino/hardware/avr/*/boards.txt >/dev/null 2>&1",
            launchUrl = null,
            uninstallCommand = "export PATH=\"/home/ubuntu/.local/bin:\$PATH\"; arduino-cli core uninstall arduino:avr 2>/dev/null || true; rm -rf /home/ubuntu/.arduino15/packages/arduino/hardware/avr; if (ls /home/ubuntu/.arduino15/packages/arduino/hardware/avr/*/boards.txt) >/dev/null 2>&1; then echo '[AnLix] arduino-avr-core still present after uninstall'; exit 1; else echo '[AnLix] arduino-avr-core uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "esptool",
            name = "esptool (Espressif)",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "Espressif's ESP32/ESP8266 ROM flasher and image tool (merge_bin, elf2image, read_mac). Direct upload needs a serial port, so flashing itself goes through 'anlix flash'; esptool prepares and inspects images here.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python esptool - esptool; else pip3 install --break-system-packages --no-cache-dir esptool; fi",
            checkInstalledCommand = "which esptool || which esptool.py || python3 -c 'import esptool'",
            launchUrl = null
        ),
        LinuxPackage(
            id = "platformio",
            name = "PlatformIO Core (pio)",
            category = PackageCategory.DEV_TOOLS,
            version = "Latest",
            description = "PlatformIO build system for ESP32/ESP8266/Arduino (platforms download on first build, can be large). Build with 'pio run', then flash .pio/build/<env>/firmware.bin with 'anlix flash' — pio upload cannot see the OTG board from inside Ubuntu.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python platformio - platformio; else pip3 install --break-system-packages --no-cache-dir platformio; fi",
            checkInstalledCommand = "which pio || which platformio || python3 -c 'import platformio'",
            launchUrl = null
        )
        )
    }

    private val databasesPackages: List<LinuxPackage> by lazy {
        listOf(
        LinuxPackage(
            id = "sqlite3",
            name = "SQLite3 Embedded Database",
            category = PackageCategory.DATABASES,
            version = "3.45+",
            description = "Serverless, zero-configuration, transactional SQL database engine CLI.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y sqlite3 libsqlite3-dev || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y sqlite3 libsqlite3-dev)",
            checkInstalledCommand = "which sqlite3",
            launchUrl = null
        ),
        LinuxPackage(
            id = "postgresql-client",
            name = "PostgreSQL Client (psql)",
            category = PackageCategory.DATABASES,
            version = "16+",
            description = "Front-end terminal program for querying PostgreSQL database servers.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends postgresql-client || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends postgresql-client) && psql --version",
            checkInstalledCommand = "which psql",
            launchUrl = null
        ),
        LinuxPackage(
            id = "postgresql",
            name = "PostgreSQL Server",
            category = PackageCategory.DATABASES,
            version = "16+",
            description = "Powerful, open source object-relational database system.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y postgresql || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y postgresql)",
            checkInstalledCommand = "which postgres || which psql",
            launchUrl = null
        ),
        LinuxPackage(
            id = "mariadb-client",
            name = "MariaDB / MySQL Client",
            category = PackageCategory.DATABASES,
            version = "10.x+",
            description = "Command-line client for MariaDB and MySQL relational database management systems.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y mariadb-client || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y mariadb-client)",
            checkInstalledCommand = "which mysql || which mariadb",
            launchUrl = null
        ),
        LinuxPackage(
            id = "mariadb-server",
            name = "MariaDB Server",
            category = PackageCategory.DATABASES,
            version = "10.x+",
            description = "Community developed fork of MySQL relational database management system.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y mariadb-server || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y mariadb-server)",
            checkInstalledCommand = "which mysqld || which mariadbd",
            launchUrl = null
        ),
        LinuxPackage(
            id = "redis-tools",
            name = "Redis Tools & CLI",
            category = PackageCategory.DATABASES,
            version = "7.x+",
            description = "Client command line tool (redis-cli) and benchmark utilities for Redis.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y redis-tools || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y redis-tools)",
            checkInstalledCommand = "which redis-cli",
            launchUrl = null
        ),
        LinuxPackage(
            id = "redis-server",
            name = "Redis In-Memory Server",
            category = PackageCategory.DATABASES,
            version = "7.x+",
            description = "In-memory data structure store used as a database, cache, message broker, and queue.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y redis-server || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y redis-server)",
            checkInstalledCommand = "which redis-server",
            launchUrl = null
        ),
        LinuxPackage(
            id = "memcached",
            name = "Memcached",
            category = PackageCategory.DATABASES,
            version = "1.6+",
            description = "High-performance, distributed memory object caching system for speeding up dynamic web applications.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y memcached || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y memcached)",
            checkInstalledCommand = "which memcached",
            launchUrl = null
        ),
        LinuxPackage(
            id = "nginx",
            name = "Nginx HTTP & Reverse Proxy",
            category = PackageCategory.DATABASES,
            version = "1.24+",
            description = "High-performance HTTP server, reverse proxy, and IMAP/POP3 proxy server.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y nginx || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y nginx)",
            checkInstalledCommand = "which nginx",
            launchUrl = "http://127.0.0.1:80"
        ),
        LinuxPackage(
            id = "apache2",
            name = "Apache2 HTTP Server",
            category = PackageCategory.DATABASES,
            version = "2.4+",
            description = "The most popular web server on the Internet with support for modular extensions and CGI.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y apache2 || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y apache2)",
            checkInstalledCommand = "which apache2",
            launchUrl = "http://127.0.0.1:80"
        ),
        LinuxPackage(
            id = "caddy",
            name = "Caddy Web Server",
            category = PackageCategory.DATABASES,
            version = "2.x",
            description = "Enterprise-ready, open source web server with automatic HTTPS written in Go.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y caddy || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y caddy)",
            checkInstalledCommand = "which caddy",
            launchUrl = "http://127.0.0.1:2019"
        ),
        LinuxPackage(
            id = "lighttpd",
            name = "Lighttpd Fast Server",
            category = PackageCategory.DATABASES,
            version = "1.4+",
            description = "Web server optimized for speed-critical environments with very low memory footprint.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y lighttpd || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y lighttpd)",
            checkInstalledCommand = "which lighttpd",
            launchUrl = "http://127.0.0.1:80"
        ),
        LinuxPackage(
            id = "haproxy",
            name = "HAProxy Load Balancer",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Reliable, high performance TCP/HTTP load balancer and proxying server.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y haproxy || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y haproxy)",
            checkInstalledCommand = "which haproxy",
            launchUrl = null
        ),
        LinuxPackage(
            id = "squid",
            name = "Squid Proxy Cache",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Full-featured Web proxy cache server application which provides proxy and cache services.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y squid || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y squid)",
            checkInstalledCommand = "which squid",
            launchUrl = null
        ),
        LinuxPackage(
            id = "privoxy",
            name = "Privoxy Privacy Proxy",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Non-caching web proxy with advanced filtering capabilities for enhancing privacy.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y privoxy || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y privoxy)",
            checkInstalledCommand = "which privoxy",
            launchUrl = null
        ),
        LinuxPackage(
            id = "dnsmasq",
            name = "Dnsmasq DNS/DHCP",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Lightweight, easy to configure DNS forwarder and DHCP server designed for small networks.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y dnsmasq || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y dnsmasq)",
            checkInstalledCommand = "which dnsmasq",
            launchUrl = null
        ),
        LinuxPackage(
            id = "bind9-dnsutils",
            name = "DNS Query Utilities (dig, nslookup)",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Clients for querying DNS name servers: dig, host, and nslookup.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y bind9-dnsutils || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y bind9-dnsutils)",
            checkInstalledCommand = "which dig && which nslookup",
            launchUrl = null
        ),
        LinuxPackage(
            id = "mosquitto",
            name = "Mosquitto MQTT Broker",
            category = PackageCategory.DATABASES,
            version = "2.0+",
            description = "Open source message broker that implements the MQTT protocol versions 5.0, 3.1.1 and 3.1.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y mosquitto mosquitto-clients || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y mosquitto mosquitto-clients)",
            checkInstalledCommand = "which mosquitto && which mosquitto_pub",
            launchUrl = null
        ),
        LinuxPackage(
            id = "rabbitmq",
            name = "RabbitMQ Server",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Robust and highly scalable AMQP message broker written in Erlang.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y rabbitmq-server || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y rabbitmq-server)",
            checkInstalledCommand = "which rabbitmqctl",
            launchUrl = "http://127.0.0.1:15672"
        ),
        LinuxPackage(
            id = "zeromq",
            name = "ZeroMQ Messaging Library",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "High-performance asynchronous messaging library aimed at use in distributed applications.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y libzmq3-dev || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y libzmq3-dev)",
            checkInstalledCommand = "test -f /usr/include/zmq.h && dpkg-query -W -f='\${Status}' libzmq3-dev 2>/dev/null | grep -q 'install ok installed'",
            launchUrl = null
        ),
        LinuxPackage(
            id = "etcd-client",
            name = "Etcd Client",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Distributed, reliable key-value store for the most critical data of a distributed system.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y etcd-client || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y etcd-client)",
            checkInstalledCommand = "which etcdctl",
            launchUrl = null
        ),
        LinuxPackage(
            id = "consul",
            name = "Consul Service Mesh",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Distributed, highly available, and data center-aware tool for service discovery and config.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y consul 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl unzip && curl -fsSL https://releases.hashicorp.com/consul/2.1.1/consul_2.1.1_linux_arm64.zip -o /tmp/consul.zip && sudo unzip -q -o /tmp/consul.zip -d /usr/local/bin/ && sudo chmod +x /usr/local/bin/consul && rm -f /tmp/consul.zip)",
            checkInstalledCommand = "which consul",
            launchUrl = "http://127.0.0.1:8500",
            uninstallCommand = "echo '[AnLix] Removing Consul...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y consul 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/consul 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' consul 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which consul) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] consul uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "vault",
            name = "HashiCorp Vault",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Tool for secrets management, encryption as a service, and privileged access management.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y vault 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl unzip && curl -fsSL https://releases.hashicorp.com/vault/2.2.2/vault_2.2.2_linux_arm64.zip -o /tmp/vault.zip && sudo unzip -q -o /tmp/vault.zip -d /usr/local/bin/ && sudo chmod +x /usr/local/bin/vault && rm -f /tmp/vault.zip)",
            checkInstalledCommand = "which vault",
            launchUrl = "http://127.0.0.1:8200",
            uninstallCommand = "echo '[AnLix] Removing Vault...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y vault 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/vault 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' vault 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which vault) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] vault uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "influxdb-client",
            name = "InfluxDB CLI",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Command-line interface for InfluxDB time series database.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y influxdb-client || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y influxdb-client)",
            checkInstalledCommand = "which influx",
            launchUrl = null
        ),
        LinuxPackage(
            id = "prometheus",
            name = "Prometheus Monitoring",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Systems monitoring and alerting toolkit with dimensional data model and PromQL.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y prometheus || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y prometheus)",
            checkInstalledCommand = "which prometheus",
            launchUrl = "http://127.0.0.1:9090"
        ),
        LinuxPackage(
            id = "grafana",
            name = "Grafana Analytics Dashboard",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Operational dashboards for your data here, there, or anywhere.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y grafana 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl tar && curl -fsSL https://dl.grafana.com/oss/release/grafana-13.4.0.linux-arm64.tar.gz -o /tmp/grafana.tar.gz && sudo tar -C /opt -xzf /tmp/grafana.tar.gz && sudo ln -sf /opt/grafana-*/bin/grafana-server /usr/local/bin/grafana-server && rm -f /tmp/grafana.tar.gz)",
            checkInstalledCommand = "which grafana-server || test -x /usr/local/bin/grafana-server",
            launchUrl = "http://127.0.0.1:3000",
            uninstallCommand = "echo '[AnLix] Removing Grafana...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y grafana 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -rf /opt/grafana* /usr/local/bin/grafana-server 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' grafana 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which grafana-server || test -x /usr/local/bin/grafana-server) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] grafana uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "certbot",
            name = "Certbot SSL Automator",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "EFF's tool to obtain certs from Let's Encrypt and auto-enable HTTPS on web servers.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y certbot || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y certbot)",
            checkInstalledCommand = "which certbot",
            launchUrl = null
        ),
        LinuxPackage(
            id = "mkcert",
            name = "Mkcert Local CA",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Zero-config tool to make locally trusted development certificates with any names you'd like.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y mkcert || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y mkcert)",
            checkInstalledCommand = "which mkcert",
            launchUrl = null
        ),
        LinuxPackage(
            id = "pgcli",
            name = "PgCLI PostgreSQL Terminal",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Postgres CLI with autocompletion and syntax highlighting for productive SQL writing.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python pgcli pgcli pgcli; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y pgcli || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y pgcli)) || pip3 install --break-system-packages --no-cache-dir pgcli; fi",
            checkInstalledCommand = "which pgcli",
            launchUrl = null
        ),
        LinuxPackage(
            id = "mycli",
            name = "MyCLI MySQL Terminal",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "MySQL and MariaDB CLI with autocompletion and syntax highlighting.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python mycli mycli mycli; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y mycli || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y mycli)) || pip3 install --break-system-packages --no-cache-dir mycli; fi",
            checkInstalledCommand = "which mycli",
            launchUrl = null
        ),
        LinuxPackage(
            id = "litecli",
            name = "LiteCLI SQLite Terminal",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "CLI for SQLite Databases with Auto-completion and Syntax Highlighting.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python litecli - litecli; else pip3 install --break-system-packages --no-cache-dir litecli; fi",
            checkInstalledCommand = "which litecli",
            launchUrl = null
        ),
        LinuxPackage(
            id = "iredis",
            name = "IRedis Interactive Client",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "A Terminal Client for Redis with AutoCompletion and Syntax Highlighting.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python iredis - iredis; else pip3 install --break-system-packages --no-cache-dir iredis; fi",
            checkInstalledCommand = "which iredis",
            launchUrl = null
        ),
        LinuxPackage(
            id = "usql",
            name = "USQL Universal Database CLI",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Universal command-line interface for SQL databases: PostgreSQL, MySQL, SQLite, Oracle, etc.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y usql 2>/dev/null) || ((which go >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y golang-go) && export PATH=\"/home/ubuntu/go/bin:\$PATH\" && GOTOOLCHAIN=local GOMAXPROCS=2 go install github.com/xo/usql@latest && (sudo cp -f /home/ubuntu/go/bin/usql /usr/local/bin/usql 2>/dev/null || sudo cp -f /root/go/bin/usql /usr/local/bin/usql) && test -x /usr/local/bin/usql)",
            checkInstalledCommand = "which usql || test -x /home/ubuntu/go/bin/usql",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing USQL...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y usql 2>&1 || ANLIX_PURGE_RC=$?; rm -f /home/ubuntu/go/bin/usql /usr/local/bin/usql 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' usql 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which usql || test -x /home/ubuntu/go/bin/usql) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] usql uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "k6",
            name = "k6 Load Testing Tool",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Modern load testing tool, using Go and JavaScript for developer happiness.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y k6 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl tar && curl -fsSL https://github.com/grafana/k6/releases/download/v2.4.0/k6-v2.4.0-linux-arm64.tar.gz -o /tmp/k6.tar.gz && sudo tar -C /tmp -xzf /tmp/k6.tar.gz && sudo mv /tmp/k6-v2.4.0-linux-arm64/k6 /usr/local/bin/ && sudo chmod +x /usr/local/bin/k6 && rm -rf /tmp/k6*)",
            checkInstalledCommand = "which k6",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing k6...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y k6 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/k6 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' k6 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which k6) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] k6 uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "wrk",
            name = "Wrk HTTP Benchmark",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Modern HTTP benchmarking tool capable of generating significant load when run on a single multi-core CPU.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y wrk || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y wrk)",
            checkInstalledCommand = "which wrk",
            launchUrl = null
        ),
        LinuxPackage(
            id = "apache2-utils",
            name = "ApacheBench (ab)",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Apache HTTP server benchmarking tool for measuring web server requests-per-second.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y apache2-utils || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y apache2-utils)",
            checkInstalledCommand = "which ab",
            launchUrl = null
        ),
        LinuxPackage(
            id = "vegeta",
            name = "Vegeta HTTP Load Tester",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Versatile HTTP load testing tool built out of a need to drill HTTP services with constant request rates.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y vegeta 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl tar && curl -fsSL https://github.com/tsenart/vegeta/releases/download/v12.13.0/vegeta_12.13.0_linux_arm64.tar.gz -o /tmp/vegeta.tar.gz && sudo tar -C /usr/local/bin -xzf /tmp/vegeta.tar.gz vegeta && sudo chmod +x /usr/local/bin/vegeta && rm -f /tmp/vegeta.tar.gz)",
            checkInstalledCommand = "which vegeta",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Vegeta...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y vegeta 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/vegeta 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' vegeta 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which vegeta) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] vegeta uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "cockroachdb",
            name = "CockroachDB SQL CLI",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Distributed SQL database designed for cloud resilience and scale.",
            installCommand = "(which curl >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends curl tar) && (curl -fsSL https://binaries.cockroachdb.com/cockroach-v26.4.0.linux-arm64.tgz 2>/dev/null | tar -xz && sudo cp -f cockroach-*/cockroach /usr/local/bin/ && rm -rf cockroach-*)",
            checkInstalledCommand = "which cockroach || [ -x /usr/local/bin/cockroach ]",
            launchUrl = null
        ),
        LinuxPackage(
            id = "surrealdb",
            name = "SurrealDB Multi-Model DB",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Ultimate multi-model database for tomorrow's applications with SQL-like query language.",
            installCommand = "(which curl >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends curl ca-certificates) && (curl -sSf https://install.surrealdb.com | sh)",
            checkInstalledCommand = "which surreal || [ -x /usr/local/bin/surreal ]",
            launchUrl = null
        ),
        LinuxPackage(
            id = "meilisearch",
            name = "Meilisearch Search Engine",
            category = PackageCategory.DATABASES,
            version = "Latest",
            description = "Lightning-fast, ultra-relevant and typo-tolerant search engine API.",
            installCommand = "(which curl >/dev/null 2>&1 || sudo apt-get -o DPkg::Lock::Timeout=60 install -y --no-install-recommends curl ca-certificates) && (curl -sSf https://install.meilisearch.com | sh && sudo mv -f meilisearch /usr/local/bin/meilisearch && test -x /usr/local/bin/meilisearch)",
            checkInstalledCommand = "which meilisearch || [ -x /usr/local/bin/meilisearch ]",
            launchUrl = "http://127.0.0.1:7700"
        )
        )
    }

    private val utilitiesPackages: List<LinuxPackage> by lazy {
        listOf(
        LinuxPackage(
            id = "curl",
            name = "cURL Transfer Utility",
            category = PackageCategory.UTILITIES,
            version = "8.5+",
            description = "Command-line tool for transferring data with URLs using HTTP, HTTPS, FTP, FTPS, and more.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl)",
            checkInstalledCommand = "which curl",
            launchUrl = null
        ),
        LinuxPackage(
            id = "wget",
            name = "GNU Wget",
            category = PackageCategory.UTILITIES,
            version = "1.21+",
            description = "Retrieves files from the web using HTTP, HTTPS, and FTP with recursive download support.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y wget || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y wget)",
            checkInstalledCommand = "which wget",
            launchUrl = null
        ),
        LinuxPackage(
            id = "net-tools",
            name = "Net-Tools (ifconfig, arp, netstat)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Controlling and monitoring network subsystem of the Linux kernel.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y net-tools || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y net-tools)",
            checkInstalledCommand = "which ifconfig && which netstat",
            launchUrl = null
        ),
        LinuxPackage(
            id = "iproute2",
            name = "IPRoute2 (ip, ss)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Networking and traffic control tools: modern replacements for ifconfig, arp, route, and netstat.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y iproute2 || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y iproute2)",
            checkInstalledCommand = "which ip && which ss",
            launchUrl = null
        ),
        LinuxPackage(
            id = "iptables",
            name = "IPtables Packet Filter",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Administration tools for packet filtering and NAT in Linux.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y iptables || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y iptables)",
            checkInstalledCommand = "which iptables",
            launchUrl = null
        ),
        LinuxPackage(
            id = "nftables",
            name = "NFTables Framework",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Modern packet classification framework that provides a new packet filtering engine.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y nftables || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y nftables)",
            checkInstalledCommand = "which nft",
            launchUrl = null
        ),
        LinuxPackage(
            id = "iputils-ping",
            name = "IPUtils Ping",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Tools to test the reachability of network hosts on an Internet Protocol (IP) network.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y iputils-ping || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y iputils-ping)",
            checkInstalledCommand = "which ping",
            launchUrl = null
        ),
        LinuxPackage(
            id = "mtr-tiny",
            name = "MTR Traceroute & Ping",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Full screen ncurses traceroute and ping tool combining both utilities into a single diagnostic.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y mtr-tiny || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y mtr-tiny)",
            checkInstalledCommand = "which mtr",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ethtool",
            name = "Ethtool Device Utility",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Utility for controlling network drivers and hardware, particularly for wired Ethernet devices.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ethtool || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ethtool)",
            checkInstalledCommand = "which ethtool",
            launchUrl = null
        ),
        LinuxPackage(
            id = "speedtest-cli",
            name = "Speedtest CLI",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Command line interface for testing internet bandwidth using speedtest.net servers.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python speedtest-cli speedtest-cli speedtest; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y speedtest-cli || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y speedtest-cli)) || pip3 install --break-system-packages --no-cache-dir speedtest-cli; fi",
            checkInstalledCommand = "which speedtest-cli || which speedtest",
            launchUrl = null
        ),
        LinuxPackage(
            id = "fastfetch",
            name = "Fastfetch System Info",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Neofetch-like tool written in C for instant system information and terminal logo display.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y fastfetch 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl tar && curl -fsSL https://github.com/fastfetch-cli/fastfetch/releases/download/2.72.0/fastfetch-linux-aarch64.tar.gz -o /tmp/ff.tar.gz && sudo tar -C /usr/local/bin -xzf /tmp/ff.tar.gz --strip-components=3 usr/bin/fastfetch && sudo chmod +x /usr/local/bin/fastfetch && rm -f /tmp/ff.tar.gz)",
            checkInstalledCommand = "which fastfetch",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Fastfetch...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y fastfetch 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/fastfetch 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' fastfetch 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which fastfetch) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] fastfetch uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "neofetch",
            name = "Neofetch CLI Info",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Fast, highly customizable CLI system information tool written in Bash.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y neofetch || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y neofetch)",
            checkInstalledCommand = "which neofetch",
            launchUrl = null
        ),
        LinuxPackage(
            id = "screenfetch",
            name = "ScreenFetch Screenshot Tool",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Bash Screenshot Information Tool to display system specs along with ASCII distribution logo.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y screenfetch || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y screenfetch)",
            checkInstalledCommand = "which screenfetch",
            launchUrl = null
        ),
        LinuxPackage(
            id = "htop",
            name = "Htop Process Viewer",
            category = PackageCategory.UTILITIES,
            version = "3.3+",
            description = "Interactive process viewer and system monitor with color-coded CPU and memory bars.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y htop || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y htop)",
            checkInstalledCommand = "which htop",
            launchUrl = null
        ),
        LinuxPackage(
            id = "btop",
            name = "Btop Resource Monitor",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Resource monitor that shows usage and stats for processor, memory, disks, network and processes.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y btop || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y btop)",
            checkInstalledCommand = "which btop",
            launchUrl = null
        ),
        LinuxPackage(
            id = "glances",
            name = "Glances System Monitor",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Cross-platform curses-based system monitoring tool with web interface and JSON API.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python glances glances glances; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y glances || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y glances)) || pip3 install --break-system-packages --no-cache-dir glances; fi",
            checkInstalledCommand = "which glances",
            launchUrl = null
        ),
        LinuxPackage(
            id = "iotop",
            name = "IOtop Disk Monitor",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Simple top-like I/O monitor displaying disk read/write bandwidth by process.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y iotop || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y iotop)",
            checkInstalledCommand = "which iotop",
            launchUrl = null
        ),
        LinuxPackage(
            id = "iftop",
            name = "IFtop Bandwidth Monitor",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Displays bandwidth usage on an interface, displaying pairs of host connections.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y iftop || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y iftop)",
            checkInstalledCommand = "which iftop",
            launchUrl = null
        ),
        LinuxPackage(
            id = "nethogs",
            name = "NetHogs Per-Process Bandwidth",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Small 'net top' tool grouping bandwidth by process rather than per-protocol.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y nethogs || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y nethogs)",
            checkInstalledCommand = "which nethogs",
            launchUrl = null
        ),
        LinuxPackage(
            id = "bmon",
            name = "Bmon Bandwidth Monitor",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Bandwidth monitor and rate estimator displaying real-time ASCII visual graphs.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y bmon || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y bmon)",
            checkInstalledCommand = "which bmon",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ncdu",
            name = "NCDU Disk Usage Analyzer",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "NCurses Disk Usage analyzer provides a fast way to find disk hogs in your filesystem.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ncdu || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ncdu)",
            checkInstalledCommand = "which ncdu",
            launchUrl = null
        ),
        LinuxPackage(
            id = "duf",
            name = "Duf Disk Free Utility",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Modern and intuitive Disk Usage/Free Utility with colored tabular visualization.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y duf || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y duf)",
            checkInstalledCommand = "which duf",
            launchUrl = null
        ),
        LinuxPackage(
            id = "dust",
            name = "Dust (du + rust)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "A more intuitive version of du in Rust that provides an instant visual tree of directory sizes.",
            installCommand = "(sudo apt-get -o DPkg::Lock::Timeout=60 install -y du-dust 2>/dev/null) || (sudo apt-get -o DPkg::Lock::Timeout=60 install -y curl tar && curl -fsSL https://github.com/bootandy/dust/releases/download/v1.2.8/dust-v1.2.8-aarch64-unknown-linux-gnu.tar.gz -o /tmp/dust.tar.gz && sudo tar -C /tmp -xzf /tmp/dust.tar.gz && sudo mv /tmp/dust-v1.2.8-aarch64-unknown-linux-gnu/dust /usr/local/bin/dust && sudo chmod +x /usr/local/bin/dust && rm -rf /tmp/dust*)",
            checkInstalledCommand = "which dust",
            launchUrl = null,
            uninstallCommand = "echo '[AnLix] Removing Dust...'; sudo apt-get -o DPkg::Lock::Timeout=60 purge -y du-dust 2>&1 || ANLIX_PURGE_RC=$?; sudo rm -f /usr/local/bin/dust 2>/dev/null || true; if [ \"\${ANLIX_PURGE_RC:-0}\" -ne 0 ] && dpkg-query -W -f='\${Status}' du-dust 2>/dev/null | grep -q 'install ok installed'; then echo '[AnLix] purge failed and the package is still installed'; exit 1; fi; if (which dust) >/dev/null 2>&1; then echo '[AnLix] still present after uninstall'; exit 1; else echo '[AnLix] dust uninstalled'; exit 0; fi"
        ),
        LinuxPackage(
            id = "tree",
            name = "Tree Directory Visualizer",
            category = PackageCategory.UTILITIES,
            version = "2.1+",
            description = "Recursive directory listing program that produces a depth indented listing of files.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y tree || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y tree)",
            checkInstalledCommand = "which tree",
            launchUrl = null
        ),
        LinuxPackage(
            id = "lsd",
            name = "LSDeluxe",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "The next gen ls command with colors, icons, tree-view, and formatting options.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y lsd || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y lsd)",
            checkInstalledCommand = "which lsd",
            launchUrl = null
        ),
        LinuxPackage(
            id = "zip",
            name = "Zip Archiver",
            category = PackageCategory.UTILITIES,
            version = "3.0+",
            description = "Archiver for creating and updating .zip compressed archives.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y zip || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y zip)",
            checkInstalledCommand = "which zip",
            launchUrl = null
        ),
        LinuxPackage(
            id = "unzip",
            name = "Unzip De-Archiver",
            category = PackageCategory.UTILITIES,
            version = "6.0+",
            description = "De-archiver for extracting files from .zip compressed archives.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y unzip || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y unzip)",
            checkInstalledCommand = "which unzip",
            launchUrl = null
        ),
        LinuxPackage(
            id = "p7zip-full",
            name = "7-Zip (p7zip)",
            category = PackageCategory.UTILITIES,
            version = "16.02+",
            description = "7z and 7za file archiver with very high compression ratio using LZMA algorithms.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y p7zip-full || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y p7zip-full)",
            checkInstalledCommand = "which 7z || which 7za",
            launchUrl = null
        ),
        LinuxPackage(
            id = "tar",
            name = "GNU Tar",
            category = PackageCategory.UTILITIES,
            version = "1.35+",
            description = "GNU tape archiver program designed to store multiple files into a single archive.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y tar || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y tar)",
            checkInstalledCommand = "which tar",
            launchUrl = null
        ),
        LinuxPackage(
            id = "gzip",
            name = "GNU Gzip",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Popular data compression program that reduces file size using Lempel-Ziv coding (LZ77).",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y gzip || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y gzip)",
            checkInstalledCommand = "which gzip",
            launchUrl = null
        ),
        LinuxPackage(
            id = "bzip2",
            name = "Bzip2 Compressor",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "High-quality data compressor that compresses files using the Burrows-Wheeler block sorting algorithm.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y bzip2 || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y bzip2)",
            checkInstalledCommand = "which bzip2",
            launchUrl = null
        ),
        LinuxPackage(
            id = "xz-utils",
            name = "XZ Utils",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "XZ-format compression and decompression utilities based on LZMA2 algorithms.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y xz-utils || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y xz-utils)",
            checkInstalledCommand = "which xz",
            launchUrl = null
        ),
        LinuxPackage(
            id = "zstd",
            name = "Zstandard (zstd) Compressor",
            category = PackageCategory.UTILITIES,
            version = "1.5+",
            description = "Fast real-time lossless compression algorithm developed by Meta with high compression ratios.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y zstd || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y zstd)",
            checkInstalledCommand = "which zstd",
            launchUrl = null
        ),
        LinuxPackage(
            id = "unrar",
            name = "UnRAR Free Archiver",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Extract, test and view contents of archives created with RAR.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y unrar-free || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y unrar-free)",
            checkInstalledCommand = "which unrar || which unrar-free",
            launchUrl = null
        ),
        LinuxPackage(
            id = "pigz",
            name = "Pigz Parallel Gzip",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Parallel implementation of gzip for modern multi-core processors, speeding up compression.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y pigz || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y pigz)",
            checkInstalledCommand = "which pigz",
            launchUrl = null
        ),
        LinuxPackage(
            id = "rsync",
            name = "Rsync Fast File Transfer",
            category = PackageCategory.UTILITIES,
            version = "3.2+",
            description = "Fast and extraordinarily versatile file-copying tool capable of remote differential updates.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y rsync || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y rsync)",
            checkInstalledCommand = "which rsync",
            launchUrl = null
        ),
        LinuxPackage(
            id = "pv",
            name = "Pipe Viewer (pv)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Monitor the progress of data through a pipeline with rate, throughput, and estimated time.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y pv || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y pv)",
            checkInstalledCommand = "which pv",
            launchUrl = null
        ),
        LinuxPackage(
            id = "progress",
            name = "Coreutils Progress Monitor",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Looks for coreutils basic commands (cp, mv, dd, tar) currently running and shows progress.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y progress || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y progress)",
            checkInstalledCommand = "which progress",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ffmpeg",
            name = "FFmpeg Multimedia Suite",
            category = PackageCategory.UTILITIES,
            version = "6.1+",
            description = "Complete, cross-platform solution to record, convert, transcode, and stream audio and video.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ffmpeg || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ffmpeg)",
            checkInstalledCommand = "which ffmpeg",
            launchUrl = null
        ),
        LinuxPackage(
            id = "imagemagick",
            name = "ImageMagick",
            category = PackageCategory.UTILITIES,
            version = "7.x",
            description = "Create, edit, compose, or convert digital bitmap images across 200+ image formats.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y imagemagick || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y imagemagick)",
            checkInstalledCommand = "which convert || which magick",
            launchUrl = null
        ),
        LinuxPackage(
            id = "graphviz",
            name = "Graphviz Visualization",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Graph visualization software to represent structural information as diagrams of abstract graphs.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y graphviz || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y graphviz)",
            checkInstalledCommand = "which dot",
            launchUrl = null
        ),
        LinuxPackage(
            id = "poppler-utils",
            name = "Poppler PDF Utilities",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "PDF document processing tools: pdftotext, pdfimages, pdftoppm, pdfinfo, pdftohtml.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y poppler-utils || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y poppler-utils)",
            checkInstalledCommand = "which pdftotext && which pdfimages",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ghostscript",
            name = "Ghostscript PostScript/PDF",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Interpreter for the PostScript language and for PDF files, raster image processor.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ghostscript || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ghostscript)",
            checkInstalledCommand = "which gs",
            launchUrl = null
        ),
        LinuxPackage(
            id = "tesseract-ocr",
            name = "Tesseract OCR Engine",
            category = PackageCategory.UTILITIES,
            version = "5.x",
            description = "Open source Optical Character Recognition engine to extract text from scanned images.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y tesseract-ocr || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y tesseract-ocr)",
            checkInstalledCommand = "which tesseract",
            launchUrl = null
        ),
        LinuxPackage(
            id = "pandoc",
            name = "Pandoc Universal Document Converter",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Swiss-army knife for converting markup documents: Markdown, LaTeX, HTML, PDF, DOCX.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y pandoc || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y pandoc)",
            checkInstalledCommand = "which pandoc",
            launchUrl = null
        ),
        LinuxPackage(
            id = "mediainfo",
            name = "MediaInfo Metadata Reader",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Command-line utility for reading technical and tag information for video and audio files.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y mediainfo || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y mediainfo)",
            checkInstalledCommand = "which mediainfo",
            launchUrl = null
        ),
        LinuxPackage(
            id = "sox",
            name = "SoX Sound eXchange",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "The Swiss Army knife of sound processing programs: format translation and audio effect filters.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y sox || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y sox)",
            checkInstalledCommand = "which sox",
            launchUrl = null
        ),
        LinuxPackage(
            id = "mpv",
            name = "MPV Media Player",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Command line video player with broad support for diverse media file formats and audio codecs.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y mpv || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y mpv)",
            checkInstalledCommand = "which mpv",
            launchUrl = null
        ),
        LinuxPackage(
            id = "yt-dlp",
            name = "yt-dlp Video Downloader",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Feature-rich command-line audio/video downloader from YouTube and thousands of video sites.",
            installCommand = "if [ -x /usr/local/bin/pkg-install-python ]; then /usr/local/bin/pkg-install-python yt-dlp yt-dlp yt_dlp; else (sudo apt-get -o DPkg::Lock::Timeout=60 install -y yt-dlp || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y yt-dlp)) || pip3 install --break-system-packages --no-cache-dir yt-dlp; fi",
            checkInstalledCommand = "which yt-dlp",
            launchUrl = null
        ),
        LinuxPackage(
            id = "cron",
            name = "Cron Daemon",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Daemon to execute scheduled commands at periodic fixed times, dates, or intervals.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y cron || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y cron)",
            checkInstalledCommand = "which crontab",
            launchUrl = null
        ),
        LinuxPackage(
            id = "at",
            name = "At Delayed Task Scheduler",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Queue, examine or delete jobs for later execution at a specified point in time.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y at || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y at)",
            checkInstalledCommand = "which at",
            launchUrl = null
        ),
        LinuxPackage(
            id = "dos2unix",
            name = "Dos2Unix Line Ending Converter",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Converts plain text files between DOS/Mac/Unix newline formats (CRLF to LF).",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y dos2unix || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y dos2unix)",
            checkInstalledCommand = "which dos2unix",
            launchUrl = null
        ),
        LinuxPackage(
            id = "sed",
            name = "GNU Sed Stream Editor",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Non-interactive stream editor for filtering and transforming text in a data stream.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y sed || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y sed)",
            checkInstalledCommand = "which sed",
            launchUrl = null
        ),
        LinuxPackage(
            id = "gawk",
            name = "GNU Awk Pattern Language",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Pattern scanning and processing language for data extraction and reporting.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y gawk || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y gawk)",
            checkInstalledCommand = "which awk || which gawk",
            launchUrl = null
        ),
        LinuxPackage(
            id = "grep",
            name = "GNU Grep Pattern Searcher",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Searches input files for lines matching regular expression patterns.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y grep || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y grep)",
            checkInstalledCommand = "which grep",
            launchUrl = null
        ),
        LinuxPackage(
            id = "diffutils",
            name = "Diffutils (diff, cmp)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Tools for comparing files line by line and producing patch differences.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y diffutils || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y diffutils)",
            checkInstalledCommand = "which diff && which cmp",
            launchUrl = null
        ),
        LinuxPackage(
            id = "patch",
            name = "GNU Patch",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Takes a patch file containing a difference listing and applies the differences to original files.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y patch || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y patch)",
            checkInstalledCommand = "which patch",
            launchUrl = null
        ),
        LinuxPackage(
            id = "file",
            name = "File Type Identifier",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Determines file type and format by inspecting magic numbers and data headers.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y file || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y file)",
            checkInstalledCommand = "which file",
            launchUrl = null
        ),
        LinuxPackage(
            id = "which",
            name = "Which Command Locator",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Shows the full path of shell commands.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y debianutils || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y debianutils)",
            checkInstalledCommand = "which which",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ca-certificates",
            name = "CA Certificates Bundle",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Common CA certificates for SSL/TLS verification across all network connections.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ca-certificates || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ca-certificates)",
            checkInstalledCommand = "test -s /etc/ssl/certs/ca-certificates.crt && dpkg-query -W -f='\${Status}' ca-certificates 2>/dev/null | grep -q 'install ok installed'",
            launchUrl = null
        ),
        LinuxPackage(
            id = "gnupg",
            name = "GNU Privacy Guard (GPG)",
            category = PackageCategory.UTILITIES,
            version = "2.4+",
            description = "Complete and free implementation of the OpenPGP standard for encryption and signing.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y gnupg || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y gnupg)",
            checkInstalledCommand = "which gpg",
            launchUrl = null
        ),
        LinuxPackage(
            id = "openssl",
            name = "OpenSSL Cryptography Toolkit",
            category = PackageCategory.UTILITIES,
            version = "3.x",
            description = "Robust, commercial-grade, and full-featured toolkit for the TLS and SSL protocols.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y openssl || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y openssl)",
            checkInstalledCommand = "which openssl",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ssh",
            name = "OpenSSH Client",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Secure shell client for remote login and secure file transfer.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y openssh-client || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y openssh-client)",
            checkInstalledCommand = "which ssh",
            launchUrl = null
        ),
        LinuxPackage(
            id = "openssh-server",
            name = "OpenSSH Server",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Secure shell server. Powers the Muse Bridge in Settings (key-only login).",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y openssh-server || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y openssh-server)",
            checkInstalledCommand = "test -x /usr/sbin/sshd",
            launchUrl = null
        ),
        LinuxPackage(
            id = "autossh",
            name = "AutoSSH Tunnel Restarter",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Automatically restarts SSH sessions and tunnels when connections drop.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y autossh || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y autossh)",
            checkInstalledCommand = "which autossh",
            launchUrl = null
        ),
        LinuxPackage(
            id = "mosh",
            name = "Mosh Mobile Shell",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Remote terminal application that supports roaming, intermittent connectivity, and predictive echo.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y mosh || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y mosh)",
            checkInstalledCommand = "which mosh",
            launchUrl = null
        ),
        LinuxPackage(
            id = "sshpass",
            name = "SSHPass Non-interactive Auth",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Tool for non-interactively performing password authentication with SSH.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y sshpass || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y sshpass)",
            checkInstalledCommand = "which sshpass",
            launchUrl = null
        ),
        LinuxPackage(
            id = "w3m",
            name = "W3M Text Web Browser",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "WWW browsable pager with tabular layout and interactive link navigation.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y w3m || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y w3m)",
            checkInstalledCommand = "which w3m",
            launchUrl = null
        ),
        LinuxPackage(
            id = "lynx",
            name = "Lynx Terminal Web Browser",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Classic, highly configurable text-based web browser.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y lynx || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y lynx)",
            checkInstalledCommand = "which lynx",
            launchUrl = null
        ),
        LinuxPackage(
            id = "links2",
            name = "Links2 Web Browser",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Web browser running in text and graphics mode for fast browsing without heavyweight engines.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y links2 || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y links2)",
            checkInstalledCommand = "which links2",
            launchUrl = null
        ),
        LinuxPackage(
            id = "taskwarrior",
            name = "Taskwarrior Task Manager",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Feature-rich command-line todo list manager that scales from simple tasks to complex GTD.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y taskwarrior || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y taskwarrior)",
            checkInstalledCommand = "which task",
            launchUrl = null
        ),
        LinuxPackage(
            id = "cmatrix",
            name = "CMatrix Matrix Animation",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Simulates the display from The Matrix movies in your terminal in glorious green text.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y cmatrix || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y cmatrix)",
            checkInstalledCommand = "which cmatrix",
            launchUrl = null
        ),
        LinuxPackage(
            id = "sl",
            name = "SL (Steam Locomotive)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Steam Locomotive runs across your screen if you mistakenly type 'sl' instead of 'ls'.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y sl || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y sl)",
            checkInstalledCommand = "which sl",
            launchUrl = null
        ),
        LinuxPackage(
            id = "cowsay",
            name = "Cowsay Talking Cow",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Configurable talking cow ASCII banner generator.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y cowsay || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y cowsay)",
            checkInstalledCommand = "which cowsay",
            launchUrl = null
        ),
        LinuxPackage(
            id = "fortune-mod",
            name = "Fortune Epigrams",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Prints a random, hopefully interesting, adage or quote in your terminal.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y fortune-mod || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y fortune-mod)",
            checkInstalledCommand = "which fortune",
            launchUrl = null
        ),
        LinuxPackage(
            id = "figlet",
            name = "FIGlet Large Text Banners",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Program for making large letters out of ordinary text characters.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y figlet || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y figlet)",
            checkInstalledCommand = "which figlet",
            launchUrl = null
        ),
        LinuxPackage(
            id = "toilet",
            name = "TOIlet Colourful Text Banner",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Display colour text and large colourful banners in terminal with unicode support.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y toilet || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y toilet)",
            checkInstalledCommand = "which toilet",
            launchUrl = null
        ),
        LinuxPackage(
            id = "lolcat",
            name = "Lolcat Rainbow Styler",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Rainbow coloring effect for text in Linux terminal console.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y lolcat || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y lolcat)",
            checkInstalledCommand = "which lolcat",
            launchUrl = null
        ),
        LinuxPackage(
            id = "util-linux",
            name = "Util-linux (lsblk, findmnt, blkid)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Block device, mount and system reporting tools used to inspect what storage the kernel can see.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y util-linux || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y util-linux)",
            checkInstalledCommand = "which lsblk && which findmnt",
            launchUrl = null
        ),
        LinuxPackage(
            id = "e2fsprogs",
            name = "E2fsprogs (mkfs.ext4, fsck)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "ext2/3/4 filesystem tools. Formatting needs a block device this app cannot reach without root.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y e2fsprogs || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y e2fsprogs)",
            checkInstalledCommand = "which mkfs.ext4",
            launchUrl = null
        ),
        LinuxPackage(
            id = "dosfstools",
            name = "Dosfstools (mkfs.fat, fsck.fat)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "FAT/exFAT-adjacent utilities for FAT volumes. Useful for repairing images and loopback files.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y dosfstools || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y dosfstools)",
            checkInstalledCommand = "which mkfs.fat",
            launchUrl = null
        ),
        LinuxPackage(
            id = "exfatprogs",
            name = "exfatprogs (mkfs.exfat)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Modern exFAT tools. Creating exFAT needs a block device; reading exFAT that Android already mounted works at /mnt.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y exfatprogs || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y exfatprogs)",
            checkInstalledCommand = "which mkfs.exfat",
            launchUrl = null
        ),
        LinuxPackage(
            id = "ntfs-3g",
            name = "NTFS-3G (mkntfs)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "NTFS read/write tooling. Mounting NTFS yourself requires root; Android-mounted volumes appear at /mnt.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y ntfs-3g || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y ntfs-3g)",
            checkInstalledCommand = "which mkntfs",
            launchUrl = null
        ),
        LinuxPackage(
            id = "mtools",
            name = "Mtools (mcopy, mdir)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Access FAT volumes and disk images without mounting them — the closest non-root equivalent to a pendrive reader.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y mtools || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y mtools)",
            checkInstalledCommand = "which mcopy",
            launchUrl = null
        ),
        LinuxPackage(
            id = "usbutils",
            name = "usbutils (lsusb)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Lists USB devices visible to the container. Android does not expose /dev/bus/usb to unrooted apps, so this can be empty.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y usbutils || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y usbutils)",
            checkInstalledCommand = "which lsusb",
            launchUrl = null
        ),
        LinuxPackage(
            id = "time",
            name = "GNU time",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Reports elapsed wall time, user/system CPU time and peak memory for any command.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y time || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y time)",
            checkInstalledCommand = "which time && test -x /usr/bin/time",
            launchUrl = null
        ),
        LinuxPackage(
            id = "tzdata",
            name = "Timezone Data (zoneinfo)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "The zoneinfo database Ubuntu reads for 'date', cron and log timestamps. AnLix links /etc/localtime into it.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y tzdata || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y tzdata)",
            checkInstalledCommand = "test -f /usr/share/zoneinfo/Etc/UTC && test -f /usr/share/zoneinfo/Asia/Dhaka && dpkg-query -W -f='\${Status}' tzdata 2>/dev/null | grep -q 'install ok installed'",
            launchUrl = null
        ),
        LinuxPackage(
            id = "locales",
            name = "GNU Locales (locale-gen)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "Builds the locale data behind LANG/LC_ALL so programmes can sort, collate and translate text correctly.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y locales || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y locales)",
            checkInstalledCommand = "test -x /usr/sbin/locale-gen || which locale-gen",
            launchUrl = null
        ),
        LinuxPackage(
            id = "udisks2",
            name = "udisks2 (udisksctl)",
            category = PackageCategory.UTILITIES,
            version = "Latest",
            description = "The daemon that automounts removable media is not reachable under PRoot, so udisksctl reports no drives here; 'anlix storage list' is the working route.",
            installCommand = "sudo apt-get -o DPkg::Lock::Timeout=60 install -y udisks2 || ((sudo apt-get -o DPkg::Lock::Timeout=60 update || true) && sudo apt-get -o DPkg::Lock::Timeout=60 install -y udisks2)",
            checkInstalledCommand = "which udisksctl",
            launchUrl = null
        )
        )
    }
}
