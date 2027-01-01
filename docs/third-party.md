# Third-party materials

The project code is [MIT licensed](../LICENSE). This does not relicense third-party software, weights, training or evaluation data.

## Included and linked software

- The Rust core has no Cargo dependencies. The WebAssembly module and Android native library link Rust standard library code. Their release archives include the Rust toolchain version, library copyright information and license texts in `notices/`.
- The Android JNI bridge uses [jni-rs](https://github.com/jni-rs/jni-rs) and the dependencies pinned in [its lockfile](../android/native/Cargo.lock). The Android release ZIP includes `notices/JNI.txt`, generated from these dependencies. Preserve the notices when distributing the AAR. Kotlin, Android and the host app's own dependencies remain the host's responsibility.
- The separate Android model-store ZIP includes its own JNI notices, generated from the [model binding lockfile](../android/model-native/Cargo.lock), including SHA-256 via RustCrypto. The Rust model store is optional and independent of the core.
- [Gradle](https://github.com/gradle/gradle) wrapper 9.9.4 is included for building Android, under [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0). The launcher scripts retain their headers; the wrapper JAR includes `META-INF/LICENSE`. [Check the wrapper](../scripts/verify-wrapper.sh) against [Gradle's checksums](https://gradle.org/release-checksums/) before use.
- Bun, Fallow, Playwright and the other developer tools are used to build or verify the project, not required by consumers of the Rust crate. See [bun.lock](../bun.lock) and [mise.toml](../mise.toml).

## Not bundled

The optional [Nano instructions](nano.md) refer to sherpa-onnx (Apache-2.0), ONNX Runtime (MIT with third-party notices) and Cohere Transcribe 2 Nano (model card: Apache-2.0). Neither those artifacts nor any transformed weights are shipped in the repository or library releases. The converter uses ONNX, NumPy and their dependencies locally. If you redistribute a runtime or weights, review all upstream terms, preserve applicable license and notice files and mark modifications, including any quantization.

The upstream model archive includes [FLEURS](https://huggingface.co/datasets/google/fleurs) speech examples ([CC BY 4.0](https://creativecommons.org/licenses/by/4.0/); see the [sample metadata](https://huggingface.co/CohereLabs/cohere-transcribe-2.0-nano/blob/main/tests/samples.json)). They are not part of this project. The Android provisioning instructions copy only the tokenizer and model pair. If you distribute those examples independently, credit the dataset, link its license and identify changes.

The playground uses fictional text. Examples and automated tests use text or synthetic audio rather than personal voice recordings. References to prior art in the README describe related techniques, not a claim of endorsement or invention.
