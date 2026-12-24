#!/usr/bin/env bash
set -euo pipefail

artifacts=artifacts/emulator
mkdir -p "$artifacts"
extra_wait=${EXTRA_WAIT:-25}
if [[ ! "$extra_wait" =~ ^[0-9]+$ ]]; then
  echo "EXTRA_WAIT must be a nonnegative integer" >&2
  exit 1
fi

adb wait-for-device
{
  echo "release=$(adb shell getprop ro.build.version.release | tr -d '\r')"
  echo "sdk=$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
  echo "abi=$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"
  adb shell wm size | tr -d '\r'
  adb shell wm density | tr -d '\r'
} > "$artifacts/device-info.txt"

shopt -s nullglob
apks=(app/build/outputs/apk/debug/*.apk)
if (( ${#apks[@]} != 1 )); then
  echo "Expected exactly one debug APK; found ${#apks[@]}" >&2
  exit 1
fi
APK=${apks[0]}
echo "Installing $APK"
adb install -r -t "$APK"
adb logcat -c
if ! adb shell am start -W -n com.dc.andagent/.MainActivity > "$artifacts/am-start.txt" 2>&1; then
  cat "$artifacts/am-start.txt" >&2
  exit 1
fi
if ! grep -q '^Status: ok' "$artifacts/am-start.txt"; then
  cat "$artifacts/am-start.txt" >&2
  echo "MainActivity did not report a successful launch" >&2
  exit 1
fi
sleep "$extra_wait"
adb exec-out screencap -p > "$artifacts/01-home.png"
if [[ ! -s "$artifacts/01-home.png" ]] || ! file -b --mime-type "$artifacts/01-home.png" | grep -qx 'image/png'; then
  echo 'Screenshot missing or is not a PNG' >&2
  exit 1
fi
adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 || true
adb pull /sdcard/ui.xml "$artifacts/ui.xml" || true
adb shell dumpsys activity activities > "$artifacts/activities.txt" 2>&1 || true
adb logcat -d > "$artifacts/logcat.txt" 2>&1 || true
