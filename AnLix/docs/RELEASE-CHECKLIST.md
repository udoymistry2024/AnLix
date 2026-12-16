# AnLix release and manual testing checklist

Run the automated checks first:

```bash
bash scripts/verify.sh
./gradlew :app:testDebugUnitTest
./gradlew :app:lintRelease
```

`scripts/verify.sh` checks the bundled rootfs checksum, 16 KB ELF alignment of
the native libraries, that no keystore is present, that restricted Play
permissions have not crept back into the manifest, and that the AnLix brand and
package identity are intact.

## Signed build

```bash
export ML_KEYSTORE_PATH=/secure/path/mobilelinux-release.jks
export ML_KEYSTORE_PASSWORD='...'
export ML_KEY_PASSWORD='...'
export ML_KEY_ALIAS=mobilelinux          # existing 2.0 upload key, not rotated
./gradlew :app:assembleRelease :app:bundleRelease
```

Verify the artifacts:

```bash
APK=app/build/outputs/apk/release/app-release.apk
"$ANDROID_HOME/build-tools/35.0.0/zipalign" -c -P 16 -v 4 "$APK"
"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --print-certs "$APK"
"$ANDROID_HOME/build-tools/35.0.0/aapt" dump badging "$APK" | grep -E "package|application-label|native-code|uses-permission"
unzip -l "$APK" | grep ubuntu-24.04-arm64-minimal.tar.xz
```

Expected: application id `com.anlix.shell`, label `AnLix`, only `arm64-v8a`
native code, no camera/microphone/audio permissions, `MANAGE_EXTERNAL_STORAGE`
plus legacy read/write storage declared, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`
declared, the 164,766,524-byte rootfs asset present, and the signing certificate
matching the existing 2.0 upload key.

## Manual checklist (physical ARM64 device)

- [ ] Fresh install; launcher shows **AnLix** with the new logo (circle and
      squircle masks), and the setup screen shows the new logo.
- [ ] Complete setup without leaving the app (force-stop during extraction,
      relaunch, setup resumes/restarts cleanly).
- [ ] Open terminal: prompt is `ubuntu@anlix`, `hostname` prints `anlix`, and
      `~/AnLix` / `/sdcard/AnLix` both exist.
- [ ] Grant all-files access from setup, Settings, or the prompt; open terminal
      without leaving the app and confirm `ls /sdcard/Download` lists real phone
      folders. Sessions should restart automatically after the grant; without
      the grant the terminal falls back to the app workspace.
- [ ] Settings → Permissions & access shows the live state of phone storage,
      notifications, background running, and the foreground service, and opens
      Android App info. Confirm the battery exemption request appears once.
- [ ] Run `uname -a`, `apt update`, install `curl` and `python3-pip`; output is
      prefixed `[AnLix]` and progress reaches 100% only on real success.
- [ ] Type Bangla/CJK text and emoji at a prompt and in `nano`; characters are
      not corrupted or duplicated while using an IME with composition.
- [ ] Pinch-zoom and rotate the device; terminal does not spam resize and the
      text wraps correctly afterwards.
- [ ] Start VNC and Jupyter; confirm inside Ubuntu with
      `ss -tlnp | grep -E '5901|8888'` that both bind `127.0.0.1` only.
- [ ] Install a `.mle` extension without permissions; `executeLinuxCommand`
      is rejected. Install an archive containing `../evil`; import is rejected.
- [ ] Edit a file in Code IDE, switch tabs, background the app, kill the app;
      reopen and confirm the draft is restored.
- [ ] Run a long command in a terminal background session; return after several
      minutes; session is alive and the wake lock is released while idle.
- [ ] Close the app and reopen; the restore-sessions prompt restores sessions.
- [ ] Reboot the device; boot restore recreates sessions if enabled.
- [ ] Export a workspace, uninstall, reinstall, and import it via
      Settings → Import files.
- [ ] Legacy migration: with an existing app-scoped `MobileLinux/` workspace,
      launch AnLix and confirm it appears as `AnLix/` without data loss.
- [ ] Notification title reads **AnLix**.
- [ ] Old MobileLinux app remains installed until AnLix export/import is
      verified; then uninstall it.
