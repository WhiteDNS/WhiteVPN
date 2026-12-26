#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FLCLASH_REPOSITORY="https://github.com/WhiteDNS/FlClash.git"
MIHOMO_REPOSITORY="https://github.com/WhiteDNS/mihomo.git"
FLCLASH_COMMIT="6631f476312c6b5da0418178f3d4c3f47ba2d52b"
MIHOMO_COMMIT="deef0cffd2fdc136c30e5ed887b4f77fae6fa6c9"
MIHOMO_UPSTREAM_COMMIT="af0c8cd6fe314e01cad8bb6bfbe3df717262a1a0"
MIHOMO_MERGED_TREE="bb40a02d416275b36b63225ada054d0de3eb38f7"
MIHOMO_VERSION="v1.19.35"
MIHOMO_PATCH="${ROOT_DIR}/native/patches/mihomo-generator-compatibility.patch"
AWG_PATCH="${ROOT_DIR}/native/patches/mihomo-amneziawg-v3.patch"
FILTERNET_DIR="${ROOT_DIR}/native/filternet"
FILTERNET_PATCH="${ROOT_DIR}/native/patches/flclash-filternet-bridge.patch"
OUT_JNI_DIR="${ROOT_DIR}/app/src/main/jniLibs"
OUT_INCLUDE_DIR="${ROOT_DIR}/app/src/main/cpp/includes"
VERSION_FILE="${OUT_JNI_DIR}/.mihomo-version"
# Pin the compiler as well as source: dependency-only and security-patch changes
# must never reuse an old libclash.so.
export GOTOOLCHAIN=go1.26.8
API_LEVEL="${ANDROID_API_LEVEL:-26}"
MIHOMO_PATCH_HASH="$(sha256sum "${MIHOMO_PATCH}")"
FILTERNET_HASH="$( (cd "${FILTERNET_DIR}" && find . -type f | LC_ALL=C sort | xargs sha256sum) | sha256sum )"
FILTERNET_PATCH_HASH="$(sha256sum "${FILTERNET_PATCH}")"
PAGE_SIZE_LDFLAGS="-Wl,-z,max-page-size=16384,-z,common-page-size=16384"
CORE_BUILD_ID="16k-${FLCLASH_COMMIT}-${MIHOMO_MERGED_TREE}-${GOTOOLCHAIN}-${MIHOMO_PATCH_HASH%% *}-${FILTERNET_HASH%% *}-${FILTERNET_PATCH_HASH%% *}-$(git hash-object "${AWG_PATCH}" "${ROOT_DIR}/scripts/prepare-mihomo-amneziawg.sh" | tr '\n' ':')"
ABIS=("armeabi-v7a" "arm64-v8a" "x86" "x86_64")

outputs_exist() {
  local abi
  [[ -f "${VERSION_FILE}" ]] || return 1
  [[ "$(<"${VERSION_FILE}")" == "${CORE_BUILD_ID}" ]] || return 1
  for abi in "${ABIS[@]}"; do
    [[ -f "${OUT_JNI_DIR}/${abi}/libclash.so" ]] || return 1
    [[ -f "${OUT_INCLUDE_DIR}/${abi}/libclash.h" ]] || return 1
    [[ -f "${OUT_INCLUDE_DIR}/${abi}/bride.h" ]] || return 1
  done
}

if [[ "${FORCE_FLCLASH_CORE_BUILD:-0}" != "1" ]] && outputs_exist; then
  echo "FlClash core outputs already exist. Set FORCE_FLCLASH_CORE_BUILD=1 to rebuild."
  exit 0
fi

BUILD_TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${BUILD_TMP_DIR}"' EXIT
FLCLASH_DIR="${BUILD_TMP_DIR}/FlClash"
CORE_DIR="${FLCLASH_DIR}/core"
SUBMODULE_DIR="${CORE_DIR}/Clash.Meta"

