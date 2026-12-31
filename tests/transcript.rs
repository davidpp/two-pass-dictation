use two_pass_dictation::{Preview, PreviewIssue, Transcript};

fn marked(t: &Transcript) -> Vec<&str> {
    t.corrected.iter().map(|r| &t.text[r.clone()]).collect()
}

#[test]
fn highlights_use_new_utf8_bytes_and_skip_the_fast_tail() {
    let mut t = Transcript::default();
    t.update(Preview::Words("🦀 du cafe et du the demain"), "", false);
    let fast = Preview::Words("🦀 du cafe et du the vendredi");
    t.update(fast, "🦀 du café et du thé", false);
    assert_eq!(t.text, "🦀 du café et du thé vendredi");
    assert_eq!(t.corrected, [8..13, 20..24]);
    assert_eq!(marked(&t), ["café", "thé"]);
    t.update(
        Preview::Words("🦀 du café et du thé samedi"),
        "🦀 du café et du thé",
        false,
    );
    assert!(t.corrected.is_empty());
}

#[test]
fn insertion_deletion_and_continuation() {
    let mut t = Transcript::default();
    let fast = Preview::Words("je peux venir ici");
    t.update(fast, "", false);
    t.update(fast, "je ne peux pas venir", false);
    assert_eq!(t.text, "je ne peux pas venir ici");
    assert_eq!(marked(&t), ["ne", "pas"]);
    t.update(fast, "je peux venir ici", false);
    assert!(t.corrected.is_empty());
    t.update(fast, "je peux venir ici demain", true);
    assert!(t.corrected.is_empty());
}

#[test]
fn unavailable_and_disagreement_are_recoverable_not_corrections() {
    let mut t = Transcript::default();
    let fast = Preview::Words("take the green train tomorrow");
    t.update(fast, "", false);
    t.update(fast, "A bright orange", false);
    assert_eq!(t.issue, Some(PreviewIssue::NoAlignment));
    assert_eq!(t.text, "A bright orange");
    assert!(t.corrected.is_empty());
    t.update(fast, "Take the green train", false);
    assert_eq!(t.issue, None);
    assert_eq!(t.text, "Take the green train tomorrow");
    assert!(t.corrected.is_empty());

    for why in [
        PreviewIssue::Unavailable,
        PreviewIssue::MissingLanguage,
        PreviewIssue::UnsupportedLanguage,
        PreviewIssue::LanguageMismatch,
    ] {
        t.update(Preview::Unavailable(why), "Take the blue train", false);
        assert_eq!(t.issue, Some(why));
        assert_eq!(t.text, "Take the blue train");
        assert!(t.corrected.is_empty());
        t.update(fast, "Take the green train", false);
        assert_eq!(t.issue, None);
        assert!(t.corrected.is_empty());
    }
}

#[test]
fn prefix_boundary_is_not_a_word_count() {
    for (fast, refined, expected) in [
        ("go go go home", "Go go", "Go go go home"),
        (
            "we can not wait today",
            "We cannot wait",
            "We cannot wait today",
        ),
        (
            "we cannot wait today",
            "We can not wait",
            "We can not wait today",
        ),
        (
            "   déjà vu   encore  demain ",
            " Déjà vu! ",
            "Déjà vu! encore  demain",
        ),
        ("", " Hello ", "Hello"),
        (" Hello ", "", "Hello"),
    ] {
        let mut t = Transcript::default();
        t.update(Preview::Words(fast), refined, false);
        assert_eq!(t.text, expected);
        assert_eq!(t.issue, None);
        assert!(t.corrected.is_empty());
    }
}

#[test]
fn mismatched_short_inputs_are_not_spliced() {
    for (fast, refined) in [
        ("🌙 tonight", "🌞"),
        ("bike rack", "boat"),
        ("one two three four", "one red blue"),
    ] {
        let mut t = Transcript::default();
        t.update(Preview::Words(fast), refined, false);
        assert_eq!(t.text, refined);
        assert_eq!(t.issue, Some(PreviewIssue::NoAlignment));
    }
}

#[test]
fn final_freezes_all_fields_even_if_empty_or_shorter() {
    for final_text in ["", "  ", "Meet here.", "Try another route"] {
        let fast = Preview::Words("Meet here after lunch");
        let mut t = Transcript::default();
        t.update(fast, "", false);
        t.update(fast, final_text, true);
        assert_eq!(t.text, final_text.trim());
        if final_text == "Meet here." {
            assert_eq!(marked(&t), ["here."]);
        }
        let edits = t.corrected.clone();
        let issue = t.issue;
        t.update(fast, "late", false);
        t.update(
            Preview::Unavailable(PreviewIssue::Unavailable),
            "later",
            true,
        );
        assert_eq!(t.text, final_text.trim());
        assert_eq!(t.corrected, edits);
        assert_eq!(t.issue, issue);
    }
}

#[test]
fn drift_is_inclusive_and_out_of_band_scores_are_not_candidates() {
    let shared = "north ".repeat(100);
    let fast = format!("{shared}station");
    for (drift, issue) in [(48, None), (49, Some(PreviewIssue::NoAlignment))] {
        let refined = format!("{shared}{}station", "east ".repeat(drift));
        let mut t = Transcript::default();
        t.update(Preview::Words(&fast), &refined, false);
        assert_eq!(t.issue, issue);
        assert_eq!(t.text, refined);
    }

    // The only shared words are at the start; old cells on the left of
    // the final row would suggest a short, cheap alignment.
    let mut t = Transcript::default();
    let fast = format!("start {}", "east ".repeat(300));
    let refined = format!("start {}", "west ".repeat(300));
    t.update(Preview::Words(&fast), &refined, false);
    assert_eq!(t.issue, Some(PreviewIssue::NoAlignment));
}

#[test]
fn long_take_with_an_early_edit_preserves_the_tail_and_bounds_highlights() {
    let middle = "next ".repeat(4000);
    let fast = format!("first {middle}last");
    let refined = format!("First {middle}");
    let mut t = Transcript::default();
    t.update(Preview::Words(&fast), "", false);
    t.update(Preview::Words(&fast), &refined, false);
    assert_eq!(t.text, format!("{refined}last"));
    assert_eq!(marked(&t), ["First"]);
    t.update(Preview::Words(&fast), &refined.to_uppercase(), true);
    assert_eq!(t.corrected.len(), 128);
}
