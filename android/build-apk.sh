#!/bin/bash
set -e
umask 077
tools=${ANDROID_BUILD_TOOLS:-"$ANDROID_HOME/build-tools/35.0.0"}
export PATH="$tools:$PATH"
mkdir -p ../dist
out=../dist/Kohaku-Link-2.0.0-native.apk
python prepare-assets.py
python phone.py
python chibi/prepare.py
# Remove WebView/Wasm artifacts so APK stays lean and purely native
rm -rf assets/room.html assets/pair.html assets/jsQR.js assets/phone-setup.js \
       assets/chibi/dist assets/chibi/js assets/chibi/worker.mjs

export KOHAKU_ASR_BUILD="${KOHAKU_ASR_BUILD:-$PWD/native-asr/.build}"
export KOHAKU_L2D_BUILD="${KOHAKU_L2D_BUILD:-$PWD/native-live2d/.build}"
bash native-asr/build.sh app
bash native-live2d/build.sh

rm -rf classes dex
bash build-base.sh
python - <<'PY'
import os,zipfile
with zipfile.ZipFile('base.apk','a') as z:
 z.write('dex/classes.dex','classes.dex')
 z.write(os.environ['KOHAKU_ASR_BUILD']+'/libkohaku_asr.so','lib/armeabi-v7a/libkohaku_asr.so',compress_type=zipfile.ZIP_DEFLATED)
 z.write(os.environ['KOHAKU_ASR_BUILD']+'/native-notices.txt','assets/chibi/native-notices.txt',compress_type=zipfile.ZIP_DEFLATED)
 z.write(os.environ['KOHAKU_L2D_BUILD']+'/libkohaku_live2d.so','lib/armeabi-v7a/libkohaku_live2d.so',compress_type=zipfile.ZIP_DEFLATED)
PY
zipalign -f 4 base.apk aligned.apk
if ! [ -f release.jks ]; then
 openssl rand -hex 32 >.sign
 keytool -genkeypair -alias kohaku -keyalg RSA -keysize 3072 -keystore release.jks -storepass:file .sign -keypass:file .sign -validity 11000 -dname "CN=Kohaku Link"
fi
apksigner sign --ks release.jks --ks-pass file:.sign --v4-signing-enabled false --out "$out" aligned.apk
apksigner verify --verbose "$out"
aapt dump badging "$out" |head -19
ls -lh "$out"
