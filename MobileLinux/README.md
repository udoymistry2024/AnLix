# AnLix

**Ubuntu 24.04 ARM64 on Android — Premium tmux-like Terminal App**

একটি অ্যান্ড্রয়েড অ্যাপ্লিকেশন যা আপনার মোবাইল ফোনকে সরাসরি একটি Ubuntu Linux সার্ভারে পরিণত করে।

> **Version 2.0.0** — new application ID `com.anlix.shell`, ARM64-only. The 2.0
> upload key is reused; the previous package was `com.mobilelinux.shell`.
> Migrating from MobileLinux? See [docs/MIGRATION-2.0.md](docs/MIGRATION-2.0.md).

---

## Screenshots

```
┌────────────────────────────────────────────────┐
│ [≡] AnLix — Main        [+New] [⚙]             │
├────────────────────────────────────────────────┤
│┌──────────┐  ╔════════════════════════════════╗│
││Sessions  │  ║                                ║│
││          │  ║  ┌─[AnLix]─[ubuntu@anlix]       ║│
││▐ Main    │  ║  └─$ uname -a                  ║│
││  Session2│  ║  Linux anlix 5.15.0-android    ║│
││  debug   │  ║  aarch64                       ║│
││          │  ║                                ║│
││+ New     │  ║  ┌─[AnLix]─[ubuntu@anlix]       ║│
││          │  ║  └─$ python3 --version         ║│
│└──────────┘  ║  Python 3.12.4                 ║│
│              ╚════════════════════════════════╝│
├────────────────────────────────────────────────┤
│[ESC][Tab][Ctrl][↑][↓][←][→][C-c][|][~][/]..    │
└────────────────────────────────────────────────┘
```

---

## Features

- 🐧 **Real Ubuntu 24.04 LTS ARM64** — authentic Linux environment (rootfs bundled in the APK)
- 🔓 **Root + Rootless** — proot (non-rooted) and chroot (rooted) support
- 📟 **tmux-like UI** — left drawer sidebar, multiple sessions
- 🔑 **sudo works** — proot `--root-id` + fake-sudo wrapper
- ⌨️ **40+ extra keys** — Ctrl, Alt, Tab, arrows, symbols
- 🧠 **UTF-8 correct terminal** — incremental decoder (Bangla/CJK/emoji survive chunk boundaries), wide-character cells, combining marks, IME composition without double input
- 🔋 **Background persistence** — foreground service + scoped wake lock; sessions and shell history are restored after a restart
- 🧩 **Code IDE** — Ace editor with `.mle` extensions, permission-gated JS bridge, autosave/draft recovery
- 🖥️ **XFCE4 desktop + Jupyter** — served on `127.0.0.1` only (5901 / 8888)
- 📦 **Pre-installed tools** — git, python3, nodejs, tmux, vim; 384-package store
- 🎨 **Premium dark theme** — GitHub-inspired color palette

---

## Project Structure

```
MobileLinux/
├── app/
│   ├── src/main/
│   │   ├── AndroidManifest.xml
│   │   ├── assets/
│   │   │   ├── editor/               ← Ace editor bundle
│   │   │   ├── fonts/                ← JetBrains Mono
│   │   │   ├── scripts/              ← setup, launch, sudo wrapper, desktop/Jupyter scripts
│   │   │   └── ubuntu-rootfs/        ← bundled rootfs tarball + rootfs.sha256
│   │   ├── java/com/mobilelinux/
│   │   │   ├── runtime/              ← UbuntuRuntime, AssetExtractor, RootDetector, setup repository
│   │   │   ├── terminal/             ← PTY sessions, VT100 buffer, UTF-8 decoder, width tables, renderer
│   │   │   ├── ide/                  ← Code IDE + sandboxed .mle extension system
│   │   │   ├── service/              ← foreground services, package installation manager
│   │   │   ├── ui/                   ← activities, fragments, setup wizard
│   │   │   └── util/                 ← storage helper, colors, progress parser
│   │   ├── jniLibs/arm64-v8a/        ← proot, loader, talloc, shmem/getifaddrs shims
│   │   └── res/
│   └── src/test/                     ← unit tests (UTF-8, terminal buffer, extensions, progress)
├── docs/                             ← migration guide + release checklist
├── scripts/                          ← verify.sh + ELF 16 KB alignment check
├── gradle/                           ← Gradle 8.7 wrapper
└── build.gradle.kts
```

The repository folder and the Kotlin namespace (`com.mobilelinux`) keep their
original names; they are internal identifiers and are not user-visible. The
GitHub repo, issue tracker and rootfs download URLs also keep their existing
`MobileLinux` names until the deferred repository rename happens.

