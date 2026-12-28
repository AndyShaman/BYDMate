# Vendored binaries

## sherpa-onnx-static-link-onnxruntime-1.13.3.aar

- Source: https://github.com/k2-fsa/sherpa-onnx/releases/tag/v1.13.3 (official release asset)
- SHA-256: 9f065fe6f2cab09fd48eaa580097293e077637ad53a5e89c5c58a36509386ac7
- Licenses inside: Apache-2.0 (sherpa-onnx), MIT (ONNX Runtime, statically linked), GPL-3.0-or-later (eSpeak NG, statically linked)
- Why vendored: no Maven artifact exists; onnxruntime statically linked, arm64-only
  (see `app/build.gradle.kts` dependency comment). STRICTLY >= 1.13.3 — 1.13.2
  crashed on int8 re-generation (k2-fsa/sherpa-onnx#3675).

Re-verify after any replacement:
    shasum -a 256 app/libs/sherpa-onnx-static-link-onnxruntime-1.13.3.aar

## app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so

- Source: https://github.com/dkaraush/tinyasr @ `39021c5372df3d311c9968583c60331e03ab097b` + `jni/tinyasr_jni.c`
- SHA-256: 616451b61fd8c3cd20fa37f85558803f1448694b89288ae03fc2f8724ff5690f
- Reference toolchain: `rustc 1.101.0` + Android NDK `28.2.13676358` (`cargo build --locked`)
- License: GPL-3.0-or-later
- Why vendored: CI does not install Rust or Android NDK; prebuilt arm64-v8a binary with 16 KB page alignment and version script (`jni/tinyasr_jni.map`) exporting only `TinyAsrNative` JNI entry points.
- Rebuild from source (requires `rustup target add aarch64-linux-android` and Android NDK >= 27):
    ./scripts/build-tinyasr-android.sh
