#!/usr/bin/env bash
set -euo pipefail

# Cross-compiles Telegram's TinyASR (https://github.com/dkaraush/tinyasr, GPL-3.0+)
# for Android arm64-v8a (API 26+) as a static library (libtinyasr.a) with C API
# headers (tinyasr.h, tinylid.h) and copies them into asr/src/main/cpp/tinyasr/.

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SRC_DIR="${TINYASR_SRC_DIR:-${REPO_ROOT}/.cache/tinyasr-src}"
TINYASR_REPO="${TINYASR_REPO:-https://github.com/dkaraush/tinyasr.git}"
TINYASR_REF="${TINYASR_REF:-main}"
OUT_DIR="${REPO_ROOT}/asr/src/main/cpp/tinyasr"
OUT_LIB_DIR="${OUT_DIR}/arm64-v8a"
ANDROID_API="${ANDROID_API:-26}"

# Load Cargo environment if installed via rustup
if [[ -f "${HOME}/.cargo/env" ]]; then
  # shellcheck disable=SC1091
  source "${HOME}/.cargo/env"
fi

# Auto-detect Android NDK
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  DEFAULT_NDK="${HOME}/Library/Android/sdk/ndk/28.2.13676358"
  if [[ -d "${DEFAULT_NDK}" ]]; then
    export ANDROID_NDK_HOME="${DEFAULT_NDK}"
  elif [[ -n "${ANDROID_HOME:-}" && -d "${ANDROID_HOME}/ndk" ]]; then
    LATEST_NDK="$(ls -1 "${ANDROID_HOME}/ndk" | sort -V | tail -n 1 || true)"
    if [[ -n "${LATEST_NDK}" ]]; then
      export ANDROID_NDK_HOME="${ANDROID_HOME}/ndk/${LATEST_NDK}"
    fi
  elif [[ -d "${HOME}/Library/Android/sdk/ndk" ]]; then
    LATEST_NDK="$(ls -1 "${HOME}/Library/Android/sdk/ndk" | sort -V | tail -n 1 || true)"
    if [[ -n "${LATEST_NDK}" ]]; then
      export ANDROID_NDK_HOME="${HOME}/Library/Android/sdk/ndk/${LATEST_NDK}"
    fi
  fi
fi

if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "${ANDROID_NDK_HOME}" ]]; then
  echo "ERROR: ANDROID_NDK_HOME is not set or does not exist." >&2
  exit 1
fi

command -v rustc >/dev/null 2>&1 || { echo "ERROR: rustc not found. Install rustup first." >&2; exit 1; }
command -v cargo >/dev/null 2>&1 || { echo "ERROR: cargo not found. Install rustup first." >&2; exit 1; }
command -v cargo-ndk >/dev/null 2>&1 || { echo "ERROR: cargo-ndk not found. Run: cargo install cargo-ndk" >&2; exit 1; }

echo "==> Using ANDROID_NDK_HOME=${ANDROID_NDK_HOME}"
echo "==> Rust version: $(rustc --version)"
echo "==> Target: aarch64-linux-android (arm64-v8a, API ${ANDROID_API})"

if ! rustup target list --installed | grep -q '^aarch64-linux-android$'; then
  echo "==> Adding Rust target aarch64-linux-android..."
  rustup target add aarch64-linux-android
fi

mkdir -p "$(dirname "${SRC_DIR}")"
if [[ -d "${SRC_DIR}/.git" ]]; then
  echo "==> Updating TinyASR source in ${SRC_DIR}..."
  git -C "${SRC_DIR}" fetch --depth 1 --filter=blob:none origin "${TINYASR_REF}"
  git -C "${SRC_DIR}" checkout -f FETCH_HEAD
else
  echo "==> Sparse-cloning ${TINYASR_REPO} (${TINYASR_REF}) into ${SRC_DIR} (skipping bundled model weights)..."
  git clone --depth 1 --filter=blob:none --no-checkout --branch "${TINYASR_REF}" "${TINYASR_REPO}" "${SRC_DIR}"
  git -C "${SRC_DIR}" sparse-checkout set --no-cone /Cargo.toml /Cargo.lock /build.rs /LICENSE /include/ /src/
  git -C "${SRC_DIR}" checkout
fi

echo "==> Building libtinyasr.a (--release --features c-api)..."
(
  cd "${SRC_DIR}"
  RUSTFLAGS="${RUSTFLAGS:-} -C target-feature=+neon" \
    cargo ndk -t arm64-v8a --platform "${ANDROID_API}" build --release --features c-api
)

STATIC_LIB="${SRC_DIR}/target/aarch64-linux-android/release/libtinyasr.a"
if [[ ! -f "${STATIC_LIB}" ]]; then
  echo "ERROR: Expected static library not found at ${STATIC_LIB}" >&2
  exit 1
fi

mkdir -p "${OUT_LIB_DIR}"
cp -f "${STATIC_LIB}" "${OUT_LIB_DIR}/libtinyasr.a"
cp -f "${SRC_DIR}/include/tinyasr.h" "${OUT_DIR}/tinyasr.h"
cp -f "${SRC_DIR}/include/tinylid.h" "${OUT_DIR}/tinylid.h"
if [[ -f "${SRC_DIR}/LICENSE" ]]; then
  cp -f "${SRC_DIR}/LICENSE" "${OUT_DIR}/LICENSE"
fi

echo "==> Copied artifacts to ${OUT_DIR}:"
ls -lh "${OUT_LIB_DIR}/libtinyasr.a" "${OUT_DIR}/tinyasr.h" "${OUT_DIR}/tinylid.h"

# Verify exported C API symbols with NDK llvm-nm
LLVM_NM="$(find "${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt" -name llvm-nm -type f 2>/dev/null | head -n 1 || true)"
if [[ -n "${LLVM_NM}" ]]; then
  echo "==> Checking key C API symbols via ${LLVM_NM}..."
  "${LLVM_NM}" -g --defined-only "${OUT_LIB_DIR}/libtinyasr.a" | grep -E " (tinyasr_load_file|tinyasr_session_push|tinyasr_session_finish|tinyasr_file_new|tinyasr_set_para_file|tinylid_detect)$" || {
    echo "WARNING: One or more expected TinyASR symbols were not listed in global defined symbols." >&2
    exit 1
  }
  echo "==> All expected TinyASR & TinyLID C API symbols verified."
else
  echo "NOTE: llvm-nm not found under ANDROID_NDK_HOME; skipping symbol check."
fi

echo "==> TinyASR Android build complete."
