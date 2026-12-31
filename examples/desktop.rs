//! cargo run --example desktop -- --demo
//! cargo run --example desktop -- DECODER [ARG ...] < audio.s16le

use std::env;
use std::io::{self, Read, Write};
use std::process::{Command, Stdio};
use std::thread;
use two_pass_dictation::{Dictation, RATE};

fn decode(command: &mut Command, window: &[i16]) -> io::Result<String> {
    let pcm: Vec<_> = window.iter().flat_map(|s| s.to_le_bytes()).collect();
    let mut child = command
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;

    // Drain stdout while sending PCM: either pipe can fill first. Dropping
    // stdin after write_all signals EOF even if the decoder waits for it.
    let mut input = child.stdin.take().unwrap();
    let writer = thread::spawn(move || input.write_all(&pcm));
    const LIMIT: u64 = 64 * 1024;
    let mut text = Vec::new();
    let read = child
        .stdout
        .take()
        .unwrap()
        .take(LIMIT + 1)
        .read_to_end(&mut text);
    if read.is_err() || text.len() as u64 > LIMIT {
        let _ = child.kill();
    }
    let status = child.wait()?;
    let sent = writer.join().unwrap();
    read?;
    if text.len() as u64 > LIMIT {
        return Err(io::Error::other("decoder stdout exceeded 64 KiB"));
    }
    // Prefer the exit status to a broken pipe if the decoder exited early.
    if !status.success() {
        return Err(io::Error::other(format!("decoder failed: {status}")));
    }
    sent?;
    String::from_utf8(text).map_err(|_| io::Error::other("decoder stdout is not UTF-8"))
}

fn transcribe(mut audio: impl Read, mut command: Command) -> io::Result<String> {
    let mut take = Dictation::default();
    let mut hear = |window: &[i16]| decode(&mut command, window);
    let mut bytes = Vec::new();
    loop {
        // Fill an even-sized block across short reads, including split samples.
        bytes.clear();
        if audio.by_ref().take(8192).read_to_end(&mut bytes)? == 0 {
            return take.finish(hear);
        }
        let (pairs, tail) = bytes.as_chunks::<2>();
        if !tail.is_empty() {
            return Err(io::Error::other("incomplete s16le sample at EOF"));
        }
        let samples: Vec<_> = pairs.iter().copied().map(i16::from_le_bytes).collect();
        take.feed(&samples, false, &mut hear)?;
    }
}

fn main() -> io::Result<()> {
    let mut args = env::args_os().skip(1);
    let program = args.next().ok_or_else(|| {
        io::Error::other("usage: desktop --demo | desktop DECODER [ARG ...] < audio.s16le")
    })?;

    if program == "--demo" {
        // One hard cut and a final partial window. No microphone or model.
        let pcm = (-500_i16).to_le_bytes().repeat(19 * RATE);
        let mut command = Command::new(env::current_exe()?);
        command.arg("--count-samples");
        let text = transcribe(pcm.as_slice(), command)?;
        if text != "288000 samples 16000 samples" {
            return Err(io::Error::other("unexpected demo transcript"));
        }
        println!("{text}");
    } else if program == "--count-samples" {
        let mut pcm = Vec::new();
        io::stdin()
            .take((19 * RATE * 2) as u64)
            .read_to_end(&mut pcm)?;
        if !pcm.chunks(2).all(|pair| pair == [0x0c, 0xfe]) {
            return Err(io::Error::other("expected synthetic samples"));
        }
        println!("{} samples", pcm.len() / 2);
    } else {
        let mut command = Command::new(program);
        command.args(args);
        println!("{}", transcribe(io::stdin().lock(), command)?);
    }
    Ok(())
}
