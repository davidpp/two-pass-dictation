# Two-Pass Dictation for Android

`:two-pass-dictation` targets Android 12+ (API 31), **arm64-v8a**. It contains the Rust
transcript and PCM worker via JNI, plus Kotlin adapters for Android's on-device
recognizer and microphone. It includes no model, network client or storage
service. You can use just the transcript API without microphone permission.

## Choose your integration level

- [DictationSession](https://github.com/davidpp/two-pass-dictation/blob/v0.4.0/docs/session.md) connects a microphone to recognition, checks capture completeness and optionally keeps recoverable audio.
- `LiveSpeech` accepts frames from a host-owned capture pipeline. `Transcript` works with text alone.
- [ModelStore](https://github.com/davidpp/two-pass-dictation/blob/v0.4.0/docs/android-models.md) is a [separate optional download](https://github.com/davidpp/two-pass-dictation/releases/download/v0.4.0/two-pass-dictation-0.4.0-model-store.zip). It does not require the transcription AAR or a specific decoder.
- The [Nano adapter](https://github.com/davidpp/two-pass-dictation/blob/v0.4.0/docs/nano.md) is independently optional. Model downloads, runtime assets and application permissions remain explicit.

## Use the prebuilt AAR

[Download the Android ZIP](https://github.com/davidpp/two-pass-dictation/releases/download/v0.4.0/two-pass-dictation-0.4.0-android.zip) and
[verify the release](https://github.com/davidpp/two-pass-dictation/blob/v0.4.0/SECURITY.md#verify-a-release).
No Git checkout, Rust toolchain, NDK, speech runtime or model download
is needed. The AAR already contains the compiled arm64 Rust code.

Copy `two-pass-dictation-release.aar` into your app module's `libs/` directory.
Keep the notices with your distribution. In the module's `build.gradle.kts`:

```kotlin
android {
    defaultConfig {
        minSdk = 31
        ndk.abiFilters.add("arm64-v8a")
    }
}

dependencies {
    implementation(files("libs/two-pass-dictation-release.aar"))
}
```

Keep a higher minimum SDK if your app already has one. The ABI filter selects
the devices this release supports; it doesn't compile native code. Use Kotlin
2.2.10 or a compatible newer version. A local AAR has no dependency metadata:
your app supplies the Kotlin standard library.

Jump to [reconcile text](#reconcile-text) or try the [standalone Kotlin consumer](https://github.com/davidpp/two-pass-dictation/tree/v0.4.0/android/consumer).
It uses a synthetic decoder, no permissions and no other project module. In
the repository, copy the AAR to `consumer/libs/` and run
`./gradlew -p consumer assembleDebug` from `android/`. Launch the resulting
`consumer-debug.apk` on an arm64 device or emulator to check both JNI APIs
after R8 shrinking. It should display **Passed** and a sentence with emoji.

## Build and consume

From this directory, on macOS or x86-64 Linux with Java 17, Android SDK 36,
NDK 27.1.12297006, Rust 1.88+ and the `aarch64-linux-android` target installed:

```sh
./gradlew :two-pass-dictation:assembleRelease
```

Set `JAVA_HOME` and `ANDROID_HOME` for your installation. Gradle runs Cargo
automatically. The result is `two-pass-dictation/build/outputs/aar/two-pass-dictation-release.aar`,
including `libtwo_pass_dictation_jni.so` with 16 KiB segment alignment and scoped R8
consumer rules. No separate native library load is needed.

Within this source build use `implementation(project(":two-pass-dictation"))`.
The optional `:nano` module requires `-PwithNano=true`; it is not needed by
`:two-pass-dictation`.

## Reconcile text

Give each take a new `Transcript`. Submit both **cumulative** snapshots in
order, whenever either changes. Use a single ordered executor for updates if
the two engines run on different threads.

```kotlin
import io.github.davidpp.twopassdictation.Preview
import io.github.davidpp.twopassdictation.Transcript

val take = Transcript()
val fast = Preview.Words("🚀 café open on moon")
val first = take.update(fast, "", finished = false)
val next = take.update(fast, "🚀 café opens", finished = false)
check(next.text == "🚀 café opens on moon")
check(next.text.substring(next.corrected.single()) == "opens")
val last = take.update(fast, "🚀 café opens.", finished = true)
check(last.text == "🚀 café opens.")
```

Replace the whole display each time. Corrections are best-effort Kotlin
`IntRange` values in the **new** text, measured in UTF-16 code units. For an
API taking an exclusive end, use `range.last + 1`. No native handle needs
closing. The first finished update freezes the revision, including highlights
and issue. The trimmed refinement wins even if shorter or intentionally empty.
If refinement fails or is disabled, only use a trusted `Heard.Final` as the
final refinement. Without either result, keep partial text marked incomplete
and end the session without a finished update.

If a preview is absent or untrustworthy, pass
`Preview.Unavailable(PreviewIssue.Unavailable)` or a more specific reason.
Missing/unsupported languages and language mismatch can be reported as
`MissingLanguage`, `UnsupportedLanguage` and `LanguageMismatch`.
`NoAlignment` means the two texts don't match well enough to splice, not
that languages differ. A fallback shows only the refinement. Supply
`Preview.Words` again to retry alignment before finalization.

## Run a live session

Use `LiveSpeech` to keep the preview, decoder and completion policy together.
It does not open the microphone or save, transmit or submit anything. Each
take is independent. The preview and decoder are both optional. The supplied
`phoneSpeech` adapter needs Android 13+ for piped input; on Android 12 you
can still capture, use a decoder, or provide your own `Speech`.

```kotlin
import android.content.Context
import io.github.davidpp.twopassdictation.DecoderSession
import io.github.davidpp.twopassdictation.LiveSpeech
import io.github.davidpp.twopassdictation.LiveUpdate
import io.github.davidpp.twopassdictation.phoneSpeech

fun listen(
    context: Context,
    languageTag: String,
    decoder: DecoderSession?,
    render: (LiveUpdate) -> Unit,
): LiveSpeech = LiveSpeech(
    preview = { report -> phoneSpeech(context, languageTag, report) },
    decoder = decoder,
).also { it.start(render) }
```

1. Start on main. Implement `DecoderSession { consume -> … }` by opening
   your model, calling `consume { samples -> … }` once with a synchronous
   decoder and closing the model in a `finally` block. This runs on the
   library's serial inference worker; it never holds the microphone.
2. On a separate capture worker pass `live::write` as the `heard` callback
   to `mic.record` or `mic.recordTo` (see below). It copies the valid samples.
   A stalled recognizer does not stop capture. Only the host stops the mic.
3. After successful capture call `live.finish()` on main. On cancellation or
   failed capture close the mic and call `live.close()` on main instead.
   Cancellation discards queued work, not a decode already in progress.
4. Replace the display with each `update.revision` on main. The outcome is
   `Pending` until a terminal `Refined`, `Preview` or `Failed`. A successful
   refinement wins even if blank. Only an issue-free preview final after
   capture can substitute for a missing, failed or timed-out decoder.
   A terminal failure is **not** a successful empty transcript. The finish
   deadline defaults to 15 seconds and never limits speaking time.
   `available` tells you if a complete result is still possible;
   `refinementFailed` distinguishes a missing or broken decoder from a
   deliberately disabled second pass.

For a model-free example with synthetic frames, see the [standalone consumer](https://github.com/davidpp/two-pass-dictation/tree/v0.4.0/android/consumer).
Use the lower-level APIs below for independent passes, replay or custom
worker scheduling.

## Language handling

For custom engines, `LanguageSignals(requested, preview, refinement)` accepts
three optional BCP 47 tags. Use only confident spoken-language detections for
the last two. Refinement wins, then preview, then an explicit request.
`signals.support { tag -> ... }` queries one engine; call it separately for the
other. Return `LanguageSupport.Available`, `NotInstalled`, `Unsupported` or
`Unknown`. With no tag the lookup is skipped. `canTry` includes unknown;
`previewIssue` maps a negative answer to a specific fallback. See the
[decision table](../README.md#what-if-only-one-recognizer-handles-the-spoken-language).

For a phone preview **with a second pass**, use `adaptivePhoneSpeech` in
place of `phoneSpeech`. Omit the requested language to use the device's
preferred installed locale. Android 14+ may supply confident detections;
the optional `onDetectedLanguage` callback exposes those tags on main.
A backend can supply detections even on Android 13. For example, given a
synchronous `decodeWindow: (ShortArray) -> DecodedWindow` and main-thread
handlers for the same take:

```kotlin
val main = Handler(Looper.getMainLooper())
val local = adaptivePhoneSpeech(context, onLanguageIssue = ::onIssue)
local?.start(::onHeard)
val pass = Pass.withLanguage(
    decode = decodeWindow,
    detection = { tag -> main.post { local?.refinementLanguage(tag) } },
    revision = { text, final -> main.post { onRevision(text, final) } },
)
```

Return `DecodedWindow(text, detectedLanguage)` from each **window**.
A null tag withdraws the previous backend detection. Detections arrive on
the worker even when text is unchanged. Revisions remain cumulative. Keep
callbacks ordered and ignore cancelled takes, as in [the example](app/src/main/kotlin/io/github/davidpp/twopassdictation/app/Take.kt).
Text-only decoders can keep using `Pass(decode, revision)`.

- A confident Android mismatch is advisory: hide the tail on `Mismatch`
  and allow it again on `Recovered`. A backend tag alone doesn't establish
  that the phone lacks support.
- The adaptive adapter asks the on-device service about the detected language,
  accepting regional variants. A missing pack or explicit unsupported result
  reports `NotInstalled` or `Unsupported`, then `Heard.Failed`. Drop the
  previous preview immediately. Only this preview closes, for the rest of
  the take; keep feeding the other pass. If it also fails, do not finalize.
- Empty inventories, inconclusive checks and stale answers do not disable
  the recognizer. No language pack is downloaded and no service is switched.
  If neither engine reports a tag, an automatic language change may go unnoticed.
  Keep `phoneSpeech` for preview-only use or advisory-only recovery.

## Capture and decode

- Declare `android.permission.RECORD_AUDIO` in the app manifest and request it
  at runtime before capture. Keep capture user-initiated and in the foreground.
- On the main thread, `phoneSpeech(context, language)` returns a one-take
  `Speech?`. Null means Android <13 or no on-device service. Call `start` once and handle
  cumulative `Heard.Partial`, `Heard.Final` and `Heard.Failed` on main.
  Preview finality does not finalize the refined take. The optional language
  callback can report mismatch and recovery on API 34+. No remote recognizer
  fallback is selected. Device services vary in language support and whether
  they honor piped audio. A service that ends before `finish()`, ends a
  segmented session with an unsettled partial, or does not respond within
  15 seconds after `finish()` fails the preview without stopping capture.
- Create one `Pass(decode, revision)` for a synchronous decoder. Call
  `pass.run()` once on a dedicated inference worker. The decoder receives
  the whole current window of 16 kHz mono PCM16 (up to 18 seconds), and
  returns text for that window. The revision callback receives cumulative
  refined text and a final flag on that same worker. Catch decoder, callback
  and queue-overflow failures around `run()`, not in the microphone loop.
- On a **different** worker, use `PhoneMic(context).record(ready, level, heard)`.
  Pass each reused frame and valid sample count to `speech?.write(frame, count)`
  and `pass.feed(frame, count)` inside `heard`. Both copy without waiting for
  recognition. Keep callbacks short. If a frame or level observer throws
  an exception (other than interruption), it is detached; handle observer errors
  yourself to report them or keep other listeners in that callback active.
  Storage or startup failures abort capture.
  Keep the mic instance to call `stop()` from the UI. Close the returned
  `AudioClip` after use; `writeTo` exports raw little-endian PCM16.
- After successful capture, call `speech?.finish()` on main and `pass.finish()`
  to drain. Wait for the inference worker before releasing its decoder.
  On cancellation or capture failure, close the mic, preview (on main) and
  pass. Closing the pass wakes the worker and any blocked replay producer;
  it can't interrupt an already running decoder or callback. Ignore stale
  callbacks from a cancelled take. Never treat a partial as a successful final.

Disk storage is optional. Use a dedicated app-private directory such as
`File(context.noBackupFilesDir, "takes")` for `Recordings`. Wrap the writer
from `begin("en")` in `use` and pass it to `mic.recordTo(writer, level, heard)`.
This saves raw **unencrypted** PCM, including unfinished takes. The app owns
consent, retention and deletion (also on cancel). After `stop()`, wait for capture and writer close before listing or deleting.
Between takes, `saved()`
lists recordings with `replay`, `writeWav` and `delete`. To decode one, run a
new pass and call `pass.replay(recording)` on a separate producer worker instead
of `feed` and `finish`. Replay waits for queue space and finishes automatically.

## Checks

```sh
./gradlew ktlintCheck :two-pass-dictation:assembleRelease :two-pass-dictation:testDebugUnitTest :two-pass-dictation:lintDebug
cargo fmt --manifest-path native/Cargo.toml --check
cargo clippy --manifest-path native/Cargo.toml --locked --all-targets -- -D warnings
```

Use `./gradlew ktlintFormat` for formatting. Tests exercise actual host JNI,
recording files and Android contracts via Robolectric, not device microphone
quality or service availability. Verify those on target hardware.

The unmodified Gradle 9.9.4 wrapper is Apache-2.0 (script headers and
`META-INF/LICENSE` in the wrapper JAR). Verify its JAR against the
[official checksum](https://services.gradle.org/distributions/gradle-9.9.4-wrapper.jar.sha256).
The distribution checksum is pinned in `gradle/wrapper/gradle-wrapper.properties`.