---

## Build

### Prerequisites

- JDK 17
- Android SDK Platform 35 + Build-Tools 35.0.0 (`sdkmanager "platforms;android-35" "build-tools;35.0.0"`)
- Git LFS (the 164 MB rootfs is stored via LFS)

### Debug build

```bash
git lfs pull   # only needed if the rootfs is an LFS pointer
./gradlew :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

### Signed release build

Signing credentials are **only** read from environment variables — no keystore or
password is ever committed, and a release build fails fast without them.

```bash
export ML_KEYSTORE_PATH=/secure/path/mobilelinux-release.jks
export ML_KEYSTORE_PASSWORD='...'
export ML_KEY_PASSWORD='...'
export ML_KEY_ALIAS=mobilelinux          # optional, defaults to "mobilelinux"

./gradlew :app:assembleRelease :app:bundleRelease
```

The existing 2.0 upload key is reused for AnLix — the rebrand does not rotate it.
Keystore filenames and the `ML_*` variable names keep their original spelling and
must stay outside the repository.

Key generation (only for a fresh checkout without the existing production key;
keep the keystore **outside** the repo):

```bash
keytool -genkeypair -keystore mobilelinux-release.jks -alias mobilelinux \
  -keyalg RSA -keysize 4096 -validity 10000
```

### Integrity & tests

```bash
# from app/src/main/assets/ubuntu-rootfs/
sha256sum -c rootfs.sha256

./gradlew :app:testDebugUnitTest :app:lintRelease
./scripts/verify.sh          # rootfs hash, no keystore in tree, permission policy
./scripts/check-elf-alignment.sh   # 16 KB page-size compatibility for 64-bit libs
```

CI (`.github/workflows/android.yml`) runs the same checks and produces signed
release artifacts when `ML_KEYSTORE_BASE64` and friends are configured as secrets.
Release steps and the manual ARM64 device checklist are in
[docs/RELEASE-CHECKLIST.md](docs/RELEASE-CHECKLIST.md).

---

## Technical Details

### Root Mode Detection
- `RootDetector.isRooted()` — checks su binary existence
- `RootDetector.canExecuteAsRoot()` — tests actual execution
- Auto-selects proot (non-rooted) or chroot (rooted)

### proot Configuration
```bash
proot --rootfs=/data/user/0/com.anlix.shell/files/ubuntu \
      --root-id \                 # Appear as UID 0 inside container
      --link2symlink \            # Handle symlinks correctly
      --sysvipc \                 # IPC support
      --bind=/proc \
      --bind=/dev \
      --bind=/sys \
      --bind=/storage \
      --bind=<imported volumes>:/mnt \
      --bind=<phone storage>:/sdcard   # primary shared storage when granted
      --kill-on-exit \            # Clean up on exit
      /bin/bash --login
```

### Storage Model
- When the user grants **all files access** (Android 11+:
  `MANAGE_EXTERNAL_STORAGE`; Android 8–10: `WRITE_EXTERNAL_STORAGE`), the real
  shared storage root (`/storage/emulated/0`) is bound as `/sdcard` inside
  Ubuntu. The terminal can then browse every folder on *internal* storage, and
  `/sdcard/AnLix`, `~/AnLix`, `~/sdcard` and `~/downloads` are created for quick
  access.
- `/sdcard` is the **primary emulated volume only**. A removable SD card or an
  OTG pendrive appears as `/storage/<UUID>` and many OEMs do not expose those to
  ordinary apps even with all-files access, so they are not silently promised.
- `/mnt` holds external volumes. Volumes Android reports as directly readable are
  bind-mounted live; everything else is imported by copy. Run
  `anlix storage list` to see each volume, how AnLix can reach it, and whether
  Ubuntu can write to it — the same list Settings → *Storage & USB* shows.
  `lsblk` and `df` inside the container cannot see unbound volumes, so
  `anlix storage list` reads Android's own answer from `/etc/anlix/volumes.json`.
- Importing is a copy into app storage, capped at 2 GB per volume with a
  confirmation, because `/data` also holds the rootfs. A SAF tree has no POSIX
  path, so it cannot be bind-mounted — that is why the two models coexist.
- Without that grant, AnLix falls back to the app-scoped external `AnLix/`
  directory, so the terminal still works but only sees the app workspace.
- An existing app-scoped `AnLix/` (or legacy `MobileLinux/`) workspace is
  migrated once into shared storage the first time access is granted.
- Setup and Settings show the current state and open the system all-files
  access screen. After a new grant, AnLix recreates open terminal sessions so
  `/sdcard` works immediately; on OEMs that only expose storage to a fresh
  process, it relaunches once automatically.
- **Settings → Permissions & access** lists every permission AnLix uses and
  explains where Android hides special access. All-files access appears under
  *Special app access*, not under *App info → Permissions*.
- AnLix asks for a battery optimization exemption (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`)
  during setup and from the permissions screen, so Linux keeps running when the
  screen is off. The request can be declined; nothing else depends on it.
