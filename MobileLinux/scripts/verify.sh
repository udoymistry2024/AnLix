#!/usr/bin/env bash
# Static pre-release checks that do not require a device or signing key.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

echo "[1/9] Verifying bundled Ubuntu rootfs checksum"
(
    cd app/src/main/assets/ubuntu-rootfs
    test -f ubuntu-24.04-arm64-minimal.tar.xz
    sha256sum -c rootfs.sha256
)

echo "[2/9] Checking 16 KB ELF alignment"
set +e
bash scripts/check-elf-alignment.sh
alignment_status=$?
set -e
if [ "$alignment_status" -eq 2 ]; then
    echo "WARNING: readelf is unavailable; alignment check skipped locally."
elif [ "$alignment_status" -ne 0 ]; then
    exit "$alignment_status"
fi

echo "[3/9] Checking that no signing material is committed"
if find . \( -path ./build -o -path ./app/build -o -path ./.gradle \) -prune -o \
    \( -name '*.jks' -o -name '*.keystore' \) -print | grep -q .; then
    echo "FAIL: a keystore file was found in the working tree" >&2
    exit 1
fi

echo "[4/9] Checking permissions (storage + battery exemption allowed; audio/camera forbidden)"
if grep -Eq 'RECORD_AUDIO|android\.permission\.CAMERA' \
    app/src/main/AndroidManifest.xml; then
    echo "FAIL: AndroidManifest.xml requests a restricted permission" >&2
    exit 1
fi
grep -q 'MANAGE_EXTERNAL_STORAGE' app/src/main/AndroidManifest.xml || {
    echo "FAIL: all-files storage access permission is missing" >&2
    exit 1
}
grep -q 'REQUEST_IGNORE_BATTERY_OPTIMIZATIONS' app/src/main/AndroidManifest.xml || {
    echo "FAIL: battery exemption permission is missing" >&2
    exit 1
}
# Every Manifest.permission.X the bridge touches must be declared, otherwise the
# call throws SecurityException at runtime instead of degrading honestly.
missing_permissions=0
while read -r permission; do
    if ! grep -q "android.permission.$permission\"" app/src/main/AndroidManifest.xml; then
        echo "FAIL: $permission is used in code but not declared in AndroidManifest.xml" >&2
        missing_permissions=1
    fi
done < <(
    grep -rhoE 'Manifest\.permission\.[A-Z_0-9]+' \
        app/src/main/java/com/mobilelinux/device app/src/main/java/com/mobilelinux/util \
        | sed 's/Manifest\.permission\.//' | sort -u
)
if [ "$missing_permissions" -ne 0 ]; then
    exit 1
fi

echo "[5/9] Checking AnLix package identity and brand assets"
grep -q 'applicationId = "com.anlix.shell"' app/build.gradle.kts || {
    echo "FAIL: applicationId is not com.anlix.shell" >&2
    exit 1
}
grep -q '<string name="app_name">AnLix</string>' app/src/main/res/values/strings.xml || {
    echo "FAIL: app_name is not AnLix" >&2
    exit 1
}
grep -q 'android:name=".AnLixApp"' app/src/main/AndroidManifest.xml || {
    echo "FAIL: manifest does not use .AnLixApp" >&2
    exit 1
}
for density in mdpi hdpi xhdpi xxhdpi xxxhdpi; do
    for icon in ic_launcher.png ic_launcher_round.png ic_launcher_foreground.png; do
        test -f "app/src/main/res/mipmap-$density/$icon" || {
            echo "FAIL: missing mipmap-$density/$icon" >&2
            exit 1
        }
    done
done
test -f app/src/main/res/drawable/ic_app_logo.png || {
    echo "FAIL: missing drawable/ic_app_logo.png" >&2
    exit 1
}
test ! -e app/src/main/res/raw/mobilelinux_logo.svg || {
    echo "FAIL: legacy res/raw/mobilelinux_logo.svg still exists" >&2
    exit 1
}

echo "[6/9] Checking package store and browser hardening"
if grep -rn 'dpkg/updates' app/src/main; then
    echo "FAIL: dpkg journal deletion must not be emitted" >&2
    exit 1
fi
if grep -rn 'substringAfter("pkg-install-python")' app/src/main; then
    echo "FAIL: wrapper arguments must be parsed by PackageCompat" >&2
    exit 1
