#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../android/gradle/wrapper"

# Compare to Gradle's published checksums before running any wrapper code.
echo '621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8  gradle-wrapper.jar' | shasum -a 256 -c -
grep -Fxq 'distributionUrl=https\://services.gradle.org/distributions/gradle-9.9.4-bin.zip' gradle-wrapper.properties
grep -Fxq 'distributionSha256Sum=b2e9488498a2495d12f499d55c9a16fc48b1961ef051d384e13276e333de9f9b' gradle-wrapper.properties
