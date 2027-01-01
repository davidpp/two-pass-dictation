# Tracking corrections in Rust

Use one `CorrectionTracker` per take. Feed **complete snapshots in order**, not word deltas. Choose one input method below. For one-shot edit ranges from a two-pass transcript, you can still use `Transcript::corrected` alone.

Each call returns all surviving `Correction { id, range }` values in text order. Ranges are half-open **UTF-8 byte offsets in the new text**. Replace the entire display, then apply the new ranges. Don't carry old offsets over to a new string.

## One cumulative recognizer

No preview, merger or audio scheduler is required.

```rust
use two_pass_dictation::CorrectionTracker;

let mut tracker = CorrectionTracker::default();
tracker.update("bring a seat tom", false);
let id = tracker.update("bring a sheet tomorrow", false)[0].id;
let text = "Please bring a sheet tomorrow.";
let marks = tracker.update(text, true);
assert_eq!(marks.len(), 1);
assert_eq!(marks[0].id, id);
assert_eq!(&text[marks[0].range.clone()], "sheet");
```

- A partial can replace an earlier word, but the **previous last word** may still be forming. Completing “tom” doesn't count. A final can correct that last word and freezes the tracker, even if the final is empty.
- Insertions, deletions, case and punctuation alone don't create marks. A replacement between matching words can become several words. At the open end, extra words count as new speech.
- Broad replacements don't create individual marks. A broad partial keeps only still-matching marks; a broad final gets one span from the first word through the last. This applies to changes **on that update**, not an earlier rewrite repeated at finalization.
- Matching is approximate. It uses bounded lookahead, not timestamps. Repetition and large shifts can be ambiguous. Han, kana and some other unspaced scripts use character-sized units, not dictionary words. There is no Unicode normalization or full grapheme segmentation.

## Existing two-pass transcript

Call `update_transcript` **after each** `Transcript::update`, including preview-only updates.

```rust
use two_pass_dictation::{CorrectionTracker, Preview, Transcript};

let mut take = Transcript::default();
let mut tracker = CorrectionTracker::default();
let preview = Preview::Words("open the door now");
take.update(preview, "", false);
tracker.update_transcript(&take);
take.update(preview, "Open the door", false);
let id = tracker.update_transcript(&take)[0].id;

take.update(Preview::Words("open the door slowly"), "Open the door", false);
assert!(take.corrected.is_empty()); // No new edits.
let mark = &tracker.update_transcript(&take)[0];
assert_eq!(mark.id, id);
assert_eq!(&take.text[mark.range.clone()], "Open");
```

This follows the merger's hints instead of inferring additional changes. Case and punctuation **can** count here. The fast tail doesn't create marks, fallback clears marks, and recovery doesn't flash the whole text. Finality remains with `Transcript`.

## A host that already receives ranges

```rust
use two_pass_dictation::CorrectionTracker;

let mut tracker = CorrectionTracker::default();
let text = "🪁 bleu clair";
let hints = [5..9, 10..15];
let marks = tracker.update_with_hints(text, &hints);
assert_eq!(&text[marks[0].range.clone()], "bleu");
let id = marks[0].id;
let moved = tracker.update_with_hints("un 🪁 bleu clair", &[]);
assert_eq!(moved[0].id, id);
assert_eq!(moved[0].range, 8..12);
```

Convert offsets in the host **before** calling Rust. For example, “bleu” above starts at UTF-16 offset 3 in Kotlin, but byte 5 in Rust. Convert both endpoints against the same snapshot; discard hints that split a surrogate pair. Rust ignores empty, out-of-bounds and non-UTF-8-boundary ranges. Supply non-overlapping word ranges. The first snapshot can already have hints; later repeats for unchanged words don't restart them. Pass `&[]` for an update without new hints. The host stops submitting snapshots at finality.

## Rendering and lifetime

Use `tracker.corrections()` for redraws. Key animation start times by ID, not position. IDs increase within a take but may appear out of order in the text. Remember expired IDs while still present, or keep a high-water mark: compare **all** IDs to the previous maximum before advancing it. A mark disappears when its word no longer matches. The tracker doesn't own a clock, animation policy or storage.

The tracker holds the latest text in memory. Drop it and clear host state between takes, on cancellation or on failure. Don't present a failed decode as an empty final. No microphone, model or network access is needed.

See [synthetic regression tests](../tests/corrections.rs).
