//! Turn cumulative speech recognition snapshots into one revisable transcript.
//! Bring your own recognizers; Two-Pass Dictation does not capture or recognize speech.
//!
//! Use [`Transcript`] to combine two text streams and [`CorrectionTracker`]
//! for stable highlights with one recognizer or two. [`Dictation`] schedules a
//! synchronous decoder on PCM and produces cumulative refined snapshots.
//!
//! ```
//! use two_pass_dictation::{Preview, Transcript};
//!
//! let mut take = Transcript::default();
//! let fast = Preview::Words("bring the pair tomorrow");
//! take.update(fast, "", false);
//! take.update(fast, "Bring the pear", false);
//! assert_eq!(take.text, "Bring the pear tomorrow");
//! let edits: Vec<_> = take.corrected.iter().map(|r| &take.text[r.clone()]).collect();
//! assert_eq!(edits, ["Bring", "pear"]);
//!
//! take.update(fast, "Bring the pear.", true);
//! assert_eq!(take.text, "Bring the pear.");
//! ```
#![forbid(unsafe_code)]
#![deny(missing_docs)]

mod combined;
mod corrections;
mod language;
pub use combined::{Preview, PreviewIssue, Transcript};
pub use corrections::{Correction, CorrectionTracker};
pub use language::{LanguageSignals, LanguageSupport};

/// Mono PCM samples per second expected by [`Dictation`].
pub const RATE: usize = 16_000;
const FRAME: usize = RATE / 50; // 20 ms
const PAUSE: usize = 20; // 400 ms
const PREVIEW: usize = RATE * 2;
const SETTLE: usize = RATE * 6;
const MAX: usize = RATE * 18;

#[derive(Default)]
struct LevelGate {
    frames: usize,
    current: i64,
    previous: Option<i64>,
}

impl LevelGate {
    fn voiced(&mut self, samples: &[i16]) -> bool {
        let energy = samples.iter().map(|&s| i64::from(s).pow(2)).sum::<i64>();
        // Minimum frame energy of this and the preceding second. Work in
        // squared units: 3x the background RMS corresponds to 9x the energy.
        self.current = if self.frames == 0 {
            energy
        } else {
            self.current.min(energy)
        };
        let floor = self.previous.map_or(self.current, |e| e.min(self.current));
        self.frames += 1;
        if self.frames == RATE / FRAME {
            self.previous = Some(self.current);
            self.frames = 0;
        }
        let threshold = (9 * floor).clamp(FRAME as i64 * 12 * 12, FRAME as i64 * 110 * 110);
        energy > threshold
    }
}

/// A single take of signed 16-bit mono PCM at [`RATE`]. Drop to cancel.
///
/// Feed ordered blocks to one worker. Each decoder call receives the entire
/// open window (at most 18 seconds), **not** a delta, and returns its current
/// transcript. Windows do not overlap; a hard cut can split a word. Only
/// the current window can be revised. Text grows with the take; audio does not.
///
/// A 20 ms frame counts as voiced above three times the quietest frame RMS
/// of the current and preceding second, clamped to 12–110 PCM units. This
/// simple gate is not a speech classifier; sustained background noise or
/// quiet speech with no contrast can be misclassified. A window needs at least three voiced frames
/// for decoding; silence alone never calls the decoder.
///
/// ```
/// use two_pass_dictation::{Dictation, RATE};
///
/// let mut take = Dictation::default();
/// let pcm = vec![500_i16; RATE]; // synthetic input
/// assert_eq!(take.feed(&pcm, false, |_| Ok::<_, ()>("".into())), Ok(None));
/// let text = take.finish(|window| {
///     assert_eq!(window, pcm);
///     Ok::<_, ()>("  Meet   at noon. ".into())
/// });
/// assert_eq!(text.as_deref(), Ok("Meet at noon."));
/// ```
#[derive(Default)]
pub struct Dictation {
    gate: LevelGate,
    pcm: Vec<i16>,
    settled: String,
    last: String,
    voiced: usize,
    quiet: usize,
    since_decode: usize,
    dirty: bool,
}