# Fetch the pinned commits themselves, not branch tips: a later push to a fork branch must not
# break rebuilding an older WhiteVPN revision or release tag.
git init -q "${FLCLASH_DIR}"
git -C "${FLCLASH_DIR}" remote add origin "${FLCLASH_REPOSITORY}"
git -C "${FLCLASH_DIR}" fetch --depth 1 origin "${FLCLASH_COMMIT}"
git -C "${FLCLASH_DIR}" checkout -q --detach FETCH_HEAD

if [[ "$(git -C "${FLCLASH_DIR}" rev-parse HEAD)" != "${FLCLASH_COMMIT}" ]]; then
  echo "FlClash checkout must be pinned to ${FLCLASH_COMMIT}" >&2
  exit 1
fi

git -C "${FLCLASH_DIR}" submodule sync -- core/Clash.Meta
git -C "${FLCLASH_DIR}" submodule update --init --depth 1 core/Clash.Meta

if [[ "$(git -C "${SUBMODULE_DIR}" remote get-url origin)" != "${MIHOMO_REPOSITORY}" ]]; then
  echo "FlClash must source Mihomo from ${MIHOMO_REPOSITORY}" >&2
  exit 1
fi

git -C "${SUBMODULE_DIR}" fetch --depth 96 origin "${MIHOMO_COMMIT}"
git -C "${SUBMODULE_DIR}" checkout -q --detach FETCH_HEAD

if [[ "$(git -C "${SUBMODULE_DIR}" rev-parse HEAD)" != "${MIHOMO_COMMIT}" ]]; then
  echo "FlClash Mihomo checkout must be pinned to ${MIHOMO_COMMIT}: ${SUBMODULE_DIR}" >&2
  exit 1
fi

git -C "${SUBMODULE_DIR}" fetch --depth 96 https://github.com/MetaCubeX/mihomo.git "${MIHOMO_UPSTREAM_COMMIT}"
merged_tree="$(git -C "${SUBMODULE_DIR}" merge-tree --write-tree HEAD "${MIHOMO_UPSTREAM_COMMIT}")"
if [[ "${merged_tree}" != "${MIHOMO_MERGED_TREE}" ]]; then
  echo "Unexpected source tree after merging upstream Mihomo into the WhiteDNS fork." >&2
  exit 1
fi
git -C "${SUBMODULE_DIR}" read-tree --reset -u "${merged_tree}"

sed 's/\r$//' "${MIHOMO_PATCH}" | git -C "${SUBMODULE_DIR}" apply --index
if [[ "$(git -C "${SUBMODULE_DIR}" diff --cached --name-only -- config/whitevpn_policy.go)" != "config/whitevpn_policy.go" ]]; then
  echo "Mihomo compatibility patch did not modify the Android config policy." >&2
  exit 1
fi

validate_amnezia_v3_support() {
  local wireguard_source="${SUBMODULE_DIR}/adapter/outbound/wireguard.go"
  local marker
  local markers=(
    'Version int `proxy:"version,omitempty"`'
    'HeaderProtectionKey'
    'ContentPaddingAddition'
    'RekeyAfterTime'
    'RekeyTimeout'
    'RejectAfterTime'
    'KeepaliveTimeout'
    'MaxHandshakeAttempts'
    'RandomTrailers'
    'DisableCookies'
    'amneziav3.NewDevice'
    'header_protection_key='
    'content_padding_addition='
    'rekey_after_time='
    'rekey_timeout='
    'reject_after_time='
    'keepalive_timeout='
    'max_handshake_attempts='
    'random_trailers=1'
    'disable_cookies=1'
  )
  for marker in "${markers[@]}"; do
    if ! grep -Fq "${marker}" "${wireguard_source}"; then
      echo "Pinned Mihomo core lacks AmneziaWG v3 support marker: ${marker}" >&2
      exit 1
    fi
  done
}

validate_amnezia_v3_support

