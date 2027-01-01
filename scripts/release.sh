#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ -n "$(git status --porcelain)" ]]; then
  echo 'Package a clean checkout, including tracked documentation.' >&2
  exit 1
fi
version=$(cargo metadata --no-deps --locked --format-version=1 | jq -er '.packages[0].version')
base="two-pass-dictation-$version"
for file in web/Cargo.toml android/native/Cargo.toml models/Cargo.toml android/model-native/Cargo.toml; do
  grep -Fxq "version = \"$version\"" "$file"
done
grep -Fq "versionName = \"$version\"" android/app/build.gradle.kts
grep -Fq "## $version " CHANGELOG.md
scripts/verify-wrapper.sh
bun run test:browser
scripts/site.sh
(cd android && ./gradlew -PwithModelStore=true :model-store:assembleRelease :model-store:testDebugUnitTest :two-pass-dictation:assembleRelease :two-pass-dictation:testDebugUnitTest)
cargo package --locked

stage=$(mktemp -d build/package.XXXXXXXX)
trap 'rm -rf "$stage"' EXIT
mkdir "$stage/out" "$stage/android" "$stage/model-store"
cp "target/package/$base.crate" "$stage/out/"
cp -R build/site/notices "$stage/android/"
cp android/README.md "$stage/android/"
aar=two-pass-dictation-release.aar
cp "android/two-pass-dictation/build/outputs/aar/$aar" "$stage/android/"
cargo about generate --locked --offline -c about.toml -m android/native/Cargo.toml --format json > "$stage/about.json"
jq -er -f scripts/notices.jq "$stage/about.json" > "$stage/android/notices/JNI.txt"
# A standalone project AAR only, never a sample APK, speech engine, model or recording.
unzip -Z1 "$stage/android/$aar" > "$stage/aar-files"
grep -Fxq 'jni/arm64-v8a/libtwo_pass_dictation_jni.so' "$stage/aar-files"
if grep -Eiv '^((jni|META-INF)/.*|classes\.jar|proguard\.txt|AndroidManifest\.xml|R\.txt)$' "$stage/aar-files" ||
   grep -Ei '(sherpa|onnx|\.pcm$|\.wav$|\.apk$)' "$stage/aar-files"; then
  echo 'Unexpected Android archive content' >&2
  exit 1
fi
test "$(grep -c '\.so$' "$stage/aar-files")" -eq 1
scripts/check-consumer.sh "$stage/android/$aar"
cp -R build/site/notices "$stage/model-store/"
cp docs/android-models.md "$stage/model-store/README.md"
cargo about generate --locked --offline -c about.toml -m android/model-native/Cargo.toml --format json > "$stage/models.json"
jq -er -f scripts/notices.jq "$stage/models.json" > "$stage/model-store/notices/JNI.txt"
models=model-store-release.aar
cp "android/model-store/build/outputs/aar/$models" "$stage/model-store/"
unzip -Z1 "$stage/model-store/$models" > "$stage/model-files"
test "$(grep -Ei '\.so$|^assets/|sherpa|onnx|\.pcm$|\.wav$|\.apk$' "$stage/model-files")" = jni/arm64-v8a/libdictation_models_jni.so
cp -R build/site "$stage/playground"
(
  cd "$stage"
  for part in playground android model-store; do
    (cd "$part" && zip -qXr "../out/$base-$part.zip" .)
    unzip -tq "out/$base-$part.zip"
  done
  cd out
  shasum -a 256 "$base".crate "$base"-*.zip > SHA256SUMS
  shasum -a 256 -c SHA256SUMS
)
rm -rf build/release
mv "$stage/out" build/release
printf 'Local release: %s\n' "build/release/$base"
