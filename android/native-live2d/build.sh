#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME}"
: "${CUBISM_NATIVE_CORE:?Set CUBISM_NATIVE_CORE to Core dir}"
out="${KOHAKU_L2D_BUILD:-$PWD/.build}"
mkdir -p "$out"
cxx="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi26-clang++"
"$cxx" -O3 -fPIC -mcpu=cortex-a53 -march=armv8-a -mfpu=neon-fp-armv8 \
  -std=c++17 -fno-exceptions -fno-rtti -fvisibility=hidden \
  -I"$CUBISM_NATIVE_CORE/include" \
  -shared renderer.cpp \
  "$CUBISM_NATIVE_CORE/lib/android/armeabi-v7a/libLive2DCubismCore.a" \
  -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,defs \
  -lGLESv2 -landroid -llog -lm -static-libstdc++ -s \
  -o "$out/libkohaku_live2d.so"
ls -lh "$out/libkohaku_live2d.so"
