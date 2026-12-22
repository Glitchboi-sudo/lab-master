#!/usr/bin/env bash
# Builds Lab Master: APK (debug + release), its host tests, and the static rootd/rootdctl
# binaries for ARM64 and ARMv7. Output goes to ./dist (and to ~/Clip3_Hack/lab when it exists).
set -euo pipefail
cd "$(dirname "$0")"
VERSION=$(sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' app/build.gradle.kts)
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$JAVA_HOME/bin:$PATH"

./gradlew --no-daemon testDebugUnitTest assembleDebug assembleRelease

NDK="${NDK:-$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -1)}"
BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
mkdir -p dist rootd/bin/arm64-v8a rootd/bin/armeabi-v7a
for pair in "aarch64-linux-android*-clang arm64-v8a" "armv7a-linux-androideabi*-clang armeabi-v7a"; do
  set -- $pair
  # Highest API wrapper: NDK r27 with API 21 links an 8-byte TLS alignment that Android 15's
  # linker refuses on arm64 (needs 64); API 35 gives the aligned segment.
  cc="$(ls "$BIN"/$1 2>/dev/null | sort -V | tail -1)"
  "$cc" -O2 -static -o "rootd/bin/$2/labrootd" rootd/labrootd.c
  "$cc" -O2 -static -o "rootd/bin/$2/rootdctl" rootd/rootdctl.c
done

# Root-side SIM helper (TelephonyManager + USIM logical channel via app_process). Not minified;
# d8 output is a jar with classes.dex, pushed to /data/local/tmp/lab/simhelper.jar.
D8="$(ls -d "$ANDROID_HOME"/build-tools/*/d8 2>/dev/null | sort -V | tail -1)"
AJ="$(ls "$ANDROID_HOME"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1)"
if [ -x "$D8" ] && [ -f "$AJ" ]; then
  rm -rf build/simhelper && mkdir -p build/simhelper
  "$JAVA_HOME/bin/javac" -source 8 -target 8 -cp "$AJ" -d build/simhelper rootd/simhelper/SimHelper.java
  "$D8" --min-api 35 --lib "$AJ" --output build/simhelper/simhelper.jar build/simhelper/SimHelper.class
  cp build/simhelper/simhelper.jar dist/simhelper.jar
else
  echo "WARN: without d8/android.jar dist/simhelper.jar is not rebuilt" >&2
fi

cp app/build/outputs/apk/debug/app-debug.apk "dist/LabMaster-$VERSION-debug.apk"
cp app/build/outputs/apk/release/app-release.apk "dist/LabMaster-$VERSION.apk"
cp rootd/bin/arm64-v8a/labrootd "dist/labrootd-arm64-v8a"
cp rootd/bin/arm64-v8a/rootdctl "dist/rootdctl-arm64-v8a"
cp rootd/bin/armeabi-v7a/labrootd "dist/labrootd-armeabi-v7a"
cp rootd/bin/armeabi-v7a/rootdctl "dist/rootdctl-armeabi-v7a"
echo "OK: dist/LabMaster-$VERSION.apk + labrootd/rootdctl (arm64-v8a, armeabi-v7a) + simhelper.jar"
