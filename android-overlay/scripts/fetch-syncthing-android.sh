#!/usr/bin/env bash
set -euo pipefail

# Downloads official Syncthing release binaries and places them as
# app/src/main/jniLibs/<abi>/libsyncthing.so for Android 10+ W^X compliance.
#
# Usage:
#   ./fetch-syncthing-android.sh [version]
# Example:
#   ./fetch-syncthing-android.sh v1.28.1

VERSION="${1:-v1.28.1}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JNILIBS_DIR="${SCRIPT_DIR}/../../src-tauri/gen/android/app/src/main/jniLibs"
TMP_DIR="$(mktemp -d)"

cleanup() {
  rm -rf "${TMP_DIR}"
}
trap cleanup EXIT

declare -A ARCH_MAP=(
  ["arm64-v8a"]="arm64"
  ["armeabi-v7a"]="arm"
  ["x86_64"]="amd64"
)

for ABI in "${!ARCH_MAP[@]}"; do
  GOARCH="${ARCH_MAP[$ABI]}"
  ARCHIVE="syncthing-linux-${GOARCH}-${VERSION}.tar.gz"
  URL="https://github.com/syncthing/syncthing/releases/download/${VERSION}/${ARCHIVE}"
  DEST_DIR="${JNILIBS_DIR}/${ABI}"

  echo "Fetching Syncthing ${VERSION} for ${ABI} (${GOARCH})..."
  mkdir -p "${DEST_DIR}"
  curl -fL "${URL}" -o "${TMP_DIR}/${ARCHIVE}"
  tar -xzf "${TMP_DIR}/${ARCHIVE}" -C "${TMP_DIR}"
  cp "${TMP_DIR}/syncthing-linux-${GOARCH}-${VERSION}/syncthing" "${DEST_DIR}/libsyncthing.so"
  chmod +x "${DEST_DIR}/libsyncthing.so"
  echo "Installed ${DEST_DIR}/libsyncthing.so"
done

echo "All Syncthing Android native binaries are ready."
