# Working on Two-Pass Dictation

Keep the Rust core dependency-free and portable. Recognition, microphone access, storage and presentation belong in adapters or hosts. A model integration must remain optional.

- Feed cumulative snapshots in order. Test preview-only, refinement-only, divergence, recovery and finality when changing reconciliation.
- Ranges index the new text: UTF-8 bytes in Rust, UTF-16 code units in Kotlin. Exercise non-ASCII input.
- Keep capture independent of inference. Preserve cancellation, backpressure and failure semantics. Do not silently turn errors into empty finals.
- Use synthetic fixtures. Never commit private recordings, transcripts, model weights, external runtimes, signing material or generated builds.
- Follow [CONTRIBUTING.md](CONTRIBUTING.md). Run the checks for the affected platforms and document what was actually exercised.
- Keep public examples, API docs, privacy guidance and the changelog consistent with changes. Do not present a successful compile as a hardware test.
