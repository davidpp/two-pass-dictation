# Optional second pass on Android

Start with [the Android prerequisites](../android/README.md). From `android/`,
`./gradlew :app:assembleDebug` builds the arm64 example **without** a model or
sherpa. No account needed. Allow microphone access, then tap **Record**.
The meter and private recording still work if Android's on-device preview
or language pack is unavailable. Tap **Finish**, then a recording to play,
export WAV or delete it. The document provider you choose can be cloud-backed.

**Discard** removes the take. Leaving the foreground (including rotation)
stops capture and keeps the audio written so far. Relaunch to recover interrupted
takes. The app requests no network permission and keeps no transcript history.
The PCM in app-private, backup-excluded storage is not separately encrypted.
Deleting a recording does not delete exported copies.

## Add Nano

From `android/`:

```sh
nano/fetch-sherpa.sh
./gradlew -PwithNano=true :app:assembleDebug
```

This uses curl and shasum to fetch and verify a ~65 MiB AAR from the public
[upstream CI mirror](https://huggingface.co/csukuangfj2/sherpa-onnx-libs/tree/af98084b0149ca64077d6250e03d2a6427167f53/android/aar).
The [upstream run](https://github.com/k2-fsa/sherpa-onnx/actions/runs/51964494581)
contains Cohere v2 prompt support **not** in the same-numbered 2.0.4 release.
The script checks cached downloads too; Gradle does not download or authenticate
local AARs. `:nano` compiles against the AAR, and `:app` packages it separately
at runtime. Other hosts must do the same. See [the adapter](../android/nano/src/main/kotlin/io/github/davidpp/twopassdictation/nano/Nano.kt)
and [the example session](../android/app/src/main/kotlin/io/github/davidpp/twopassdictation/app/Take.kt). Keep each model's setup, decode
and release on a single worker. Supply your own synchronous decoder to
`Pass` instead if you don't need Nano.

### Choose a model profile

`Nano(dir)` looks for exactly one complete built-in profile. The first two
profiles share file names but have different encoder **and** decoder sizes.
Compact is a local conversion, not a separate Cohere release.

| `NanoProfile` | Total storage | How to obtain |
| --- | ---: | --- |
| `UPSTREAM_INT8` | 954,701,982 bytes | Extract the verified archive below |
| `COMPACT` (experimental) | 466,168,894 bytes | Run the optional conversion on those files |
| `EXTERNAL_DATA` | 504,840,385 bytes | Supply a compatible [five-file export](https://huggingface.co/ttakplayer/cohere-transcribe-2.0-nano-onnx-q4/tree/96b3317938536ff0cc29e54d9cafbd65f877f2eb) |

For `EXTERNAL_DATA`, keep `encoder.onnx`, `decoder.onnx`, `encoder.data`,
`decoder.data` and `tokens.txt` together. ONNX Runtime opens the data files
relative to the graphs; renaming just the data files breaks their references.
The provisioning script below covers only the three-file profiles.

The [converter](../android/nano/tools/compact.py) quantizes the remaining
large FP32 weights (at least 1 MiB) to signed 8-bit values, using a separate
scale per output column, channel or embedding row. It inserts ONNX
`DequantizeLinear` nodes before the original operations. This saves 51% of
**storage**, not necessarily RAM or inference time. Quantization is lossy.
In a four-clip smoke comparison with the [upstream v2 reference](https://github.com/k2-fsa/sherpa-onnx/blob/372085d359e260744843084ba9f5849a62ff96cb/scripts/cohere_transcribe/v2/test_onnx.py)
(ONNX Runtime 1.32 CPU, explicit language, verbatim), both English clips and
one French clip matched exactly; the other French result differed. This
is not an accuracy benchmark. Compare on your own test set before choosing.

### Use a profile in your host

On the inference worker, pass a profile to require that specific layout.
Omit it to use auto-detection. `decode` takes mono PCM16 at 16 kHz and
defaults to English. Let failures reach the session's error handler.

```kotlin
import io.github.davidpp.twopassdictation.nano.Nano
import io.github.davidpp.twopassdictation.nano.NanoProfile
import java.io.File

fun transcribe(dir: File, samples: ShortArray): String =
    Nano(dir, NanoProfile.EXTERNAL_DATA).use { model ->
        model.decode(samples, language = "fr")
    }
```

For another compatible export, declare the exact lengths from its trusted
manifest. This example uses **synthetic** sizes. Omit both data entries for
graphs with embedded weights.

```kotlin
import io.github.davidpp.twopassdictation.nano.NanoFile
import io.github.davidpp.twopassdictation.nano.NanoProfile

val custom = NanoProfile(
    encoder = NanoFile("input.onnx", 11),
    decoder = NanoFile("output.onnx", 12),
    tokens = NanoFile("vocab.txt", 13),
    encoderData = NanoFile("input.data", 14),
    decoderData = NanoFile("output.data", 15),
)
```

`custom.matches(dir)` checks the files without initializing native code.
`NanoProfile.detect(dir, listOf(custom, NanoProfile.COMPACT))` returns
the unique match or `null`. Pass the selected profile to `Nano(dir, profile)`;
custom profiles are not registered globally. Constructors throw
`IllegalArgumentException` if the requested set is incomplete or automatic
selection is ambiguous. Extra files are ignored, not used to fill gaps.

Use distinct, plain file names and positive byte counts. The adapter checks
for readable regular files (not symlinks) and exact lengths, **not** hashes,
graph compatibility or same-size substitutions. Verify each revision before
use, keep it private and unchanged until `close()`, and use separate
directories for upgrades. No model manager is required.

After fetching the runtime, run `./gradlew -PwithNano=true :nano:testDebugUnitTest`
from `android/` to test profile selection and recognizer configuration with
synthetic files. These JVM tests don't load weights or exercise native ASR.

### Provision the debug app

Install `app/build/outputs/apk/debug/app-debug.apk` on an authorized Android 13+
arm64 device. The enhanced app **does not contain or fetch weights**.
In Bash, start in the repository root, then work in a new directory outside
the checkout. Connect just the target device or set `ANDROID_SERIAL`.

```bash
set -euo pipefail
tools="$PWD/android/nano/tools"
cd "$(mktemp -d)"
model=sherpa-onnx-cohere-transcribe-2.0-nano-int8
curl -fL --retry 2 -o "$model.tar.bz2" \
  "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$model.tar.bz2"
echo "9ebcb7a6e2717f685111d515e39e872bc54e9c2bd45c2b16a52e8b619b9cafb3  $model.tar.bz2" | shasum -a 256 -c -
tar -xjf "$model.tar.bz2"
profile=upstream
```

**Optional:** for the compact profile, run this in the same shell. [uv](https://docs.astral.sh/uv/)
can install Python 3.11 and the pinned conversion packages in isolation.
The tool verifies both input and output hashes. Tested on macOS arm64.
Do not install files if verification fails.

```bash
uv run --no-project --script "$tools/compact.py" "$model" compact
model=compact
profile=compact
```

For either profile, stop recording and close the app before provisioning:

```bash
cd "$model"
checks="$tools/$profile.sha256"
shasum -a 256 -c "$checks"
pkg=io.github.davidpp.twopassdictation.app
adb shell am force-stop "$pkg"
adb shell run-as "$pkg" mkdir -p no_backup/nano
while read -r digest file; do
  path="no_backup/nano/$file"
  adb shell -T run-as "$pkg" sh -c "'cat > $path.part'" < "$file"
  actual=$(adb shell -n -T run-as "$pkg" sha256sum "$path.part" | cut -d ' ' -f 1)
  test "$actual" = "$digest"
done < "$checks"
while read -r _ file; do
  path="no_backup/nano/$file"
  adb shell -n run-as "$pkg" mv "$path.part" "$path"
done < "$checks"
```

This copies only the three runtime files, not the upstream test audio.
`run-as` requires a debuggable build. Uninstall removes both weights and
private recordings.

Choose English, French or (in the Nano build) **Auto**. Auto passes
`"auto"` to Nano v2 and starts the phone preview in a preferred local
language. [Nano detects speech without returning a language label](https://huggingface.co/CohereLabs/cohere-transcribe-2.0-nano#usage).
Its adapter reports text only, not the prompt as a detection. An explicit
language can work better for short clips. On Android 14+, a confident
device detection can hide a mismatched preview; confirmed lack of local
support stops that preview for this take. Without device detections, Auto
cannot prevent every wrong-language preview. See [language handling](../android/README.md#language-handling).

The screen replaces cumulative text as the
preview and refinement change, underlining detected corrections. **Finish**
drains the second pass. If the model is missing, slow or fails, capture can
continue. Choose a recording → **Retry transcription** to run just Nano
from disk with the original language setting (including Auto), without the mic. **Cancel** leaves the
original intact. A running native decode may take time to return after cancel.
Low-memory devices can terminate the process; an incompatible model can also
crash native code. Test on your target hardware. Review results: noise,
pauses, model errors and window boundaries can change or omit words.

## Rebuild the dependency if the mirror disappears

Use a clean external directory, not this checkout. This is the arm64 subset
of [upstream's Android workflow](https://github.com/k2-fsa/sherpa-onnx/blob/372085d359e260744843084ba9f5849a62ff96cb/.github/workflows/android.yaml).
Review upstream scripts and dependencies before building. Use Linux, Git,
CMake, Make, wget, Java 21 for upstream Gradle, Android SDK 34 and the NDK.
Set `ANDROID_HOME` and `JAVA_HOME` first. Compare the pin with the upstream
run's head SHA independently before running any build scripts.

```bash
set -euo pipefail
pin=372085d359e260744843084ba9f5849a62ff96cb
git clone --no-checkout https://github.com/k2-fsa/sherpa-onnx.git
cd sherpa-onnx
git checkout --detach "$pin"
test "$(git rev-parse HEAD)" = "$pin"
export ANDROID_NDK="$ANDROID_HOME/ndk/27.1.12297006"
export SHERPA_ONNX_ENABLE_C_API=ON BUILD_SHARED_LIBS=ON
./new-release.sh
./build-android-arm64-v8a.sh
dest=android/SherpaOnnxAar/sherpa_onnx/src/main/jniLibs/arm64-v8a
mkdir -p "$dest"
cp build-android-arm64-v8a/install/lib/*.so "$dest/"
cd android/SherpaOnnxAar
./gradlew :sherpa_onnx:assembleRelease
shasum -a 256 sherpa_onnx/build/outputs/aar/sherpa_onnx-release.aar
```

Keep that checksum for your own build. Copy the resulting AAR to
`android/nano/libs/sherpa-onnx-2.0.4.aar` in this project (create `libs`
if needed), switch back to Java 17 and rerun the enhanced Gradle command
**without** the fetch script. This build uses upstream dependencies, including
prebuilt ONNX Runtime. It is not a bit-for-bit reproduction of the multi-ABI
CI artifact and won't pass its checksum.

## Third-party terms

The project's MIT license doesn't cover the [sherpa-onnx library](https://github.com/k2-fsa/sherpa-onnx/blob/372085d359e260744843084ba9f5849a62ff96cb/LICENSE)
(Apache-2.0), [ONNX Runtime](https://github.com/microsoft/onnxruntime/blob/main/LICENSE)
(MIT) or [Cohere Transcribe 2 Nano](https://huggingface.co/CohereLabs/cohere-transcribe-2.0-nano)
(model card: [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0)).
Review the [converted models](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models),
dependency licenses and [third-party notices](https://github.com/microsoft/onnxruntime/blob/main/ThirdPartyNotices.txt)
before use or redistribution. Preserve required licenses, attribution and notices.
