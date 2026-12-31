#!/usr/bin/env bash
# Build a separate, minified Android application using only the public AAR.
set -euo pipefail
cd "$(dirname "$0")/.."
scripts/verify-wrapper.sh
aar=two-pass-dictation-release.aar
source=${1:-android/two-pass-dictation/build/outputs/aar/$aar}
mkdir -p build
stage=$(mktemp -d build/consumer.XXXXXXXX)
trap 'rm -rf "$stage"' EXIT
mkdir "$stage/libs"
cp -R android/consumer/{src,*.gradle.kts} "$stage/"
cp "$source" "$stage/libs/$aar"
android/gradlew -p "$stage" assembleDebug
apk="$stage/build/outputs/apk/debug/consumer-debug.apk"
unzip -Z1 "$apk" > "$stage/files"
test "$(grep -E '^(lib|assets)/' "$stage/files")" = lib/arm64-v8a/libtwo_pass_dictation_jni.so
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Set ANDROID_HOME}}
"$sdk/build-tools/36.0.0/aapt2" dump permissions "$apk" > "$stage/permissions"
if grep -q 'uses-permission' "$stage/permissions"; then
  echo "The text-only consumer should not need any permissions." >&2
  exit 1
fi
echo "Verified the standalone Kotlin consumer."
