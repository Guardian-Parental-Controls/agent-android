#!/usr/bin/env bash
set -euo pipefail

APK_DIR="${1:?APK output directory required}"
mapfile -t APK_FILES < <(find "$APK_DIR" -maxdepth 1 -type f -name '*.apk' -print | sort)

if [[ "${#APK_FILES[@]}" -ne 1 ]]; then
    echo "error: expected exactly one release APK in $APK_DIR; found ${#APK_FILES[@]}" >&2
    exit 1
fi

printf '%s\n' "${APK_FILES[0]}"
