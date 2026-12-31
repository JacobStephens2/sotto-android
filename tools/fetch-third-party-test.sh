#!/usr/bin/env bash
# Regression for third-party digest verification. The expected digests are
# computed here from the fixture bytes with sha256sum or shasum and written
# into a sandbox copy of the fetch script, never read back from the script's
# own constants, so a verify step that compares a file to itself cannot pass.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
fetch=$root/tools/fetch-third-party.sh
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

# Same tool choice as the fetch script, so the regression also runs on a
# shasum-only host; the digests below still come from the fixture bytes.
sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    fail "sha256sum or shasum not found"
  fi
}

# Fixtures: fake upstream bytes with the layout the fetch script stages.
fixtures=$tmp/fixtures
mkdir -p "$fixtures"
printf 'fake sherpa aar bytes\n' >"$fixtures/sherpa-onnx-1.13.2.aar"
model_src=$tmp/model-src/kokoro-int8-multi-lang-v1_0
mkdir -p "$model_src/espeak-ng-data" "$model_src/dict"
printf 'fake int8 model\n' >"$model_src/model.int8.onnx"
printf 'fake voices\n' >"$model_src/voices.bin"
printf 'fake tokens\n' >"$model_src/tokens.txt"
printf 'fake lexicon us\n' >"$model_src/lexicon-us-en.txt"
printf 'fake lexicon zh\n' >"$model_src/lexicon-zh.txt"
printf 'fake phondata\n' >"$model_src/espeak-ng-data/phondata"
printf 'fake dict\n' >"$model_src/dict/README"
tar cjf "$fixtures/kokoro-int8-multi-lang-v1_0.tar.bz2" \
  -C "$tmp/model-src" kokoro-int8-multi-lang-v1_0

printf 'fake fp32 model\n' >"$tmp/fp32-model.onnx"

good_aar_sha=$(sha256_of "$fixtures/sherpa-onnx-1.13.2.aar")
good_archive_sha=$(sha256_of "$fixtures/kokoro-int8-multi-lang-v1_0.tar.bz2")
good_fp32_sha=$(sha256_of "$tmp/fp32-model.onnx")

bad_fixtures=$tmp/bad-fixtures
mkdir -p "$bad_fixtures"
printf 'tampered aar bytes\n' >"$bad_fixtures/sherpa-onnx-1.13.2.aar"
cp "$fixtures/kokoro-int8-multi-lang-v1_0.tar.bz2" "$bad_fixtures/"

bad_archive_fixtures=$tmp/bad-archive-fixtures
mkdir -p "$bad_archive_fixtures"
cp "$fixtures/sherpa-onnx-1.13.2.aar" "$bad_archive_fixtures/"
printf 'tampered archive bytes\n' >"$bad_archive_fixtures/kokoro-int8-multi-lang-v1_0.tar.bz2"

# gh stub: serves fixture bytes for `gh release download` and logs each call,
# so a cache-restore case can prove no download happened.
mkdir -p "$tmp/bin"
cat >"$tmp/bin/gh" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$*" >>"${GH_STUB_LOG:?}"
pattern=
dir=
while [ $# -gt 0 ]; do
  case "$1" in
    -p) pattern=$2; shift 2 ;;
    -D) dir=$2; shift 2 ;;
    *) shift ;;
  esac
done
mkdir -p "$dir"
cp "${GH_STUB_FIXTURES:?}/$pattern" "$dir/$pattern"
EOF
chmod +x "$tmp/bin/gh"

