use std::ops::Range;

/// Why this snapshot uses refined text only. No language detection is performed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PreviewIssue {
    /// The preview language is not configured.
    MissingLanguage,
    /// The preview engine does not support the requested language.
    UnsupportedLanguage,
    /// The caller reports conflicting languages.
    LanguageMismatch,
    /// The caller cannot supply a preview for another reason.
    Unavailable,
    /// The texts lack a plausible prefix alignment, not necessarily due to language.
    NoAlignment,
}

/// The fast recognizer's state for a single [`Transcript::update`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Preview<'a> {
    /// Cumulative preview, possibly empty while waiting for speech.
    Words(&'a str),
    /// Use the refined snapshot alone and report this issue.
    Unavailable(PreviewIssue),
}

/// Display state for one take. Start with [`Transcript::default`].
///
/// Treat the public fields as read-only; they are also the baseline for the
/// next update. Replace the entire display with [`text`](Self::text) each time.
#[derive(Default, Debug)]
pub struct Transcript {
    /// Current display text, trimmed at both ends.
    pub text: String,
    /// Half-open UTF-8 byte ranges of corrected words in the **new** text.
    /// Not character, grapheme or UTF-16 indexes. See [`Self::update`].
    pub corrected: Vec<Range<usize>>,
    /// Current fallback reason. Cleared on recovery.
    pub issue: Option<PreviewIssue>,
    last_refined: String,
    finished: bool,
}

impl Transcript {
    /// Submit two cumulative snapshots of the same take, not incremental words.
    ///
    /// Until final, an empty refinement shows the preview. Otherwise append
    /// any estimated uncovered preview suffix to the refined text with one
    /// space. Empty previews, unavailable previews and alignment failures use
    /// just the refinement. Each update retries alignment independently.
    ///
    /// Alignment compares whitespace-separated words after lowercasing and
    /// trimming outer punctuation. It allows up to 48 words of drift and
    /// rejects alignments with at least two edits per three words of the
    /// longer aligned side. Without timestamps the boundary is approximate:
    /// repeated words, different tokenization or text without spaces can
    /// produce omissions or repetitions. There is no Unicode normalization.
    ///
    /// Highlights are best-effort, case- and punctuation-sensitive whole words
    /// within the refinement. They compare at most 128 words on each side
    /// after the common prefix. Plain continuations, preview-only changes,
    /// deletions and transitions into or out of a fallback are not highlighted.
    ///
    /// With `finished`, the trimmed refinement wins even if shorter or empty.
    /// Subsequent calls leave all fields unchanged. Start a new instance for
    /// the next take. Do not submit a failed decode as an empty final;
    /// handle failure or cancellation separately in the host.
    pub fn update(&mut self, preview: Preview<'_>, refined: &str, finished: bool) {
        if self.finished {
            return;
        }
        self.finished = finished;
        let refined = refined.trim();
        let (text, issue) = match preview {
            Preview::Unavailable(reason) => (refined.to_owned(), Some(reason)),
            Preview::Words(raw) => match combine(raw, refined, finished) {
                Some(text) => (text, None),
                None => (refined.to_owned(), Some(PreviewIssue::NoAlignment)),
            },
        };
        self.corrected.clear();
        if issue.is_none()
            && self.issue.is_none()
            && !refined.is_empty()
            && refined != self.last_refined
        {
            self.corrected = corrections(&self.text, &text);
            self.corrected.retain(|range| range.end <= refined.len());
        }
        self.text = text;
        self.issue = issue;
        self.last_refined.clear();
        self.last_refined.push_str(refined);
    }
}

fn key(word: &str) -> String {
    let core = word.trim_matches(|c: char| !c.is_alphanumeric());
    // Distinct symbols and emoji must not all match the same empty key.
    if core.is_empty() {
        word.to_owned()
    } else {
        core.to_lowercase()
    }
}

