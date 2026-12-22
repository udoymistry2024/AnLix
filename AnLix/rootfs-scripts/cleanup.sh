#!/bin/bash
# AnLix Rootfs Bloat Mitigation Script
# Prunes apt/pip/wget caches and old dpkg logs.
# Usage: ./cleanup.sh [--dry-run] [--no-pip] [--no-prompt] [--apt-size-limit 500M]
#
# Safety notes:
# - /var/lib/dpkg/status is the package database. It must NEVER be edited
#   here; an earlier version of this script truncated it and destroyed apt.
# - This script never mounts/unmounts /tmp: inside PRoot that either fails
#   or hides the session's live temp files. --apt-size-limit is accepted for
#   compatibility and only reported.

set -euo pipefail
DRY_RUN=false
NO_PIP=false
APT_SIZE_LIMIT="500M"

while [[ $# -gt 0 ]]; do
    case $1 in
        --dry-run) DRY_RUN=true; shift ;;
        --no-pip) NO_PIP=true; shift ;;
        --no-prompt) shift ;;  # non-interactive is already the only mode
        --apt-size-limit)
            if [[ $# -lt 2 ]]; then echo "--apt-size-limit needs a value" >&2; exit 1; fi
            APT_SIZE_LIMIT="$2"; shift 2 ;;
        *) echo "Unknown option: $1" >&2; exit 1 ;;
    esac
done

log() { echo "[AnLix Cleanup] $(date '+%Y-%m-%d %H:%M:%S') - $*"; }

if $DRY_RUN; then log "DRY RUN MODE - no changes will be made"; fi
log "apt cache size limit (advisory): $APT_SIZE_LIMIT"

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

# 2. Rotate old dpkg/apt logs only. The dpkg status database is NOT touched.
log "Cleaning old dpkg logs..."
if ! $DRY_RUN; then
    sudo find /var/log -name "*dpkg*" -mtime +7 -delete 2>/dev/null || true
else
    log "Would delete /var/log/*dpkg* older than 7 days"
fi

# 3. Prune pip wheel & cache directories (Python packages can bloat 1-2GB)
if ! $NO_PIP; then
    log "Pruning pip caches..."
    if ! $DRY_RUN; then
        pip3 cache purge 2>/dev/null || true
        sudo rm -rf /home/ubuntu/.cache/pip 2>/dev/null || true
        sudo rm -rf /root/.cache/pip 2>/dev/null || true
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

# 5. Prune __pycache__ directories
log "Removing Python bytecode caches..."
if ! $DRY_RUN; then
    sudo find /home/ubuntu -name "__pycache__" -type d -exec rm -rf {} + 2>/dev/null || true
    sudo find /root -name "__pycache__" -type d -exec rm -rf {} + 2>/dev/null || true
    sudo find /usr/local/lib -name "*.pyc" -delete 2>/dev/null || true
else
    log "Would delete all __pycache__ directories and .pyc files"
fi

# 6. Report current sizes (paths that exist; never fail the cleanup for this)
log "Cleanup complete."
du -sh /var /home/ubuntu 2>/dev/null || true

exit 0
