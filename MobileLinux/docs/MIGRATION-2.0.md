# Migrating from MobileLinux to AnLix 2.0

## Why the app id changed

AnLix 2.0 is published as a **new application** (`com.anlix.shell`). It replaces
two MobileLinux packages:

- MobileLinux 1.x — application id `com.mobilelinux`. Its signing key was
  committed to the public repository and must be treated as compromised.
- Earlier MobileLinux 2.0 builds — application id `com.mobilelinux.shell`.

Neither package can update in place to AnLix, so Android installs AnLix alongside
them. This also gives you a chance to export your work before uninstalling the
old app. AnLix reuses the 2.0 upload key; that key was never published.

## What changed for users

| Area | MobileLinux | AnLix 2.0 |
|---|---|---|
| App name | MobileLinux | **AnLix** |
| Application id | `com.mobilelinux` (1.x)<br>`com.mobilelinux.shell` (2.0) | `com.anlix.shell` |
| Architecture | arm64 + armv7 claims (1.x) | **arm64-v8a only** |
| Linux hostname | `mobilelinux` | `anlix` |
| Shell prompt | `root@mobilelinux` | `ubuntu@anlix` |
| Workspace | `/sdcard/MobileLinux` | `/sdcard/AnLix` (also `~/AnLix`) |
| VNC | `0.0.0.0:5901`, no password (1.x) | `127.0.0.1:5901` only, no password |
| Jupyter | `0.0.0.0:8888`, empty token, XSRF off (1.x) | `127.0.0.1:8888` only, XSRF on |
| Storage | All-files / MANAGE_EXTERNAL_STORAGE (1.x) | All-files access when the user grants it, app workspace fallback, SAF import/export |
| External volumes | none | `/mnt` (live bind where Android allows it, capped copy otherwise), `anlix storage list` |
| Device control | none | `anlix` bridge: battery/net/notify/vibrate/volume/brightness/wallpaper real, radio toggles panel-based unless adb-granted |
| Ubuntu tools | nothing beyond the minimal tarball | Timezone-correct clock, auto-installed essential set, self-installing command wrappers |
| Extensions | Unrestricted JS bridge (1.x) | Declared permissions + path sandbox |

VNC and Jupyter deliberately have no password/token (loopback-only by design).
They are only reachable from the phone itself, never from the LAN.

## Ubuntu parity on an existing install

The minimal Ubuntu 24.04 tarball AnLix ships has no editor, no `less`, no `git`,
no `gpg`, no C toolchain, an empty `apt` index and a clock pinned to `Etc/UTC`.
2.1 closes that from the app side, so **no reinstall is needed**:
`ensureParityBootstrap()` re-applies the timezone link, the essential package
set and the command wrappers to a rootfs that already exists, guarded by the
`/etc/anlix/.parity_v1` marker.

Two consequences worth knowing before upgrading:

- The essential set installs over the network on first launch and is only marked
  complete once the binaries really exist, so a phone that is offline keeps
  trying on the next session rather than recording a false success.
- Old installs used the `am start` fallback for `xdg-open`, which never worked
  because `/system` is not bind-mounted into the container. It is gone;
  `xdg-open` is now a thin `anlix browser open` wrapper, and the bridge is hosted
  by `LinuxService` so it keeps answering after the Activity is destroyed.

**Settings → System check** runs the same probe the bootstrap uses, so a suspect
install can be verified without a terminal.

## Moving your files (recommended)

1. **In the old MobileLinux app:** open **Settings → Export workspace** and pick
   a folder (for example `Documents/AnLix-backup`).
2. Install **AnLix 2.0**.
3. Complete the first-run setup.
4. In AnLix: **Settings → Import files**, pick the folder exported in step 1.
   Files are copied into `~/AnLix`.
5. Reinstall any distribution packages you need from the package store.
   The Linux rootfs is extracted from the new APK, so OS packages, Conda
   environments and Jupyter kernels from the old app are not carried over.
6. Uninstall the old app once the backup is verified.

IDE drafts, extension settings and session names from the old app are not
migrated. Copy anything important out of the old app first.

If both apps are installed on the same device, AnLix can also adopt a legacy
workspace folder on first run: an existing app-scoped `MobileLinux/` folder is
renamed to `AnLix/`, and `~/MobileLinux` or `/sdcard/MobileLinux` are used as
fallbacks when `AnLix` does not exist yet. Data owned by another package is not
accessible without export/import.

Grant **all files access** in setup or Settings to see real phone storage in the
terminal. With the grant, `/sdcard` is the shared storage root and the
app-scoped workspace is migrated once to `/sdcard/AnLix`; without it, the
terminal only sees the app-private workspace.

## For maintainers

### Release key

AnLix keeps the existing production upload key — the rebrand does not rotate it:

```bash
export ML_KEYSTORE_PATH=/secure/path/mobilelinux-release.jks
export ML_KEYSTORE_PASSWORD='...'
export ML_KEY_PASSWORD='...'
export ML_KEY_ALIAS=mobilelinux
```

The keystore filename, alias and `ML_*` variable names are unchanged. Never commit
`*.jks`, `*.keystore`, `local.properties` or passwords. The build fails if a
release artifact is requested without signing environment variables:

- `ML_KEYSTORE_PATH`
- `ML_KEYSTORE_PASSWORD`
- `ML_KEY_PASSWORD`
- `ML_KEY_ALIAS` (defaults to `mobilelinux`)

For CI, store the keystore as base64 in the `ML_KEYSTORE_BASE64` secret together
with `ML_KEYSTORE_PASSWORD`, `ML_KEY_PASSWORD` and `ML_KEY_ALIAS`.

### Play Console

1. Create a new app **AnLix** with application id `com.anlix.shell` and enroll in
   **Play App Signing**, using the existing keystore as the upload key.
2. Complete data safety: no analytics, no telemetry; VNC/Jupyter are loopback
   only.
3. Publish 2.0.0 (versionCode 1) and add a "replaced by AnLix" note to the old
   MobileLinux listings.
4. Keep the old listings installable for a transition period so users can export
   their workspace, then unpublish them.

Play re-signs distributed builds with Google's app-signing key, so the Play APK
signature differs from the sideload APK signed with the upload key.

### Old signing key

The repository previously contained `mobilelinux.jks` and its password. Treat
that 1.x key as compromised. Removing the file is not enough if the repository
has history; rewriting history/force-pushing is a destructive operation and
should only be done with an owner-approved backup of the repository.
