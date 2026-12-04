#!/usr/bin/env bash
set -euo pipefail

# Applies custom MyServer Android manifest & Kotlin services into the Tauri-generated
# Android project after `tauri android init`, and ensures AGP 8+ extracts libsyncthing.so
# into nativeLibraryDir (Android 10+ W^X compliant).

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="${SCRIPT_DIR}/.."
OVERLAY_MAIN="${ROOT_DIR}/android-overlay/app/src/main"
TARGET_MAIN="${ROOT_DIR}/src-tauri/gen/android/app/src/main"
APP_GRADLE="${ROOT_DIR}/src-tauri/gen/android/app/build.gradle.kts"

if [ ! -d "${TARGET_MAIN}" ]; then
  echo "Error: ${TARGET_MAIN} does not exist. Run 'tauri android init' first." >&2
  exit 1
fi

cp -r "${OVERLAY_MAIN}/." "${TARGET_MAIN}/"

if [ -f "${APP_GRADLE}" ] && ! grep -q "useLegacyPackaging" "${APP_GRADLE}"; then
  cat >> "${APP_GRADLE}" <<'EOF'

android {
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}
EOF
  echo "Enabled jniLibs.useLegacyPackaging = true in ${APP_GRADLE}."
fi

echo "Applied MyServer Android overlay to ${TARGET_MAIN}."
