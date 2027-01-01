# Security and privacy

## Reporting a vulnerability

Use [GitHub private vulnerability reporting](https://github.com/davidpp/two-pass-dictation/security/advisories/new) for vulnerabilities, unintended audio retention or disclosure. Please do not post sensitive data in public issues.

Include the affected version or commit, platform, impact and a minimal reproduction using synthetic text or generated samples. Do not attach personal recordings, private transcripts, credentials, device identifiers or unredacted logs.

During the initial 0.x series, fixes target the latest release and main. No older release line is independently maintained.

## Trust boundaries

- The Rust core accepts text, PCM and a caller-supplied decoder. It does not access the microphone, filesystem or network. The host decides which recognizers receive audio.
- The offline playground embeds its WebAssembly module. It does not request microphone access, persist input or send text for processing. Opening the hosted page still makes a normal request to GitHub Pages.
- Android microphone access is opt-in and requires runtime permission. `LiveSpeech` only forwards frames to the adapters you supply. The supplied preview adapter requests on-device recognition; availability and behavior depend on the installed service.
- The adaptive preview may send a detected language tag to the on-device recognition service to check support. It does not send the second pass's transcript, download packs or select a network recognizer. Treat language metadata as private. The sample stores the requested language setting, not detected tags, with saved takes.
- Android saved takes are raw PCM in a directory selected by the host. Use app-private, backup-excluded storage and define consent, retention and deletion explicitly. Files are not separately encrypted. Interrupted takes may remain. Deleting a take cannot revoke copies exported to document providers.
- Do not interpret a recognition failure as permission to upload audio. Keep decoder failure, cancellation and a successful empty result distinct.
- Model files and native libraries are executable-runtime inputs. Obtain them from trusted sources and verify the exact version and checksum before loading. A native crash can terminate the host. Never load arbitrary models from untrusted user input.
- Treat transcript text as untrusted content. Escape it when rendering, and enforce authorization in the application that acts on it.

## Verify a release

Download the release assets into an empty directory. The GitHub CLI can verify provenance independently of the checksum file:

```sh
repo=davidpp/two-pass-dictation
gh release download v0.4.0 --repo "$repo"
gh attestation verify SHA256SUMS --repo "$repo" --signer-workflow "$repo/.github/workflows/release.yml"
shasum -a 256 -c SHA256SUMS
for file in *.crate *.zip; do
  gh attestation verify "$file" --repo "$repo" --signer-workflow "$repo/.github/workflows/release.yml"
done
```

Inspect the reported workflow, source repository and version tag. Checksums alone detect corruption, not a malicious replacement of both assets and checksums. GitHub-generated source archives are separate from the packaged release assets.

For a source checkout, run `scripts/verify-wrapper.sh` before invoking Gradle. The optional Nano adapter has its own [dependency and model verification instructions](docs/nano.md).
