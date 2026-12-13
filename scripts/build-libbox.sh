#!/usr/bin/env bash
set -euo pipefail

# Build full-featured sing-box libbox.aar (retaining all sing-box capabilities)
# Output: app/libs/libbox.aar
#
# Requirements: Go 1.23+, Android SDK + NDK (ANDROID_HOME & ANDROID_NDK_HOME)

SING_BOX_VERSION="${SING_BOX_VERSION:-v1.11.4}"
TARGETS="${TARGETS:-android/arm64}"
TAGS="with_gvisor,with_quic,with_dhcp,with_wireguard,with_utls,with_acme,with_clash_api"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
OUT_DIR="${ROOT_DIR}/app/libs"
WORK_DIR="${ROOT_DIR}/.build-libbox"

mkdir -p "${OUT_DIR}" "${WORK_DIR}"

if [ ! -d "${WORK_DIR}/sing-box" ]; then
  git clone --depth 1 --branch "${SING_BOX_VERSION}" https://github.com/SagerNet/sing-box.git "${WORK_DIR}/sing-box"
fi

cd "${WORK_DIR}/sing-box"
export PATH="$(go env GOPATH)/bin:${PATH}"

echo "==> Installing matching sagernet gomobile..."
if make lib_install; then
  echo "make lib_install succeeded"
else
  go install -v github.com/sagernet/gomobile/cmd/gomobile@latest
  go install -v github.com/sagernet/gomobile/cmd/gobind@latest
  gomobile init
fi

echo "==> Building libbox.aar (${SING_BOX_VERSION}, targets=${TARGETS}, tags=${TAGS})..."
gomobile bind -v \
  -androidapi 29 \
  -target="${TARGETS}" \
  -javapkg=io.nekohasekai \
  -libname=box \
  -tags="${TAGS}" \
  -trimpath \
  -buildvcs=false \
  -ldflags="-s -w -buildid=" \
  -o "${OUT_DIR}/libbox.aar" \
  ./experimental/libbox

echo "==> Done: ${OUT_DIR}/libbox.aar"
ls -lh "${OUT_DIR}/libbox.aar"
