<div align="center">

  <img src="AnLix/app/src/main/res/drawable/ic_app_logo.png" alt="AnLix Logo" width="180" height="180" />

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
- **Built-in Code IDE & `.alx` Extensions:** Ace editor with multi-tab editing, project drawer with copy/cut/paste/multi-select, whole-project search & replace, Git panel, command palette, formatter, Python + TypeScript/JavaScript language servers (IntelliSense, diagnostics, go-to-definition), crash-safe drafts, and `.alx` extensions (custom editors such as Jupyter notebooks, commands, themes, icon themes) with strict install validation and per-extension permissions.
- **XFCE4 Desktop & Jupyter (Loopback Only):** Full XFCE4 desktop over TigerVNC (`127.0.0.1:5901`) with trackpad/OTG gestures, plus Jupyter Notebook/Lab (`127.0.0.1:8888`, XSRF enabled) — bound exclusively to loopback.
- **Libraries Package Store (400 Tools):** Curated catalog with background install/uninstall queue, live progress, verified install/uninstall detection, and wake-lock persistence. The XFCE4 desktop is optional and installs from here.
- **Integrated Dev Browser:** Multi-tab Chromium WebView with native editable DevTools (elements, console, network, storage), desktop-site mode, and history-based address suggestions.
- **Built-in File Manager:** Browse Ubuntu home, phone storage and OTG/SD volumes; copy/move/rename/delete with conflict handling, search, properties, image/audio/video viewers, and share/export.
- **Muse Bridge:** Optional key-only SSH server inside Ubuntu (port 2222) so your own Muse can connect over your Tailscale network. No embedded keys — you paste your Muse's public key.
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
    B --> D[Code IDE - Ace Editor & .alx Extensions]
    B --> E[Dev Browser & VNC Desktop Client]
    B --> F[LinuxService & PackageInstallationManager]
    B --> G[Container Layer: PRoot / Root Chroot]
    G --> H[Ubuntu 24.04 LTS ARM64 glibc Userland]
    H --> I[Bash / APT / Python / Node / GCC / XFCE4 / Jupyter]
```

More technical details, release checklists, and Android configuration notes live in [`AnLix/README.md`](AnLix/README.md) and [`AnLix/docs/`](AnLix/docs/).

---

## Building from Source

### Prerequisites
- **JDK 17**
- **Android SDK** Platform 35 & Build-Tools `35.0.0`
- **Git LFS** (required for the bundled slim Ubuntu rootfs (~75 MB, desktop packages install later from Libraries) `ubuntu-24.04-arm64-minimal.tar.xz`)

### Commands

```bash
git clone https://github.com/udoymistry2024/AnLix.git
cd AnLix
git lfs pull
cd AnLix

# Debug APK + unit tests
./gradlew :app:testDebugUnitTest :app:assembleDebug

# Signed release build (requires keystore outside the repo)
export ANLIX_KEYSTORE_PATH=/secure/path/anlix-release.jks
export ANLIX_KEYSTORE_PASSWORD='...'
export ANLIX_KEY_PASSWORD='...'
export ANLIX_KEY_ALIAS=anlix
./gradlew :app:assembleRelease :app:bundleRelease
```

---

## Origin

**AnLix was created by Udoy Mistry.** He started this project to bring a real
Ubuntu workstation — terminal, code editor, desktop, package store, and file
manager — together in one Android app. AnLix is the original foundation; if
you build on it, keep the attribution in [`NOTICE`](NOTICE) as the Apache
License requires.

## License

Licensed under the **Apache License, Version 2.0**. See [`LICENSE`](LICENSE) for the full text.
Copyright 2026 Udoy Mistry. Derivative works must retain the [`NOTICE`](NOTICE) attribution.

The **AnLix name and logo are trademarks of Udoy Mistry** and are not licensed
under Apache 2.0 — see [`TRADEMARK.md`](TRADEMARK.md).

Terminal emulator components are inspired by [Termux](https://github.com/termux/termux-app) (Apache 2.0).
