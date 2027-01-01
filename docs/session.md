# Android dictation sessions

Use `DictationSession` when the library should connect a microphone to one or more recognizers. Use `LiveSpeech` directly if your application already owns the audio stream. Both APIs are part of the standard Android AAR. Neither requires Nano, a model download or a model store.

## One foreground take

Request microphone permission in the host first. Create a fresh session for every take. Call `start`, `finish` and `close` on the main thread. The session runs capture on a worker and reports updates on main.

```kotlin
import io.github.davidpp.twopassdictation.*

val session = DictationSession(
    mic = PhoneMic(context),
    speech = LiveSpeech(
        preview = { phoneSpeech(context) },
        decoder = optionalDecoder, // DecoderSession?; null is fine
    ),
)

session.start(
    ready = { showListening() },
    level = { peak -> updateMeter(peak) },
    update = { event ->
        // Replace the display rather than appending a delta.
        showText(event.revision.text, event.revision.corrected)
    },
    done = { result ->
        // The host now owns result.clip. Close it when no longer needed.
        val final = result.revision
        if (final != null) {
            showText(final.text, final.corrected)
            acceptFinal(final.text, result.clip)
        } else {
            offerRecovery(result.clip, result.recording, result.error)
        }
    },
)

// When the user finishes speaking:
session.finish()

// To cancel instead, e.g. on an explicit discard:
// session.close()
```

The UI callbacks, optional decoder and decisions about delivery in this example belong to the host. `finish()` requests an orderly stop and returns immediately. It is safe to call it more than once. The listener receives pending updates followed by one terminal result unless cancelled. A preview ending early cannot stop the microphone.

## What is safe to send?

| Result | Meaning |
| --- | --- |
| `Preview` | A complete, issue-free preview final was available. |
| `Refined` | The refinement completed successfully and takes precedence. |
| `Failed` | No trustworthy final is available. There is no sendable revision. |

A successful empty string is **not** the same as a failure. Never use the last pending revision as a substitute for a failed final. If the recognizers receive fewer PCM bytes than the microphone captured, the session rejects the transcript even if a recognizer produced plausible words. The complete clip can still be recovered. A microphone that returns before an orderly stop is treated as an interruption.

Completeness checks cover delivery of PCM to the transcription pipeline. They cannot prove that a recognizer understood every word or that a third-party implementation honored its own audio contract.

## Keep audio independently of recognition

For opt-in recovery, supply a private, backup-excluded directory and the language tag used for the recording:

```kotlin
val recordings = Recordings(context.noBackupFilesDir.resolve("dictation"))
val session = DictationSession(
    mic = PhoneMic(context),
    speech = LiveSpeech(preview = { phoneSpeech(context) }),
    recordings = recordings,
    language = "fr",
)
```

Each frame is appended to the recording before being offered to the recognizers. The ordinary microphone still returns its in-memory clip; persistence is an additional recovery copy, not a way to bypass microphone memory or duration limits. For a disk-only capture pipeline use the lower-level `PhoneMic.recordTo` API.

- `result.clip` is a transferable PCM16LE clip. Close it after retry, export, delivery or discard. Do not perform blocking exports on main.
- `result.recording` is the saved recording when one exists. A capture failure may leave a partial recording even when no clip was returned.
- `recordings.saved()` lists recoverable recordings between takes, including after restart. Use `replay`, `writeWav` or `delete` according to the host's policy.
- `close()` cancels callbacks and disposes undelivered in-memory audio. It does not erase persisted recordings. An application offering **Discard** must implement its own deletion policy after capture has stopped.
- Persistence is off by default. Storage failures, abrupt process termination and full disks can still cause loss. No audio is transmitted, automatically retried or retained indefinitely by a library policy.

Use a fresh microphone and recognizers for the next take. If supplying a custom executor, run capture off main and serialize access to hardware. Custom microphones must report all captured PCM through `heard`, preserve frame order, and report the actual raw byte count in `AudioClip.size`.
