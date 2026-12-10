#!/usr/bin/env bash
# Regression for the manifest guard. The expected names are the exact
# uses-permission allowlist from constitution boundary 3 and ADR-007, not
# whatever the script currently embeds.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
guard=$root/tools/check-manifest-permissions.sh
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

local_names=(
  android.permission.FOREGROUND_SERVICE
  android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK
  android.permission.POST_NOTIFICATIONS
  android.permission.WAKE_LOCK
  page.stephens.sotto.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
)

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

write_dump() {
  local file=$1
  shift
  {
    printf 'package: page.stephens.sotto\n'
    printf 'permission: page.stephens.sotto.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION\n'
    for name in "$@"; do
      printf "uses-permission: name='%s'\n" "$name"
    done
  } >"$file"
}

expect_pass() {
  local flavor=$1 file=$2
  if ! "$guard" "$flavor" --dump "$file" >"$tmp/out" 2>"$tmp/err"; then
    printf 'expected pass: %s %s\n' "$flavor" "$file" >&2
    cat "$tmp/err" >&2
    exit 1
  fi
}

expect_fail() {
  local flavor=$1 file=$2 needle=$3
  if "$guard" "$flavor" --dump "$file" >"$tmp/out" 2>"$tmp/err"; then
    printf 'expected fail: %s %s\n' "$flavor" "$file" >&2
    exit 1
  fi
  if ! grep -F -q "$needle" "$tmp/err"; then
    printf 'expected failure to mention %s\n' "$needle" >&2
    cat "$tmp/err" >&2
    exit 1
  fi
}

write_dump "$tmp/local-exact.txt" "${local_names[@]}"
expect_pass local "$tmp/local-exact.txt"

write_dump "$tmp/sync-exact.txt" "${local_names[@]}" android.permission.INTERNET
expect_pass sync "$tmp/sync-exact.txt"

# Upper bound, not a required set, except INTERNET on sync.
write_dump "$tmp/sync-internet-only.txt" android.permission.INTERNET
expect_pass sync "$tmp/sync-internet-only.txt"
write_dump "$tmp/local-empty.txt"
expect_pass local "$tmp/local-empty.txt"

# A defined permission is not a use. Sync still needs a uses-permission INTERNET.
{
  printf 'package: page.stephens.sotto\n'
  printf 'permission: android.permission.INTERNET\n'
  printf "uses-permission: name='%s'\n" android.permission.WAKE_LOCK
} >"$tmp/sync-defined-not-used.txt"
expect_fail sync "$tmp/sync-defined-not-used.txt" "android.permission.INTERNET"

# The old guard matched these as substrings of allowed tokens.
write_dump "$tmp/local-fgs-data-sync.txt" "${local_names[@]}" \
  android.permission.FOREGROUND_SERVICE_DATA_SYNC
expect_fail local "$tmp/local-fgs-data-sync.txt" \
  "android.permission.FOREGROUND_SERVICE_DATA_SYNC"

write_dump "$tmp/local-fgs-projection.txt" "${local_names[@]}" \
  android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION
expect_fail local "$tmp/local-fgs-projection.txt" \
  "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION"

write_dump "$tmp/sync-internet2.txt" "${local_names[@]}" \
  android.permission.INTERNET android.permission.INTERNET2
expect_fail sync "$tmp/sync-internet2.txt" "android.permission.INTERNET2"

write_dump "$tmp/local-embedded-wake.txt" "${local_names[@]}" com.attacker.WAKE_LOCK
expect_fail local "$tmp/local-embedded-wake.txt" "com.attacker.WAKE_LOCK"

write_dump "$tmp/local-other-receiver.txt" "${local_names[@]}" \
  com.attacker.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
expect_fail local "$tmp/local-other-receiver.txt" \
  "com.attacker.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"

write_dump "$tmp/local-receiver-suffix.txt" "${local_names[@]}" \
  page.stephens.sotto.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION.extra
expect_fail local "$tmp/local-receiver-suffix.txt" \
  "page.stephens.sotto.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION.extra"

write_dump "$tmp/local-internet.txt" "${local_names[@]}" android.permission.INTERNET
expect_fail local "$tmp/local-internet.txt" "android.permission.INTERNET"

write_dump "$tmp/local-network-state.txt" "${local_names[@]}" \
  android.permission.ACCESS_NETWORK_STATE
expect_fail local "$tmp/local-network-state.txt" "android.permission.ACCESS_NETWORK_STATE"

write_dump "$tmp/sync-network-state.txt" "${local_names[@]}" \
  android.permission.INTERNET android.permission.ACCESS_NETWORK_STATE
expect_fail sync "$tmp/sync-network-state.txt" "android.permission.ACCESS_NETWORK_STATE"

write_dump "$tmp/local-contacts.txt" "${local_names[@]}" android.permission.READ_CONTACTS
expect_fail local "$tmp/local-contacts.txt" "android.permission.READ_CONTACTS"

write_dump "$tmp/sync-contacts.txt" "${local_names[@]}" \
  android.permission.INTERNET android.permission.READ_CONTACTS
expect_fail sync "$tmp/sync-contacts.txt" "android.permission.READ_CONTACTS"

write_dump "$tmp/sync-missing-internet.txt" "${local_names[@]}"
expect_fail sync "$tmp/sync-missing-internet.txt" "android.permission.INTERNET"

