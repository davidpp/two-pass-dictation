//! Optional, blocking model storage. The host pins a manifest, supplies byte streams
//! and keeps a verified [`Lease`] for the entire lifetime of the decoder.
//!
//! Use a private, dedicated directory on a filesystem with file locking. All users
//! must cooperate: the store does not protect against other writers bypassing it.
//! No network, runtime, model assets or dictation core are linked.
//!
//! ```
//! use two_pass_dictation_models::{Manifest, Model, ModelFile};
//!
//! # fn example(root: &std::path::Path) -> Result<(), two_pass_dictation_models::Error> {
//! let model = Model::new(root, Manifest {
//!     revision: "fixture-1",
//!     files: &[ModelFile {
//!         name: "example.dat",
//!         size: 3,
//!         sha256: "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
//!     }],
//! })?;
//! model.install(|_| Ok(&b"abc"[..]), |bytes| println!("{bytes}"), || false)?;
//! let lease = model.acquire()?;
//! assert_eq!(std::fs::read(lease.path().join("example.dat"))?, b"abc");
//! drop(lease);
//! model.remove()?;
//! # Ok(())
//! # }
//! # let root = std::env::temp_dir().join(format!("model-doc-{}", std::process::id()));
//! # std::fs::create_dir(&root).unwrap();
//! # example(&root).unwrap();
//! # std::fs::remove_dir_all(root).unwrap();
//! ```
#![forbid(unsafe_code)]
#![deny(missing_docs)]

use std::collections::HashSet;
use std::fs::File;
use std::path::{Path, PathBuf};
use std::{fmt, io};

mod store;
mod stream;

/// A flat file pinned by the host, not by the transport.
#[derive(Clone, Copy, Debug)]
pub struct ModelFile<'a> {
    /// One portable filename within the revision directory.
    pub name: &'a str,
    /// Exact expected length in bytes.
    pub size: u64,
    /// Expected SHA-256 as 64 hexadecimal digits.
    pub sha256: &'a str,
}

/// A trusted, immutable file set. Use a new revision whenever its contents change.
#[derive(Clone, Copy, Debug)]
pub struct Manifest<'a> {
    /// Portable directory name unique within the model root.
    pub revision: &'a str,
    /// Files to install, in transfer order.
    pub files: &'a [ModelFile<'a>],
}

/// A cheap snapshot, not a guarantee of integrity. Use [`Model::acquire`] before loading.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Status {
    /// No installation.
    #[default]
    Missing,
    /// Missing files, wrong sizes, no lock or a previous hash failure.
    Incomplete,
    /// Present, but unavailable to new leases.
    Disabled,
    /// Present and eligible for verification.
    Enabled,
}

/// A failed store operation.
#[derive(Debug)]
pub enum Error {
    /// Empty list, conflicting names, invalid digest or byte count overflow.
    InvalidManifest,
    /// Invalid path component, non-absolute root, link or unexpected file type.
    UnsafePath,
    /// Another writer or a conflicting lease holds the lock. Retry later.
    Busy,
    /// Disabled by the host.
    Disabled,
    /// No complete managed installation for this operation.
    NotInstalled,
    /// Bytes differ from the trusted size or digest.
    Verification,
    /// Local filesystem error, including unsupported locking.
    Io(io::Error),
    /// The host could not open or read a stream.
    Transport(io::Error),
    /// The host cancelled before publication.
    Cancelled,
}

impl From<io::Error> for Error {
    fn from(error: io::Error) -> Self {
        Self::Io(error)
    }
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(match self {
            Self::InvalidManifest => "invalid model manifest",
            Self::UnsafePath => "unsafe model path",
            Self::Busy => "model store busy",
            Self::Disabled => "model disabled",
            Self::NotInstalled => "model not installed",
            Self::Verification => "model verification failed",
            Self::Io(_) => "model storage error",
            Self::Transport(_) => "model transport error",
            Self::Cancelled => "model installation cancelled",
        })
    }
}

impl std::error::Error for Error {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Io(e) | Self::Transport(e) => Some(e),
            _ => None,
        }
    }
}

/// A shared file lock. Drop **after** all work that may access this revision.
#[derive(Debug)]
#[must_use = "dropping the lease permits removal"]
pub struct Lease {
    path: PathBuf,
    lock: File,
}

impl Lease {
    /// Verified model directory.
    pub fn path(&self) -> &Path {
        &self.path
    }

    /// Transfer ownership of the locked file to a host. Keep it open and locked
    /// as long as any decoder may still use the directory.
    pub fn into_file(self) -> File {
        self.lock
    }
}

/// Operations on one revision. Construction does not touch the filesystem.
#[derive(Clone, Debug)]
pub struct Model<'a> {
    root: PathBuf,
    path: PathBuf,
    manifest: Manifest<'a>,
    total: u64,
}

impl<'a> Model<'a> {
    /// Validate the host's absolute, private root and trusted manifest.
    /// Names use ASCII letters, digits, dots, underscores and hyphens; no leading
    /// or trailing dots, Windows device names or case-insensitive duplicates.
    pub fn new(root: impl Into<PathBuf>, manifest: Manifest<'a>) -> Result<Self, Error> {
        let root = root.into();
        if !root.is_absolute() || root.file_name().is_none() || !valid_name(manifest.revision) {
            return Err(Error::UnsafePath);
        }
        if manifest.files.is_empty() {
            return Err(Error::InvalidManifest);
        }

        let mut names = HashSet::new();
        let mut total = 0_u64;
        for file in manifest.files {
            if !valid_name(file.name) {
                return Err(Error::UnsafePath);
            }
            if !names.insert(file.name.to_ascii_lowercase())
                || file.sha256.len() != 64
                || !file.sha256.bytes().all(|b| b.is_ascii_hexdigit())
            {
                return Err(Error::InvalidManifest);
            }
            total = total.checked_add(file.size).ok_or(Error::InvalidManifest)?;
        }
        Ok(Self {
            path: root.join(manifest.revision),
            root,
            manifest,
            total,
        })
    }

    /// Expected installation path. Use a [`Lease`] before reading it.
    pub fn path(&self) -> &Path {
        &self.path
    }

    /// Combined size of all declared files, excluding store metadata.
    pub fn total_bytes(&self) -> u64 {
        self.total
    }
}

fn valid_name(name: &str) -> bool {
    if name.is_empty()
        || name.starts_with('.')
        || name.ends_with('.')
        || !name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
    {
        return false;
    }
    let stem = name.split('.').next().unwrap().to_ascii_uppercase();
    !matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL")
        && !matches!(
            stem.as_bytes(),
            [b'C', b'O', b'M', b'0'..=b'9'] | [b'L', b'P', b'T', b'0'..=b'9']
        )
}