make_sandbox() {
  local dir=$1
  mkdir -p "$dir/tools" "$dir/third_party"
  cp "$fetch" "$dir/tools/fetch-third-party.sh"
  sed -e "s/^SHERPA_ONNX_AAR_SHA256=.*/SHERPA_ONNX_AAR_SHA256=$good_aar_sha/" \
    -e "s/^KOKORO_INT8_ARCHIVE_SHA256=.*/KOKORO_INT8_ARCHIVE_SHA256=$good_archive_sha/" \
    -e "s/^KOKORO_FP32_MODEL_SHA256=.*/KOKORO_FP32_MODEL_SHA256=$good_fp32_sha/" \
    "$dir/tools/fetch-third-party.sh" >"$dir/tools/fetch-third-party.sh.tmp"
  mv "$dir/tools/fetch-third-party.sh.tmp" "$dir/tools/fetch-third-party.sh"
  chmod +x "$dir/tools/fetch-third-party.sh"
  grep -F -q "SHERPA_ONNX_AAR_SHA256=$good_aar_sha" "$dir/tools/fetch-third-party.sh" \
    || fail "fetch script does not record SHERPA_ONNX_AAR_SHA256"
  grep -F -q "KOKORO_INT8_ARCHIVE_SHA256=$good_archive_sha" "$dir/tools/fetch-third-party.sh" \
    || fail "fetch script does not record KOKORO_INT8_ARCHIVE_SHA256"
  grep -F -q "KOKORO_FP32_MODEL_SHA256=$good_fp32_sha" "$dir/tools/fetch-third-party.sh" \
    || fail "fetch script does not record KOKORO_FP32_MODEL_SHA256"
  : >"$dir/gh.log"
}

run_fetch() {
  local dir=$1 served=$2
  GH_STUB_LOG="$dir/gh.log" GH_STUB_FIXTURES="$served" PATH="$tmp/bin:$PATH" \
    "$dir/tools/fetch-third-party.sh"
}

expect_fetch_pass() {
  local dir=$1 served=$2
  if ! run_fetch "$dir" "$served" >"$dir/out" 2>"$dir/err"; then
    printf 'expected pass: %s\n' "$dir" >&2
    cat "$dir/err" >&2
    exit 1
  fi
}

expect_fetch_fail() {
  local dir=$1 served=$2 needle=$3
  if run_fetch "$dir" "$served" >"$dir/out" 2>"$dir/err"; then
    printf 'expected fail: %s\n' "$dir" >&2
    exit 1
  fi
  if ! grep -F -q "SHA-256 mismatch" "$dir/err"; then
    printf 'expected failure to report a SHA-256 mismatch\n' >&2
    cat "$dir/err" >&2
    exit 1
  fi
  if ! grep -F -q "$needle" "$dir/err"; then
    printf 'expected failure to mention %s\n' "$needle" >&2
    cat "$dir/err" >&2
    exit 1
  fi
}

# A download whose bytes do not match the recorded digest fails, stages
# nothing, and removes the bad file so a re-run downloads it again.
case_dir=$tmp/download-mismatch
make_sandbox "$case_dir"
expect_fetch_fail "$case_dir" "$bad_fixtures" "sherpa-onnx-1.13.2.aar"
[ ! -f "$case_dir/app/libs/sherpa-onnx-1.13.2.aar" ] \
  || fail "mismatched download was staged into app/libs"
[ ! -f "$case_dir/third_party/sherpa-onnx-1.13.2.aar" ] \
  || fail "mismatched download was left in third_party"

# The same holds for a downloaded model archive.
case_dir=$tmp/download-mismatch-archive
make_sandbox "$case_dir"
expect_fetch_fail "$case_dir" "$bad_archive_fixtures" "kokoro-int8-multi-lang-v1_0.tar.bz2"
[ ! -f "$case_dir/app/src/precision/int8/models/model.int8.onnx" ] \
  || fail "model was staged from a mismatched download"
[ ! -f "$case_dir/third_party/kokoro-int8-multi-lang-v1_0.tar.bz2" ] \
  || fail "mismatched download was left in third_party"

# A cache-restored AAR is verified even though no download happens.
case_dir=$tmp/cache-mismatch-aar
make_sandbox "$case_dir"
printf 'tampered aar bytes\n' >"$case_dir/third_party/sherpa-onnx-1.13.2.aar"
cp "$fixtures/kokoro-int8-multi-lang-v1_0.tar.bz2" "$case_dir/third_party/"
expect_fetch_fail "$case_dir" "$fixtures" "sherpa-onnx-1.13.2.aar"
[ ! -s "$case_dir/gh.log" ] || fail "cache case downloaded instead of verifying the restored file"
[ ! -f "$case_dir/app/libs/sherpa-onnx-1.13.2.aar" ] \
  || fail "mismatched cache file was staged into app/libs"