{
  cat "$tmp/local-exact.txt"
  printf "uses-permission-sdk-23: name='%s'\n" android.permission.READ_CONTACTS
} >"$tmp/sdk23.txt"
expect_fail local "$tmp/sdk23.txt" "android.permission.READ_CONTACTS"

{
  cat "$tmp/local-exact.txt"
  printf "uses-permission: name='%s' maxSdkVersion='28'\n" android.permission.WAKE_LOCK
} >"$tmp/max-sdk.txt"
expect_pass local "$tmp/max-sdk.txt"

{
  cat "$tmp/local-exact.txt"
  printf "optional-permission: name='%s'\n" android.permission.CAMERA
} >"$tmp/optional.txt"
expect_fail local "$tmp/optional.txt" "android.permission.CAMERA"

{
  cat "$tmp/local-exact.txt"
  printf "uses-permission: name='%s' surprise='1'\n" android.permission.WAKE_LOCK
} >"$tmp/trailer.txt"
expect_fail local "$tmp/trailer.txt" "unrecognized line"

# dump permissions does not emit requiredFeature. Accepting it would be a
# second parser the guard does not need.
{
  cat "$tmp/local-exact.txt"
  printf "uses-permission: name='%s' requiredFeature='android.hardware.camera'\n" \
    android.permission.WAKE_LOCK
} >"$tmp/required-feature.txt"
expect_fail local "$tmp/required-feature.txt" "unrecognized line"

printf "uses-permission: name=''\n" >"$tmp/empty-name.txt"
expect_fail local "$tmp/empty-name.txt" "empty name"

# A missing APK is a failure even before aapt runs.
if "$guard" local "$tmp/missing.apk" >"$tmp/out" 2>"$tmp/err"; then
  fail "missing APK was accepted"
fi
grep -F -q "missing.apk" "$tmp/err" || fail "missing APK error did not name the path"

# Both workflows call the guard on the APKs they build, and release cannot
# publish until that check has run.
ci=$root/.github/workflows/ci.yml
release=$root/.github/workflows/release.yml
grep -F -q 'tools/check-manifest-permissions-test.sh' "$ci"
grep -F -q 'tools/check-manifest-permissions.sh local app/build/outputs/apk/local/debug/' "$ci"
grep -F -q 'tools/check-manifest-permissions.sh sync app/build/outputs/apk/sync/debug/' "$ci"
grep -F -q 'tools/check-manifest-permissions-test.sh' "$release"
grep -F -q 'tools/check-manifest-permissions.sh local app/build/outputs/apk/local/release/' "$release"
grep -F -q 'tools/check-manifest-permissions.sh sync app/build/outputs/apk/sync/release/' "$release"
guard_line=$(grep -n 'tools/check-manifest-permissions.sh local' "$release" | head -1 | cut -d: -f1)
publish_line=$(grep -n 'gh release create' "$release" | head -1 | cut -d: -f1)
if [ -z "$guard_line" ] || [ -z "$publish_line" ] || [ "$guard_line" -ge "$publish_line" ]; then
  fail "release publishes before the manifest guard"
fi

# APK mode has to accept aapt's own dump, including maxSdkVersion, and reject
# the substring bypass the old guard allowed.
[ -n "${ANDROID_HOME:-}" ] || fail "ANDROID_HOME is unset"
shopt -s nullglob
aapts=("$ANDROID_HOME"/build-tools/*/aapt)
jars=("$ANDROID_HOME"/platforms/android-*/android.jar)
shopt -u nullglob
[ "${#aapts[@]}" -gt 0 ] || fail "aapt not found under $ANDROID_HOME/build-tools"
[ "${#jars[@]}" -gt 0 ] || fail "android.jar not found under $ANDROID_HOME/platforms"
aapt=${aapts[${#aapts[@]}-1]}
jar=${jars[${#jars[@]}-1]}
cat >"$tmp/AndroidManifest.xml" <<'EOF'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="page.stephens.sotto">
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <uses-permission android:name="android.permission.WAKE_LOCK" android:maxSdkVersion="28" />
    <permission android:name="page.stephens.sotto.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION" android:protectionLevel="signature" />
    <uses-permission android:name="page.stephens.sotto.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION" />
</manifest>
EOF
"$aapt" package -M "$tmp/AndroidManifest.xml" -I "$jar" -F "$tmp/local.apk" >&2
if ! "$guard" local "$tmp/local.apk" >"$tmp/out" 2>"$tmp/err"; then
  cat "$tmp/err" >&2
  fail "aapt local APK was rejected"
fi
cat >"$tmp/AndroidManifest.xml" <<'EOF'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="page.stephens.sotto">
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
</manifest>
EOF
"$aapt" package -M "$tmp/AndroidManifest.xml" -I "$jar" -F "$tmp/bad.apk" >&2
if "$guard" sync "$tmp/bad.apk" >"$tmp/out" 2>"$tmp/err"; then
  fail "aapt accepted FOREGROUND_SERVICE_DATA_SYNC"
fi
grep -F -q "android.permission.FOREGROUND_SERVICE_DATA_SYNC" "$tmp/err" \
  || fail "aapt rejection did not name FOREGROUND_SERVICE_DATA_SYNC"

printf 'ok\n'