impl Dictation {
    /// Append any number of samples. Returns the newest complete display
    /// string if any decode changed the open text, otherwise `None`. An empty string
    /// clears the display. Whitespace is collapsed to single spaces.
    ///
    /// With `preview`, a window with at least six voiced frames and new
    /// voice since its last decode can refresh after two seconds of audio
    /// since that decode (or window start), or at 400 ms of quiet. Regardless of
    /// `preview`, settle at 18 seconds, at 1.5 seconds of quiet, or when
    /// a pause reaches 400 ms in a window already at least six seconds long.
    /// If no new voiced frame arrived, reuse the last decode at settlement.
    ///
    /// # Errors
    ///
    /// A decoder error aborts the take and resets the worker. The rest of
    /// this block is discarded. Do not treat a partial transcript as final.
    pub fn feed<E>(
        &mut self,
        mut samples: &[i16],
        preview: bool,
        mut decode: impl FnMut(&[i16]) -> Result<String, E>,
    ) -> Result<Option<String>, E> {
        let mut changed = false;
        while !samples.is_empty() {
            let n = (FRAME - self.pcm.len() % FRAME).min(samples.len());
            self.pcm.extend_from_slice(&samples[..n]);
            samples = &samples[n..];
            if !self.pcm.len().is_multiple_of(FRAME) {
                break;
            }
            let len = self.pcm.len();
            let frame = &self.pcm[len - FRAME..];
            if self.gate.voiced(frame) {
                self.quiet = 0;
                self.voiced += 1;
                self.dirty = true;
            } else {
                self.quiet += 1;
            }
            self.since_decode += FRAME;
            let pause = self.quiet == PAUSE;
            let commit = len >= MAX || (pause && len >= SETTLE) || self.quiet >= 75;
            let refresh = preview
                && self.dirty
                && self.voiced >= 6
                && (self.since_decode >= PREVIEW || pause);
            if commit || refresh {
                match self.hear(&mut decode) {
                    Ok(revised) => changed |= revised,
                    Err(error) => {
                        *self = Self::default();
                        return Err(error);
                    }
                }
                if commit {
                    self.settle();
                }
            }
        }
        Ok(changed.then(|| {
            let mut text = self.settled.clone();
            append(&mut text, &self.last);
            text
        }))
    }

    /// Settle the last window and return the complete transcript, consuming
    /// this take. Include any trailing partial frame in an eligible decode.
    /// A window below the three-frame threshold contributes nothing.
    ///
    /// # Errors
    ///
    /// Returns the decoder error instead of a truncated transcript. Have
    /// the decoder return `Err` for failures, not an empty string: `Ok("")`
    /// deliberately discards any preview of the open window.
    pub fn finish<E>(
        mut self,
        mut decode: impl FnMut(&[i16]) -> Result<String, E>,
    ) -> Result<String, E> {
        if !self.pcm.len().is_multiple_of(FRAME) {
            self.dirty = true;
        }
        self.hear(&mut decode)?;
        self.settle();
        Ok(self.settled)
    }

    fn hear<E>(&mut self, decode: &mut impl FnMut(&[i16]) -> Result<String, E>) -> Result<bool, E> {
        if !self.dirty || self.voiced < 3 {
            return Ok(false);
        }
        let text = decode(&self.pcm)?;
        let text = text.split_whitespace().collect::<Vec<_>>().join(" ");
        self.dirty = false;
        self.since_decode = 0;
        let changed = text != self.last;
        self.last = text;
        Ok(changed)
    }

    fn settle(&mut self) {
        append(&mut self.settled, &self.last);
        self.last.clear();
        self.pcm.clear();
        self.quiet = 0;
        self.voiced = 0;
        self.since_decode = 0;
        self.dirty = false;
    }
}

fn append(full: &mut String, piece: &str) {
    if !piece.is_empty() {
        if !full.is_empty() {
            full.push(' ');
        }
        full.push_str(piece);
    }
}
