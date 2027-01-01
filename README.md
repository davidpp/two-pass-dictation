# Two-Pass Dictation

[![CI](https://github.com/davidpp/two-pass-dictation/actions/workflows/ci.yml/badge.svg)](https://github.com/davidpp/two-pass-dictation/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Rust 1.88+](https://img.shields.io/badge/Rust-1.88%2B-orange.svg)](Cargo.toml)

**Show words immediately. Correct them as better recognition arrives. Keep the audio if recognition fails.**

Two-Pass Dictation reconciles a fast speech preview with a slower, revisable transcript. Bring your own recognizers. The Rust core has **zero dependencies** and needs neither word timestamps nor a particular model.

[Guide and live demo](https://davidpp.com/projects/two-pass-dictation) · [Playground](https://davidpp.github.io/two-pass-dictation/) · [Android guide](android/README.md) · [Desktop example](docs/desktop.md) · [Releases](https://github.com/davidpp/two-pass-dictation/releases)

[![The fast pass heard “Meet at the calf near the park”. The accurate pass has reached “Meet at the café”. The merged text reads “Meet at the café near the park”, with “café” marked as corrected.](docs/two-pass.png)](https://davidpp.com/projects/two-pass-dictation)

The live demo and the playground both run the real Rust reconciliation code in WebAssembly. Play a replay or type your own text. No microphone, model download or server inference.

## Choose only the pieces you need

| Goal | Component | Additional requirements |
| --- | --- | --- |
| Combine a preview and refinement | Rust core or Android AAR | No model or timestamps |
| Animate corrections without restarting existing highlights | [CorrectionTracker](docs/corrections.md) | Dependency-free Rust; also works with a single recognizer |
| Record, finalize and recover interrupted dictation | [DictationSession](docs/session.md) | Standard Android AAR; host supplies permission and recognizers |
| Download and verify models, disable them or remove them safely | [Rust model store](docs/models.md) or [Android model store](docs/android-models.md) | Optional separate crate or AAR; host supplies transport |
| Decode locally with a supported Nano profile | [Nano adapter](docs/nano.md) | Optional sherpa-onnx runtime and separately provisioned weights |

The core has no dependencies on these adapters. A text-only Rust consumer does not link a model manager, and the standard Android library does not pull in a speech runtime or model assets.

## Why two passes?

A fast recognizer may hear *calf* instead of *café*. A more accurate decoder may get it right, but still be several words behind.

| Input or output | Text |
| --- | --- |
| Fast preview | Meet at the calf near the park |
| Refined so far | Meet at the café |
| Display | Meet at the **café** near the park |

The library estimates how much of the preview the refinement covers, keeps the uncovered tail, and returns ranges you can highlight in the new text. Neither recognizer needs to know about the other.

If the preview disappears or the two passes disagree too much, display the refinement alone. When a useful preview returns, alignment resumes. A fallback is not treated as a screen full of corrections.

## Using Kotlin on Android?

[Download just the Android ZIP](https://github.com/davidpp/two-pass-dictation/releases/download/v0.4.0/two-pass-dictation-0.4.0-android.zip) for Android 12+ arm64. It contains the prebuilt AAR, a guide and notices. **No Rust toolchain, NDK, model or other platform download is needed.** Copy the AAR into your app module's `libs/` directory:

```kotlin
dependencies {
    implementation(files("libs/two-pass-dictation-release.aar"))
}
```

[Reconcile text](android/README.md#reconcile-text) without permissions, use [LiveSpeech](android/README.md#run-a-live-session) for one evolving transcript, or use the individual capture, decoder and recovery APIs. Android’s optional piped preview requires Android 13+. See the [standalone Kotlin app](android/consumer/) for a synthetic, model-free example.

## Try it in Rust

Rust 1.88 or newer. No audio hardware, API keys or model files required.

```sh
git clone https://github.com/davidpp/two-pass-dictation.git
cd two-pass-dictation
cargo run --locked --example dictation
cargo test --locked
```

To use the library in your own project:

```toml
[dependencies]
two-pass-dictation = { git = "https://github.com/davidpp/two-pass-dictation.git", tag = "v0.4.0" }
```

```rust
use two_pass_dictation::{Preview, Transcript};

let mut take = Transcript::default();
let fast = Preview::Words("Meet at the calf near the park");

take.update(fast, "", false);
take.update(fast, "Meet at the café", false);

assert_eq!(take.text, "Meet at the café near the park");
let changed = take.corrected.iter()
    .map(|range| &take.text[range.clone()])
    .collect::<Vec<_>>();
assert_eq!(changed, ["café"]);

take.update(fast, "Meet at the café near the park.", true);
assert_eq!(take.text, "Meet at the café near the park.");
```

See [the runnable example](examples/dictation.rs) for audio scheduling and fallback. Run `cargo doc --no-deps --open` for the full API.

## Choose the pieces you need

| Component | What it provides | What you supply |
| --- | --- | --- |
| [Rust `Transcript`](src/combined.rs) | Alignment, correction ranges and fallback reasons | Two cumulative text snapshots |
| [Rust `Dictation`](src/lib.rs) | Bounded audio windows, pause detection and cumulative refinements | PCM16 mono at 16 kHz and a decoder closure |
| [Android library](android/README.md) | Kotlin/JNI bridge, live sessions, on-device preview, microphone, inference queue, optional recoverable recordings, replay and WAV export | An Android 12+ arm64 host, permissions, retention policy and your preferred decoder |
| [Desktop example](docs/desktop.md) | Pipe PCM into a decoder executable on Linux, macOS or Windows | A decoder and a file or microphone source |
| [Browser playground](web/) | Interactive text reconciliation through WebAssembly | A modern browser |
| [Optional Nano example](docs/nano.md) | Android adapter for Cohere Transcribe 2 Nano via sherpa-onnx | Separate runtime and [compact or upstream weights](docs/nano.md#choose-a-model-profile) |

The core is portable Rust. **Android is the native capture adapter currently included.** The desktop example is not a packaged microphone service, and there is no Swift/iOS adapter yet.

### Already have two recognizers?

Use `Transcript` alone. Give each take its own instance. Whenever either pass changes, submit **both complete snapshots**, in order, not just the latest words. Replace the visible text with the new revision.

- Rust correction ranges are half-open **UTF-8 byte offsets** in the new text. The Android API converts them to Kotlin UTF-16 ranges.
- Report preview failure with `Preview::Unavailable`. A language mismatch is a host signal; the core does not detect languages.
- The first finished update locks the trimmed refinement, **even if it is empty**. Never turn a failed decode into a successful empty final.
- If your app sends messages, send the revision the user saw. Never silently substitute a later result after submission.

### What if only one recognizer handles the spoken language?

Use [`LanguageSignals` and `LanguageSupport`](src/language.rs) without changing
your decoder or `Transcript` API. Supply current, trusted language tags from
either recognizer, both or neither. The refinement detection takes priority,
then preview detection, then an explicit user choice. Don't pass a device
default or a model's "auto" prompt as a detection.

Query support **independently for each pass** with `signals.support(lookup)`.
The host decides which locales and scripts are interchangeable. Unknown
support (including no known language) leaves that engine eligible. A missing
pack and an unsupported language are separate reasons to skip it.

| Eligible preview | Eligible refinement | What to display |
| --- | --- | --- |
| Yes | Yes | Reconcile both snapshots as usual |
| No | Yes | Only refinement; use `Preview::Unavailable` with the preview issue |
| Yes | No | Preview only; only a trusted preview final can finish |
| No | No | Report recognition unavailable, not an empty final |

Re-evaluate when evidence changes. A host can suppress a snapshot and recover
later, or close a recognizer for the take. Neither choice stops capture.
See [Android language handling](android/README.md#language-handling) for a live adapter.

### Have a batch decoder instead?

Feed ordered PCM blocks to `Dictation::feed` on a worker. The decoder receives the current window, not just new samples. Each returned string is a replacement snapshot for the entire take. Call `finish` to drain it, or drop the worker to cancel.

Decoding is synchronous. Separate it from microphone capture. On Android, `Pass` provides that queue and accepts a Kotlin `(ShortArray) -> String` decoder. No ONNX runtime or model is linked into the default library.

### Need recoverable audio?

On Android, opt into `Recordings` and write frames before notifying the recognizers. A failed pass need not terminate the recording. Replay a saved take through a different decoder or export it as WAV.

The host controls consent, storage, retry, export and deletion. Recordings are raw, **not separately encrypted**, and are not a guarantee against storage failure or process termination. See [the capture contract](android/README.md#capture-and-decode) and [security guidance](SECURITY.md).

## Limitations

- This is not a speech model, a grammar corrector or forced alignment. A refinement can be wrong.
- Alignment uses whitespace-separated words and approximate edit distance. Repetitions, different tokenization, scripts without spaces and long divergences can produce omissions or duplication.
- Correction highlights are best-effort, not an exhaustive edit history. Provisional words can change.
- The PCM scheduler uses an adaptive energy gate, not a neural voice activity detector. Noise, very quiet speech and the 18-second hard window boundary can affect results.
- Audio windows are bounded; the cumulative transcript grows with the take. Performance and battery consumption depend on your recognizers and hardware.

## Related work

Two-pass recognition and incremental transcription are established techniques. See [sherpa-onnx's Android two-pass example](https://github.com/k2-fsa/sherpa-onnx/tree/master/android/SherpaOnnx2Pass), [FunASR](https://github.com/modelscope/FunASR) and [Whisper-Streaming](https://github.com/ufal/whisper_streaming).

This project's focus is a small, decoder-independent interface for reconciling two asynchronous text snapshots without timestamps, plus optional capture and recovery that can outlive recognition failures.

## Contributing

[Development and tests](CONTRIBUTING.md) · [Security](SECURITY.md) · [Changelog](CHANGELOG.md)

MIT licensed. See [LICENSE](LICENSE) and [third-party notices](docs/third-party.md). Model weights, sample recordings and external speech engines are not distributed with the library.