# A cache-restored model archive is verified the same way.
case_dir=$tmp/cache-mismatch-archive
make_sandbox "$case_dir"
cp "$fixtures/sherpa-onnx-1.13.2.aar" "$case_dir/third_party/"
printf 'tampered archive bytes\n' >"$case_dir/third_party/kokoro-int8-multi-lang-v1_0.tar.bz2"
expect_fetch_fail "$case_dir" "$fixtures" "kokoro-int8-multi-lang-v1_0.tar.bz2"
[ ! -s "$case_dir/gh.log" ] || fail "cache case downloaded instead of verifying the restored file"
[ ! -f "$case_dir/app/src/precision/int8/models/model.int8.onnx" ] \
  || fail "model was staged from a mismatched archive"

# Matching downloads stage the AAR and the model files.
case_dir=$tmp/download-ok
make_sandbox "$case_dir"
expect_fetch_pass "$case_dir" "$fixtures"
cmp "$fixtures/sherpa-onnx-1.13.2.aar" "$case_dir/app/libs/sherpa-onnx-1.13.2.aar" \
  || fail "staged AAR differs from the verified download"
grep -F -q 'fake int8 model' "$case_dir/app/src/precision/int8/models/model.int8.onnx" \
  || fail "int8 model was not staged from the verified archive"
for staged in voices.bin tokens.txt lexicon-us-en.txt lexicon-zh.txt \
  espeak-ng-data/phondata dict/README; do
  [ -f "$case_dir/app/src/main/assets/models/$staged" ] \
    || fail "missing staged model file: $staged"
done

# A restored extracted directory cannot override the verified archive: the
# staged model comes from the archive, not from the tampered copy.
case_dir=$tmp/cache-tampered-extract
make_sandbox "$case_dir"
cp "$fixtures/sherpa-onnx-1.13.2.aar" "$case_dir/third_party/"
cp "$fixtures/kokoro-int8-multi-lang-v1_0.tar.bz2" "$case_dir/third_party/"
mkdir -p "$case_dir/third_party/kokoro-int8-multi-lang-v1_0"
printf 'tampered model\n' >"$case_dir/third_party/kokoro-int8-multi-lang-v1_0/model.int8.onnx"
expect_fetch_pass "$case_dir" "$fixtures"
[ ! -s "$case_dir/gh.log" ] || fail "cache case downloaded instead of using the restored files"
grep -F -q 'fake int8 model' "$case_dir/app/src/precision/int8/models/model.int8.onnx" \
  || fail "staged model did not come from the verified archive"
if grep -F -q 'tampered model' "$case_dir/app/src/precision/int8/models/model.int8.onnx"; then
  fail "tampered extracted model was staged"
fi

# The optional fp32 weights are verified too when present, and a tampered
# cache-restored copy fails instead of being staged.
case_dir=$tmp/cache-fp32-ok
make_sandbox "$case_dir"
cp "$fixtures/sherpa-onnx-1.13.2.aar" "$case_dir/third_party/"
cp "$fixtures/kokoro-int8-multi-lang-v1_0.tar.bz2" "$case_dir/third_party/"
mkdir -p "$case_dir/third_party/kokoro-multi-lang-v1_0"
cp "$tmp/fp32-model.onnx" "$case_dir/third_party/kokoro-multi-lang-v1_0/model.onnx"
expect_fetch_pass "$case_dir" "$fixtures"
grep -F -q 'fake fp32 model' "$case_dir/app/src/precision/fp32/models/model.fp32.onnx" \
  || fail "verified fp32 model was not staged"

case_dir=$tmp/cache-fp32-mismatch
make_sandbox "$case_dir"
cp "$fixtures/sherpa-onnx-1.13.2.aar" "$case_dir/third_party/"
cp "$fixtures/kokoro-int8-multi-lang-v1_0.tar.bz2" "$case_dir/third_party/"
mkdir -p "$case_dir/third_party/kokoro-multi-lang-v1_0"
printf 'tampered fp32 model\n' >"$case_dir/third_party/kokoro-multi-lang-v1_0/model.onnx"
expect_fetch_fail "$case_dir" "$fixtures" "kokoro-multi-lang-v1_0/model.onnx"
[ ! -f "$case_dir/app/src/precision/fp32/models/model.fp32.onnx" ] \
  || fail "tampered fp32 model was staged"

