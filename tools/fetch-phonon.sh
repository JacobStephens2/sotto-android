#!/usr/bin/env bash
# Build and stage the fast voices for a -Pphonon build (ADR-012, proposed): Phonon's C
# library for Android and its 31M English checkpoint. Nothing here is committed; like
# tools/fetch-third-party.sh, this script is the record.
#
#   tools/fetch-phonon.sh          library for arm64-v8a and x86_64, plus the checkpoint
#   tools/fetch-phonon.sh --host   also this machine's library, for PhononLibraryTest
#   tools/fetch-phonon.sh --host-only   just that library, on x86-64 or arm64 Linux
#
# The source is pinned by commit, the makers' Core ML bundle and the checkpoint rebuilt
# from it by SHA-256. The bundle is the only copy of the weights attached to a GitHub
# release, so tools/phonon/rebuild.py turns it back into a checkpoint. A shipped build
# should pin the makers' own checkpoint file instead.
#
# Needs git, curl, unzip, python3, rustup and an installed Android NDK.
set -euo pipefail

PHONON_REPO=https://github.com/gradium-ai/xn-ptts
PHONON_TAG=v0.10.2
PHONON_COMMIT=17250de1522f56e047f6ea9517011ab74c2481f8
PHONON_BUNDLE_SHA256=4019f3cda8e9922872243e5fdbcf33b359ff47f09b66050d7715f993450a4d14
# Every staged checkpoint file at once: the SHA-256 of their sorted sha256sum listing.
PHONON_CHECKPOINT_SHA256=835ebd2cbaf9610cf1b8deebb8a6c907aa6a874b61489bde28d5d660f935ad63
RUST_TOOLCHAIN=1.100.1
MIN_SDK=29
# The voices PhononVoices.kt offers, by their names in the checkpoint.
VOICES=(Harper Zoey Lottie Hugh)

case "${1:-}" in
  "" | --host | --host-only) mode=${1:-} ;;
  *) sed -n '2,20p' "$0" >&2; exit 2 ;;
esac

cd "$(dirname "$0")/.."
root=$PWD
cache=$root/third_party/phonon
work=$cache/work
host_lib=$cache/host-$(uname -m)/libptts_ffi.so
assets=$root/app/src/phonon/assets/phonon
libs=$root/app/src/phonon/jniLibs

verify_sha256() {
  local file=$1 expected=$2 actual
  actual=$(sha256sum "$file" | awk '{print $1}')
  if [ "$actual" != "$expected" ]; then
    printf 'FAIL: SHA-256 mismatch for %s\n  expected: %s\n  actual:   %s\n' \
      "$file" "$expected" "$actual" >&2
    rm -f "$file"
    return 1
  fi
}

fetch_source() {
  [ ! -d "$work/src" ] || return 0
  mkdir -p "$work"
  git clone -q --depth 1 --branch "$PHONON_TAG" -c advice.detachedHead=false "$PHONON_REPO" "$work/src.part"
  local commit
  commit=$(git -C "$work/src.part" rev-parse HEAD)
  if [ "$commit" != "$PHONON_COMMIT" ]; then
    printf 'FAIL: %s is %s, expected %s\n' "$PHONON_TAG" "$commit" "$PHONON_COMMIT" >&2
    return 1
  fi
  # Sotto's one change; the patch says what and why.
  git -C "$work/src.part" apply "$root/tools/phonon/ptts-ffi-inline-decode.patch"
  mv "$work/src.part" "$work/src"
  rustup toolchain install "$RUST_TOOLCHAIN" --profile minimal --no-self-update \
    --target aarch64-linux-android --target x86_64-linux-android >/dev/null
}

build_checkpoint() {
  fetch_source
  local zip=$cache/phonon-31m-en-coreml.zip
  [ -f "$zip" ] || curl -fsSL -o "$zip" \
    "$PHONON_REPO/releases/download/$PHONON_TAG/phonon-31m-en-coreml.zip"
  verify_sha256 "$zip" "$PHONON_BUNDLE_SHA256"
  rm -rf "$work/bundle" "$work/checkpoint" "$cache/checkpoint"
  mkdir -p "$work/bundle"
  unzip -q "$zip" -d "$work/bundle"
  python3 -m venv "$work/venv"
  "$work/venv/bin/pip" -q install numpy==2.2.6
  "$work/venv/bin/python" "$root/tools/phonon/rebuild.py" \
    "$work/bundle/phonon-31m-en" "$work/checkpoint" >"$work/rebuild.log"
  (
    cd "$work/src"
    RUSTFLAGS="-C target-cpu=x86-64-v3" cargo "+$RUST_TOOLCHAIN" build --release --locked \
      -p ptts --features cli --example quantize
    target/release/examples/quantize --quant q8_0 --force-bf16 \
      "$work/checkpoint/model.safetensors" "$work/checkpoint/model.q8.gguf" >"$work/quantize.log"
  )
  rm "$work/checkpoint/model.safetensors"
  mv "$work/checkpoint" "$cache/checkpoint"
}

