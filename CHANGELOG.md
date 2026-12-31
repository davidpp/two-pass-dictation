# Changelog

Notable changes are listed here. During 0.x, incompatible API changes may be made in minor releases.

## 0.1.0 — 2026-12-31

Initial public release.

- Dependency-free Rust reconciliation of cumulative preview and refinement snapshots, including recoverable fallback reasons and per-revision correction ranges.
- Optional PCM scheduling with bounded windows and a caller-provided synchronous decoder.
- Android 13+ arm64 adapter with on-device preview, independent microphone capture, optional saved takes, replay, WAV export and Kotlin correction offsets. Early Android termination is not a complete transcript.
- Prebuilt Android AAR with a standalone Kotlin consumer that exercises both JNI APIs without a Rust build, models or permissions.
- Android example app with a model-free build and an optional on-device Nano integration, including a verified compact conversion recipe.
- Rust desktop example and an offline WebAssembly transcript playground.
- Cross-platform Rust checks, Android and browser tests, Fallow audits and release packaging.

No recognition models, external speech runtimes or recordings are included in the published library.
