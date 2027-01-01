use two_pass_dictation::{Correction, CorrectionTracker, Preview, PreviewIssue, Transcript};

fn highlighted<'a>(text: &'a str, marks: &[Correction]) -> Vec<&'a str> {
    marks.iter().map(|m| &text[m.range.clone()]).collect()
}

#[test]
fn growth_deletion_formatting_and_unfinished_tails_are_quiet() {
    for (before, after) in [
        ("", "walk by"),
        ("walk by", "walk by the quay"),
        ("walk by", "walk near the quay"),
        ("walk near the quay", "walk quietly near the quay"),
        ("walk near the quay", "walk the quay"),
        ("walk near the quay", ""),
        ("well lit", "Well-lit!"),
        ("it’s a tea-pot", "ITS a teapot."),
        ("by the gate", "By, the “gate”"),
    ] {
        let mut tracker = CorrectionTracker::default();
        assert!(tracker.update(before, false).is_empty());
        assert!(
            tracker.update(after, false).is_empty(),
            "{before} -> {after}"
        );
    }
}

#[test]
fn a_replacement_can_split_without_lighting_the_continuation() {
    for (before, after, expected) in [
        (
            "push each button",
            "push these two buttons now",
            &["these"][..],
        ),
        (
            "ring twice now",
            "ring two times now please",
            &["two", "times"],
        ),
        ("read three more lines", "read fewer lines", &["fewer"]),
        ("open the red bo", "open the blue box today", &["blue"]),
    ] {
        let mut tracker = CorrectionTracker::default();
        tracker.update(before, false);
        assert_eq!(highlighted(after, tracker.update(after, false)), expected);
    }
}

#[test]
fn final_can_replace_the_last_word_and_then_freezes() {
    let mut tracker = CorrectionTracker::default();
    tracker.update("choose a root", false);
    let text = "Choose a route home.";
    let last = tracker.update(text, true).to_vec();
    assert_eq!(highlighted(text, &last), ["route"]);
    assert_eq!(tracker.update("", false), last);
    assert_eq!(tracker.update("ignored", true), last);
    assert_eq!(tracker.corrections(), last);

    let mut empty = CorrectionTracker::default();
    empty.update("choose a root", false);
    assert!(empty.update("", true).is_empty());
    assert!(empty.update("late", true).is_empty());
}

#[test]
fn identities_follow_words_not_offsets_or_updates() {
    let mut tracker = CorrectionTracker::default();
    tracker.update("pack a pear today", false);
    let text = "pack a pair today";
    let original = tracker.update(text, false).to_vec();
    assert_eq!(highlighted(text, &original), ["pair"]);
    assert_eq!(tracker.update(text, false), original);
    let shifted = "🌻 Now pack a “PAIR” today please";
    let moved = tracker.update(shifted, false);
    assert_eq!(highlighted(shifted, moved), ["PAIR"]);
    assert_eq!(moved[0].id, original[0].id);
    let text = "Now send a pair today please";
    let marks = tracker.update(text, false);
    assert_eq!(highlighted(text, marks), ["send", "pair"]);
    assert_eq!(marks[1].id, original[0].id);
    assert!(marks[0].id > marks[1].id);
    let newest = marks[0].id;
    assert!(tracker.update("Now today please", false).is_empty());
    let text = "Now tomorrow please";
    let later = tracker.update(text, false);
    assert_eq!(highlighted(text, later), ["tomorrow"]);
    assert!(later[0].id > newest);
}

#[test]
fn unicode_replacements_use_new_byte_boundaries() {
    for (before, after, expected) in [
        ("une pile ici", "🪶 une «île» ici", "île"),
        ("à sec ici", "  à e\u{301}tages ici  ", "e\u{301}tages"),
        ("赤い猫です", "赤い鳥です。", "鳥"),
        ("東門出口", "東門入口", "入"),
        ("見る", "𠮷る", "𠮷"),
        ("あおい", "あかい", "か"),
        ("ขาว", "ข้าว", "ข้"),
    ] {
        let mut tracker = CorrectionTracker::default();
        tracker.update(before, false);
        let marks = tracker.update(after, false);
        assert_eq!(highlighted(after, marks), [expected]);
        assert_eq!(marks[0].range.start, after.find(expected).unwrap());
    }
}

#[test]
fn rewrites_are_silent_until_final_and_never_pulse_each_word() {
    for old in ["turn left at the oak".into(), "echo ".repeat(3000)] {
        let new = "  «Écoute la pluie!» ";
        let mut tracker = CorrectionTracker::default();
        tracker.update(&old, false);
        assert!(tracker.update(new, false).is_empty());
        let mut tracker = CorrectionTracker::default();
        tracker.update(&old, false);
        assert_eq!(
            highlighted(new, tracker.update(new, true)),
            ["Écoute la pluie"]
        );
    }
}