# As the makers' android/build.sh: xn picks its kernels at compile time, so the arm64
# library needs ARMv8.2 dotprod and fp16 (PhononVoices.kt checks for them), and pages of
# 16 KB for Android 15. Without cargo-ndk, which would be one more tool to pin.
build_android() {
  fetch_source
  local ndk=${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_ROOT:-}}}
  [ -d "$ndk" ] || { printf 'FAIL: set ANDROID_NDK_HOME to an installed NDK\n' >&2; return 1; }
  local bin=$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin
  local common="-C strip=symbols -C link-arg=-Wl,-z,max-page-size=16384 --remap-path-prefix=$work/src=xn-ptts"
  (
    cd "$work/src"
    unset RUSTFLAGS CARGO_ENCODED_RUSTFLAGS
    export AR_aarch64_linux_android=$bin/llvm-ar AR_x86_64_linux_android=$bin/llvm-ar
    export CC_aarch64_linux_android=$bin/aarch64-linux-android$MIN_SDK-clang
    export CC_x86_64_linux_android=$bin/x86_64-linux-android$MIN_SDK-clang
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$CC_aarch64_linux_android
    export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER=$CC_x86_64_linux_android
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="$common -C target-cpu=generic -C target-feature=+dotprod,+fp16"
    export CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS="$common -C target-cpu=x86-64"
    cargo "+$RUST_TOOLCHAIN" build --release --locked -p ptts-ffi \
      --target aarch64-linux-android --target x86_64-linux-android
  )
  mkdir -p "$cache/jniLibs/arm64-v8a" "$cache/jniLibs/x86_64"
  cp "$work/src/target/x86_64-linux-android/release/libptts_ffi.so" "$cache/jniLibs/x86_64/"
  cp "$work/src/target/aarch64-linux-android/release/libptts_ffi.so" "$cache/jniLibs/arm64-v8a/"
}

build_host() {
  fetch_source
  local flags="-C target-cpu=x86-64-v3"
  # On arm64, the phone library's flags, so tools/phonon/repeat.py checks the same kernels.
  [ "$(uname -m)" != aarch64 ] || flags="-C target-cpu=generic -C target-feature=+dotprod,+fp16"
  (cd "$work/src" && RUSTFLAGS="$flags" \
    cargo "+$RUST_TOOLCHAIN" build --release --locked -p ptts-ffi)
  mkdir -p "$(dirname "$host_lib")"
  cp "$work/src/target/release/libptts_ffi.so" "$host_lib"
}

mkdir -p "$cache"
if [ -n "$mode" ] && [ ! -f "$host_lib" ]; then build_host; fi
[ "$mode" != "--host-only" ] || exit 0
[ -f "$cache/checkpoint/model.q8.gguf" ] || build_checkpoint
[ -f "$cache/jniLibs/arm64-v8a/libptts_ffi.so" ] || build_android

rm -rf "$assets" "$libs"
mkdir -p "$assets/voices" "$libs"
cp "$cache"/checkpoint/{model.q8.gguf,config.json,tokenizer.json} "$assets/"
for voice in "${VOICES[@]}"; do cp "$cache/checkpoint/voices/$voice.safetensors" "$assets/voices/"; done

# On every run, not only after a build: in CI the checkpoint usually comes from actions/cache.
# The library has no recorded digest, since its bytes depend on the runner's NDK; its source,
# lock file and compiler are pinned instead, and the cache key covers this script.
listing=$(cd "$assets" && find . -type f | LC_ALL=C sort | xargs sha256sum)
actual=$(printf '%s\n' "$listing" | sha256sum | awk '{print $1}')
if [ "$actual" != "$PHONON_CHECKPOINT_SHA256" ]; then
  printf 'FAIL: SHA-256 mismatch for the Phonon checkpoint\n  expected: %s\n  actual:   %s\n%s\n' \
    "$PHONON_CHECKPOINT_SHA256" "$actual" "$listing" >&2
  rm -rf "$assets" "$cache/checkpoint"
  exit 1
fi
cp -r "$cache/jniLibs/." "$libs/"
# The app copies the checkpoint out of the APK once per version of it.
printf '%s\n' "${actual:0:16}" >"$assets/VERSION"
echo "staged the fast voices: checkpoint ${actual:0:16}, $(du -h "$libs/arm64-v8a/libptts_ffi.so" | cut -f1) arm64 library"
