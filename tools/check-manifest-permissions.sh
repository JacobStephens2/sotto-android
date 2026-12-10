#!/usr/bin/env bash
# Fail when an APK uses a permission outside the exact names constitution
# boundary 3 and ADR-007 allow. Substring matches are not enough: a longer
# name such as FOREGROUND_SERVICE_DATA_SYNC must fail.
set -euo pipefail

# local, both flavors. sync may add only INTERNET, and it must use it.
local_allow=(
  android.permission.FOREGROUND_SERVICE
  android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK
  android.permission.POST_NOTIFICATIONS
  android.permission.WAKE_LOCK
  page.stephens.sotto.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
)
sync_internet=android.permission.INTERNET
q="'"

usage() {
  printf 'Usage: %s <local|sync> <apk>\n       %s <local|sync> --dump <aapt-dump>\n' \
    "$0" "$0" >&2
}

fail() {
  printf 'FAIL: %s\n' "$*" >&2
  exit 1
}

is_allowed() {
  local flavor=$1 name=$2 candidate
  for candidate in "${local_allow[@]}"; do
    [ "$name" = "$candidate" ] && return 0
  done
  [ "$flavor" = "sync" ] && [ "$name" = "$sync_internet" ]
}

# aapt dump permissions may append maxSdkVersion, requiredFeature, and
# requiredNotFeature after the quoted name. Anything else is rejected.
trailer_ok() {
  local rest=$1 key value
  while [ -n "$rest" ]; do
    case "$rest" in
      " maxSdkVersion=$q"*) key=" maxSdkVersion" ;;
      " requiredFeature=$q"*) key=" requiredFeature" ;;
      " requiredNotFeature=$q"*) key=" requiredNotFeature" ;;
      *) return 1 ;;
    esac
    rest=${rest#*"$key=$q"}
    value=${rest%%"$q"*}
    [ "$rest" != "$value" ] || return 1
    rest=${rest:${#value}+1}
    case "$key" in
      " maxSdkVersion")
        case "$value" in
          "" | *[!0-9]*) return 1 ;;
        esac
        ;;
    esac
  done
}

request_name() {
  local line=$1 rest
  case "$line" in
    "uses-permission: name=$q"*) ;;
    "uses-permission-sdk-23: name=$q"*) ;;
    "optional-permission: name=$q"*) ;;
    *) return 1 ;;
  esac
  rest=${line#*"name=$q"}
  request_parsed_name=${rest%%"$q"*}
  [ "$rest" != "$request_parsed_name" ] || return 1
  rest=${rest:${#request_parsed_name}+1}
  trailer_ok "$rest"
}

plain_token() {
  case $1 in
    "" | *" "* | *"$q"*) return 1 ;;
  esac
}

check_dump() {
  local flavor=$1 file=$2 line name seen_internet=0
  [ -f "$file" ] || fail "permission dump not found: $file"
  cat "$file"
  while IFS= read -r line || [ -n "$line" ]; do
    [ -n "$line" ] || continue
    case "$line" in
      "package: "*)
        plain_token "${line#"package: "}" \
          || fail "$flavor permission dump has an unrecognized line: $line"
        continue
        ;;
      "permission: "*)
        plain_token "${line#"permission: "}" \
          || fail "$flavor permission dump has an unrecognized line: $line"
        continue
        ;;
    esac
    if ! request_name "$line"; then
      fail "$flavor permission dump has an unrecognized line: $line"
    fi
    name=$request_parsed_name
    [ -n "$name" ] || fail "$flavor uses-permission has an empty name"
    if ! is_allowed "$flavor" "$name"; then
      fail "$flavor uses-permission '$name' is outside the allowlist"
    fi
    [ "$name" = "$sync_internet" ] && seen_internet=1
  done <"$file"
  if [ "$flavor" = "sync" ] && [ "$seen_internet" -ne 1 ]; then
    fail "sync does not use $sync_internet"
  fi
}

dump_apk() {
  local apk=$1 aapt candidates
  [ -f "$apk" ] || fail "APK not found: $apk"
  [ -n "${ANDROID_HOME:-}" ] || fail "ANDROID_HOME is unset; cannot read $apk"
  shopt -s nullglob
  candidates=("$ANDROID_HOME"/build-tools/*/aapt)
  shopt -u nullglob
  [ "${#candidates[@]}" -gt 0 ] || fail "aapt not found under $ANDROID_HOME/build-tools"
  aapt=${candidates[${#candidates[@]}-1]}
  "$aapt" dump permissions "$apk"
}

if [ "$#" -eq 3 ] && [ "$2" = "--dump" ]; then
  flavor=$1
  dump_file=$3
elif [ "$#" -eq 2 ]; then
  flavor=$1
  dump_file=$(mktemp)
  trap 'rm -f "$dump_file"' EXIT
  dump_apk "$2" >"$dump_file"
else
  usage
  exit 2
fi

case "$flavor" in
  local | sync) ;;
  *) usage; exit 2 ;;
esac

check_dump "$flavor" "$dump_file"