#[test]
fn distant_edits_keep_the_island_between_them() {
    let island = "drip ".repeat(2500);
    let mut tracker = CorrectionTracker::default();
    tracker.update(&format!("sand {island}sea now"), false);
    let next = format!("salt {island}see now");
    assert_eq!(
        highlighted(&next, tracker.update(&next, false)),
        ["salt", "see"]
    );
}

#[test]
fn hints_can_arrive_first_are_validated_and_do_not_retrigger() {
    let mut tracker = CorrectionTracker::default();
    let text = "🛶 lake ice";
    let marks = tracker
        .update_with_hints(
            text,
            &[10..13, 1..4, 5..9, 0..2, 9..9, 5..9, 6..10, 5..usize::MAX],
        )
        .to_vec();
    assert_eq!(highlighted(text, &marks), ["lake", "ice"]);
    assert_eq!(tracker.update_with_hints(text, &[]), marks);
    assert_eq!(
        tracker.update_with_hints("🛶 lake ice melts", &[5..9, 10..13]),
        marks
    );
    let shifted = "by 🛶 lake ice melts";
    let next = tracker.update_with_hints(shifted, &[8..12, 13..16]);
    assert_eq!(highlighted(shifted, next), ["lake", "ice"]);
    assert_eq!(next[0].id, marks[0].id);
    assert_eq!(next[1].id, marks[1].id);
    let changed = "by 🛶 lake snow melts";
    assert_eq!(
        highlighted(changed, tracker.update_with_hints(changed, &[])),
        ["lake"]
    );
}

#[test]
fn repeated_words_do_not_duplicate_an_id_or_revive_an_old_hint() {
    let mut tracker = CorrectionTracker::default();
    let ranges = [3..5, 6..8];
    let marks = tracker.update_with_hints("la la la", &ranges).to_vec();
    assert_eq!(tracker.update_with_hints("la la la la", &ranges), marks);
    assert_eq!(tracker.update_with_hints("la la", &[]), &marks[..1]);
    assert!(tracker.update_with_hints("la", &[]).is_empty());
    assert!(tracker.update_with_hints("la la", &[0..2, 0..2]).is_empty());
}

#[test]
fn adjacent_word_hints_can_move_as_a_unit_but_not_stretch() {
    let mut tracker = CorrectionTracker::default();
    let id = tracker.update_with_hints("a sunny day", std::slice::from_ref(&(2..11)))[0].id;
    let text = "what a sunny day";
    let moved = tracker.update_with_hints(text, &[]);
    assert_eq!(highlighted(text, moved), ["sunny day"]);
    assert_eq!(moved[0].id, id);
    assert!(
        tracker
            .update_with_hints("what a sunny warm day", &[])
            .is_empty()
    );
}

#[test]
fn combined_uses_only_refined_hints_and_respects_fallback_and_finality() {
    let mut take = Transcript::default();
    let mut tracker = CorrectionTracker::default();
    let preview = Preview::Words("cut the cord here");
    take.update(preview, "", false);
    assert!(tracker.update_transcript(&take).is_empty());
    take.update(preview, "Cut the cord", false);
    let first = tracker.update_transcript(&take).to_vec();
    assert_eq!(highlighted(&take.text, &first), ["Cut"]);
    take.update(Preview::Words("cut the cord there"), "Cut the cord", false);
    assert_eq!(tracker.update_transcript(&take), first);
    take.update(preview, "unrelated new sentence", false);
    assert_eq!(take.issue, Some(PreviewIssue::NoAlignment));
    assert!(tracker.update_transcript(&take).is_empty());
    take.update(preview, "Cut the cord", false);
    assert!(take.issue.is_none());
    assert!(tracker.update_transcript(&take).is_empty());
    take.update(Preview::Words(""), "Cut the cord.", true);
    let last = tracker.update_transcript(&take).to_vec();
    assert_eq!(highlighted(&take.text, &last), ["cord."]);
    assert!(last[0].id > first[0].id);
    take.update(preview, "too late", false);
    assert_eq!(tracker.update_transcript(&take), last);
}

#[test]
fn unspaced_hint_survives_a_continuation_and_a_shift() {
    let mut tracker = CorrectionTracker::default();
    let range = 3..6;
    let mark = tracker.update_with_hints("赤色", std::slice::from_ref(&range))[0].clone();
    assert_eq!(
        tracker.update_with_hints("赤色です", std::slice::from_ref(&range)),
        std::slice::from_ref(&mark)
    );
    let text = "今赤色です。";
    let moved = tracker.update_with_hints(text, &[]);
    assert_eq!(moved[0].id, mark.id);
    assert_eq!(highlighted(text, moved), ["色"]);
}

#[test]
fn explicit_replacement_gets_a_fresh_id_even_with_unchanged_offsets() {
    let mut tracker = CorrectionTracker::default();
    let hints = [0..3, 4..8];
    let first = tracker.update_with_hints("The sun.", &hints).to_vec();
    let next = tracker.update_with_hints("The sun!", &hints);
    assert_eq!(next[0].id, first[0].id);
    assert!(next[1].id > first[1].id);
    assert!(tracker.update_with_hints("", &[]).is_empty());
}
