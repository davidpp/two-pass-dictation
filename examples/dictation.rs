//! Run with `cargo run --example dictation`. No microphone or model needed.
//! Constant sample levels exercise scheduling, not speech recognition.

use two_pass_dictation::{Dictation, Preview, PreviewIssue, RATE, Transcript};

fn show(label: &str, take: &Transcript) {
    let mut display = take.text.clone();
    // Work backwards so inserting brackets doesn't shift earlier byte offsets.
    for word in take.corrected.iter().rev() {
        display.insert(word.end, ']');
        display.insert(word.start, '[');
    }
    println!("{label:>14} | {display}");
}

fn main() {
    let mut take = Transcript::default();
    let mut worker = Dictation::default();
    let fast = Preview::Words("Meet at the calf near the park");
    take.update(fast, "", false);
    show("fast preview", &take);

    let speech = vec![500; 2 * RATE];
    let refined = worker
        .feed(&speech, true, |_| Ok::<_, ()>("Meet at the café".into()))
        .unwrap()
        .unwrap();
    take.update(fast, &refined, false);
    show("correction", &take);

    // A long pause settles the first window. No new voiced frames means
    // the worker reuses the last decode, even with previews switched off.
    let pause = vec![0; RATE * 3 / 2];
    worker
        .feed(&pause, false, |_| Err("unexpected decode"))
        .unwrap();
    take.update(
        Preview::Unavailable(PreviewIssue::Unavailable),
        &refined,
        false,
    );
    show("no preview", &take);

    let fast = Preview::Words("Meet at the café near the park at noon");
    take.update(fast, &refined, false);
    show("recovered", &take);

    worker
        .feed(&speech, false, |_| Err("unexpected decode"))
        .unwrap();
    let final_text = worker
        .finish(|_| Ok::<_, ()>("near the park at noon.".into()))
        .unwrap();
    take.update(fast, &final_text, true);
    show("final", &take);
}
