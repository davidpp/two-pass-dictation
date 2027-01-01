# Verified model storage (optional Rust crate)

[`two-pass-dictation-models`](../models/Cargo.toml) is a separate, unpublished crate for hosts with a local filesystem. It needs Rust 1.89+ for standard-library file locks and uses [RustCrypto SHA-2](https://docs.rs/sha2/) for verification. The Rust dictation core has no dependency on it. It does not select a model, fetch URLs, unpack archives, load a recognizer or handle audio.

For Android, use the [optional model-store AAR](android-models.md). In a Rust project, pin the same release as the core:

```toml
[dependencies]
two-pass-dictation-models = { git = "https://github.com/davidpp/two-pass-dictation.git", tag = "v0.3.0" }
```

## Install from host-provided streams

Run blocking operations on a worker, not in a capture callback or on a UI thread. This synthetic example installs three bytes; no network or actual weights are needed.

```rust
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use two_pass_dictation_models::{Error, Manifest, Model, ModelFile, Status};

fn example(private_root: &Path, stop: &AtomicBool) -> Result<(), Error> {
    let model = Model::new(private_root, Manifest {
        revision: "demo-v1",
        files: &[ModelFile {
            name: "demo.dat",
            size: 3,
            sha256: "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        }],
    })?;

    model.install(
        |name| {
            assert_eq!(name, "demo.dat");
            Ok(&b"abc"[..]) // Replace with a blocking io::Read for this filename.
        },
        |bytes| println!("{bytes} / {}", model.total_bytes()),
        || stop.load(Ordering::Relaxed),
    )?;

    model.set_enabled(true)?;
    assert_eq!(model.status()?, Status::Enabled);
    let lease = model.acquire()?;
    let data = std::fs::read(lease.path().join("demo.dat"))?;
    assert_eq!(data, b"abc");
    model.set_enabled(false)?; // No new leases; this one remains valid.
    assert!(matches!(model.remove(), Err(Error::Busy)));
    drop(lease); // Only after the decoder and all its workers have stopped.
    model.remove()?;
    Ok(())
}
```

Pin a **trusted** manifest independently of the transfer. Use a new, unique revision for any change, including case-only name changes on case-insensitive filesystems. Use single-component ASCII names with letters, digits, `-`, `_` and internal dots. Hidden names, Windows device names and duplicate filenames (including case variants) are rejected. A digest detects changed bytes; it does not establish who published them or make a runtime safe.

The host maps names to readers and owns origin policy, authentication, consent, timeouts, redirects, retries, data costs and licensing. Do not log credentials or private paths from underlying errors. A cancelled operation cannot interrupt a blocked reader by itself. Bound connection and read stalls or arrange for transport cancellation. The installer checks cancellation between chunks and before publication, verifies exact lengths through EOF and checks SHA-256. Progress is cumulative bytes written across files, **not** a success signal: cancellation, verification or storage may still fail. Only `Ok(())` means installation succeeded.

## Reuse, adoption and lifetime

- `status()` checks markers, file types and lengths without hashing. It is a snapshot for UI, not permission to load. `install()` verifies an existing complete revision and skips transport on a match. `set_enabled(false)` and `set_enabled(true)` persist the preference without downloading or deleting anything. Installation preserves a disabled preference.
- `acquire()` checks enabled state, takes a shared lease and rehashes every declared file. A same-length change can pass `status()` but fail here. A failed digest marks the installation incomplete. Retry `install()` to repair a managed revision. Keep the lease with the decoder, not just the loader. To transfer it across a host boundary, copy the path and retain the locked file returned by `lease.into_file()` until the last use; do not reopen the file as a substitute.
- For manually provisioned files, place regular files at `model.path().join(name)` in a **dedicated** directory, stop external writers, then call `model.adopt()?`. It verifies the files before registering the revision in place. A directory without a `.lock` is not automatically overwritten or removed. Adoption gives the store ownership of the **entire** directory; removal or repair also deletes unlisted files. Only use declared files as decoder inputs.
- Use a private, absolute store root under trusted, stable ancestors. The layout is `root/revision/{files..., .lock}` plus optional `.disabled` and `.damaged` markers. The root reserves `.writer` and `.partial`. Staging stays on the same filesystem; only a complete verified directory is renamed into place. An interrupted transfer can leave staging data for the next install or removal to clean up. Atomic publication does not guarantee power-loss durability.
- Writers serialize per root. Removal and repair require an exclusive revision lock. Competing operations fail with `Error::Busy` rather than waiting. These locks coordinate cooperating threads and processes on filesystems supporting the standard file-lock APIs; locking failures are errors, not a fallback to unprotected deletion. Do not use a shared writable or untrusted tree, replace markers or change directories behind a live store. Path checks do not defend against hostile concurrent filesystem changes.

## Focused checks

```sh
cd models
cargo fmt --check
cargo test --locked
cargo clippy --locked --all-targets -- -D warnings
RUSTDOCFLAGS="-D warnings" cargo doc --locked --no-deps
```

The tests use synthetic readers and temporary directories, including a second process for locking. They do not exercise network transport, device storage or recognition hardware.
