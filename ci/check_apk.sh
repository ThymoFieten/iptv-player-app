#!/usr/bin/env bash
# Refuses a file that phones would reject, or that could not update itself any more. check_apk.sh NEW PUBLISHED CODE
set -euo pipefail
A="${ANDROID_HOME:?}/cmdline-tools/latest/bin/apkanalyzer"
SIGNER=$(find "$ANDROID_HOME/build-tools" -name apksigner | sort -V | tail -1)
key() { "$SIGNER" verify --print-certs "$1" | sed -n 's/.*certificate SHA-256 digest: //p' | sort -u; }
fail() { echo "FAILED: $*" >&2; exit 1; }
[ "$("$A" manifest application-id "$1")" = app.iptvplayer.cast ] || fail "wrong package name"
[ "$("$A" manifest version-code "$1")" = "$3" ] || fail "wrong version"
[ "$("$A" manifest version-code "$1")" -gt "$("$A" manifest version-code "$2")" ] || fail "not newer than the published version"
[ -n "$(key "$2")" ] || fail "the published version has no readable signature"
[ "$(key "$1")" = "$(key "$2")" ] || fail "signed with another key than the published version"
permissions=$("$A" manifest permissions "$1")
for p in INTERNET REQUEST_INSTALL_PACKAGES UPDATE_PACKAGES_WITHOUT_USER_ACTION; do grep -q "android.permission.$p$" <<<"$permissions" || fail "no permission $p"; done
folder=$(mktemp -d); unzip -q "$1" 'classes*.dex' -d "$folder"
grep -qaF "https://raw.githubusercontent.com/ThymoFieten/iptv-player/main/latest.json" "$folder"/classes*.dex || fail "does not look for updates on the download page"
echo "The file is in order."
