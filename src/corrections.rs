use crate::Transcript;
use std::ops::Range;

/// A highlight in the latest accepted snapshot.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Correction {
    /// Stable while the corrected word survives. New IDs increase within a take,
    /// starting at 1. They need not be in numerical order in the text.
    pub id: u64,
    /// Half-open UTF-8 byte offsets in the **new** text, not the old one.
    pub range: Range<usize>,
}

/// Stable correction identities for one ordered stream of cumulative snapshots.
///
/// Pick one input method per take: [infer replacements](Self::update),
/// [follow a combined transcript](Self::update_transcript), or
/// [supply explicit ranges](Self::update_with_hints). The returned slice is
/// the current set in text order, **not** just the latest edits. Start a
/// host-side timer only for unseen IDs. A redraw, repeat or shift doesn't
/// have to restart a highlight. The tracker doesn't read a clock or expire IDs.
///
/// Keeps the latest text in memory for comparison. Drop it at the end of a
/// take, on cancellation or on failure; never fabricate an empty final.
///
/// ```
/// use two_pass_dictation::CorrectionTracker;
///
/// let mut tracker = CorrectionTracker::default();
/// tracker.update("turn on the light", false);
/// let first = tracker.update("turn off the light", false)[0].clone();
/// let text = "Please turn off the light.";
/// let moved = &tracker.update(text, true)[0];
/// assert_eq!(moved.id, first.id);
/// assert_eq!(&text[moved.range.clone()], "off");
/// ```
#[derive(Default)]
pub struct CorrectionTracker {
    text: String,
    marks: Vec<Correction>,
    last_id: u64,
    finished: bool,
}

impl CorrectionTracker {
    /// Read highlights again without submitting another snapshot.
    pub fn corrections(&self) -> &[Correction] {
        &self.marks
    }

    /// Infer corrections from one recognizer's full, untrimmed text.
    ///
    /// Only replacements count, not standalone insertions, deletions, case
    /// or punctuation changes. In a partial update the previous last word
    /// is still provisional. A final can correct it and freezes this tracker.
    /// Broad rewrites give no new partial marks and one span on final.
    ///
    /// Word boundaries and alignment are approximate, especially with
    /// repetitions. Han and kana are compared one character at a time.
    /// No Unicode normalization or dictionary segmentation is performed.
    pub fn update(&mut self, text: &str, finished: bool) -> &[Correction] {
        if self.finished {
            return self.corrections();
        }
        self.finished = finished;
        if self.text != text {
            let old = words(&self.text, false);
            let new = words(text, false);
            let pairs = align(&old, &new, equivalent);
            let mut marks = Vec::new();
            let mut changes = Vec::new();
            let mut removed = 0;
            let settled = old.len().saturating_sub(usize::from(!finished));
            let (mut left, mut right) = (0, 0);
            // A pair of anchors bounds a replacement. At the open end,
            // don't mistake the rest of the new speech for corrections.
            for (i, j) in pairs.into_iter().chain([(old.len(), new.len())]) {
                let count = i.min(settled).saturating_sub(left);
                if count > 0
                    && right < j
                    && !equivalent(&self.text[span(&old[left..i])], &text[span(&new[right..j])])
                {
                    removed += count;
                    let end = if i == old.len() {
                        j.min(right + count)
                    } else {
                        j
                    };
                    changes.extend(new[right..end].iter().map(|word| word.range.clone()));
                }
                if i < old.len() {
                    if let Ok(index) = self
                        .marks
                        .binary_search_by_key(&old[i].range.start, |m| m.range.start)
                    {
                        marks.push(Correction {
                            id: self.marks[index].id,
                            range: new[j].range.clone(),
                        });
                    }
                    (left, right) = (i + 1, j + 1);
                }
            }

            let replaced = removed.min(changes.len());
            let broad =
                removed.max(changes.len()) > 4 || (replaced >= 2 && replaced * 3 > old.len());
            if broad {
                changes.clear();
                if finished {
                    marks.clear();
                    changes.push(span(&new));
                }
            }
            self.store(text, marks, changes);
        }
        self.corrections()
    }

