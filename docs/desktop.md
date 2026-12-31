# Desktop: bring a decoder executable

Run the [Rust host](../examples/desktop.rs) from the repository root on Linux,
macOS or Windows with Rust 1.88 or newer. Try the offline check first:

```sh
cargo run --example desktop -- --demo
```

Expected stdout: `288000 samples 16000 samples`. The host generates 19 seconds of
synthetic PCM and launches itself twice to check the bytes and count samples:
one 18-second window and one second at EOF. This checks the subprocess protocol,
not speech recognition. It needs no microphone, network, model or other tools.

## Connect a recognizer

Replace `my-decoder` and its arguments with your executable and options:

```sh
cargo run --release --example desktop -- my-decoder --model "models/my model" < audio.s16le
```

- **Host input:** headerless 16 kHz mono signed 16-bit little-endian PCM on
  stdin (32,000 bytes/s). An odd trailing byte is an error.
- **Decoder input:** the same format, one complete window per process. Read
  binary stdin to EOF. With previews off, `Dictation` skips silence and calls
  the decoder once per eligible window. No timestamps or lengths are prepended.
- **Decoder output:** only the final UTF-8 text for that window on stdout
  (at most 64 KiB). Exit zero for success, nonzero for failure. The host
  discards decoder stderr, reports failures and prints no partial transcript.
  At input EOF it prints one whitespace-normalized transcript.
- **Arguments:** the host uses `Command` with OS-native arguments, not a
  shell or a command template. Quote paths for your calling shell. Use a
  native executable on Windows, not a batch file. If your model expects WAV
  files or emits JSON, adapt the decoder boundary rather than the core.

Use a trusted decoder that terminates after EOF and doesn't leave descendants
holding the pipes open. This synchronous example has no timeout or process-tree
supervisor. It doesn't log or save PCM, but **your decoder controls whether
audio stays private and offline**. Check its storage, logging and network
behavior before supplying sensitive input. Stdout contains your transcript.

## Convert a file or capture a short take

Use a private working directory with no existing `take.s16le`. With FFmpeg,
check conversion **before** starting transcription: a failed conversion can
still produce a valid-looking prefix of PCM. The example cannot distinguish
that from an intentional end of input. These commands work in a POSIX shell
or Windows `cmd.exe`.

```sh
ffmpeg -nostdin -v error -xerror -n -i recording.wav -ac 1 -ar 16000 -f s16le take.s16le && cargo run --release --example desktop -- my-decoder < take.s16le
```

For a microphone, record first so a slow decoder can't stall capture. Pick
one command, substituting the correct device for your machine:

```sh
# Linux (PulseAudio)
ffmpeg -f pulse -i default -t 10 -ac 1 -ar 16000 -f s16le take.s16le
# macOS (AVFoundation, audio device 0)
ffmpeg -f avfoundation -i ":0" -t 10 -ac 1 -ar 16000 -f s16le take.s16le
# Windows (DirectShow)
ffmpeg -f dshow -i audio="Microphone" -t 10 -ac 1 -ar 16000 -f s16le take.s16le
```

After FFmpeg succeeds, run the decoder command above with `< take.s16le`.
This leaves a raw recording on disk; remove it when no longer needed.

To merge a fast preview with refined snapshots in a UI, see
[the transcript example](../examples/dictation.rs) (`cargo run --example dictation`).
