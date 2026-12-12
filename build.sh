#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [ -z "$SDK" ] && [ -f "$ROOT/local.properties" ]; then
    SDK="$(sed -n 's/^sdk.dir=//p' "$ROOT/local.properties")"
fi
SDK="${SDK:-$HOME/Android/Sdk}"
NDK="${ANDROID_NDK_ROOT:-$SDK/ndk/28.2.13676358}"
if [ -z "${JAVA_HOME:-}" ] && [ -d "$HOME/.jdks/temurin-17" ]; then
    export JAVA_HOME="$HOME/.jdks/temurin-17"
fi
CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android28-clang"
LAUNCHER="$ROOT/app/src/main/assets/launcher/quasar-openio-launcher"
DISPLAY_GUARD="$ROOT/app/src/main/assets/root/sdk-display-guard"
APK_OUT="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
DIST="$ROOT/dist"

export ANDROID_SDK_ROOT="$SDK"
export ANDROID_HOME="$SDK"
export ANDROID_NDK_ROOT="$NDK"
if [ ! -x "$CC" ]; then
    echo "Android NDK compiler missing: $CC (set ANDROID_NDK_ROOT)" >&2
    exit 1
fi

echo "== launcher =="
mkdir -p "$(dirname "$LAUNCHER")"
"$CC" -O2 -fPIE -pie -Wall -Wextra -Werror \
    "$ROOT/app/src/main/cpp/quasar_launcher.c" -o "$LAUNCHER"
chmod 0755 "$LAUNCHER"
file "$LAUNCHER" | sed 's/^/   /'
sha256sum "$LAUNCHER"

echo "== stock display guard =="
mkdir -p "$(dirname "$DISPLAY_GUARD")"
"$CC" -std=c11 -O2 -fPIE -pie -Wall -Wextra -Werror \
    "$ROOT/app/src/main/cpp/sdk_display_guard.c" -o "$DISPLAY_GUARD"
chmod 0755 "$DISPLAY_GUARD"
sha256sum "$DISPLAY_GUARD"

echo "== domain tests + debug APK =="
cd "$ROOT"
NDK_VERSION="$(sed -n 's/^Pkg.Revision *= *//p' "$NDK/source.properties")"
./gradlew --no-daemon "-Pquasar.ndkVersion=$NDK_VERSION" :domain:test :app:assembleDebug "$@"

echo "== dist =="
mkdir -p "$DIST"
cp -f "$APK_OUT" "$DIST/quasar-openio-debug.apk"
cp -f "$LAUNCHER" "$DIST/quasar-openio-launcher"
( cd "$DIST" && sha256sum quasar-openio-debug.apk quasar-openio-launcher | tee SHA256SUMS )
echo "APK: $DIST/quasar-openio-debug.apk"
