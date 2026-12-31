use two_pass_dictation::{Dictation, RATE};

const FRAME: usize = RATE / 50;
const MAX: usize = 18 * RATE;

fn unexpected(_: &[i16]) -> Result<String, ()> {
    panic!("unexpected decoder call")
}

#[test]
fn silence_noise_and_short_clicks_are_not_decoded() {
    let mut d = Dictation::default();
    assert_eq!(d.feed(&[], true, unexpected), Ok(None));
    assert_eq!(d.feed(&vec![110; MAX], true, unexpected), Ok(None));
    d.feed(&vec![i16::MIN; 3 * FRAME - 1], true, unexpected)
        .unwrap();
    assert_eq!(d.finish(unexpected).unwrap(), "");
}

#[test]
fn busy_worker_preserves_samples_in_bounded_windows_across_odd_blocks() {
    let pcm: Vec<_> = (0..2 * MAX + RATE + 1)
        .map(|i| 500 + (i % 997) as i16)
        .collect();
    let mut d = Dictation::default();
    let mut windows = pcm.chunks(MAX);
    let mut decode = |samples: &[i16]| {
        assert_eq!(Some(samples), windows.next());
        Ok::<_, ()>("go".into())
    };
    for block in pcm.chunks(777) {
        d.feed(block, false, &mut decode).unwrap();
    }
    assert_eq!(d.finish(decode).unwrap(), "go go go");
    assert!(windows.next().is_none());
}

#[test]
fn short_pause_revises_then_long_pause_seals_without_redecoding() {
    let mut d = Dictation::default();
    let mut words = ["A red", "A  red\n kite.", "  It flies!"].into_iter();
    let mut decode = |_: &[i16]| Ok::<_, ()>(words.next().unwrap().to_owned());
    let preview = d.feed(&vec![500; RATE * 2], true, &mut decode).unwrap();
    assert_eq!(preview.as_deref(), Some("A red"));
    d.feed(&vec![500; RATE], true, unexpected).unwrap();
    let pause = d.feed(&vec![0; FRAME * 20], true, &mut decode).unwrap();
    assert_eq!(pause.as_deref(), Some("A red kite."));
    assert_eq!(d.feed(&vec![0; FRAME * 55], true, unexpected), Ok(None));
    d.feed(&vec![500; RATE], false, unexpected).unwrap();
    assert_eq!(d.finish(decode).unwrap(), "A red kite. It flies!");
}

#[test]
fn pause_at_six_seconds_settles_even_without_previews() {
    let mut d = Dictation::default();
    let mut block = vec![400; 6 * RATE - 20 * FRAME];
    block.resize(6 * RATE, 0);
    block.extend_from_within(..);
    let mut words = ["One.", "Two."].into_iter();
    let text = d
        .feed(&block, false, |s| {
            assert_eq!(s.len(), 6 * RATE);
            Ok::<_, ()>(words.next().unwrap().to_owned())
        })
        .unwrap();
    assert_eq!(text.as_deref(), Some("One. Two."));
    assert_eq!(d.finish(unexpected).unwrap(), "One. Two.");
}

#[test]
fn empty_revision_clears_stale_words() {
    let mut d = Dictation::default();
    let speech = vec![500; 2 * RATE];
    let mut words = ["maybe", "maybe", "  "].into_iter();
    let mut decode = |_: &[i16]| Ok::<_, ()>(words.next().unwrap().to_owned());
    assert_eq!(
        d.feed(&speech, true, &mut decode).unwrap().as_deref(),
        Some("maybe")
    );
    assert_eq!(d.feed(&speech, true, &mut decode), Ok(None));
    assert_eq!(
        d.feed(&speech, true, &mut decode).unwrap().as_deref(),
        Some("")
    );
    assert_eq!(d.finish(unexpected).unwrap(), "");
}

#[test]
fn finish_includes_partial_frame_after_preview_and_propagates_failure() {
    let mut d = Dictation::default();
    d.feed(&vec![500; 2 * RATE + 1], true, |_| {
        Ok::<_, ()>("partial".into())
    })
    .unwrap();
    let result = d.finish(|s| {
        assert_eq!(s.len(), 2 * RATE + 1);
        Err("decoder failed")
    });
    assert_eq!(result, Err("decoder failed"));
}

#[test]
fn failed_boundary_does_not_leave_an_oversized_window_on_reuse() {
    let mut d = Dictation::default();
    let result = d.feed(&vec![500; MAX + RATE], false, |_| Err("decoder failed"));
    assert_eq!(result, Err("decoder failed"));
    d.feed(&vec![500; 3 * FRAME], false, unexpected).unwrap();
    let result = d.finish(|s| {
        assert_eq!(s.len(), 3 * FRAME);
        Ok::<_, ()>("Fresh".into())
    });
    assert_eq!(result.unwrap(), "Fresh");
}

#[test]
fn quiet_contrasting_speech_reaches_decoder_unchanged_after_silence() {
    let mut d = Dictation::default();
    d.feed(&vec![3; FRAME * 75], false, unexpected).unwrap();
    let pcm: Vec<i16> = (0..RATE)
        .map(|n| if n % 16 < 8 { 35 } else { -35 })
        .collect();
    for part in pcm.chunks(477) {
        d.feed(part, false, unexpected).unwrap();
    }
    let text = d.finish(|s| {
        assert_eq!(s, pcm);
        Ok::<_, ()>("quiet words".to_owned())
    });
    assert_eq!(text.unwrap(), "quiet words");
}

#[test]
fn adaptive_floor_rejects_steady_low_noise_and_digital_hiss() {
    for level in [0, 2, 12, 35, 110] {
        let mut d = Dictation::default();
        d.feed(&vec![level; RATE * 4], true, unexpected).unwrap();
        assert_eq!(d.finish(unexpected).unwrap(), "");
    }
    let mut d = Dictation::default();
    d.feed(&[0; FRAME], true, unexpected).unwrap();
    d.feed(&vec![12; RATE * 3], true, unexpected).unwrap();
    assert_eq!(d.finish(unexpected).unwrap(), "");
}
