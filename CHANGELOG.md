# Changelog

Notable changes are listed here. During 0.x, incompatible API changes may be made in minor releases.

## 0.4.0 — 2027-01-01

- Optional language signals and per-engine support checks in Rust and Kotlin. Unknown capabilities don't disable recognition.
- Android: `Pass.withLanguage` accepts window-level detections. `adaptivePhoneSpeech` can use them or confident Android detections to close a preview when local support is missing, without stopping capture or refinement.
- The optional Nano example offers Auto alongside English and French. Nano v2 transcribes automatically but does not emit a language tag.

## 0.3.0 — 2027-01-01

- Rust: added dependency-free correction tracking for cumulative recognition and combined transcripts. Stable identities let hosts preserve animation timing when words shift.
- Android: added `DictationSession` for foreground capture, orderly finalization, cancellation, optional recording recovery and rejection of incomplete audio delivery. Existing lower-level APIs remain available.
- Added an independent model-management crate and optional Android model-store AAR. Hosts supply trusted manifests and byte streams; the store verifies sizes and SHA-256, publishes verified files, supports cancellation and progress, and protects active decoders with scoped leases.
- Android: separated the optional Nano adapter's model file profiles from decoder operation. No weights, recognition runtime or network transport are added to the default library.
- Added integration guides, synthetic regression tests and release checks for the separate model-store artifact.

## 0.2.0 — 2026-12-31

- Android: `LiveSpeech` joins a pluggable preview and a pluggable decoder into one stream of revisions, with per-take cancellation, bounded finalization and explicit result provenance. The host still owns capture, retention and submission.
- Android: arm64 library and standalone consumer now support Android 12 (API 31). The optional system preview still needs Android 13+. The example app and optional Nano module still target API 33+.
- Hardened tests for early preview termination, language recovery, missing runtimes, decoder failure, Unicode highlights, timeout and cancellation. The minified standalone consumer now exercises a complete synthetic session.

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
