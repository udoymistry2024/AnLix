#!/usr/bin/env bash
# Android 15+ devices can use 16 KB memory pages. Every 64-bit shared object
# shipped in the APK must have its PT_LOAD segments aligned to at least 16 KB
# or the app crashes at load time on those devices.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

if ! command -v readelf >/dev/null 2>&1; then
    echo "readelf not found. Install binutils (Linux) or run this check in CI." >&2
    exit 2
fi

status=0
shopt -s nullglob
for lib in app/src/main/jniLibs/*/*.so; do
    # ELF class byte: 1 = 32-bit, 2 = 64-bit. The 16 KB page requirement only
    # applies to 64-bit libraries.
    class_byte="$(od -An -t u1 -j 4 -N 1 "$lib" | tr -d '[:space:]')"
    if [ "$class_byte" != "2" ]; then
        echo "skip 32-bit library: $lib"
        continue
    fi

    while read -r align; do
        value=$((align))
        if [ "$value" -lt 16384 ]; then
            echo "FAIL: $lib has a PT_LOAD segment aligned to $align (needs >= 0x4000)" >&2
            status=1
        fi
    done < <(readelf -lW "$lib" | awk '$1 == "LOAD" { print $NF }')

    echo "checked $lib"
done

if [ "$status" -eq 0 ]; then
    echo "All 64-bit native libraries are 16 KB page-size compatible."
fi
exit "$status"
