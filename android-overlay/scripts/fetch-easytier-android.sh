#!/usr/bin/env bash
set -euo pipefail

# Downloads official EasyTier ARM64 Linux binary into jniLibs/arm64-v8a/libeasytier.so
# (non-fatal if upstream release URL changes so APK build never breaks).

VERSION="${1:-v2.2.4}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEST_DIR="${SCRIPT_DIR}/../../src-tauri/gen/android/app/src/main/jniLibs/arm64-v8a"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_DIR}"' EXIT

mkdir -p "${DEST_DIR}"
URL="https://github.com/EasyTier/EasyTier/releases/download/${VERSION}/easytier-linux-aarch64-${VERSION}.zip"
echo "Fetching EasyTier ${VERSION} for arm64-v8a..."
if curl -fsSL "${URL}" -o "${TMP_DIR}/easytier.zip"; then
  unzip -qo "${TMP_DIR}/easytier.zip" -d "${TMP_DIR}/out"
  BIN="$(find "${TMP_DIR}/out" -type f -name "easytier-core" | head -n 1 || true)"
  if [ -n "${BIN}" ]; then
    cp "${BIN}" "${DEST_DIR}/libeasytier.so"
    chmod +x "${DEST_DIR}/libeasytier.so"
    echo "Installed ${DEST_DIR}/libeasytier.so"
    exit 0
  fi
fi
echo "Warning: Could not bundle EasyTier ${VERSION}; continuing without bundled libeasytier.so."
