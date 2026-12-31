#!/usr/bin/env bash
# Regression for tools/fetch-phonon.sh: a restored cache is checked against the recorded
# digest before it is staged. No network and no compiler; the cache here holds fake files,
# and the expected digest is computed from them, not read back from the script.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

cache=$tmp/third_party/phonon
mkdir -p "$tmp/tools" "$cache/checkpoint/voices" "$cache/jniLibs/arm64-v8a" "$cache/jniLibs/x86_64"
printf 'fake weights\n' >"$cache/checkpoint/model.q8.gguf"
printf 'fake config\n' >"$cache/checkpoint/config.json"
printf 'fake tokenizer\n' >"$cache/checkpoint/tokenizer.json"
for voice in Harper Zoey Lottie Hugh Unlisted; do
  printf 'fake %s\n' "$voice" >"$cache/checkpoint/voices/$voice.safetensors"
done
printf 'fake arm64\n' >"$cache/jniLibs/arm64-v8a/libptts_ffi.so"
printf 'fake x86_64\n' >"$cache/jniLibs/x86_64/libptts_ffi.so"
good=$(cd "$cache/checkpoint" && sha256sum ./config.json ./model.q8.gguf ./tokenizer.json \
  ./voices/{Harper,Hugh,Lottie,Zoey}.safetensors | sha256sum | awk '{print $1}')

grep -E -q '^PHONON_COMMIT=[0-9a-f]{40}$' "$root/tools/fetch-phonon.sh" || fail "source commit is not pinned"
grep -E -q '^PHONON_BUNDLE_SHA256=[0-9a-f]{64}$' "$root/tools/fetch-phonon.sh" || fail "bundle digest is not recorded"
grep -E -q '^PHONON_CHECKPOINT_SHA256=[0-9a-f]{64}$' "$root/tools/fetch-phonon.sh" || fail "checkpoint digest is not recorded"
sed "s/^PHONON_CHECKPOINT_SHA256=.*/PHONON_CHECKPOINT_SHA256=$good/" \
  "$root/tools/fetch-phonon.sh" >"$tmp/tools/fetch-phonon.sh"
chmod +x "$tmp/tools/fetch-phonon.sh"

staged=$tmp/app/src/phonon/assets/phonon
"$tmp/tools/fetch-phonon.sh" >"$tmp/out" 2>"$tmp/err" || { cat "$tmp/err" >&2; fail "matching cache was refused"; }
[ "$(cat "$staged/VERSION")" = "${good:0:16}" ] || fail "VERSION does not name the checkpoint"
[ -f "$tmp/app/src/phonon/jniLibs/arm64-v8a/libptts_ffi.so" ] || fail "library was not staged"
[ ! -e "$staged/voices/Unlisted.safetensors" ] || fail "a voice the app does not offer was staged"

printf 'tampered\n' >"$cache/checkpoint/voices/Zoey.safetensors"
if "$tmp/tools/fetch-phonon.sh" >"$tmp/out" 2>"$tmp/err"; then fail "tampered cache was accepted"; fi
grep -F -q 'SHA-256 mismatch' "$tmp/err" || fail "refusal does not name the mismatch"
[ ! -e "$staged" ] || fail "tampered checkpoint was staged"
[ ! -e "$cache/checkpoint" ] || fail "tampered checkpoint was left in the cache"

# The app offers exactly the voices that are staged.
offered=$(grep -oE 'Voice\("ph_[a-z]+", "[A-Za-z]+"' \
  "$root/app/src/main/kotlin/page/stephens/sotto/shell/synth/PhononVoices.kt" | cut -d'"' -f4 | sort | xargs)
listed=$(sed -n 's/^VOICES=(\(.*\))$/\1/p' "$root/tools/fetch-phonon.sh" | tr ' ' '\n' | sort | xargs)
[ "$offered" = "$listed" ] || fail "PhononVoices.kt offers '$offered', the script stages '$listed'"

printf 'ok\n'
