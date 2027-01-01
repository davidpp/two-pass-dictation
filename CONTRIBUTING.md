# Contributing

A small failing example is an excellent contribution. Use invented transcripts or generated PCM. Please do **not** upload personal recordings, private transcripts, credentials, device identifiers or large model files. For disclosure or data-loss concerns, use [private reporting](SECURITY.md).

## Start small

The core and examples need only Rust 1.88 or newer. No account, microphone, Android SDK or model is needed.

```sh
cargo test --locked
cargo test --locked --examples
cargo run --locked --example dictation
cargo run --locked --example desktop -- --demo
```

- Alignment and edit highlights: [src/combined.rs](src/combined.rs), [regression tests](tests/transcript.rs).
- PCM windows and decoder scheduling: [src/lib.rs](src/lib.rs), [scheduler tests](tests/dictation.rs).
- [Desktop host protocol](docs/desktop.md), [Android and JNI](android/README.md), [optional Nano adapter](docs/nano.md).
- [WebAssembly boundary](web/src/lib.rs), [playground](web/demo.ts) and [offline browser tests](web/browser.ts).

A good first fix is a minimal counterexample for a repeated word, punctuation change, disappearing preview, or a boundary in synthetic PCM. For a new recognizer, show it as a host adapter or example first. Preserve the dependency-free Rust core, cumulative snapshot contract and a model-free default Android build. Keep the capture path independent of decoder health.

## Full checks

Use a feature branch from current `main`. The [CI workflow](.github/workflows/ci.yml) is the reference for tool versions. On macOS or Linux, review [mise.toml](mise.toml) before trusting it. Install Git, rustup, mise, Bash, jq, curl, zip, unzip and shasum. The core does not need Bun; it drives the contributor checks and builds the playground.

```sh
rustup toolchain install 1.101.0 --profile minimal --component rustfmt,clippy,rust-docs --target wasm32-unknown-unknown,aarch64-linux-android
export RUSTUP_TOOLCHAIN=1.101.0
mise trust
mise install
# Run the remaining commands in a mise-activated shell (or with mise exec --).
bun install --frozen-lockfile
bun run hooks               # optional local Lefthook checks
bun run check
bunx --no-install playwright install chromium
bun run site                # offline browser tests and build/site/index.html
bun run audit               # workflow, secrets, dependency and license checks
```

`bun run check` runs formatting, Clippy, rustdoc, Rust and Wasm host tests, Bun type/lint checks, Fallow and ShellCheck. Fallow checks the **TypeScript** surface, including a rule against network and storage effects in the playground. Set `FALLOW_AUDIT_BASE` to a base commit for a branch-wide audit. `bun run format` applies Rust and web formatting.

For Android changes, install [the Android prerequisites](android/README.md#build-and-consume) and run:

```sh
bun run check:android       # wrapper pins, ktlint, JNI, tests, lint and standalone AAR build
bun run check:nano          # optional: downloads the pinned speech runtime, not weights
```

The Android check also builds an isolated [Kotlin consumer](android/consumer/) with R8 and checks the APK for unexpected permissions, assets or native libraries. It does not run an emulator in CI. [Run the consumer](android/README.md#use-the-prebuilt-aar) on arm64 before publishing.

Use `cd android && ./gradlew ktlintFormat` for Kotlin formatting after verifying the wrapper. The local unit tests exercise synthetic audio, a host JNI build and simulated Android services; they are **not** on-device ASR tests. For capture changes, also test a real or emulated arm64 device, denial of microphone permission, interruption, retry, export and deletion. State what was and wasn't exercised.

## Pull requests

- Keep the change focused. Include the previous behavior, a regression test, and the relevant check results. Report platform, version and recognizer where applicable.
- Never treat failed recognition as a successful empty transcript. Check premature completion, cancellation and fallback. Verify non-ASCII ranges in the **new** text.
- For performance claims give hardware, runtime and model revisions, audio duration, cold versus warm state and stop-to-final latency. Distinguish storage from RAM. Use only data you have permission to use.
- Update examples, API docs and [changelog](CHANGELOG.md) for user-facing changes. Changes should be suitable for release under the [MIT license](LICENSE); identify third-party terms separately.
- Be constructive and respectful. Discuss reproducible behavior, not the speaker or their accent.

## Maintainer release checklist

1. Align all Cargo manifests and lockfiles, Android sample version, README dependency, verification example and changelog. Review new dependencies, source permissions and [notices](docs/third-party.md).
2. Run the checks above on a clean tree, then `bun run release:local`. Inspect `build/release/`. Only the Rust source crate, standalone library and optional model-store AARs with notices, offline playground with notices and SHA-256 manifest belong there.
3. After CI succeeds on `main`, push an annotated `vX.Y.Z` tag for that commit. The [release workflow](.github/workflows/release.yml) rebuilds, attests and publishes GitHub release assets. A manual dispatch only builds. This does not upload to Cargo or Maven registries.
4. [Verify](SECURITY.md#verify-a-release) the downloaded assets, check the playground and consume the tag from a clean project. Fix a published release with a new version rather than moving the tag.
