#!/usr/bin/env bash
# Convenience wrapper delegating to AnLix/gradlew
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
exec "$DIR/AnLix/gradlew" -p "$DIR/AnLix" "$@"