fn combine(preview: &str, refined: &str, finished: bool) -> Option<String> {
    let preview = preview.trim();
    if refined.is_empty() && !finished {
        return Some(preview.to_owned());
    }
    if preview.is_empty() || refined.is_empty() {
        return Some(refined.to_owned());
    }
    let raw = preview.split_whitespace().collect::<Vec<_>>();
    let a = raw.iter().map(|word| key(word)).collect::<Vec<_>>();
    let b = refined.split_whitespace().map(key).collect::<Vec<_>>();
    let shared = a.iter().zip(&b).take_while(|(x, y)| x == y).count();
    let (end, edits) = best_prefix(&a[shared..], &b[shared..])?;
    let covered = shared + end;
    if edits * 3 >= 2 * covered.max(b.len()) {
        return None;
    }
    if finished || covered == raw.len() {
        return Some(refined.to_owned());
    }
    let tail = &preview[byte_offset(preview, raw[covered])..];
    Some(format!("{refined} {tail}"))
}

// Levenshtein with a free suffix on the fast side. Prefer a matching
// last word, then the closest word count when several alignments tie.
fn best_prefix(raw: &[String], refined: &[String]) -> Option<(usize, usize)> {
    const DRIFT: usize = 48;
    if refined.len() > raw.len() + DRIFT {
        return None;
    }
    if refined.is_empty() {
        return Some((0, 0));
    }

    // One banded row. Cells outside the band may still hold earlier rows'
    // scores, so never include those cells in the final minimum.
    let infinity = usize::MAX / 2;
    let right = raw.len().min(refined.len() + DRIFT);
    let mut cost = (0..=right)
        .map(|n| if n <= DRIFT { n } else { infinity })
        .collect::<Vec<_>>();
    for (i, word) in refined.iter().enumerate() {
        let lo = i.saturating_sub(DRIFT);
        let hi = (i + 1 + DRIFT).min(raw.len());
        let mut diagonal = cost[lo];
        cost[lo] = if i < DRIFT { i + 1 } else { infinity };
        for j in lo..hi {
            let change = diagonal + usize::from(word != &raw[j]);
            diagonal = cost[j + 1];
            cost[j + 1] = change.min(1 + diagonal.min(cost[j]));
        }
    }
    let end = (refined.len().saturating_sub(DRIFT)..=right).min_by_key(|&n| {
        (
            cost[n],
            raw[..n].last() != refined.last(),
            n.abs_diff(refined.len()),
        )
    })?;
    Some((end, cost[end]))
}

fn byte_offset(full: &str, word: &str) -> usize {
    word.as_ptr() as usize - full.as_ptr() as usize
}

/// Ranges in the new text, not the replaced text. Ignore a plain continuation
/// and keep matching islands between edits unlit. Work only on the changing
/// portion; cap the comparison for wholesale re-recognition of a long take.
fn corrections(before: &str, after: &str) -> Vec<Range<usize>> {
    const LIMIT: usize = 128;
    let mut old = before.split_whitespace().peekable();
    let mut new = after.split_whitespace().peekable();
    while old.peek().is_some() && old.peek() == new.peek() {
        old.next();
        new.next();
    }
    let a = old.take(LIMIT).collect::<Vec<_>>();
    let b = new.take(LIMIT).collect::<Vec<_>>();
    if a.is_empty() || b.is_empty() {
        return Vec::new();
    }
    // Longest common subsequence, read from the front for repeated words.
    let mut matches = vec![vec![0_u8; b.len() + 1]; a.len() + 1];
    for i in (0..a.len()).rev() {
        for j in (0..b.len()).rev() {
            matches[i][j] = if a[i] == b[j] {
                1 + matches[i + 1][j + 1]
            } else {
                matches[i + 1][j].max(matches[i][j + 1])
            };
        }
    }
    let (mut i, mut j) = (0, 0);
    let mut changes = Vec::new();
    while i < a.len() && j < b.len() {
        if a[i] == b[j] {
            i += 1;
            j += 1;
        } else if matches[i][j] > 0 && matches[i + 1][j] == matches[i][j] {
            i += 1;
        } else {
            let start = byte_offset(after, b[j]);
            changes.push(start..start + b[j].len());
            if matches[i][j] == 0 {
                i += 1;
            }
            j += 1;
        }
    }
    changes
}