validate_fragment_support() {
  local source
  local marker
  local checks=(
    'adapter/outbound/base.go|Fragments   []FragmentOption'
    'adapter/outbound/base.go|newFragmentDialerChain'
    'adapter/outbound/fragment.go|func (c *fragmentConn) writeTLSHello'
    'adapter/outbound/vless.go|CipherSuites      TLSCipherSuites'
    'adapter/parser.go|invalid fragment config'
    'component/tls/utls.go|clientFingerprint == "unsafe"'
  )
  for source in "${checks[@]}"; do
    marker="${source#*|}"
    source="${source%%|*}"
    if ! grep -Fq "${marker}" "${SUBMODULE_DIR}/${source}"; then
      echo "Pinned Mihomo core lacks fragment support marker: ${marker}" >&2
      exit 1
    fi
  done
}

validate_fragment_support

if ! command -v go >/dev/null 2>&1; then
  echo "Go is required to build the FlClash Mihomo core." >&2
  exit 1
fi

bash "${ROOT_DIR}/scripts/prepare-mihomo-amneziawg.sh" "${CORE_DIR}" "${AWG_PATCH}" "${BUILD_TMP_DIR}"
MODFILE="${BUILD_TMP_DIR}/mihomo.mod"

sed 's/\r$//' "${FILTERNET_PATCH}" | git -C "${FLCLASH_DIR}" apply --index
cp "${FILTERNET_DIR}/core_bridge/filternet_action.go" "${CORE_DIR}/filternet_action.go"
FILTERNET_STAGE="${BUILD_TMP_DIR}/filternet"
mkdir -p "${FILTERNET_STAGE}"
cp -R "${FILTERNET_DIR}/." "${FILTERNET_STAGE}"
FILTERNET_MOD_PATH="${FILTERNET_STAGE}"
if command -v cygpath >/dev/null 2>&1; then
  FILTERNET_MOD_PATH="$(cygpath -m "${FILTERNET_STAGE}")"
fi
go -C "${CORE_DIR}" mod edit -modfile="${MODFILE}" \
  -require="github.com/v7lthronyx1/filternet@v0.0.0" \
  -replace="github.com/v7lthronyx1/filternet=${FILTERNET_MOD_PATH}"

# Verify FilterNet bridge & upstream diagnostics before building Android ABIs.
(
  cd "${FILTERNET_DIR}"
  go test ./bridge/... ./pkg/filternet/...
)

# FlClash's wrapper module must follow the dependency graph of the pinned
# Mihomo replacement. The checkout is temporary, so keep it synchronized here.
(
  cd "${CORE_DIR}"
  go mod tidy -modfile="${MODFILE}"
  go mod verify -modfile="${MODFILE}"
)

read_local_property() {
  local key="$1"
  [[ -f "${ROOT_DIR}/local.properties" ]] || return 0
  sed -n "s/^[[:space:]]*${key}[[:space:]]*=[[:space:]]*//p" "${ROOT_DIR}/local.properties" | head -n 1
}

find_ndk_root() {
  if [[ -n "${ANDROID_NDK:-}" && -d "${ANDROID_NDK}" ]]; then
    printf '%s\n' "${ANDROID_NDK}"
    return 0
  fi
  if [[ -n "${ANDROID_NDK_HOME:-}" && -d "${ANDROID_NDK_HOME}" ]]; then
    printf '%s\n' "${ANDROID_NDK_HOME}"
    return 0
  fi

  local sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [[ -z "${sdk_root}" ]]; then
    sdk_root="$(read_local_property "sdk\\.dir")"
  fi

  if [[ -n "${sdk_root}" && -d "${sdk_root}/ndk" ]]; then
    find "${sdk_root}/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1
    return 0
  fi
  if [[ -n "${sdk_root}" && -d "${sdk_root}/ndk-bundle" ]]; then
    printf '%s\n' "${sdk_root}/ndk-bundle"
    return 0
  fi
}

