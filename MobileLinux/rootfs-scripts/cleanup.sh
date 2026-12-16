#!/bin/bash
# AnLix Rootfs Bloat Mitigation Script
# Prunes apt/pip/wget caches, cleans dpkg logs, rotates /tmp with tmpfs limits
# Usage: ./cleanup.sh [--dry-run] [--no-pip] [--apt-size-limit 500M]

set -euo pipefail
DRY_RUN=false
NO_PIP=false
APT_SIZE_LIMIT="500M"

while [[ $# -gt 0 ]]; do
    case $1 in
        --dry-run) DRY_RUN=true; shift ;;
        --no-pip) NO_PIP=true; shift ;;
        --apt-size-limit) APT_SIZE_LIMIT="$2"; shift 2 ;;
        *) echo "Unknown option: $1"; exit 1 ;;
    esac
done

log() { echo "[AnLix Cleanup] $(date '+%Y-%m-%d %H:%M:%S') - $*"; }

if $DRY_RUN; then log "DRY RUN MODE – no changes will be made"; fi

# 1. Clean apt cache & archives (major disk consumer during package installs)
log "Pruning apt archives & cache..."
if ! $DRY_RUN; then
    sudo apt-get clean 2>/dev/null || true
    sudo rm -rf /var/cache/apt/archives/*.deb 2>/dev/null || true
    sudo rm -rf /var/lib/apt/lists/* 2>/dev/null || true
    sudo apt-get autoremove -y 2>/dev/null || true
else
    log "Would run: apt-get clean && rm -rf /var/cache/apt/archives/*.deb"
fi

# 2. Remove dpkg status files that accumulate junk entries
log "Cleaning dpkg stale entries..."
if ! $DRY_RUN; then
    sudo sed -i '/^Package:/!d;/^Status:/d' /var/lib/dpkg/status 2>/dev/null || true
    sudo find /var/log -name "*dpkg*" -mtime +7 -delete 2>/dev/null || true
else
    log "Would prune /var/lib/dpkg/status and old /var/log/*dpkg*"
fi

# 3. Prune pip wheel & cache directories (Python packages can bloat 1–2GB)
if ! $NO_PIP; then
    log "Pruning pip caches..."
    if ! $DRY_RUN; then
        # System Python
        pip3 cache purge 2>/dev/null || true
        sudo rm -rf /home/ubuntu/.cache/pip 2>/dev/null || true
        sudo rm -rf /root/.cache/pip 2>/dev/null || true
        # Miniforge/Conda pip
        for py_dir in /home/ubuntu/miniforge3 /root/miniconda3 /opt/conda; do
            [ -d "$py_dir" ] || continue
            [ -x "$py_dir/bin/pip" ] || continue
            "$py_dir/bin/pip" cache purge 2>/dev/null || true
            rm -rf "$py_dir/.cache/pip" 2>/dev/null || true
        done
    else
        log "Would run: pip cache purge & rm -rf ~/.cache/pip *miniforge*pip"
    fi
fi

# 4. Remove wget/temp download debris
log "Cleaning temporary downloads..."
if ! $DRY_RUN; then
    sudo rm -rf /tmp/anlix-*.tar.xz /tmp/anlix-*.deb 2>/dev/null || true
    sudo rm -rf /tmp/{wget,fetch,*download}*.tmp 2>/dev/null || true
else
    log "Would remove /tmp/anlix-*.* artifacts"
fi

# 5. Prune .debcache & __pycache__ directories
log "Removing Python bytecode caches..."
if ! $DRY_RUN; then
    sudo find /home/ubuntu -name "__pycache__" -type d -exec rm -rf {} + 2>/dev/null || true
    sudo find /root -name "__pycache__" -type d -exec rm -rf {} + 2>/dev/null || true
    sudo find /usr/local/lib -name "*.pyc" -delete 2>/dev/null || true
else
    log "Would delete all __pycache__ directories and .pyc files"
fi

# 6. Optional: bind-mount /tmp as tmpfs with quota (prevents disk growth from long-running sessions)
log "Ensuring /tmp uses tmpfs with quota..."
if ! $DRY_RUN; then
    # Create symlink-based /tmp override for PRoot session if not already mounted
    local_tmp="/sdcard/Android/data/com.mobilelinux/files/tmp-anlix"
    mkdir -p "$local_tmp" 2>/dev/null || true
    if mountpoint -q /tmp; then
        sudo umount /tmp 2>/dev/null || true
    fi
    sudo mount -t tmpfs -o size=${APT_SIZE_LIMIT},mode=1777 tmpfs /tmp 2>/dev/null || \
        log "Warning: tmpfs /tmp mount failed, falling back to disk /tmp"
else
    log "Would ensure /tmp is mounted as tmpfs with size=$APT_SIZE_LIMIT"
fi

# 7. Report freed space (estimate)
log "Cleanup complete. Check `du -sh /var /home/root` for current sizes."

exit 0
