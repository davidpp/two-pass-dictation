# Android model store

For Android 12+ arm64. This is a **separate optional AAR**. It uses the same Rust installer as the desktop API. No permissions, HTTP client, decoder, speech engine or model files are included. Add only `implementation(files("libs/model-store-release.aar"))` to use it. Preserve the notices when redistributing.

Use a **dedicated private root**. The store manages revision directories and internal staging and lock files there. Do not share this directory with recordings or unrelated data. Pin the size and SHA-256 of every file in trusted app configuration, not in untrusted download responses. Use a new revision when content changes.

```kotlin
import io.github.davidpp.twopassdictation.models.ModelFile
import io.github.davidpp.twopassdictation.models.ModelStore

// Synthetic three-byte fixture. Run on a worker.
val store = ModelStore(
    context.noBackupFilesDir.resolve("speech-models"),
    "v1",
    listOf(ModelFile("example.dat", 3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")),
)
store.install(progress = { bytes -> println(bytes) }, cancelled = { false }) { name ->
    check(name == "example.dat")
    "abc".byteInputStream()
}
store.useModel { directory ->
    // Open, use and close the decoder inside this callback.
    check(directory.resolve("example.dat").readText() == "abc")
}
store.setEnabled(false)
store.setEnabled(true)
store.remove()
```

Replace the fixture with your own streams. The store reads and closes each stream, including on failure. Limit blocking reads and disconnect the transport on cancellation; the cancellation predicate is checked between reads. Progress is cumulative bytes, **not** an installation receipt. Only normal return means success. Host callback exceptions propagate. Store failures including busy leases and cancellation throw `IOException`.

`status()` checks metadata only (Missing, Incomplete, Disabled, Enabled). `adopt()` verifies an existing complete directory in place and gives the store control over that directory, including any extra files. `useModel` rehashes files on every acquisition and holds a shared lease until the synchronous callback returns. Do not return an open engine or start asynchronous inference that outlives the callback. Disabling prevents new leases; removal while leased fails rather than interrupting inference. All writers must cooperate.

Build from source: from `android/`, run `./gradlew -PwithModelStore=true :model-store:testDebugUnitTest :model-store:assembleRelease`. The default transcription AAR does not depend on this module.