NDK_ROOT="$(find_ndk_root || true)"
if [[ -z "${NDK_ROOT}" || ! -d "${NDK_ROOT}" ]]; then
  echo "Android NDK not found. Install the NDK or set ANDROID_NDK/ANDROID_NDK_HOME." >&2
  exit 1
fi

TOOLCHAIN_BIN="$(find "${NDK_ROOT}/toolchains/llvm/prebuilt" -mindepth 2 -maxdepth 2 -type d -name bin | head -n 1)"
if [[ -z "${TOOLCHAIN_BIN}" || ! -d "${TOOLCHAIN_BIN}" ]]; then
  echo "Android NDK LLVM toolchain not found under ${NDK_ROOT}." >&2
  exit 1
fi

build_abi() {
  local abi="$1"
  local goarch=""
  local goarm=""
  local cc_name=""

  case "${abi}" in
    armeabi-v7a)
      goarch="arm"
      goarm="7"
      cc_name="armv7a-linux-androideabi${API_LEVEL}-clang"
      ;;
    arm64-v8a)
      goarch="arm64"
      cc_name="aarch64-linux-android${API_LEVEL}-clang"
      ;;
    x86)
      goarch="386"
      cc_name="i686-linux-android${API_LEVEL}-clang"
      ;;
    x86_64)
      goarch="amd64"
      cc_name="x86_64-linux-android${API_LEVEL}-clang"
      ;;
    *)
      echo "Unsupported ABI: ${abi}" >&2
      return 1
      ;;
  esac

  local cc="${TOOLCHAIN_BIN}/${cc_name}"
  if [[ ! -x "${cc}" ]]; then
    echo "Missing NDK compiler: ${cc}" >&2
    return 1
  fi

  local tmp_out="${BUILD_TMP_DIR}/outputs/${abi}"
  local jni_out="${OUT_JNI_DIR}/${abi}"
  local include_out="${OUT_INCLUDE_DIR}/${abi}"
  mkdir -p "${tmp_out}" "${jni_out}" "${include_out}"

  echo "Building FlClash Mihomo core for ${abi}..."
  (
    cd "${CORE_DIR}"
    env \
      GOOS=android \
      GOARCH="${goarch}" \
      ${goarm:+GOARM="${goarm}"} \
      GOCACHE="${GOCACHE:-${BUILD_TMP_DIR}/go-build-cache}" \
      CGO_ENABLED=1 \
      CGO_LDFLAGS="${PAGE_SIZE_LDFLAGS}" \
      CC="${cc}" \
      CFLAGS="-O3 -Werror" \
      go build -modfile="${MODFILE}" \
        -ldflags="-X github.com/metacubex/mihomo/constant.Version=${MIHOMO_VERSION} -w -s" \
        -tags=with_gvisor \
        -buildmode=c-shared \
        -o "${tmp_out}/libclash.so" \
        .
  )

  install -m 0644 "${tmp_out}/libclash.so" "${jni_out}/libclash.so"
  install -m 0644 "${tmp_out}/libclash.h" "${include_out}/libclash.h"
  install -m 0644 "${CORE_DIR}/bride.h" "${include_out}/bride.h"
  echo "Finished FlClash Mihomo core for ${abi}."
}

# Exercise the policy and socket-cleanup regressions on the build host.
(
  cd "${CORE_DIR}"
  go test -modfile="${MODFILE}" \
    github.com/metacubex/mihomo/config \
    github.com/metacubex/mihomo/listener \
    github.com/metacubex/mihomo/adapter/outbound \
    -run 'WhiteVPN|Fragment|ECH|RebindWireGuard'
)

for abi in "${ABIS[@]}"; do
  build_abi "${abi}"
done

printf '%s\n' "${CORE_BUILD_ID}" > "${VERSION_FILE}"
echo "FlClash Mihomo core generated under app/src/main/jniLibs."
