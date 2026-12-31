#!/usr/bin/env bash
# Pinned upstream Android CI build, not the same-numbered release. See docs/nano.md.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p libs
cd libs
aar=sherpa-onnx-2.0.4.aar
revision=af98084b0149ca64077d6250e03d2a6427167f53
sha=5f52167e965994ce6f2ee5e1c5c252e116b6d77b8d5295c0b7033507c5d11211
check() { printf '%s  %s\n' "$sha" "$1" | shasum -a 256 -c -; }

if [[ -f "$aar" ]]; then
  check "$aar"
else
  tmp=$(mktemp "$aar.XXXXXXXX")
  trap 'rm -f "$tmp"' EXIT
  curl --proto '=https' --fail --location --retry 2 --output "$tmp" \
    "https://huggingface.co/csukuangfj2/sherpa-onnx-libs/resolve/$revision/android/aar/$aar"
  check "$tmp"
  mv "$tmp" "$aar"
fi
