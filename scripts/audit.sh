#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

actionlint
zizmor --offline .github/workflows
gitleaks git --redact --no-banner
bun audit --audit-level=high
for manifest in Cargo.toml web/Cargo.toml android/native/Cargo.toml models/Cargo.toml android/model-native/Cargo.toml; do
  cargo deny --manifest-path "$manifest" --locked check
done
