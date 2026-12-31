#!/usr/bin/env bash
# Shared unsigned stage. Inputs are the app sources and the current directory's assets/.
set -euo pipefail
android="$(cd "$(dirname "$0")" && pwd)"
tools=${ANDROID_BUILD_TOOLS:-"$ANDROID_HOME/build-tools/35.0.0"}
export ANDROID_PLATFORM=${ANDROID_PLATFORM:-"$ANDROID_HOME/platforms/android-35"}

mkdir -p classes dex
java -m jdk.compiler/com.sun.tools.javac.Main -encoding UTF-8 -Xlint:-options -source 8 -target 8 \
  -bootclasspath "$ANDROID_PLATFORM/android.jar:$tools/core-lambda-stubs.jar" \
  -d classes "$android"/src/*.java
python3 "$android/muse/build.py" dex

sed -e 's/minSdkVersion="26"/minSdkVersion="28"/' \
  -e "/<uses-sdk/r $android/muse/permissions.xml" "$android/AndroidManifest.xml" > muse-manifest.xml
"$tools/aapt2" compile --dir "$android/res" -o res.zip
"$tools/aapt2" link --manifest muse-manifest.xml -I "$ANDROID_PLATFORM/android.jar" \
  -A assets -0 gguf -0 tsv -0 moc3 -o base.apk res.zip
python3 "$android/muse/build.py" pack
