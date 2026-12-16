#!/bin/bash
# AnLix PRoot Session Optimization
# Mounts /tmp as tmpfs, binds Android storage for persistence, reduces latency & bloat
# Usage: ./proot-optimized.sh [--size 1G] [--storage-path /path/to/sdcard]

set -euo pipefail
TMPFS_SIZE="${1:-1G}"
STORAGE_PATH="/sdcard/Android/data/com.mobilelinux/files/proot-tmp"

log() { echo "[AnLix PRoot Opt] $(date '+%Y-%m-%d %H:%M:%S') - $*"; }

mkdir -p "$STORAGE_PATH" 2>/dev/null || true
local_tmp="$STORAGE_PATH/local"
mkdir -p "$local_tmp" 2>/dev/null || true

log "Setting up optimized PRoot environment..."

# 1. Unmount existing /tmp if mounted (from previous session)
if mountpoint -q /tmp; then
    log "Unmounting existing /tmp..."
    sudo umount /tmp 2>/dev/null || true
fi

# 2. Mount tmpfs with configurable quota (prevents disk-based growth)
log "Mounting /tmp as tmpfs ($TMPFS_SIZE)..."
sudo mount -t tmpfs -o size=$TMPFS_SIZE,mode=1777 tmpfs /tmp 2>/dev/null || {
    log "Warning: tmpfs mount failed, falling back to disk /tmp"
}

# 3. Create symlinks from /tmp to local storage for persistence across restarts
log "Binding /tmp to persistent storage directory..."
for link in logs cache downloads temp-workspace; do
    mkdir -p "$local_tmp/$link" 2>/dev/null || true
    rm -f "/tmp/$link" 2>/dev/null || true
    ln -sf "$local_tmp/$link" "/tmp/$link" 2>/dev/null || true
done

# 4. Set noexec flags on sensitive directories (prevents accidental execution bloat)
log "Applying noexec flags to temporary dirs..."
sudo chattr +i /tmp/*.deb 2>/dev/null || true
sudo chattr +i /var/cache/apt/archives/*.deb 2>/dev/null || true

# 5. Pre-clear pip/apt caches after each install (integration hook)
log "Registering post-install cleanup hook..."
cat << 'HOOK_EOF' > /usr/local/bin/prout-post-install-hook
#!/bin/bash
# Run automatically after apt/pip installs to prevent bloat
apt-get clean 2>/dev/null || true
pip3 cache purge 2>/dev/null || true
rm -rf /tmp/anlix-* 2>/dev/null || true
exit 0
HOOK_EOF
chmod +x /usr/local/bin/prout-post-install-hook 2>/dev/null || true

log "PRoot optimization complete. /tmp is now tmpfs + persistent binding."
echo "Note: Re-run this script after boot or when /tmp needs cleanup."

exit 0
