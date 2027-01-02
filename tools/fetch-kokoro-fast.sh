#!/usr/bin/env bash
# Build and stage the faster Kokoro for a -Pphonon build: full-precision Kokoro-82M with its
# arithmetic rearranged (tools/kokoro-fast/rewrite.py). Nothing here is committed; like
# tools/fetch-third-party.sh, this script is the record.
#
#   tools/fetch-kokoro-fast.sh            build or reuse, verify, and stage for the app
#   tools/fetch-kokoro-fast.sh --no-stage only build and verify (third_party/kokoro-fast/model.onnx)
#
# The source weights and the result are both pinned by SHA-256. The same bytes come out on
# x86-64 and arm64. Needs python3 with venv, and gh when the source weights are not there yet.
set -euo pipefail

# The same file tools/fetch-third-party.sh records for the -Pfp32 build.
KOKORO_FP32_MODEL_SHA256=b40f62b166ac8164b0627ef48a0b358eda0985e272fb03ef5252e7206305da11
KOKORO_FAST_SHA256=55616b1ab7a023ffc1db13198fbd57d46403524104db86928aa68f9d3606a249

case "${1:-}" in "" | --no-stage) ;; *) sed -n '2,12p' "$0" >&2; exit 2 ;; esac
cd "$(dirname "$0")/.."
src=third_party/kokoro-multi-lang-v1_0/model.onnx
out=third_party/kokoro-fast/model.onnx

verify_sha256() {
  local actual
  actual=$(sha256sum "$1" | awk '{print $1}')
  if [ "$actual" != "$2" ]; then
    printf 'FAIL: SHA-256 mismatch for %s\n  expected: %s\n  actual:   %s\n' "$1" "$2" "$actual" >&2
    rm -f "$1"
    return 1
  fi
}

if [ ! -f "$out" ]; then
  if [ ! -f "$src" ]; then
    mkdir -p third_party
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    gh release download tts-models -R k2-fsa/sherpa-onnx -p kokoro-multi-lang-v1_0.tar.bz2 -D "$tmp"
    tar xjf "$tmp/kokoro-multi-lang-v1_0.tar.bz2" -C third_party kokoro-multi-lang-v1_0/model.onnx
  fi
  verify_sha256 "$src" "$KOKORO_FP32_MODEL_SHA256"
  mkdir -p "$(dirname "$out")"
  venv=third_party/kokoro-fast/venv
  [ -x "$venv/bin/python" ] || python3 -m venv "$venv"
  "$venv/bin/pip" -q install onnx==1.24.0 numpy==2.6.0 mpmath==1.3.0
  "$venv/bin/python" tools/kokoro-fast/rewrite.py "$src" "$out.part"
  mv "$out.part" "$out"
fi
verify_sha256 "$out" "$KOKORO_FAST_SHA256"
[ "${1:-}" != --no-stage ] || exit 0
mkdir -p app/src/phonon/assets/kokoro-fast
cp "$out" app/src/phonon/assets/kokoro-fast/model.onnx
echo "staged the faster Kokoro, $(du -h "$out" | cut -f1)"
