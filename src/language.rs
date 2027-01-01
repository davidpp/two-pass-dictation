//! Optional host-supplied language signals, independent of recognition or alignment.

use crate::PreviewIssue;

/// One engine's support for a particular language **in this session**.
/// Use the same type for preview and refinement. Do not infer lack of support
/// from an incomplete list, a failed lookup or the absence of detection.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum LanguageSupport {
    /// No reliable capability information.
    #[default]
    Unknown,
    /// Ready to recognize this language.
    Available,
    /// Supported, but a required language pack is missing.
    NotInstalled,
    /// This engine cannot recognize this language.
    Unsupported,
}

impl LanguageSupport {
    /// Unknown capabilities preserve the existing recognition path.
    pub fn can_try(self) -> bool {
        matches!(self, Self::Available | Self::Unknown)
    }

    /// Reason to supply [`crate::Preview::Unavailable`], if any.
    pub fn preview_issue(self) -> Option<PreviewIssue> {
        match self {
            Self::Unknown | Self::Available => None,
            Self::NotInstalled => Some(PreviewIssue::MissingLanguage),
            Self::Unsupported => Some(PreviewIssue::UnsupportedLanguage),
        }
    }
}

/// Current language evidence, not a history. Supply only trusted spoken
/// language tags, not a decoder prompt or the output language of translation.
/// Use `None` for missing, uncertain or stale detections. A device locale
/// isn't an explicit request.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct LanguageSignals<'a> {
    /// Optional user selection, used only in the absence of detection.
    pub requested: Option<&'a str>,
    /// Current detection from the fast recognizer.
    pub preview: Option<&'a str>,
    /// Current detection from the second pass. Wins if both pass signals disagree.
    pub refinement: Option<&'a str>,
}

impl<'a> LanguageSignals<'a> {
    /// The best available tag. Hosts validate platform-specific tags and
    /// decide which regional/script variants their engines can handle.
    pub fn language(self) -> Option<&'a str> {
        [self.refinement, self.preview, self.requested]
            .into_iter()
            .flatten()
            .map(str::trim)
            .find(|tag| {
                let primary = tag.split('-').next().unwrap_or_default();
                !primary.is_empty()
                    && !["und", "auto", "mul", "zxx"]
                        .iter()
                        .any(|unknown| primary.eq_ignore_ascii_case(unknown))
            })
    }

    /// Resolve one engine's support. Call independently for each pass.
    /// No tag means unknown support, even with a complete capability list.
    /// This decision never starts, stops or finalizes a recognizer.
    ///
    /// ```
    /// use two_pass_dictation::{LanguageSignals, LanguageSupport, Preview, Transcript};
    /// let signals = LanguageSignals { refinement: Some("fr-CA"), ..Default::default() };
    /// let local = signals.support(|tag| match tag {
    ///     "fr-CA" => LanguageSupport::NotInstalled,
    ///     _ => LanguageSupport::Unknown,
    /// });
    /// let mut take = Transcript::default();
    /// let fast = local.preview_issue().map_or(Preview::Words("un café and"), Preview::Unavailable);
    /// take.update(fast, "Un café", false);
    /// assert_eq!(take.text, "Un café");
    /// ```
    pub fn support(self, lookup: impl FnOnce(&str) -> LanguageSupport) -> LanguageSupport {
        self.language().map_or(LanguageSupport::Unknown, lookup)
    }
}
