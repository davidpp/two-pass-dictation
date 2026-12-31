#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# Stage only the tested HTML and its notices. Never deploy the build directory.
doc="$(rustc --print sysroot)/share/doc/rust"
if [[ ! -f "$doc/COPYRIGHT-library.html" ]]; then
  echo 'Install the rust-docs component for your build toolchain (rustup component add rust-docs).' >&2
  exit 1
fi
stage=$(mktemp -d build/site.XXXXXXXX)
trap 'rm -rf "$stage"' EXIT
mkdir "$stage/notices"
cp build/two-pass-dictation.html "$stage/index.html"
cp LICENSE "$stage/notices/LICENSE.txt"
cp "$doc/COPYRIGHT-library.html" "$stage/notices/"
cp "$doc/licenses/MIT.txt" "$stage/notices/RUST-MIT.txt"
cp "$doc/licenses/Apache-2.0.txt" "$stage/notices/RUST-APACHE.txt"
rustc --version > "$stage/notices/toolchain.txt"
rm -rf build/site
mv "$stage" build/site