    /// Follow each [`Transcript::update`], including preview-only updates.
    /// Uses exactly the transcript's case- and punctuation-sensitive hints
    /// for new marks, never infers replacements in the fast tail. A fallback
    /// clears highlights; subsequent updates can recover normally.
    ///
    /// ```
    /// use two_pass_dictation::{CorrectionTracker, Preview, Transcript};
    ///
    /// let mut take = Transcript::default();
    /// let mut tracker = CorrectionTracker::default();
    /// let preview = Preview::Words("pick a card soon");
    /// take.update(preview, "", false);
    /// tracker.update_transcript(&take);
    /// take.update(preview, "Pick a card", false);
    /// let mark = &tracker.update_transcript(&take)[0];
    /// assert_eq!(&take.text[mark.range.clone()], "Pick");
    /// ```
    pub fn update_transcript(&mut self, take: &Transcript) -> &[Correction] {
        if take.issue.is_some() && !self.finished {
            self.marks.clear();
            self.text.clone_from(&take.text);
            return self.corrections();
        }
        self.update_with_hints(&take.text, &take.corrected)
    }

    /// Track explicit word hints instead of inferring replacements.
    ///
    /// Ranges are half-open UTF-8 bytes in `text`. Empty, out-of-bounds,
    /// non-boundary and overlapping hints are skipped. First-snapshot hints
    /// are accepted. Later hints for unchanged words don't start new marks.
    /// Matching uses exact words including punctuation; common unspaced
    /// scripts are split into character-sized units.
    /// Submit every snapshot, using `&[]` if there are no new hints.
    pub fn update_with_hints(&mut self, text: &str, corrected: &[Range<usize>]) -> &[Correction] {
        if self.finished || self.text == text {
            return self.corrections();
        }
        let mut changes = corrected
            .iter()
            .filter(|r| !r.is_empty() && text.get((*r).clone()).is_some())
            .cloned()
            .collect::<Vec<_>>();
        let mut marks = Vec::new();
        if !self.marks.is_empty() || !changes.is_empty() {
            let old = words(&self.text, true);
            let new = words(text, true);
            let runs = matching_runs(&self.text, text, &old, &new);
            for mark in &self.marks {
                let index = runs.partition_point(|(a, _)| a.end <= mark.range.start);
                if let Some((a, b)) = runs.get(index)
                    && a.start <= mark.range.start
                    && mark.range.end <= a.end
                {
                    let start = b.start + (mark.range.start - a.start);
                    marks.push(Correction {
                        id: mark.id,
                        range: start..start + mark.range.len(),
                    });
                }
            }
            changes.sort_unstable_by_key(|r| (r.start, r.end));
            let mut end = 0;
            changes.retain(|r| {
                let index = runs.partition_point(|(_, b)| b.end <= r.start);
                if r.start < end
                    || runs
                        .get(index)
                        .is_some_and(|(_, b)| b.start <= r.start && r.end <= b.end)
                {
                    return false;
                }
                let index = marks.partition_point(|m| m.range.end <= r.start);
                if marks.get(index).is_some_and(|m| m.range.start < r.end) {
                    return false;
                }
                end = r.end;
                true
            });
        }
        self.store(text, marks, changes);
        self.corrections()
    }

    fn store(&mut self, text: &str, mut marks: Vec<Correction>, changes: Vec<Range<usize>>) {
        for range in changes {
            self.last_id += 1;
            marks.push(Correction {
                id: self.last_id,
                range,
            });
        }
        marks.sort_unstable_by_key(|m| m.range.start);
        self.marks = marks;
        self.text.clear();
        self.text.push_str(text);
    }
}

struct Word<'a> {
    range: Range<usize>,
    text: &'a str,
}

