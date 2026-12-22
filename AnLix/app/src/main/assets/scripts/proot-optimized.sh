#!/bin/bash
# AnLix PRoot Session Optimization
# Prepares persistent temp subdirectories under the app storage dir.
# Usage: ./proot-optimized.sh [--size 1G] [--storage-path /path/to/dir]
#        ./proot-optimized.sh [1G] [/path/to/dir]   (positional, legacy)
#
# Safety notes:
# - This script does NOT mount tmpfs over /tmp and does NOT chattr +i any
#   file. Inside PRoot mounts usually fail, and making .deb files immutable
#   breaks apt. --size is accepted for compatibility and only reported.
# - The post-install hook is named proot-post-install-hook (an earlier
#   version created a misspelled "prout-..." file that nothing called).

set -euo pipefail
TMPFS_SIZE="1G"
STORAGE_PATH="/sdcard/Android/data/com.anlix.shell/files/proot-tmp"

while [[ $# -gt 0 ]]; do
    case $1 in
        --size)
            if [[ $# -lt 2 ]]; then echo "--size needs a value" >&2; exit 1; fi
            TMPFS_SIZE="$2"; shift 2 ;;
        --storage-path)
            if [[ $# -lt 2 ]]; then echo "--storage-path needs a value" >&2; exit 1; fi
            STORAGE_PATH="$2"; shift 2 ;;
        --) shift ;;
        -*) echo "Unknown option: $1" >&2; exit 1 ;;
        *)
            # Legacy positional form: first bare arg is size, second is path.
            if [[ "$TMPFS_SIZE" == "1G" && "$1" =~ ^[0-9]+[KMGkmg]?$ ]]; then
                TMPFS_SIZE="$1"
            else
                STORAGE_PATH="$1"
            fi
            shift ;;
    esac
done

log() { echo "[AnLix PRoot Opt] $(date '+%Y-%m-%d %H:%M:%S') - $*"; }

mkdir -p "$STORAGE_PATH" 2>/dev/null || true
local_tmp="$STORAGE_PATH/local"
mkdir -p "$local_tmp" 2>/dev/null || true

log "Setting up optimized PRoot environment (advisory tmpfs size: $TMPFS_SIZE)..."

# 1. Persistent subdirectories linked from /tmp (survive session restarts)
log "Binding /tmp subdirectories to persistent storage..."
for link in logs cache downloads temp-workspace; do
    mkdir -p "$local_tmp/$link" 2>/dev/null || true
    # Only replace a symlink or a missing path; never delete a real directory
    # that a running session may be using.
    if [ -L "/tmp/$link" ] || [ ! -e "/tmp/$link" ]; then
        rm -f "/tmp/$link" 2>/dev/null || true
        ln -sf "$local_tmp/$link" "/tmp/$link" 2>/dev/null || true
    fi
done

# 2. Post-install cleanup hook (call it manually or from apt hooks if wanted)
log "Registering post-install cleanup hook..."
cat << 'HOOK_EOF' > /usr/local/bin/proot-post-install-hook
#!/bin/bash
# Run after apt/pip installs to prevent bloat
apt-get clean 2>/dev/null || true
pip3 cache purge 2>/dev/null || true
rm -rf /tmp/anlix-* 2>/dev/null || true
exit 0
HOOK_EOF
chmod +x /usr/local/bin/proot-post-install-hook 2>/dev/null || true
# Remove the misspelled hook an older version may have left behind.
rm -f /usr/local/bin/prout-post-install-hook 2>/dev/null || true

log "PRoot optimization complete."
echo "Note: Re-run this script after boot or when /tmp needs cleanup."

exit 0