fi
grep -q 'importlib.util.find_spec' \
    app/src/main/java/com/mobilelinux/model/PackageRepository.kt || {
    echo "FAIL: batch package check no longer uses find_spec" >&2
    exit 1
}
grep -q 'getManualInstallCommand' \
    app/src/main/java/com/mobilelinux/model/PackageRepository.kt || {
    echo "FAIL: manual install command helper is missing" >&2
    exit 1
}
grep -q 'ensure-node' app/src/main/java/com/mobilelinux/runtime/UbuntuRuntime.kt || {
    echo "FAIL: ensure-node wrapper is missing" >&2
    exit 1
}
grep -q -- '--ignore-installed' app/src/main/java/com/mobilelinux/runtime/UbuntuRuntime.kt || {
    echo "FAIL: pip installer must retry when apt owns a Python package without a RECORD file" >&2
    exit 1
}
test -f app/src/main/assets/scripts/desktop-mode.js || {
    echo "FAIL: desktop-mode.js asset is missing" >&2
    exit 1
}
grep -q 'addDocumentStartJavaScript' \
    app/src/main/java/com/mobilelinux/ui/DevBrowserActivity.kt || {
    echo "FAIL: desktop-mode document-start script is not wired" >&2
    exit 1
}
grep -q 'getDefaultUserAgent' \
    app/src/main/java/com/mobilelinux/ui/DevBrowserActivity.kt || {
    echo "FAIL: default user agent is not captured explicitly" >&2
    exit 1
}
grep -q 'policy-rc.d' app/src/main/java/com/mobilelinux/runtime/UbuntuRuntime.kt || {
    echo "FAIL: the runtime must install policy-rc.d" >&2
    exit 1
}

echo "[7/9] Checking for stale brand strings"
if grep -rniE 'mobilelinux' \
    app/src/main/res \
    app/src/main/assets/scripts \
    app/src/main/assets/editor \
    | grep -v 'com\.mobilelinux' | grep -q .; then
    echo "FAIL: legacy MobileLinux brand string found in user-visible files" >&2
    grep -rniE 'mobilelinux' app/src/main/res app/src/main/assets/scripts app/src/main/assets/editor \
        | grep -v 'com\.mobilelinux' >&2 || true
    exit 1
fi
# Uppercase wire/env tokens (ANLIX-REQ, ANLIX_SESSION, ANLIXCHK) are machine protocol,
# not brand prose, so only human-visible spellings are policed here.
brand_exclusions='ANLIX[_-][A-Z]|ANLIXCHK|ANLIX_[A-Z_]+='
if grep -rnE 'Anlix|ANLIX' \
    app/src/main/res \
    app/src/main/java \
    app/src/main/assets \
    | grep -vE "$brand_exclusions" \
    | grep -q .; then
    echo "FAIL: brand spelling must be exactly AnLix" >&2
    grep -rnE 'Anlix|ANLIX' app/src/main/res app/src/main/java app/src/main/assets \
        | grep -vE "$brand_exclusions" >&2 || true
    exit 1
fi

echo "[8/9] Checking the green AnLix accent is used instead of blue chrome"
blue_accent='accent_blue|accent_cyan|58A6FF|1F6FEB|388BFD|90CAF9|1976D2|0D47A1|1565C0|39C5CF|56D4DD'
if grep -rniE "$blue_accent" \
    app/src/main/res/layout \
    app/src/main/res/drawable \
    app/src/main/res/values/themes.xml \
    app/src/main/java \
    app/src/main/assets/editor/index.html \
    app/src/main/assets/scripts/jupyter-mobile-patch.js \
    2>/dev/null | grep -vE 'TerminalColors\.kt|ic_file_' | grep -q .; then
    echo "FAIL: blue accent found in AnLix UI chrome; green (ide_accent / accent_green) is required" >&2
    grep -rniE "$blue_accent" \
        app/src/main/res/layout app/src/main/res/drawable app/src/main/res/values/themes.xml \
        app/src/main/java app/src/main/assets/editor/index.html \
        app/src/main/assets/scripts/jupyter-mobile-patch.js \
        2>/dev/null | grep -vE 'TerminalColors\.kt|ic_file_' | head -20 >&2
    exit 1
fi

echo "[9/9] Checking the Downloads screen stays a three-tab strip"
for tab in tab_installed tab_installing tab_error; do
    grep -q "android:id=\"@+id/$tab\"" app/src/main/res/layout/activity_package_queue.xml || {
        echo "FAIL: the Downloads screen is missing the $tab tab" >&2
        exit 1
    }
done
if grep -rEn 'TabLayout|ViewPager2|FragmentStateAdapter' app/src/main/java app/src/main/res/layout | grep -q .; then
    echo "FAIL: this app filters lists with MaterialButton pills; TabLayout/ViewPager2 are not used" >&2
    grep -rEn 'TabLayout|ViewPager2|FragmentStateAdapter' app/src/main/java app/src/main/res/layout >&2 || true
    exit 1
fi
for affordance in tv_row_percent btn_row_copy; do
    grep -q "android:id=\"@+id/$affordance\"" app/src/main/res/layout/item_queue_row.xml || {
        echo "FAIL: the Downloads rows are missing the $affordance view" >&2
        exit 1
    }
done
# A log shown as raw pip repaint noise buries the failure reason under "14.4/14.4 MB 2.7".
for wired in app/src/main/java/com/mobilelinux/ui/PackageQueueActivity.kt \
             app/src/main/java/com/mobilelinux/service/PackageInstallationManager.kt; do
    grep -q 'InstallLogFormat' "$wired" || {
        echo "FAIL: $(basename "$wired") handles installer logs without cleaning them" >&2
        exit 1
    }
done

echo "All static checks passed."
echo "Next: ./gradlew :app:testDebugUnitTest :app:lintRelease"
