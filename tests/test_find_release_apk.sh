#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
HELPER="$SCRIPT_DIR/scripts/find-release-apk.sh"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

mkdir -p "$TMP_DIR/single" "$TMP_DIR/ambiguous" "$TMP_DIR/empty"
touch "$TMP_DIR/single/app-release-unsigned.apk"
touch "$TMP_DIR/ambiguous/app-release.apk" "$TMP_DIR/ambiguous/app-release-unsigned.apk"

[[ "$("$HELPER" "$TMP_DIR/single")" == "$TMP_DIR/single/app-release-unsigned.apk" ]]
if "$HELPER" "$TMP_DIR/ambiguous"; then
    echo 'expected ambiguous APK directory to fail' >&2
    exit 1
fi
if "$HELPER" "$TMP_DIR/empty"; then
    echo 'expected empty APK directory to fail' >&2
    exit 1
fi
