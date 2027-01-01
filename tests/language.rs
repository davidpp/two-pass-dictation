use two_pass_dictation::{LanguageSignals, LanguageSupport, Preview, PreviewIssue, Transcript};

#[test]
fn either_detector_both_or_neither() {
    let mut signals = LanguageSignals::default();
    assert_eq!(
        signals.support(|_| unreachable!()),
        LanguageSupport::Unknown
    );
    signals.requested = Some("pt-BR");
    for (preview, refinement, expected) in [
        (None, None, "pt-BR"),
        (Some("es"), None, "es"),
        (None, Some("fr-CA"), "fr-CA"),
        (Some("es"), Some("fr-CA"), "fr-CA"),
        (Some("es"), Some("und"), "es"),
        (Some("  "), Some("auto"), "pt-BR"),
        (Some("mul"), Some("ZXX"), "pt-BR"),
    ] {
        signals.preview = preview;
        signals.refinement = refinement;
        assert_eq!(signals.language(), Some(expected));
    }
}

#[test]
fn support_is_independent_for_every_pair() {
    use LanguageSupport::*;
    let signals = LanguageSignals {
        preview: Some("ja"),
        ..Default::default()
    };
    let states = [Available, Unknown, NotInstalled, Unsupported];
    for a in states {
        for b in states {
            let local = signals.support(|tag| {
                assert_eq!(tag, "ja");
                a
            });
            let model = signals.support(|_| b);
            assert_eq!(local.can_try(), matches!(a, Available | Unknown));
            assert_eq!(model.can_try(), matches!(b, Available | Unknown));
            assert_eq!(local.preview_issue().is_none(), local.can_try());
        }
    }
}

#[test]
fn a_language_change_can_remove_the_tail_without_changing_the_refinement() {
    let mut take = Transcript::default();
    let mut update = |tag: Option<&str>, fast, done| {
        let signals = LanguageSignals {
            refinement: tag,
            ..Default::default()
        };
        let local = signals.support(|tag| match tag {
            "en" => LanguageSupport::Available,
            "fr" => LanguageSupport::NotInstalled,
            _ => LanguageSupport::Unsupported,
        });
        let preview = local
            .preview_issue()
            .map_or(Preview::Words(fast), Preview::Unavailable);
        take.update(preview, "🚀 Café", done);
        assert!(take.corrected.is_empty());
        (take.text.clone(), take.issue)
    };
    assert_eq!(update(None, "🚀 Café and", false).0, "🚀 Café and");
    assert_eq!(
        update(Some("fr"), "🚀 Café and", false),
        ("🚀 Café".into(), Some(PreviewIssue::MissingLanguage))
    );
    assert_eq!(
        update(Some("ja"), "🚀 Café and", false).1,
        Some(PreviewIssue::UnsupportedLanguage)
    );
    assert_eq!(
        update(Some("en"), "🚀 Café tomorrow", false),
        ("🚀 Café tomorrow".into(), None)
    );
    assert_eq!(update(Some("en"), "🚀 Café tomorrow", true).0, "🚀 Café");
    assert_eq!(update(Some("fr"), "late", false).1, None);
}