# CI has sha256sum, so force the shasum branch once or it could break
# unseen. The restricted PATH holds every external command the fetch
# script and the gh stub call, minus sha256sum.
if command -v shasum >/dev/null 2>&1; then
  case_dir=$tmp/shasum-download-ok
  make_sandbox "$case_dir"
  shasum_bin=$tmp/shasum-bin
  mkdir -p "$shasum_bin"
  for tool in awk bash bzip2 cp dirname mkdir rm tar shasum; do
    tool_path=$(command -v "$tool") || fail "forced-shasum case needs $tool"
    ln -s "$tool_path" "$shasum_bin/$tool"
  done
  if ! GH_STUB_LOG="$case_dir/gh.log" GH_STUB_FIXTURES="$fixtures" \
    PATH="$tmp/bin:$shasum_bin" "$case_dir/tools/fetch-third-party.sh" \
    >"$case_dir/out" 2>"$case_dir/err"; then
    printf 'expected pass through the shasum branch\n' >&2
    cat "$case_dir/err" >&2
    exit 1
  fi
  grep -F -q 'fake int8 model' "$case_dir/app/src/precision/int8/models/model.int8.onnx" \
    || fail "shasum-branch run did not stage the int8 model"
fi

# The shipped script records one 64-hex digest per artifact, the release
# workflow pins every action to a commit SHA, and both workflows run this
# regression before fetching.
grep -E -q '^SHERPA_ONNX_AAR_SHA256=[0-9a-f]{64}$' "$fetch" \
  || fail "fetch script does not record a SHA-256 for the sherpa-onnx AAR"
grep -E -q '^KOKORO_INT8_ARCHIVE_SHA256=[0-9a-f]{64}$' "$fetch" \
  || fail "fetch script does not record a SHA-256 for the Kokoro archive"
grep -E -q '^KOKORO_FP32_MODEL_SHA256=[0-9a-f]{64}$' "$fetch" \
  || fail "fetch script does not record a SHA-256 for the fp32 model"

ci=$root/.github/workflows/ci.yml
release=$root/.github/workflows/release.yml
grep -F -q 'tools/fetch-third-party-test.sh' "$ci" \
  || fail "ci.yml does not run tools/fetch-third-party-test.sh"
grep -F -q 'tools/fetch-third-party-test.sh' "$release" \
  || fail "release.yml does not run tools/fetch-third-party-test.sh"
grep -F -q 'tools/fetch-third-party.sh' "$ci" || fail "ci.yml no longer fetches third-party files"
grep -F -q 'tools/fetch-third-party.sh' "$release" \
  || fail "release.yml no longer fetches third-party files"
for workflow in "$ci" "$release"; do
  # Order the run steps, not every mention: the cache key also names the
  # fetch script (hashFiles) and sits above both steps.
  regression_line=$(grep -n -F 'run: tools/fetch-third-party-test.sh' "$workflow" | head -1 | cut -d: -f1)
  fetch_line=$(grep -n -F 'run: tools/fetch-third-party.sh' "$workflow" | head -1 | cut -d: -f1)
  if [ -z "$regression_line" ] || [ -z "$fetch_line" ] \
    || [ "$regression_line" -ge "$fetch_line" ]; then
    fail "$workflow fetches third-party files before the digest regression"
  fi
  # The cache key must track the recorded digests: a static key restores
  # bytes cached before verification (or before an upstream asset was
  # replaced) on every run, so the fetch fails forever instead of
  # downloading the recorded bytes once under a fresh key.
  grep -F -q "hashFiles('tools/fetch-third-party.sh')" "$workflow" \
    || fail "$workflow does not key the third_party cache by the fetch script hash"
done

uses_count=0
while IFS= read -r line; do
  uses_count=$((uses_count + 1))
  if ! printf '%s' "$line" | grep -E -q '@[0-9a-f]{40}([[:space:]]|$)'; then
    fail "release action is not pinned to a commit SHA: $line"
  fi
done < <(grep -E 'uses:[[:space:]]' "$release")
[ "$uses_count" -gt 0 ] || fail "release.yml has no uses: lines to pin"

printf 'ok\n'
