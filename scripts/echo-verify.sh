#!/usr/bin/env bash
# Safe Echo Show 5 ADB verification helper for AI agents.
# Uses adb install -r (never uninstall/wipe) and pulls screenshots via /sdcard/
# to avoid stdout binary corruption on Windows/WSL setups.
set -euo pipefail

APK=""
OUT_DIR="/tmp/kohaku-echo-verify"
WAIT_SEC=5

while [ "$#" -gt 0 ]; do
  case "$1" in
    --install) APK="${2:?missing apk path}"; shift 2 ;;
    --out) OUT_DIR="${2:?missing output dir}"; shift 2 ;;
    --wait) WAIT_SEC="${2:?missing seconds}"; shift 2 ;;
    -h|--help)
      echo "Usage: $0 [--install path/to/app.apk] [--out dir] [--wait sec]"
      exit 0
      ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

command -v adb >/dev/null 2>&1 || { echo "adb not found in PATH" >&2; exit 1; }
mkdir -p "$OUT_DIR"

echo "== Connected ADB Devices =="
adb devices -l
DEVICE_COUNT="$(adb devices | awk 'NR>1 && $2=="device" {c++} END {print c+0}')"
if [ "$DEVICE_COUNT" -lt 1 ]; then
  echo "ERROR: No connected ADB device found. Run 'adb connect <ip>:<port>' first." >&2
  exit 1
fi

echo "== Display Metrics =="
adb shell "wm size; wm density"

if [ -n "$APK" ]; then
  echo "== Installing APK (upgrade-only, preserving Muse pairing) =="
  adb install -r "$APK"
fi

echo "== Launching jp.kohaku.roomlink =="
adb logcat -c
adb shell am force-stop jp.kohaku.roomlink
adb shell am start -n jp.kohaku.roomlink/.Main
sleep "$WAIT_SEC"

REMOTE_PNG="/sdcard/kohaku_verify_standby.png"
adb shell screencap -p "$REMOTE_PNG"
adb pull "$REMOTE_PNG" "$OUT_DIR/standby.png" >/dev/null
adb shell rm -f "$REMOTE_PNG"
echo "Saved screenshot: $OUT_DIR/standby.png"

echo "== Filtered Telemetry (no tokens or utterance text) =="
adb logcat -d -s KohakuSpeech:I KohakuLive2D:I AndroidRuntime:E
