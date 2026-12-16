<div align="center">

  <img src="MobileLinux/app/src/main/res/drawable/ic_app_logo.png" alt="AnLix Logo" width="180" height="180" />

  # AnLix

  **Authentic Ubuntu 24.04 LTS (ARM64) Linux Workstation for Android**

  [![License: Apache 2.0](https://img.shields.io/badge/License-Apache%202.0-3FB950.svg)](LICENSE)
  [![Platform](https://img.shields.io/badge/Platform-Android%208.0%2B-3DDC84.svg?logo=android&logoColor=white)](https://github.com/udoymistry2024/AnLix/releases)
  [![OS: Ubuntu 24.04 LTS](https://img.shields.io/badge/Ubuntu-24.04%20LTS-E95420.svg?logo=ubuntu&logoColor=white)](https://ubuntu.com)
  [![Architecture](https://img.shields.io/badge/Arch-ARM64%20(arm64--v8a)-007ACC.svg)](#requirements)
  [![Release](https://img.shields.io/badge/Release-v0.0.1-3FB950.svg)](https://github.com/udoymistry2024/AnLix/releases/tag/v0.0.1)

  <p align="center">
    <a href="#key-features">Key Features</a> •
    <a href="#quick-start">Quick Start</a> •
    <a href="#architecture">Architecture</a> •
    <a href="#building-from-source">Build from Source</a> •
    <a href="#migration-from-mobilelinux">Migration</a> •
    <a href="#license">License</a>
  </p>

</div>

---

## Overview

**AnLix** (`com.anlix.shell`) turns your Android smartphone or tablet into an authentic **Ubuntu 24.04 LTS (Noble Numbat) ARM64** Linux workstation — **no root required**. Unlike Bionic-only terminal environments, AnLix runs a real **glibc GNU/Linux userland** via PRoot (or kernel `chroot` on rooted devices), giving you compatibility with standard Ubuntu APT packages, compilers, Node.js, Python/Conda data-science stacks, and desktop tools.

---

## Key Features

- **Authentic Ubuntu 24.04 LTS ARM64 Userland:** Real `glibc` environment with official Ubuntu `apt` repositories, pre-configured `ubuntu@anlix` shell, timezone sync, and auto-bootstrapped essential CLI tools.
- **Rootless PRoot + Rooted Chroot:** Runs unprivileged in user space with PRoot (`--root-id`, `--link2symlink`, `--sysvipc`, `/dev/shm`), and supports `chroot` on rooted devices.
- **Multi-Session Terminal Emulator:** Custom VT100/`xterm-256color` canvas renderer, tmux-style session drawer, 40+ mobile extra keys, alternate screen + scroll margins (`nano`, `vim`, `htop`, `tmux`), and chunk-safe UTF-8 decoding with Bengali/CJK/emoji & IME composition support.
- **Built-in Code IDE & `.mle` Extensions:** Ace Editor with multi-tab editing, file tree, crash-safe drafts, polyglot runner (`CodeRunner`), persistent Python kernel (`kernel_runner.py`), and `.mle` plugin support.
- **XFCE4 Desktop & Jupyter (Loopback Only):** Full XFCE4 desktop over TigerVNC (`127.0.0.1:5901`) with trackpad/OTG gestures, plus Jupyter Notebook/Lab (`127.0.0.1:8888`, XSRF enabled) — bound exclusively to loopback.
- **Built-in Package Store (390+ Tools):** Curated package catalog across 7 categories with background install/uninstall queue, live progress parsing, and wake-lock persistence.
- **Integrated Dev Browser:** Multi-tab Chromium WebView with Eruda mobile DevTools, force dark mode, SQLite history, and mobile Jupyter UX patches.
- **Device Bridge (`anlix` CLI) & Storage/USB (`/mnt`):** Query battery, network, and storage (`anlix storage list`), send notifications, adjust brightness/volume, set wallpaper, and bind-mount or import external volumes.
- **Background Foreground Service:** Keeps long-running servers, builds, and terminal sessions alive when switching apps or turning off the screen.

---

## Requirements

- **OS:** Android 8.0 (API 26) or newer (targets Android 15 / API 35)
- **CPU:** ARM64 (`arm64-v8a`) device
- **Storage:** ~5 GB free internal storage for rootfs extraction and packages

---

## Quick Start

1. Download **`AnLix_v0.0.1.apk`** from [**GitHub Releases**](https://github.com/udoymistry2024/AnLix/releases/tag/v0.0.1).
2. Install the APK and open **AnLix**.
3. Follow the first-run setup wizard (grant storage/all-files access if you want `/sdcard` mapped to shared phone storage, plus optional notifications and battery exemption).
4. Once extraction completes, you land in the Ubuntu shell:
   ```bash
   ubuntu@anlix:~$ uname -a
   ```

---

## Architecture

```mermaid
graph TD
    A[Android OS / Bionic] --> B[AnLix Android App - Kotlin]
    B --> C[TerminalView + TerminalBuffer]
    B --> D[Code IDE - Ace Editor & .mle Extensions]
    B --> E[Dev Browser & VNC Desktop Client]
    B --> F[LinuxService & PackageInstallationManager]
    B --> G[Container Layer: PRoot / Root Chroot]
    G --> H[Ubuntu 24.04 LTS ARM64 glibc Userland]
    H --> I[Bash / APT / Python / Node / GCC / XFCE4 / Jupyter]
```

More technical details, release checklists, and Android configuration notes live in [`MobileLinux/README.md`](MobileLinux/README.md) and [`MobileLinux/docs/`](MobileLinux/docs/).

---

## Building from Source

### Prerequisites
- **JDK 17**
- **Android SDK** Platform 35 & Build-Tools `35.0.0`
- **Git LFS** (required for the bundled 157 MB Ubuntu rootfs `ubuntu-24.04-arm64-minimal.tar.xz`)

### Commands

```bash
git clone https://github.com/udoymistry2024/AnLix.git
cd AnLix
git lfs pull
cd MobileLinux

# Debug APK + unit tests
./gradlew :app:testDebugUnitTest :app:assembleDebug

# Signed release build (requires keystore outside the repo)
export ML_KEYSTORE_PATH=/secure/path/anlix-release.jks
export ML_KEYSTORE_PASSWORD='...'
export ML_KEY_PASSWORD='...'
export ML_KEY_ALIAS=anlix
./gradlew :app:assembleRelease :app:bundleRelease
```

---

## Migration from MobileLinux

AnLix uses the application ID `com.anlix.shell` (replacing `com.mobilelinux` and `com.mobilelinux.shell`), so it installs alongside older MobileLinux builds rather than updating in place. See [`MobileLinux/docs/MIGRATION-2.0.md`](MobileLinux/docs/MIGRATION-2.0.md) for workspace export/import instructions.

---

## License

Licensed under the **Apache License, Version 2.0**. See [`LICENSE`](LICENSE) for the full text.

Terminal emulator components are inspired by [Termux](https://github.com/termux/termux-app) (Apache 2.0).
