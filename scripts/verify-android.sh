#!/usr/bin/env bash
# Compile the current checkout without invoking the signing or device scripts.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
export ANDROID_PLATFORM=${ANDROID_PLATFORM:-"$ANDROID_HOME/platforms/android-35"}
export KOHAKU_MUSE_CACHE="${KOHAKU_CI_MUSE_CACHE:-$tmp/deps}"

# Asset generators write relative to their own location. Stage only their inputs.
mkdir -p "$tmp"/{web,android/{assets,muse}}
cp "$root/wake-weights.json" "$tmp/"
cp "$root/web/model.json" "$tmp/web/"
cd "$tmp/android"
cp "$root"/android/{prepare-assets.py,phone.py,phone.html,phone-setup.js} .
cp "$root/android/muse/wake-muse.json" muse/
cp -R "$root/android/qr" .
cp -R "$root/android/assets/fonts" assets/
python3 prepare-assets.py
python3 phone.py
rm assets/phone-setup.js

bash "$root/android/build-base.sh"
test -s dex/classes.dex
tools=${ANDROID_BUILD_TOOLS:-"$ANDROID_HOME/build-tools/35.0.0"}
"$tools/aapt" dump badging base.apk > badging.txt
grep -q "^launchable-activity: name='jp.kohaku.roomlink.Main'" badging.txt
grep -q "^uses-permission: name='android.permission.ACCESS_WIFI_STATE'" badging.txt
python3 "$root/android/muse/build.py" test
python3 - <<'PY'
from pathlib import Path
from zipfile import ZipFile

with ZipFile("base.apk") as apk:
    for name in ("AndroidManifest.xml", "classes2.dex", "assets/wake-model.json",
                 "assets/wake/melspectrogram.onnx", "assets/wake/embedding_model.onnx",
                 "assets/wake/negatives.bin", "assets/echo-muse-custom-wake/LICENSE",
                 "lib/armeabi-v7a/libcustom_wake_trainer.so", "lib/armeabi-v7a/libonnxruntime.so",
                 "lib/armeabi-v7a/libonnxruntime4j_jni.so", "lib/armeabi-v7a/libmuse_wakeword.so",
                 "assets/wake-muse.json", "assets/phone.html", "assets/live2d/kohaku.moc3",
                 "assets/fonts/Outfit-Medium.ttf", "assets/fonts/ZenMaruGothic-Medium.ttf"):
        if not apk.getinfo(name).file_size:
            raise SystemExit(f"Empty APK entry: {name}")
    online = apk.read("assets/phone.html")
offline = Path("../dist/Kohaku-Link-Phone.html").read_bytes()
if b"connect-src 'self'" not in online or b"connect-src 'none'" not in offline:
    raise SystemExit("Unexpected phone setup connection policy")
print("PASS  DEX, resources, Muse SDK and phone setup pages")
PY
