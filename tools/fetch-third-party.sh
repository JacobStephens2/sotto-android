#!/usr/bin/env bash
# Fetch the sherpa-onnx AAR and the Kokoro int8 model, and stage them where the
# build expects them. Neither is committed (size); this script is the record.
# The SHA-256 digests below pin the exact upstream bytes from the
# k2-fsa/sherpa-onnx releases (v1.13.2 for the AAR, tts-models for the Kokoro
# archive); update them only with a deliberate upstream bump. A replaced
# release asset or a poisoned third_party cache fails here instead of
# reaching the APK.
set -euo pipefail

SHERPA_ONNX_AAR_SHA256=aa5505c0ec4f8bdaee5f214a64ba3012be64f2aecc022e82a64f33392b8dd245
KOKORO_INT8_ARCHIVE_SHA256=986f8279096a8feeba7debbb229c9d878cb52caed46ad53279b2a0557bf121d7
# Only the extracted fp32 weights file is ever staged, so its own digest is
# recorded; it comes from the kokoro-multi-lang-v1_0 archive in tts-models.
KOKORO_FP32_MODEL_SHA256=b40f62b166ac8164b0627ef48a0b358eda0985e272fb03ef5252e7206305da11

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    printf 'FAIL: sha256sum or shasum is required to verify third-party downloads\n' >&2
    return 1
  fi
}

# Verification runs on every invocation, not only after a download: in CI the
# files usually arrive from the actions/cache restore of third_party.
verify_sha256() {
  local file=$1 expected=$2 actual
  actual=$(sha256_of "$file")
  if [ "$actual" != "$expected" ]; then
    printf 'FAIL: SHA-256 mismatch for %s\n  expected: %s\n  actual:   %s\n' \
      "$file" "$expected" "$actual" >&2
    rm -f "$file"
    printf 'removed %s; restore the recorded bytes and re-run (CI: delete the third_party cache entry first)\n' \
      "$file" >&2
    return 1
  fi
}

cd "$(dirname "$0")/.."
mkdir -p third_party app/libs app/src/main/assets/models app/src/precision/int8/models app/src/precision/fp32/models
[ -f third_party/sherpa-onnx-1.13.2.aar ] || gh release download v1.13.2 -R k2-fsa/sherpa-onnx -p "sherpa-onnx-1.13.2.aar" -D third_party
[ -f third_party/kokoro-int8-multi-lang-v1_0.tar.bz2 ] || gh release download tts-models -R k2-fsa/sherpa-onnx -p "kokoro-int8-multi-lang-v1_0.tar.bz2" -D third_party
verify_sha256 third_party/sherpa-onnx-1.13.2.aar "$SHERPA_ONNX_AAR_SHA256"
verify_sha256 third_party/kokoro-int8-multi-lang-v1_0.tar.bz2 "$KOKORO_INT8_ARCHIVE_SHA256"
# Re-extract from the verified archive on every run, so a restored cache
# cannot stage model files the archive does not contain.
rm -rf third_party/kokoro-int8-multi-lang-v1_0
tar xjf third_party/kokoro-int8-multi-lang-v1_0.tar.bz2 -C third_party
cp third_party/sherpa-onnx-1.13.2.aar app/libs/
cd third_party/kokoro-int8-multi-lang-v1_0
cp model.int8.onnx ../../app/src/precision/int8/models/
cp voices.bin tokens.txt lexicon-us-en.txt lexicon-zh.txt ../../app/src/main/assets/models/
cp -r espeak-ng-data dict ../../app/src/main/assets/models/
cd ../..
# fp32 model only when present (the -Pfp32 A/B build); not fetched by
# default, but verified like the rest before it is staged.
if [ -f third_party/kokoro-multi-lang-v1_0/model.onnx ]; then
  verify_sha256 third_party/kokoro-multi-lang-v1_0/model.onnx "$KOKORO_FP32_MODEL_SHA256"
  cp third_party/kokoro-multi-lang-v1_0/model.onnx app/src/precision/fp32/models/model.fp32.onnx
fi
echo "staged shared assets + int8 model (+ fp32 if fetched)"
