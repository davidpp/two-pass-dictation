#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

for manifest in Cargo.toml web/Cargo.toml android/native/Cargo.toml models/Cargo.toml android/model-native/Cargo.toml; do
  if [[ ${1:-check} == format ]]; then
    cargo fmt --manifest-path "$manifest"
    continue
  fi
  cargo fmt --manifest-path "$manifest" --check
  cargo clippy --manifest-path "$manifest" --locked --all-targets -- -D warnings
done
if [[ ${1:-check} == check ]]; then
  RUSTDOCFLAGS="-D warnings" cargo doc --locked --no-deps
  RUSTDOCFLAGS="-D warnings" cargo doc --locked --no-deps --manifest-path models/Cargo.toml
fi
