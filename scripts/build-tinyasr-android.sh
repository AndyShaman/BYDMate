#!/usr/bin/env bash
# Reproducibly builds app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so from pinned dkaraush/tinyasr.
# Requirements: rustup (target aarch64-linux-android) and Android NDK >= 27.
# Reference toolchain used for the vendored binary: rustc 1.101.0 + Android NDK 28.2.13676358.
set -euo pipefail

TINYASR_REPO="https://github.com/dkaraush/tinyasr.git"
TINYASR_COMMIT="39021c5372df3d311c9968583c60331e03ab097b"
API_LEVEL=29

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
NDK_DIR="${ANDROID_NDK_HOME:-$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/ndk/* 2>/dev/null | sort -V | tail -n 1)}"
if [[ -z "${NDK_DIR:-}" || ! -d "$NDK_DIR" ]]; then
    echo "Android NDK not found. Set ANDROID_NDK_HOME or install via sdkmanager." >&2
    exit 1
fi

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
case "$HOST_OS" in
    darwin) HOST_TAG="darwin-x86_64" ;;
    linux)  HOST_TAG="linux-x86_64" ;;
    *)      echo "Unsupported host OS: $HOST_OS" >&2; exit 1 ;;
esac

TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/$HOST_TAG"
CC="$TOOLCHAIN/bin/aarch64-linux-android${API_LEVEL}-clang"
STRIP="$TOOLCHAIN/bin/llvm-strip"
export PATH="$HOME/.cargo/bin:/opt/homebrew/opt/rustup/bin:$PATH"

if [[ ! -x "$CC" ]]; then
    echo "NDK clang not found at $CC" >&2
    exit 1
fi

WORK_DIR="${TINYASR_BUILD_DIR:-$(mktemp -d)}"
cleanup() {
    if [[ -z "${TINYASR_BUILD_DIR:-}" ]]; then rm -rf "$WORK_DIR"; fi
}
trap cleanup EXIT

SRC_DIR="$WORK_DIR/tinyasr"
if [[ ! -d "$SRC_DIR/.git" ]]; then
    git init -q "$SRC_DIR"
    git -C "$SRC_DIR" remote add origin "$TINYASR_REPO"
    git -C "$SRC_DIR" config core.sparseCheckout true
    git -C "$SRC_DIR" sparse-checkout init --no-cone
    git -C "$SRC_DIR" sparse-checkout set '/*' '!/models/' '!/models/**'
fi
git -C "$SRC_DIR" fetch -q --depth 1 --filter=blob:none origin "$TINYASR_COMMIT"
git -C "$SRC_DIR" checkout -q --detach "$TINYASR_COMMIT"

echo "Building libtinyasr.a from $TINYASR_COMMIT for aarch64-linux-android ($(rustc --version), NDK $(basename "$NDK_DIR"))..."
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC" \
CC_aarch64_linux_android="$CC" \
cargo build \
    --locked \
    --manifest-path "$SRC_DIR/Cargo.toml" \
    --release \
    --target aarch64-linux-android \
    --features "std c-api"

STATIC_LIB="$SRC_DIR/target/aarch64-linux-android/release/libtinyasr.a"
OUT_DIR="$ROOT_DIR/app/src/main/jniLibs/arm64-v8a"
OUT_SO="$OUT_DIR/libtinyasr_jni.so"
mkdir -p "$OUT_DIR"

echo "Linking $OUT_SO..."
"$CC" -shared -O2 -fPIC \
    -I"$SRC_DIR/include" \
    "$ROOT_DIR/jni/tinyasr_jni.c" \
    -Wl,--whole-archive "$STATIC_LIB" -Wl,--no-whole-archive \
    -Wl,--version-script="$ROOT_DIR/jni/tinyasr_jni.map" \
    -Wl,--gc-sections \
    -Wl,--exclude-libs,ALL \
    -Wl,-z,max-page-size=16384 \
    -lm -ldl -llog \
    -o "$OUT_SO"

"$STRIP" --strip-unneeded "$OUT_SO"
ls -lh "$OUT_SO"
shasum -a 256 "$OUT_SO"
