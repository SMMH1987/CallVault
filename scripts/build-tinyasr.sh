#!/usr/bin/env bash
# Builds the on-phone Persian speech-to-text engine tinyasr (https://github.com/dkaraush/tinyasr,
# GPL-3.0-or-later, same licence as this app) for arm64 Android, and fetches its two model files.
#
# Output (all git-ignored, rebuilt by CI):
#   app/src/main/cpp/tinyasr/include/tinyasr.h
#   app/src/main/cpp/tinyasr/arm64-v8a/libtinyasr.a      static Rust library, linked by CMake
#   app/src/full/assets/tinyasr/en-fa.tzf                 lombalo Persian model (checked by SHA-256)
#   app/src/full/assets/tinyasr/silero_vad.onnx           voice-activity model from the engine repo
#
# Needs: git, cargo/rustup, curl, python3, and ANDROID_NDK_HOME (any NDK r25+; the linker only).
set -euo pipefail

# Pinned engine revision: reads model files TZF1..TZF6 (tinyasr.h, tinyasr_version() = 6).
REV="8ca4715e57fce38e7e48a3fc2558776dd29b1d53"
# The ONLY Persian model this app ships: lombalo en-fa.tzf (Hugging Face lombalo/persian-lombalo).
# Never the Telegram fa.tzf (no redistribution licence). 34,619,127 bytes.
MODEL_REPO="lombalo/persian-lombalo"
MODEL_SHA256="ab1d1a7c78eab2c372800789cb4a2e45f0b74564e860d392cd15bc345f839731"

root="$(cd "$(dirname "$0")/.." && pwd)"
work="${RUNNER_TEMP:-/tmp}/tinyasr-src"
out="$root/app/src/main/cpp/tinyasr"
assets="$root/app/src/full/assets/tinyasr"

: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to an installed NDK}"

if [ ! -d "$work/.git" ]; then
    git init -q "$work"
    git -C "$work" remote add origin https://github.com/dkaraush/tinyasr.git
fi
git -C "$work" fetch -q --depth 1 origin "$REV"
git -C "$work" checkout -q --detach FETCH_HEAD

# Cargo links the Rust staticlib's test/bin targets with the NDK's clang; API 26 = this app's minSdk floor.
tc="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
export CC_aarch64_linux_android="$tc/aarch64-linux-android26-clang"
export AR_aarch64_linux_android="$tc/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$tc/aarch64-linux-android26-clang"
rustup target add aarch64-linux-android
cargo build --manifest-path "$work/Cargo.toml" --release --features c-api --target aarch64-linux-android

mkdir -p "$out/include" "$out/arm64-v8a" "$assets"
cp "$work/include/tinyasr.h" "$out/include/"
cp "$work/target/aarch64-linux-android/release/libtinyasr.a" "$out/arm64-v8a/"
gzip -dc "$work/models/silero_vad.onnx.gz" > "$assets/silero_vad.onnx"

# Model: list the repo's .tzf files and keep the one whose hash is the approved one.
if [ ! -f "$assets/en-fa.tzf" ] || ! echo "$MODEL_SHA256  $assets/en-fa.tzf" | sha256sum -c --quiet; then
    files=$(curl -fsSL "https://huggingface.co/api/models/$MODEL_REPO" \
        | python3 -c 'import json,sys; print("\n".join(s["rfilename"] for s in json.load(sys.stdin)["siblings"] if s["rfilename"].endswith(".tzf")))')
    ok=""
    for f in $files; do
        curl -fsSL -o "$assets/en-fa.tzf" "https://huggingface.co/$MODEL_REPO/resolve/main/$f"
        if echo "$MODEL_SHA256  $assets/en-fa.tzf" | sha256sum -c --quiet; then ok="$f"; break; fi
    done
    [ -n "$ok" ] || { echo "No file in $MODEL_REPO has SHA-256 $MODEL_SHA256" >&2; rm -f "$assets/en-fa.tzf"; exit 1; }
    echo "model: $MODEL_REPO/$ok"
fi
echo "tinyasr $REV ready in $out"
