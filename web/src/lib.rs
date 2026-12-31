//! One transcript per single-threaded WebAssembly instance.
//! JS writes only into the scratch buffer and copies out results before the next update.

use std::cell::RefCell;
use two_pass_dictation::{Preview, PreviewIssue, Transcript};

// Two fields of at most 512 UTF-16 units, each requiring at most three bytes per unit.
const CAPACITY: usize = 3072;
thread_local! {
    static INPUT: RefCell<[u8; CAPACITY]> = const { RefCell::new([0; CAPACITY]) };
    static TAKE: RefCell<Transcript> = RefCell::new(Transcript::default());
}

#[unsafe(no_mangle)]
pub extern "C" fn reset() {
    TAKE.with_borrow_mut(|take| *take = Transcript::default());
}

#[unsafe(no_mangle)]
pub extern "C" fn input() -> *mut u8 {
    INPUT.with_borrow_mut(|bytes| bytes.as_mut_ptr())
}

// Returns text length in bytes, or -1 for invalid input.
#[unsafe(no_mangle)]
pub extern "C" fn update(split: usize, total: usize, missing: bool, finished: bool) -> i32 {
    INPUT.with_borrow(|bytes| {
        let Some((raw, refined)) = bytes
            .get(..total)
            .and_then(|s| str::from_utf8(s).ok())
            .and_then(|s| s.split_at_checked(split))
        else {
            return -1;
        };
        let preview = if missing {
            Preview::Unavailable(PreviewIssue::MissingLanguage)
        } else {
            Preview::Words(raw)
        };
        TAKE.with_borrow_mut(|take| {
            take.update(preview, refined, finished);
            take.text.len() as i32
        })
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn text() -> *const u8 {
    TAKE.with_borrow(|take| take.text.as_ptr())
}

#[unsafe(no_mangle)]
pub extern "C" fn issue() -> i32 {
    TAKE.with_borrow(|take| match take.issue {
        None => 0,
        Some(PreviewIssue::MissingLanguage) => 1,
        Some(_) => 2,
    })
}

// Avoid exposing Rust's Range layout. Both byte offsets fit in 16 bits.
#[unsafe(no_mangle)]
pub extern "C" fn correction(index: usize) -> usize {
    TAKE.with_borrow(|take| {
        take.corrected
            .get(index)
            .map_or(0, |r| (r.start << 16) | r.end)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn checks_utf8_and_buffer_bounds() {
        INPUT.with_borrow_mut(|bytes| bytes[..2].copy_from_slice("é".as_bytes()));
        for (split, total) in [(1, 2), (0, 1), (3, 2), (0, CAPACITY + 1)] {
            assert_eq!(update(split, total, false, false), -1);
        }
    }

    #[test]
    fn reports_new_word_byte_offsets_and_freezes_at_finish() {
        let raw = "Un café glace ici";
        let refined = "Un café glacé";
        let both = format!("{raw}{refined}");
        INPUT.with_borrow_mut(|bytes| bytes[..both.len()].copy_from_slice(both.as_bytes()));
        reset();
        update(raw.len(), raw.len(), false, false);
        update(raw.len(), both.len(), false, false);
        assert_eq!(correction(0), (9 << 16) | 15);
        assert_eq!(correction(1), 0);
        update(raw.len(), both.len(), false, true);
        assert_eq!(update(0, 0, true, false), refined.len() as i32);
        assert_eq!(issue(), 0);
        reset();
        assert_eq!(update(0, 0, true, false), 0);
        assert_eq!(issue(), 1);
    }
}