- Import/export via the Storage Access Framework remains available as a
  permission-free path.

### Device Bridge (`anlix`)
Linux cannot reach Android's hardware directly, so `/usr/local/bin/anlix` sends a
one-line request over the container's IPC channel and the app — hosted by
`LinuxService`, not an open Activity — answers it.

| Command | What actually happens |
|---|---|
| `anlix battery`, `net`, `device`, `storage list` | Reads and prints real state |
| `anlix notify <title> <body>`, `vibrate <ms>` | Performs the action |
| `anlix volume get\|set\|mute`, `brightness get\|set` | Performs the action (grants permitting) |
| `anlix wallpaper <path>` | Sets wallpaper from a file under `/sdcard` |
| `anlix bluetooth on`, `open <panel>` | Real system dialog / settings panel |
| `anlix wifi on\|off`, `data`, `airplane`, `bluetooth off` | Opens the system panel and says why |

Android 10+ made `setWifiEnabled()` a no-op for ordinary apps, cellular-data
writes are `@SystemApi`, and airplane mode needs `WRITE_SECURE_SETTINGS`. Those
commands therefore open the relevant panel with an explanation instead of
pretending. With the optional adb grant (`pm grant com.anlix.shell
android.permission.WRITE_SECURE_SETTINGS`), Settings → *Elevated radio toggles*
turns the same commands into real toggles. Nothing is bundled from Shizuku, and
`anlix wifi on` is a no-op claim-free path either way.

Flashlight/torch is deliberately absent: it would require the camera permission,
which AnLix refuses to request.

### Ubuntu Parity
The stock `ubuntu-24.04-arm64-minimal` tarball has no editor, no `less`, no
`git`, no `gpg` and no C toolchain, and its clock is pinned to `Etc/UTC`. On
first launch AnLix:
- repoints `/etc/localtime` and `/etc/timezone` at the phone's timezone;
- installs a broad essential set (`nano less vim-tiny git zip unzip file tree
  htop patch rsync tmux net-tools man-db locales gnupg apt-transport-https
  procps util-linux`) with a 5-minute budget, and only marks itself done after
  the binaries actually exist;
- seeds the `apt` index once, since the tarball ships `/var/lib/apt/lists` empty;
- installs on-demand wrappers so a missing command self-installs rather than
  printing `command not found`.

`ensureParityBootstrap()` re-applies this to installs that predate it, so an
existing rootfs upgrades without a reinstall. **Settings → System check** runs
the same probe the bootstrap uses to verify the result.

### Network Services
- TigerVNC/XFCE4: `-localhost`, `127.0.0.1:5901`, `SecurityTypes None`
  (loopback only, by design — no password).
- JupyterLab/Notebook: `ServerApp.ip = 127.0.0.1`, port `8888`, XSRF protection
  enabled; no network exposure.

### Session Architecture
```
Android App → TerminalFragment
                → output reader coroutine (Dispatchers.IO)
                    ← SessionProcess.inputStream (stdout)
                TerminalView ← incremental UTF-8 decode → VT100 buffer
                              → Canvas render
                ExtraKeysView → sendInput(bytes)
                    → SessionProcess.outputStream (stdin)
```

### Background Survival
```
LinuxService (Foreground)
  + scoped PARTIAL_WAKE_LOCK (released when sessions are idle)
  + START_STICKY
  + stopWithTask=false
  + session metadata persisted → restore prompt on relaunch
```

---

## Migration from MobileLinux

AnLix 2.0 is a new application ID (`com.anlix.shell`), so it installs alongside
the old MobileLinux app instead of updating it. The old app's data — including
the 1.x signing key that was exposed in the repository — is not reused. Export
your workspace from the old app, install AnLix, complete setup, and import the
files. Full steps: [docs/MIGRATION-2.0.md](docs/MIGRATION-2.0.md).

---

## License

Apache License 2.0

Terminal emulator code inspired by [Termux](https://github.com/termux/termux-app) (Apache 2.0).