fn span(words: &[Word<'_>]) -> Range<usize> {
    words[0].range.start..words[words.len() - 1].range.end
}

// Explicit hints use exact words (including punctuation), but must still
// follow a corrected character as an unspaced sentence grows.
fn words(text: &str, exact: bool) -> Vec<Word<'_>> {
    let mut out = Vec::new();
    let mut iter = text.char_indices().peekable();
    while let Some((start, first)) = iter.next() {
        if first.is_whitespace() || (!exact && !first.is_alphanumeric()) {
            continue;
        }
        let mut end = start + first.len_utf8();
        let single = unspaced(first);
        while let Some(&(offset, c)) = iter.peek() {
            if combining(c)
                || (!single && !c.is_whitespace() && !unspaced(c) && (exact || c.is_alphanumeric()))
            {
                end = offset + c.len_utf8();
            } else if single || !matches!(c, '\'' | '’') {
                break;
            }
            iter.next();
        }
        out.push(Word {
            range: start..end,
            text: &text[start..end],
        });
    }
    out
}

// Approximate units for common scripts without inter-word spaces. Include
// extensions outside the BMP and keep adjacent diacritics with their base.
fn unspaced(c: char) -> bool {
    matches!(c as u32, 0x0e00..=0x0eff | 0x3040..=0x30ff | 0x3400..=0x4dbf |
        0x4e00..=0x9fff | 0xf900..=0xfaff | 0xff66..=0xff9f | 0x20000..=0x323af)
}

fn combining(c: char) -> bool {
    matches!(c as u32, 0x0300..=0x036f | 0x0e31 | 0x0e34..=0x0e3a |
        0x0e47..=0x0e4e | 0x0eb1 | 0x0eb4..=0x0ebc | 0x0ec8..=0x0ecd |
        0x3099..=0x309a | 0xfe00..=0xfe0f | 0xe0100..=0xe01ef)
}

fn equivalent(a: &str, b: &str) -> bool {
    let folded = |c: &char| c.is_alphanumeric() || combining(*c);
    a == b
        || a.chars()
            .filter(folded)
            .flat_map(char::to_lowercase)
            .eq(b.chars().filter(folded).flat_map(char::to_lowercase))
}

// Keep the common ends. At a mismatch look for the closest pair of matching
// words, favoring small shifts. A distant mismatch is a single gap, never a
// transcript-sized edit matrix. The result is monotone and one-to-one.
fn align(old: &[Word<'_>], new: &[Word<'_>], same: fn(&str, &str) -> bool) -> Vec<(usize, usize)> {
    const LOOKAHEAD: usize = 12;
    let matches = |i: usize, j: usize| same(old[i].text, new[j].text);
    let mut pairs = Vec::new();
    let (mut i, mut j) = (0, 0);
    while i < old.len() && j < new.len() && matches(i, j) {
        pairs.push((i, j));
        i += 1;
        j += 1;
    }
    let (mut a, mut b) = (old.len(), new.len());
    while a > i && b > j && matches(a - 1, b - 1) {
        a -= 1;
        b -= 1;
    }
    while i < a && j < b {
        if !matches(i, j) {
            let mut nearest = None;
            for skip in 1..=LOOKAHEAD {
                nearest = (0..=skip)
                    .map(|di| (di, skip - di))
                    .filter(|&(di, dj)| i + di < a && j + dj < b && matches(i + di, j + dj))
                    .min_by_key(|&(di, dj)| di.abs_diff(dj));
                if nearest.is_some() {
                    break;
                }
            }
            let Some((di, dj)) = nearest else { break };
            i += di;
            j += dj;
        }
        pairs.push((i, j));
        i += 1;
        j += 1;
    }
    pairs.extend((a..old.len()).zip(b..new.len()));
    pairs
}

// Join adjacent retained words only across identical separators. This lets
// a multi-word hint move as a unit, but not stretch over an insertion.
fn matching_runs(
    before: &str,
    after: &str,
    old: &[Word<'_>],
    new: &[Word<'_>],
) -> Vec<(Range<usize>, Range<usize>)> {
    let mut runs: Vec<(Range<usize>, Range<usize>)> = Vec::new();
    for (i, j) in align(old, new, |a, b| a == b) {
        let a = &old[i].range;
        let b = &new[j].range;
        if let Some((left, right)) = runs.last_mut()
            && before[left.end..a.start] == after[right.end..b.start]
        {
            left.end = a.end;
            right.end = b.end;
        } else {
            runs.push((a.clone(), b.clone()));
        }
    }
    runs
}
