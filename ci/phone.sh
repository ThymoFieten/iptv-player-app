#!/usr/bin/env bash
# Tests on an emulator what cannot be repaired from a distance.
#   phone.sh start                 boots an emulator
#   phone.sh self-update OLD NEW   OLD must fetch NEW by itself, install it, and still start. Both look for updates on port 8123 of this computer.
#   phone.sh over OLD NEW          NEW must install over OLD, start, and keep what the app stored
set -euo pipefail
PACKAGE=app.iptvplayer.cast
IMAGE="system-images;android-34;aosp_atd;x86_64"
TOOLS="${ANDROID_HOME:?}/cmdline-tools/latest/bin"
ADB="$ANDROID_HOME/platform-tools/adb"
APKANALYZER="$TOOLS/apkanalyzer"
DATA=/data/data/$PACKAGE/files/ci-marker

shell() { "$ADB" shell "$@"; }
version() { shell dumpsys package "$PACKAGE" | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -1; }
fail() { echo "FAILED: $*" >&2; shell logcat -d -t 400 '*:W' >&2 || true; exit 1; }

start_app() {
    shell logcat -c
    shell am start -W -n "$PACKAGE/app.iptvcast.MainActivity" >/dev/null
    sleep "${SETTLE:-15}" # A crash at the start needs time to happen.
    local pid
    pid=$(shell pidof "$PACKAGE" || true)
    [ -n "$pid" ] || fail "the app stopped after it was opened"
    if grep -q "$PACKAGE" <<<"$(shell logcat -d -b crash)"; then fail "the app crashed"; fi
    grep -q "ResumedActivity.*$PACKAGE" <<<"$(shell dumpsys activity activities)" || fail "the app is not on the screen"
}

fresh() {
    "$ADB" uninstall "$PACKAGE" >/dev/null 2>&1 || true
    "$ADB" install "$1" >/dev/null
    start_app
    shell "mkdir -p $(dirname $DATA) && echo kept > $DATA"
}

still_works() {
    local want
    want=$("$APKANALYZER" manifest version-code "$1")
    [ "$(version)" = "$want" ] || fail "version $(version) is installed instead of $want"
    start_app
    [ "$(shell cat $DATA | tr -d '\r')" = kept ] || fail "the update threw away what the app had stored"
}

case "$1" in
start)
    # The two tools disagree about where an emulator belongs, unless told.
    export ANDROID_AVD_HOME="${RUNNER_TEMP:-/tmp}/avd"
    mkdir -p "$ANDROID_AVD_HOME"
    log="${RUNNER_TEMP:-/tmp}/emulator.log"
    yes | "$TOOLS/sdkmanager" --licenses >/dev/null 2>&1 || true
    "$TOOLS/sdkmanager" --install emulator platform-tools "$IMAGE" >/dev/null
    echo no | "$TOOLS/avdmanager" create avd --force --name ci --package "$IMAGE" >/dev/null
    nohup "$ANDROID_HOME/emulator/emulator" -avd ci -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect -memory 3072 >"$log" 2>&1 &
    timeout 120 "$ADB" wait-for-device || { tail -40 "$log"; exit 1; }
    # shellcheck disable=SC2016 # Runs on the phone.
    timeout 300 "$ADB" shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done' || { tail -40 "$log"; exit 1; }
    "$ADB" root >/dev/null; sleep 3; "$ADB" wait-for-device
    ;;
self-update | live)
    fresh "$2"
    folder=$(mktemp -d)
    cp "$3" "$folder/new.apk"
    printf '{"code": %s, "name": "test", "apk": "new.apk", "sha256": "%s"}' "$("$APKANALYZER" manifest version-code "$3")" "$(sha256sum "$3" | cut -d' ' -f1)" >"$folder/latest.json"
    [ "$1" = live ] || python3 -m http.server 8123 --directory "$folder" &
    server=$!
    trap 'kill $server || true' EXIT
    shell appops set "$PACKAGE" REQUEST_INSTALL_PACKAGES allow
    shell input keyevent KEYCODE_HOME
    sleep 5
    shell cmd jobscheduler run -f "$PACKAGE" 2
    want=$("$APKANALYZER" manifest version-code "$3")
    for _ in $(seq 40); do [ "$(version)" = "$want" ] && break; sleep 3; done
    still_works "$3"
    echo "The app updated itself from $("$APKANALYZER" manifest version-code "$2") to $want."
    ;;
over)
    fresh "$2"
    "$ADB" install -r "$3" >/dev/null || fail "the new version does not install over the old one"
    still_works "$3"
    echo "Version $("$APKANALYZER" manifest version-code "$3") installs over $("$APKANALYZER" manifest version-code "$2")."
    ;;
*) echo "Unknown: $1" >&2; exit 2 ;;
esac
