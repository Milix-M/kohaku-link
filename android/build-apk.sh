#!/bin/bash
set -e
umask 077
tools=${ANDROID_BUILD_TOOLS:-"$ANDROID_HOME/build-tools/35.0.0"}
platform=${ANDROID_PLATFORM:-"$ANDROID_HOME/platforms/android-35"}
export PATH="$tools:$PATH"
mkdir -p ../dist
out=../dist/Kohaku-Link-1.12.7.apk
python mobile.py
python phone.py
python chibi/prepare.py
if [ "${KOHAKU_ARMV7_ASR:-0}" = 1 ]; then
  export KOHAKU_ASR_BUILD="${KOHAKU_ASR_BUILD:-$PWD/native-asr/.build}"
  bash native-asr/build.sh app
fi
mkdir -p classes dex
java -m jdk.compiler/com.sun.tools.javac.Main -Xlint:-options -source 8 -target 8 -bootclasspath "$platform/android.jar":"$tools/core-lambda-stubs.jar" -d classes src/*.java
d8 --min-api 26 --lib "$platform/android.jar" --output dex classes/jp/kohaku/roomlink/*.class
aapt2 compile --dir res -o res.zip
aapt2 link --manifest AndroidManifest.xml -I "$platform/android.jar" -A assets -0 gguf -0 wasm -o base.apk res.zip
python - <<'PY'
import os,zipfile
with zipfile.ZipFile('base.apk','a') as z:
 z.write('dex/classes.dex','classes.dex')
 if os.getenv('KOHAKU_ARMV7_ASR')=='1':
  z.write(os.environ['KOHAKU_ASR_BUILD']+'/libkohaku_asr.so','lib/armeabi-v7a/libkohaku_asr.so',compress_type=zipfile.ZIP_DEFLATED)
  z.write(os.environ['KOHAKU_ASR_BUILD']+'/native-notices.txt','assets/chibi/native-notices.txt',compress_type=zipfile.ZIP_DEFLATED)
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
