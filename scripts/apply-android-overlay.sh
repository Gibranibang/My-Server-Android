#!/usr/bin/env bash
set -euo pipefail

# Applies custom MyServer Android manifest & Kotlin services into the Tauri-generated
# Android project after `tauri android init`.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="${SCRIPT_DIR}/.."
OVERLAY_MAIN="${ROOT_DIR}/android-overlay/app/src/main"
TARGET_MAIN="${ROOT_DIR}/src-tauri/gen/android/app/src/main"

if [ ! -d "${TARGET_MAIN}" ]; then
  echo "Error: ${TARGET_MAIN} does not exist. Run 'tauri android init' first." >&2
  exit 1
fi

cp -r "${OVERLAY_MAIN}/." "${TARGET_MAIN}/"
echo "Applied MyServer Android overlay to ${TARGET_MAIN}."
